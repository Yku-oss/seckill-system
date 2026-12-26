package com.example.seckill.task;

import com.example.seckill.config.mq.OrderTimeoutMQConfig;
import com.example.seckill.config.mq.SeckillCorrelationData;
import com.example.seckill.entity.MqFailLog;
import com.example.seckill.mapper.MqFailLogMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * MQ 失败消息重投任务 —— 补上「mq_fail_log 表」的最后一环
 *
 * ========== 为什么需要它？ ==========
 *   MqConfirmCallback / MqReturnsCallback 只做了一半：
 *     ✅ 把失败消息【写进 mq_fail_log 表】
 *     ❌ 但没人【重新投递】→ 消息永远躺在表里 → 可靠性链路断在这里
 *
 *   本类就是那个"翻笔记本重投"的人。
 *
 * ========== 它在四道传送带里的位置 ==========
 *   ① 生产者 → Exchange  ─┐
 *   ② Exchange → Queue   ─┤ 掉货 → 存 mq_fail_log → 【本类重投】→ 回到 ①
 *   ③ Queue → 磁盘        │ 掉货 → 框架自己兜（durable）
 *   ④ Queue → 消费者      ┘ 掉货 → 框架自己兜（重试 + DLQ）
 *
 * ========== 安全性设计 ==========
 *   1. 单条失败不影响其他消息（try-catch 包住每条）
 *   2. 整个任务抛异常不能让调度线程挂掉（最外层再包一层）
 *   3. 有最大重投次数，防止"永远投不成功"的消息无限循环（毒消息）
 *   4. 单批限量，避免一次捞出几万条把内存/连接打爆
 */
@Slf4j
@Component
public class MqFailRetryTask {

    private final MqFailLogMapper failLogMapper;
    private final RabbitTemplate rabbitTemplate;

    /** 最多重投几次，超过就置为"放弃"（status=2），等人工处理 */
    private static final int MAX_RETRY = 3;

    /** 一次最多捞出多少条重投（防止一次拉爆） */
    private static final int BATCH_SIZE = 100;

    public MqFailRetryTask(MqFailLogMapper failLogMapper, RabbitTemplate rabbitTemplate) {
        this.failLogMapper = failLogMapper;
        this.rabbitTemplate = rabbitTemplate;
    }

    /**
     * 每 60 秒扫一次 mq_fail_log，把 status=0（待重投）的消息重新发出去。
     *
     * fixedDelay：上一次【执行完】之后，再等 60 秒才执行下一次。
     *   —— 用 fixedDelay 而不是 fixedRate，避免上一轮没跑完下一轮又压上来。
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void retryFailedMessages() {
        List<MqFailLog> pendingList;
        try {
            pendingList = failLogMapper.selectPending(MAX_RETRY, BATCH_SIZE);
        } catch (Exception e) {
            // DB 挂了：本轮放弃，等下一轮。绝不能让异常把调度线程干掉
            log.error("【重投任务】查询待重投消息失败", e);
            return;
        }

        if (pendingList == null || pendingList.isEmpty()) {
            return;   // 没有待重投的，静默返回（不要刷日志）
        }

        log.info("【重投任务】本轮待重投 {} 条", pendingList.size());

        for (MqFailLog item : pendingList) {
            try {
                doRetry(item);
            } catch (Exception e) {
                // 单条重投失败：记录，继续处理下一条
                log.warn("【重投任务】重投失败，id={}", item.getId(), e);
                safeMarkRetryFailed(item.getId());
            }
        }
    }

    /**
     * 重投单条消息。
     *
     * 面单三要素：exchange + routingKey + body —— 缺 routingKey 就无法定位队列，只能转人工。
     *
     * 面单还带 failLogId：confirm 回调看到它就知道「这条是重投」，不会重复 insert 一条新记录。
     *
     * I10：成功判据换成 publisher confirm —— 发送后用 cd.getFuture().get(3s) 等 broker 回执，
     *   ack 才 markSuccess；nack / 超时 / 同步异常都算失败，由本方法自己记一次账。
     *   后续消费失败会走原有的重试 + 死信链路，那时归 DLQ 管。
     */
    private void doRetry(MqFailLog item) {
        // 逻辑是 :  先进行判断路由是否为空，因为在丢掉的过程中信息遗失
        // 如果 为空 就得进行人工补偿，记录id，然后将其放入表中进行持久化，不为空就进行下一部分
        // 依旧是将其拆分，进行重新发送,发送完后再进行回馈，方便判断
        String routingKey = item.getRoutingKey();
        Object messageBody = item.getMessageBody();
        String exchangeName = item.getExchangeName();
        // returns 回调拿不到 CorrelationData（协议限制），落库时 correlation_id 为 NULL；
        // 但 CorrelationData 的 id 不允许为空，否则构造就抛 IllegalArgumentException。
        // 用失败记录的主键补一个稳定 id（confirm 回调对 failLogId 非空的消息本来就短路）。
        String correlationId = item.getCorrelationId();
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = "failLog-" + item.getId();
        }
        // 创建一个对象，一起发送，防止第二次重试的时候丢掉信息
        SeckillCorrelationData cd = new SeckillCorrelationData(
                correlationId, item.getMessageBody(), exchangeName, routingKey,item.getId());


        if (routingKey == null || routingKey.isBlank()) {
            log.warn("【重投任务】id={} 缺 routingKey，无法重投，转人工", item.getId());
            safeMarkRetryFailed(item.getId());
            return;
        }

        // 延迟消息必须在重投时重新设置消息级 TTL：
        //   mq_fail_log 只存 body，不存消息属性；不补 TTL 的话，去掉队列级 TTL 后
        //   这条消息会永远躺在延迟队列里。用 body 第 4 段的 expireAt 重算剩余时间，
        //   重投不会把 30 分钟重新计时。
        final Long delayTtl = OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY.equals(routingKey)
                ? resolveDelayTtl(messageBody)
                : null;

        // 默认交换机用 "" 表示，统一走带 exchange 的重载，少一层分支
        String exchange = (exchangeName == null || exchangeName.isBlank()) ? "" : exchangeName;

        // 发送 + 等回执必须放在同一个 try 里：失败只有这一个出口（catch），
        // 不会出现「内层记一次、外层再记一次」导致 retry_count 一次 +2。
        try {
            if (delayTtl == null) {
                rabbitTemplate.convertAndSend(exchange, routingKey, messageBody, cd);
            } else {
                rabbitTemplate.convertAndSend(exchange, routingKey, messageBody, message -> {
                    message.getMessageProperties().setExpiration(String.valueOf(delayTtl));
                    return message;
                }, cd);
            }

            // convertAndSend 返回 void，只代表字节写进了 socket；真正的成败看 broker 的 publisher confirm。
            // getFuture() 只有三种结局：ack（isAck=true）、nack（isAck=false）、broker 不说话（超时）。
            // 3 秒是「broker 半死不活」的止损线 —— 正常回执是毫秒级。
            CorrelationData.Confirm c = cd.getFuture().get(3, TimeUnit.SECONDS);
            if (!c.isAck()) {
                throw new AmqpException("broker nack: " + c.getReason());
            }

            failLogMapper.markSuccess(item.getId());
            log.info("【重投任务】已重投（已确认），id={}, 交换机={}, 路由={}, ttl={}, 信息={}", item.getId(),
                    (exchange.isEmpty() ? "默认" : exchange),
                    routingKey, (delayTtl == null ? "无" : delayTtl), messageBody);
        } catch (Exception e) {
            // 同步发送异常 / nack / confirm 超时，全部在这里记一次账。
            // 不要再往外抛：外层 retryFailedMessages 还有一层 catch，抛出去会重复记账。
            safeMarkRetryFailed(item.getId());
            log.warn("【重投任务】未确认，id={}", item.getId(), e);
        }
    }

    /**
     * 延迟消息重投时的剩余 TTL。
     *
     * body 4 段：userId:goodsId:orderNo:expireAt。
     * 3 段老消息没有 expireAt，按默认超时兜底 —— 否则去掉队列级 TTL 后会永久滞留。
     * 已经过期的消息给 1ms，让它立刻死信去取消。
     */
    private Long resolveDelayTtl(Object messageBody) {
        String body = messageBody == null ? "" : String.valueOf(messageBody);
        String[] parts = body.split(":");
        if (parts.length >= 4) {
            try {
                long expireAt = Long.parseLong(parts[3]);
                return Math.max(1L, expireAt - System.currentTimeMillis());
            } catch (NumberFormatException e) {
                log.warn("【重投任务】expireAt 非法，按默认超时处理：{}", body);
            }
        }
        return (long) OrderTimeoutMQConfig.ORDER_TIMEOUT_MS;
    }

    /** 标记重投失败（再包一层 try-catch，防止 DB 又挂了把循环打断） */
    private void safeMarkRetryFailed(Long id) {
        try {
            failLogMapper.markRetryFailed(id, MqFailRetryTask.MAX_RETRY);
        } catch (Exception e) {
            log.error("【重投任务】标记失败状态也失败了，id={}", id, e);
        }
    }
}
