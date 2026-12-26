package com.example.seckill.consumer;

import com.example.seckill.config.mq.OrderTimeoutMQConfig;
import com.example.seckill.config.mq.RabbitMQConfig;
import com.example.seckill.config.mq.SeckillCorrelationData;
import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.service.StockCompensationService;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;


/**
 * 秒杀订单消费者 —— MQ 削峰的核心
 *
 * 主流程（doSeckillByRedis）扣完库存后只发一条消息就返回，
 * 真正"落单"由这里异步完成：MQ 把洪峰排队，消费者按自己节奏慢慢落库，DB 不被瞬时打爆。
 */
@Slf4j
@Component
public class OrderConsumer {

    private final SeckillOrderMapper orderMapper;
    private final StockCompensationService stockCompensationService;
    private final RabbitTemplate rabbitTemplate;


    @Value("${seckill.mq.fail-test:false}")
    private boolean failTest;

    public OrderConsumer(SeckillOrderMapper orderMapper,
                         StockCompensationService stockCompensationService, RabbitTemplate rabbitTemplate) {
        this.orderMapper = orderMapper;
        this.stockCompensationService = stockCompensationService;
        this.rabbitTemplate = rabbitTemplate;
    }


    private void sendDelayMessage(String body, Long expireAt){

        String orderNo = body.split(":")[2];
        long now = System.currentTimeMillis();
        long deadline = (expireAt != null) ? expireAt : now + OrderTimeoutMQConfig.ORDER_TIMEOUT_MS;
        long ttl = Math.max(1, deadline - now);
        String exchange = OrderTimeoutMQConfig.SECKILL_DELAY_EXCHANGE;
        String routingKey = OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY;
        SeckillCorrelationData cd = new SeckillCorrelationData(
                orderNo + ":delay", body, exchange, routingKey);
        rabbitTemplate.convertAndSend(exchange, routingKey, body, msg -> {
            msg.getMessageProperties().setExpiration(String.valueOf(ttl));
            return msg;
        }, cd);
        log.info("【延迟消息】已发送：orderNo={}, ttl={}ms", orderNo, ttl);

    }


    @RabbitListener(queues = RabbitMQConfig.SECKILL_ORDER_QUEUE)
    public void consume(String message) {
        // 消息格式：userId:goodsId:orderNo:expireAt（expireAt 是毫秒时间戳）
        // 兼容老消息：只有 3 段时 expire_time 留空，订单页按 create_time + timeout 兜底
        String[] parts = message.split(":");
        Long userId = Long.valueOf(parts[0]);
        Long goodsId = Long.valueOf(parts[1]);
        String orderNo = parts[2];
        // 兼容 3 段老消息：没有 expireAt 时交给 sendDelayMessage 用默认超时兜底。
        // 直接取 parts[3] 会数组越界 → 老消息每次消费都失败 → 重试 3 次后进 DLQ。
        Long expireAt = parts.length >= 4 ? Long.valueOf(parts[3]) : null;

        // 测试开关：故意失败，用于验证「重试 → 死信队列」链路
        // 必须放在落库【之前】，否则数据会脏（重试会重复插入）
        if (failTest) {
            throw new RuntimeException("【测试】故意失败，验证死信链路 " + orderNo);
        }

        // 重建订单并落库（异步）
        SeckillOrder order = new SeckillOrder();
        order.setOrderNo(orderNo);
        order.setUserId(userId);
        order.setGoodsId(goodsId);
        order.setStatus(0);

        // 支付截止时刻：生产端抢购成功时算好，随消息传过来。
        // 用系统时区转成 LocalDateTime —— 存进去的是「本地墙上时间」，与 MySQL 的 NOW() 同源。
        if (parts.length >= 4) {
            order.setExpireTime(LocalDateTime.ofInstant(
                    Instant.ofEpochMilli(Long.parseLong(parts[3])), ZoneId.systemDefault()));
        }


        // ========== 幂等：重复投递必须"当成功"，不能当失败 ==========
        // 什么情况会重复投递？
        //   ① 消费者 insert 成功后、ack 之前进程被杀/网络断
        //      → broker 认为没消费成功 → 消息重新入队 → 又被消费一次
        //   ② 网络抖动导致 ack 丢失
        //
        // ⚠️ 不处理会怎样？
        //   insert 撞上 uk_order_no 唯一键 → 直接进行return
        //   → 被 Spring AMQP 当成"消费失败" → 内存重试 3 次 → 3 次都撞唯一键
        //   → 消息进死信队列 seckill.order.dlq
        //   数据没错，但一条本该"静默跳过"的消息变成了死信告警，污染 DLQ。
        //
        // ✅ 正确处理：唯一键冲突 = "这条订单已经落过库了" = 本次消费【成功】
        //    直接 return → Spring 替你 basicAck → 消息正常删除，不进 DLQ
        try {
            orderMapper.insert(order);
        } catch (DuplicateKeyException e) {
            // 撞唯一键 = 这一单没插进去。但要分清撞的是哪一个键 —— 两者的补偿动作完全不同：
            //   · uk_order_no：同一个 orderNo 已落库 = 消息重复投递，库存早就正确扣过 → 什么都不做
            //   · uk_user_goods：该用户已买过这个商品 = 重复购买，这一单没落成，但下单时
            //     DB + Redis 各扣了一次 → 两边都要还回去
            //
            // ⚠️ 原来靠 e.getMessage().contains("uk_user_goods") 判断（I5）：
            //    异常文本一改（索引改名/换驱动/消息截断）就误判，已扣库存永不回补。
            //    改成【按 orderNo 主动查库】—— 查得到就是 uk_order_no，查不到就是 uk_user_goods。
            //    这只看数据事实，不依赖异常文案。
            SeckillOrder existing = orderMapper.selectByOrderNo(orderNo);
            if (existing != null) {
                // 订单已落过库 = 上一次消费没走完（延迟消息可能还没发）或单纯重复投递。
                // ⚠️ 这里不能 return —— A 方案的核心就是把「落单」和「注册超时」放在同一个
                //    ack 保护区里：上次若死在发延迟消息之前，靠这次重投补上。
                //    重复发延迟消息无害，OrderTimeoutConsumer 按订单状态幂等。
                log.info("订单已存在，幂等跳过落库（uk_order_no），继续补发延迟消息：orderNo={}", orderNo);
            } else {
                // 查不到这个 orderNo → 只能是撞了 uk_user_goods（重复购买）→ 回补
                // 走可重入补偿单元：按 orderNo 判完成，DB/Redis 各自幂等。
                // 原来的 setIfAbsent 是「先占位后做事」（I6）：占位后崩 → 重试拿到 false
                // 以为补过了、其实没补；TTL 1 天后过期重投 → 又重复补。换成完成标记彻底解决。
                stockCompensationService.compensate(orderNo, goodsId);
                log.warn("用户重复购买，已回补库存（DB + Redis）：goodsId={}, orderNo={}", goodsId, orderNo);
                return;   // ← 这一单没落成，没有超时可注册，直接 ack
            }
        }
        sendDelayMessage(message, expireAt);
        log.info("【MQ异步落单】orderNo={}, userId={}, goodsId={}", orderNo, userId, goodsId);
    }

}
