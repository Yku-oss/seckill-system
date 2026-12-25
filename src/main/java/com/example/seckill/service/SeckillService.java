package com.example.seckill.service;

import java.util.UUID;
import java.time.Clock;

import com.example.seckill.config.OrderTimeoutMQConfig;
import com.example.seckill.config.RabbitMQConfig;
import com.example.seckill.config.SeckillCorrelationData;
import com.example.seckill.config.TimeConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.seckill.common.Result;
import com.example.seckill.common.SeckillResult;
import com.example.seckill.entity.MqFailLog;
import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.MqFailLogMapper;
import com.example.seckill.mapper.SeckillGoodsMapper;
import com.example.seckill.mapper.SeckillOrderMapper;


/**
 * 秒杀服务 —— 交易编排（下单 / 支付 / 取消）。
 *
 * 职责边界（遗漏4 拆分后）：
 *   · 本类：主链路编排（限流 → Redis 闸门 → DB 兜底 → 发 MQ）、支付、取消、MQ 失败兜底
 *   · RedisScriptRepository：所有 Lua 脚本与执行（限流 / 主闸门 / 撤回 / 回补 / 补偿）
 *   · SeckillQueryService：商品与订单的只读查询
 *   · StockCompensationService：库存回补与撤回（DB + Redis 各自幂等）
 *
 * 核心：超卖问题（Oversell）
 *   bug 版（check-then-act 先查后改）：SELECT stock → 判断 >0 → UPDATE
 *   两个并发请求都读到 stock=1、都通过判断、都 UPDATE → 库存变 -1（超卖）
 *
 *   本版（正确版）：UPDATE ... SET stock = stock - 1 WHERE id = ? AND stock > 0
 *   MySQL 行锁保证这条语句原子，天然防超卖 —— 这是最后一道防线
 */
@Service
@Slf4j
public class SeckillService {
    private final RabbitTemplate rabbitTemplate;
    private final SeckillGoodsMapper goodsMapper;
    private final SeckillOrderMapper orderMapper;
    private final MqFailLogMapper failLogMapper;
    private final StockCompensationService stockCompensationService;
    private final RedisScriptRepository scriptRepository;

    // ===== 限流参数：正常档从 application.yml 读，运行时可被 MqBackpressureTask 动态降档 =====
    private final SeckillRateLimitPolicy rateLimitPolicy;
    private final Clock clock;
    /** 支付截止时长（毫秒），来自 seckill.order.timeout-ms */
    private final long timeoutMs;

    public SeckillService(SeckillGoodsMapper goodsMapper, SeckillOrderMapper orderMapper,
                          RabbitTemplate rabbitTemplate,
                          MqFailLogMapper failLogMapper,
                          StockCompensationService stockCompensationService,
                          RedisScriptRepository scriptRepository,
                          SeckillRateLimitPolicy rateLimitPolicy, Clock clock,
                          @Value("${seckill.order.timeout-ms:1800000}") long timeoutMs) {
        this.goodsMapper = goodsMapper;
        this.orderMapper = orderMapper;
        this.rabbitTemplate = rabbitTemplate;
        this.failLogMapper = failLogMapper;
        this.stockCompensationService = stockCompensationService;
        this.scriptRepository = scriptRepository;
        this.rateLimitPolicy = rateLimitPolicy;
        this.clock = clock;
        this.timeoutMs = timeoutMs;
    }

    /**
     * ⚠️ 这里【故意不加 @Transactional】（原来那个注解是同步落单时代遗留的）。
     *   方法里唯一的写是 goodsMapper.deductStock，单条 UPDATE 自动提交本身就是原子的；
     *   而事务会把 InnoDB 行锁一直持到方法返回 —— 后面两次 convertAndSend 都会被算进锁里，
     *   高并发下等于让所有抢同一商品的请求一起等 MQ 的网络往返。
     *   发送移出事务后，失败照样靠 mq_fail_log + 重投兜底，一致性不依赖事务。
     */
public Result<?> doSeckillByRedis(Long userId, Long goodsId) {
    // 全局限流窗口（容量、速率均从配置读，便于压测时调整）
    // 全局限流窗口：档位由 SeckillRateLimitPolicy 持有，背压任务可在积压时把它收紧
    SeckillRateLimitPolicy.limit limit = rateLimitPolicy.current();
    Long allowed = scriptRepository.tryTokenBucket("seckill:limit:all", limit.capacity(), limit.rate());
    if(allowed == null || allowed == 0){
        return  Result.error(429, "请求过于频繁，请稍后重试");
    }
    
    
    // ===== 一人一单（预检，放在最前面省资源）=====
    // 这个用户已经抢过这个商品 → 直接拒绝，不用去扣 Redis 库存
    if (orderMapper.selectByUserAndGoods(userId, goodsId) != null) {
        return Result.error(400, "每人限购一件");
    }

    // ===== ② 先定单号：它在 Redis 标记里当「凭证」，必须早于 Lua =====
    String orderNo = "yku" + UUID.randomUUID().toString().replace("-", "");

    long t1 = clock.millis();
    // ===== ③ Redis 原子闸门：查时间窗 → 查标记 → 查库存 → 扣减 + 写标记，五步同一个脚本 =====
    //   主链路唯一的 Redis 闸门（脚本本体在 RedisScriptRepository）
    Long result = scriptRepository.tryAcquireStock(goodsId, userId, orderNo);
    long t2 = clock.millis();

    if (result == null) return Result.error(500, "系统繁忙");
    if (result == -3) return Result.error(400, "活动未开始，敬请期待");
    if (result == -4) return Result.error(400, "活动已结束");
    if (result == -2) return Result.error(400, "每人限购一件");
    if (result == -1) return Result.error(400, "商品不存在");
    if (result == -5) {
        log.error("时间窗数据缺失：goodsId={}，seckill:time 里缺少 {}:start 或 {}:end", goodsId, goodsId, goodsId);
        return Result.error(500,"系统繁忙");
    }
    if (result == 0)  return Result.error(400, "已售罄");

    // ===== ④ DB 兜底，从数据库中扣除 =====
    int rows = goodsMapper.deductStock(goodsId);
    // t3 必须取在 DB 扣减【之后】，否则 t3-t2≈0，DB 耗时永远显示 0
    long t3 = clock.millis();
    if (rows == 0) {
        // DB 没扣成 → 把 Redis 那一步整体撤回，否则用户会被自己的标记永久挡住（少卖）
        // 撤回逻辑归 StockCompensationService：与「取消/超时回补」同属库存补偿，方向相反
        stockCompensationService.rollbackSeckill(userId, goodsId, orderNo);
        return Result.error(400, "库存不足");
    }

    // 创建时间戳
    long expireAt = clock.millis() + timeoutMs;
    // 扣成功 → 发 MQ 消息（异步落单，削峰），不再同步 insert
    String body = userId + ":" + goodsId + ":" + orderNo + ":" + expireAt;
    // 消息格式：userId:goodsId:orderNo:expireAt（消费者靠前三样重建订单，expireAt 是支付截止时刻）



    // 订单消息（异步落单）+ 延迟消息（30 分钟后超时取消）两条都走 sendWithFallback：
    // 同步发送抛异常时不往外抛，而是落 mq_fail_log 由重投任务补发。
    // 这样 DB 事务正常提交、Redis 预减保持不变，订单靠重投最终落库，三处数据一致。
    sendWithFallback("", RabbitMQConfig.SECKILL_ORDER_QUEUE,
            body, orderNo + ":order");

    // 延迟消息：TTL = 截止时刻 - 发送此刻；消息级 TTL，不再依赖队列声明的 x-message-ttl。
    // 重投时由 MqFailRetryTask 用 body 里的 expireAt 重新算，body 本身不变。
    long delayTtl = Math.max(1, expireAt - clock.millis());
    sendWithFallback(OrderTimeoutMQConfig.SECKILL_DELAY_EXCHANGE,
            OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY,
            body, orderNo + ":delay", delayTtl);

    long t4 = clock.millis();
    log.info("耗时拆解: Redis={}ms, DB={}ms, MQ={}ms, 总={}ms",
            t2 - t1, t3 - t2, t4 - t3, t4 - t1);

    return Result.success(new SeckillResult(orderNo, "抢购成功，订单处理中"));
}

    /** 普通消息（不设 TTL）—— 订单消息走这个 */
    // 思路就是先正常发送消息，然后再调用的方法中，再发送延迟消息，顺便还可以保证发送的消息不会缺失部分信息
    private void sendWithFallback(String exchange, String routingKey, String body, String id) {
        sendWithFallback(exchange, routingKey, body, id, null);
    }

    /**
     * 发 MQ 消息，同步发送异常时落 mq_fail_log 兜底（B1 / K6 缺口修复）
     *
     * ========== 为什么 catch 住不往外抛 ==========
     *   DB 扣减是自动提交的（doSeckillByRedis 已不带事务），抛异常回滚不了库存 ——
     *   异常只会一路冒到 Controller 变成 500，于是：
     *     · DB 库存：已经扣掉 1，撤不回来
     *     · Redis 库存 + 一人一单标记：保持预减（不受 Spring 事务管）
     *     · 用户：看到 500 以为没抢到，重试又被自己的标记挡住 → 客诉
     *     · 订单：消息根本没发出去，这一单永久缺失
     *   等于「钱货两空 + 用户不知道」，而且系统无感。
     *
     *   正确做法：异常时【不回滚、不撤回】，把失败消息连同完整面单落进 mq_fail_log，
     *   由 MqFailRetryTask 每 60s 补发。这样：
     *     · DB 库存：正常提交（已扣 1）
     *     · Redis 库存 + 标记：保持预减状态
     *     · 订单：重投成功后消费者异步落库
     *   三处最终一致。confirm/returns 回调覆盖不到「建连就抛异常」这段（K6），
     *   所以必须在发送方自己落库。
     *
     * ⚠️ 为什么不能像 DB 扣减失败那样 rollbackSeckill：
     *   撤回会删标记 + 库存 +1，但消息仍会通过重投落单 → 库存多出来一件（超卖）。
     *
     * @param exchange    交换机（"" = 默认交换机）
     * @param routingKey  路由键（默认交换机下=队列名）
     * @param body        消息体 "userId:goodsId:orderNo:expireAt"
     * @param id          CorrelationData 身份证，用于日志和重投定位
     * @param ttlMs       消息级 TTL（毫秒）；null = 不设（订单消息），非 null = 延迟消息
     */
    // 同步进行发送信息
    private void sendWithFallback(String exchange, String routingKey, String body,
                                  String id, Long ttlMs) {
        try {
            // 自己创建的变量，用于面单，发送消息后会查看缺失什么
            SeckillCorrelationData cd = new SeckillCorrelationData(id, body, exchange, routingKey);
            if (ttlMs == null) {
                // 普通消息：不设过期时间
                rabbitTemplate.convertAndSend(exchange, routingKey, body, cd);
            } else {
                // 延迟消息：TTL 放消息属性，随消息进队列，不进 body
                rabbitTemplate.convertAndSend(exchange, routingKey, body, message -> {
                    message.getMessageProperties().setExpiration(String.valueOf(ttlMs));
                    return message;
                }, cd);
            }
        } catch (Exception e) {
            // 同步发送就失败（建连超时/ broker 宕机）——confirm/returns 都不会触发，
            // 只能在这里落库，交给 MqFailRetryTask 重投。绝不能让异常冒出去触发 DB 回滚。
            log.error("【MQ 同步发送失败】已落 mq_fail_log 待重投，id={}, exchange={}, routingKey={}, body={}",
                    id, exchange, routingKey, body, e);
            recordSendFailure(id, exchange, routingKey, body, e);
        }
    }

    /** 落库失败消息；落库本身失败也不能抛出（否则又触发 DB 回滚），只剩日志 + 对账兜底 */
    private void recordSendFailure(String id, String exchange, String routingKey, String body, Exception e) {
        try {
            MqFailLog failLog = new MqFailLog();
            failLog.setCorrelationId(id);
            failLog.setExchangeName(exchange);
            failLog.setRoutingKey(routingKey);
            failLog.setMessageBody(body);
            failLog.setFailType(MqFailLog.TYPE_SEND_EXCEPTION);
            failLog.setFailReason(e.getClass().getSimpleName() + ": " + e.getMessage());
            failLog.setRetryCount(0);
            failLog.setStatus(MqFailLog.STATUS_PENDING);
            failLogMapper.insert(failLog);
        } catch (Exception dbEx) {
            // 最坏情况：MQ 挂了、DB 也写不进 —— 双重故障，只能靠日志告警 + 对账
            log.error("【MQ 失败落库也失败】需人工介入，id={}, body={}", id, body, dbEx);
        }
    }

    @Transactional
    public Result<?> payOrder(String orderNo,Long userId) {
        int lows = orderMapper.makePaid(orderNo,userId);
        if(lows == 0){
            // 影响 0 行有两种可能：订单号不存在，或者它已经不是「待支付」了（已支付/已取消）。
            // 文案不能只写"订单不存在" —— 用户刚付完再点一次，会以为自己这单凭空消失了。
            return Result.error(400,"订单不存在、不属于你或状态已变更，请刷新后重试");
        }
        return Result.success("支付成功");
    }

        @Transactional
    public Result<?> cancelOrder(String orderNo,Long userId) {
        // 1. 查订单，拿到 goodsId（取消要还库存，得知道是哪个商品）
        SeckillOrder order = orderMapper.selectByOrderNo(orderNo);
        if (order == null || !userId.equals(order.getUserId())) {
            return Result.error(404, "订单不存在或无权操作");
        }

        // 2. 取消订单（只有 status=0 待支付的才能取消成 2）
        int rows = orderMapper.cancel(orderNo,userId);
        if (rows == 0) {
            return Result.error(400, "订单不是待支付状态，无法取消");
        }
        // 3. 取消成功 → 把库存加回去（DB + Redis 两边都要补！）
        //    只补 DB 不补 Redis → Redis 仍显示售罄 → 商品再也卖不出去（少卖）
        //    走可重入单元：与超时取消共用 orderNo 幂等锚点，
        //    避免「手动取消后延迟消息又到」时重复补库存（I1）。
        stockCompensationService.compensate(orderNo, order.getGoodsId());
        return Result.success("取消成功");
    }
        // 消息队列（保留给 /mq/test 接口做连通性测试）
        public void sendOrderMessage(String orderNo) {
            rabbitTemplate.convertAndSend(RabbitMQConfig.SECKILL_ORDER_QUEUE, orderNo);
        }

}
