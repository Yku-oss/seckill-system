package com.example.seckill.task;

import com.example.seckill.config.RabbitMQConfig;
import com.example.seckill.service.SeckillRateLimitPolicy;
import com.rabbitmq.client.AMQP;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * MQ 背压：用 AIMD（乘性减、加性增）闭环调节令牌桶，让入口速率自动收敛到
 * DB + 消费者当前真正能承受的水平。
 *
 * <p>为什么不用「阈值 = μ × 可容忍延迟」：
 * μ 不是常数。同一台机器实测，空闲时 μ≈110 条/秒；被 100 并发请求压着时 μ≈4 条/秒
 * —— 请求线程占满了 Hikari 的 20 个连接，消费者排队拿不到连接，退化成几乎不动。
 * 用 μ 算阈值，等于拿「取决于负载的量」去控制负载，是循环依赖。闭环只看队列涨不涨。
 *
 * <p>采样周期 3 秒的依据：实测积压从 0 涨到 700 只要 3.7 秒，
 * 采样周期必须明显小于系统恶化时间，否则每一轮都在追尾。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MqBackpressureTask {

    private final RabbitTemplate rabbitTemplate;
    private final SeckillRateLimitPolicy policy;

    /** 采样间隔（毫秒） */
    private static final long SAMPLE_INTERVAL_MS = 3000;

    /** 高水位：越过就认为开始失控（按恢复后 μ≈110 估算，排空约 4.5 秒） */
    private static final long HIGH_WATER = 500;

    /** 低水位：高水位的 1/4，与高水位构成滞回带，避免在阈值附近反复横跳 */
    private static final long LOW_WATER = 125;

    /**
     * 绝对兜底水位。AIMD 只判断「还在涨就继续降」，但队列一旦撞到 x-max-length
     * 开始拒收，深度就不再增长，AIMD 会误以为稳住了、停止下降 —— 而那时已经在丢消息。
     * 所以必须有绝对值兜底，且优先级高于趋势判断。
     */
    private static final long STOP_WATER = 1500;

    /** 增长速率阈值（条/秒）。连续两轮超过才降档，防单次抖动误触 */
    private static final long GROWTH_PER_SEC = 50;

    /**
     * 最低速率。不能取 0：Lua 只在「放行」时更新 last_refill，
     * rate=0 会让 last_refill 冻住，恢复瞬间 elapsed 巨大，一次性补满整桶，反而更炸。
     */
    private static final long MIN_RATE = 1;

    /** 恢复档位：从低往高逐档爬。直接跳回正常档会立刻再打爆一次 */
    private static final long[] RECOVER_STEPS = {1, 5, 20, 50};

    /** 连续增长轮数 / 连续平稳轮数 / 动作后的冷却轮数 */
    private int growStreak = 0;
    private int calmStreak = 0;
    private int cooldown = 0;

    /** 上一轮的队列深度；-1 表示还没采到 */
    private long lastDepth = -1;

    @Scheduled(fixedDelay = SAMPLE_INTERVAL_MS, initialDelay = 3000)
    public void adjust() {
        Long depth = readQueueDepth();
        if (depth == null) {
            // 查询失败绝不能当作「没积压」：保持当前档位，只告警
            SeckillRateLimitPolicy.limit now = policy.current();
            log.warn("【背压】队列深度读取失败，保持当前档位 capacity={} rate={}",
                    now.capacity(), now.rate());
            lastDepth = -1;
            return;
        }

        // 查询 生产速率的斜率 k
        long growth = (lastDepth < 0) ? 0 : (depth - lastDepth) / (SAMPLE_INTERVAL_MS / 1000);
        lastDepth = depth;

        // 刚动过手，先观察一轮，避免连续降档降到过低
        if (cooldown > 0) {
            cooldown--;
            return;
        }

        // ===== 最高优先级：绝对兜底 =====
        if (depth >= STOP_WATER) {
            if (policy.current().rate() > MIN_RATE) {
                long oldRate = policy.current().rate();
                policy.tighten(MIN_RATE, MIN_RATE);
                log.error("【背压】队列 {} 条已到兜底线 {}，直接切最低档 rate {} -> {}",
                        depth, STOP_WATER, oldRate, MIN_RATE);
            }
            growStreak = 0;
            calmStreak = 0;
            cooldown = 1;
            return;
        }

        // ===== 趋势判断 =====
        // 降档只看增长趋势，不看绝对深度：
        // 实测过反例——队列 919 条但正以 101 条/秒排空时，按「深度 ≥ 高水位就降档」
        // 会继续减半（25 -> 12），白白多限流十几秒。深度高只用来阻止恢复，不用来触发降档。
        if (growth > GROWTH_PER_SEC) {
            growStreak++;
            calmStreak = 0;
        } else {
            growStreak = 0;
            calmStreak = (depth <= LOW_WATER && growth <= 0) ? calmStreak + 1 : 0;
        }

        // 连续两轮在涨 → 乘性减半
        if (growStreak >= 2) {
            long oldRate = policy.current().rate();
            long newRate = Math.max(MIN_RATE, oldRate / 2);
            if (newRate < oldRate) {
                policy.tighten(newRate, newRate);
                log.warn("【背压】队列 {} 条、增长约 {}/s，降档 rate {} -> {}",
                        depth, growth, oldRate, newRate);
            }
            growStreak = 0;
            cooldown = 1;
            return;
        }

        // 连续三轮平稳/下降且低于低水位 → 升一档
        if (calmStreak >= 3 && policy.isTightened()) {
            long oldRate = policy.current().rate();
            long next = nextRecoverRate(oldRate);
            if (next >= policy.normalRate()) {
                policy.restore();
            } else {
                policy.tighten(next, next);
            }
            log.info("【背压】队列回落到 {} 条，升档 rate {} -> {}", depth, oldRate, next);
            calmStreak = 0;
            cooldown = 1;
        }
    }

    /** 取恢复序列里比当前速率大的第一档；都比当前小则回正常档 */
    private long nextRecoverRate(long current) {
        for (long step : RECOVER_STEPS) {
            if (step > current) {
                return step;
            }
        }
        return policy.normalRate();
    }

    /**
     * 用 passive declare 读队列当前消息数。
     * 不用 RabbitAdmin：本项目的连接工厂是自定义的，RabbitAdmin 没有自动装配；
     * queueDeclarePassive 在队列不存在时会抛异常，交给上层按「查询失败」处理。
     */
    private Long readQueueDepth() {
        try {
            Object result = rabbitTemplate.execute(channel -> {
                AMQP.Queue.DeclareOk ok = channel.queueDeclarePassive(RabbitMQConfig.SECKILL_ORDER_QUEUE);
                return (long) ok.getMessageCount();
            });
            return (result instanceof Long) ? (Long) result : null;
        } catch (Exception e) {
            log.warn("【背压】查询队列深度异常: {}", e.getMessage());
            return null;
        }
    }
}
