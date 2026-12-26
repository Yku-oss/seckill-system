package com.example.seckill.task;

import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.service.StockCompensationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 订单超时兜底扫描 —— I3-B
 *
 * ========== 为什么需要它 ==========
 *   超时取消原本只靠延迟消息驱动。I3-A 把「落单」和「注册超时」挪进同一个 ack 保护区后，
 *   窗口已经很小，但没有归零：
 *     · 消费者发延迟消息重试 3 次仍失败 → 消息进 DLQ，没人自动处理
 *     · 消费者没启动 / 队列积压太久没消费
 *     · 队列、binding 被人为改动
 *   这些情况下订单会永远停在 status=0，库存永久少卖 —— 而且对账查不出来：
 *   校验 A/B 用的是 countOccupied(status IN (0,1))，待支付订单算「占用中」，四项全平。
 *
 * ========== 它为什么不信任消息 ==========
 *   本任务不看队列、不看 mq_fail_log，只查订单表：
 *     status = 0 且 expire_time < NOW()  → 该取消了
 *   哪怕延迟消息全丢，只要订单在表里，就一定能被扫出来。
 *
 * ========== 为什么不会和 OrderTimeoutConsumer 打架 ==========
 *   · cancel 是条件更新（WHERE status = 0）：两条路谁先到谁成功，后到的影响 0 行
 *   · compensate 按 order_no 幂等：重复调用不会多补库存
 *   所以最坏结果是「取消一次、回补一次」，不会重复。
 *
 * ========== 固有代价 ==========
 *   扫描周期内（默认 5 分钟），已过期但没被取消的订单仍然占着库存。
 *   这是兜底任务的固有延迟，不是 bug —— 正常路径应该由延迟消息即时处理。
 */
@Slf4j
@Component
public class OrderTimeoutSweepTask {

    /** 单轮最多处理多少条：积压时不让一轮扫太久，剩下的下一轮继续 */
    private static final int BATCH_SIZE = 100;

    /** 单轮扫到超过这个数就告警：说明延迟消息在大面积丢失，不是零星兜底 */
    private static final int ALARM_THRESHOLD = 10;

    private final SeckillOrderMapper orderMapper;
    private final StockCompensationService stockCompensationService;

    public OrderTimeoutSweepTask(SeckillOrderMapper orderMapper,
                                 StockCompensationService stockCompensationService) {
        this.orderMapper = orderMapper;
        this.stockCompensationService = stockCompensationService;
    }

    /**
     * 每 5 分钟扫一轮过期未支付订单。
     *
     * fixedDelay：上一轮跑完再等 5 分钟，避免积压时两轮叠着跑（和 MqFailRetryTask 一致）。
     * initialDelay：错开启动瞬间，等预热和 MQ 消费者先起来。
     */
    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    public void sweepExpiredOrders() {
        List<SeckillOrder> expired;
        try {
            expired = orderMapper.selectExpiredPending(BATCH_SIZE);
        } catch (Exception e) {
            // DB 挂了：本轮放弃，不能让异常把调度线程干掉
            log.error("【超时兜底】查询过期订单失败", e);
            return;
        }

        if (expired == null || expired.isEmpty()) {
            return;   // 没有过期订单，静默返回（不要刷日志）
        }

        if (expired.size() > ALARM_THRESHOLD) {
            // 超过阈值说明不是零星兜底，而是延迟消息链路出问题了
            log.warn("【超时兜底】本轮扫到 {} 条过期未取消订单（阈值 {}），延迟消息可能在大面积丢失，需排查 DLQ / 消费者状态",
                    expired.size(), ALARM_THRESHOLD);
        } else {
            log.info("【超时兜底】本轮扫到 {} 条过期未取消订单", expired.size());
        }

        for (SeckillOrder order : expired) {
            try {
                handleOne(order);
            } catch (Exception e) {
                // 单条失败不影响其他（和其他定时任务一致）
                log.error("【超时兜底】处理失败，orderNo={}", order.getOrderNo(), e);
            }
        }
    }

    /**
     * 单条处理：和 OrderTimeoutConsumer 同一套动作，只是触发源从「消息」换成「表」。
     *
     * cancel 返回 0 说明期间状态变了（用户刚付款 / 并发取消），直接跳过、不回补。
     */
    private void handleOne(SeckillOrder order) {
        int rows = orderMapper.cancel(order.getOrderNo(), order.getUserId());
        if (rows == 0) {
            log.info("【超时兜底】无需取消（状态已变更，如用户已付款）：orderNo={}", order.getOrderNo());
            return;
        }
        stockCompensationService.compensate(order.getOrderNo(), order.getGoodsId());
        log.info("【超时兜底】已取消并回补库存（DB + Redis）：orderNo={}, goodsId={}",
                order.getOrderNo(), order.getGoodsId());
    }
}
