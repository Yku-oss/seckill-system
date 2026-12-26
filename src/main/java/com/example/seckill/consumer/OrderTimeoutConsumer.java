package com.example.seckill.consumer;

import com.example.seckill.config.mq.OrderTimeoutMQConfig;
import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.service.StockCompensationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * 订单超时消费者 —— 30 分钟后检查订单是否已支付
 *
 * ========== 它监听谁 ==========
 *   监听 seckill.order.timeout.queue（超时处理队列）
 *   消息能到这，说明已经在延迟队列里躺够 30 分钟，TTL 过期了
 *
 * ========== 它干什么 ==========
 *   收到消息后，查订单当前状态：
 *     · status = 0（待支付）→ 说明用户确实没付款 → 取消订单 + 回补库存
 *     · status = 1（已支付）→ 用户已经付了 → 什么都不做（千万不能取消！）
 *     · status = 2（已取消）→ 已经处理过了（幂等）→ 什么都不做
 *
 * ========== 为什么必须再查一次订单状态？ ==========
 *   因为消息是 30 分钟前发的，这 30 分钟里用户可能已经付款了！
 *   不能"消息一到就取消" —— 那会把已付款的订单也取消掉。
 *
 * ========== 幂等性 ==========
 *   MQ 可能重复投递（网络抖动、重试），所以：
 *   · cancel() 带 status=0 条件（已支付的改不了，天然幂等）
 *   · 只有 cancel 影响行数 > 0 时才回补库存（避免重复加库存）
 */
@Slf4j
@Component
public class OrderTimeoutConsumer {
    // MQ的思路就是 ： 消息进来 ->  查询订单 -> 判断状态 -> 取消 -> 还库存

    private final SeckillOrderMapper seckillOrderMapper;
    private final StockCompensationService stockCompensationService;

    public OrderTimeoutConsumer(SeckillOrderMapper seckillOrderMapper,
                                StockCompensationService stockCompensationService) {
        this.seckillOrderMapper = seckillOrderMapper;
        this.stockCompensationService = stockCompensationService;
    }

    @RabbitListener(queues = OrderTimeoutMQConfig.SECKILL_ORDER_TIMEOUT_QUEUE)
    public void consume(String message) {

        // ========== 第1步：解析消息 ==========
        // 消息格式："userId:goodsId:orderNo:expireAt"，比如 "8888:1:abc123:1798001800000"
        // split(":") 按冒号切开 → ["8888", "1", "abc123", "1798001800000"]
        String[] pair = message.split(":");

        // 校验：必须正好 4 段（生产端固定发 4 段），否则说明消息格式不对（脏数据），直接丢弃
        if (pair.length != 4) {
            log.warn("消息格式错误，丢弃：{}", message);
            return;   // ← 格式错了没法处理，直接结束
        }
        // orderNo = 第 3 段（下标从 0 开始，所以是 pair[2]）
        String orderNo = pair[2];

        // ========== 第2步：查订单当前状态 ==========
        // ⚠️ 为什么要查？因为消息是 30 分钟前发的，这期间用户可能已经付款了！
        //    不能"消息一到就取消"，必须先看订单【现在】是什么状态
        SeckillOrder order = seckillOrderMapper.selectByOrderNo(orderNo);

        // 订单查不到 → 可能被清理了，没法处理，结束
        if (order == null) {
            log.info("订单不存在：{}", orderNo);
            return;
        }

        // ========== 第3步：判断状态，决定"跳过"还是"继续" ==========
        // 订单状态：0=待支付  1=已支付  2=已取消
        // 思考方式：只有【待支付】才需要取消，其他都要跳过
        int status = order.getStatus();

        // 已支付 → 用户付过钱了，绝对不能取消！
        // 这叫"要跳过"→ 用 return 提前退出
        if (status == 1) {
            log.info("订单已支付，跳过：{}", orderNo);
            return;
        }

        // ========== 第3步续：状态分流 ==========
        // ⚠️ status=2（已取消）【不能 return】—— 这正是补偿死局（I1）的根：
        //    「cancel 成功、回补途中崩了」→ MQ 重投 → 若这里 return，库存永远补不回。
        //    改法：status=2 时也走幂等补偿单元（已完成的边自动跳过，未完成的那边补上）。

        if (status == 0) {
            // 待支付 → 尝试取消。cancel() 带 status=0 条件，天然幂等：
            //   返回 1 → 本次取消成功，继续回补
            //   返回 0 → 期间状态变了（刚付款/并发取消）→ 不回补，直接结束
            int rows = seckillOrderMapper.cancel(orderNo, order.getUserId());
            if (rows == 0) {
                log.info("无需取消（状态已变更，如用户已付款）：{}", orderNo);
                return;
            }
        }
        // status=0 且取消成功、或 status=2（取消过但补偿可能没做完）→ 都走补偿
        // status=1 已支付 已在上面 return；其他非法状态不强求，尊重数据

        // ========== 第4步：回补库存（可重入单元）==========
        // 调 StockCompensationService.compensate()：
        //   · 按 orderNo 判完成，DB / Redis 两边各自幂等
        //   · 回补失败抛异常 → MQ 重投 → 重入时已完成的边跳过、未完成的那边补上
        //   · 重复重入也不会多加（db_done + Redis 完成标记双重挡住）
        stockCompensationService.compensate(orderNo, order.getGoodsId());

        log.info("订单超时处理完成，库存已回补（DB + Redis）：orderNo={}, goodsId={}",
                orderNo, order.getGoodsId());
    }


}
