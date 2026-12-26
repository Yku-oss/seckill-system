package com.example.seckill.task;

import com.example.seckill.config.mq.OrderTimeoutMQConfig;
import com.example.seckill.config.mq.RabbitMQConfig;
import com.example.seckill.config.mq.SeckillCorrelationData;
import com.example.seckill.entity.MqFailLog;
import com.example.seckill.mapper.MqFailLogMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 重投任务：
 *   ① 延迟消息必须按 body 里的 expireAt 重算 TTL，普通消息不带 TTL；
 *   ② I10 之后，重投是否成功以 publisher confirm 为准 —— ack 才 markSuccess，nack/超时标失败；
 *   ③ 重投面单必须带 failLogId，confirm 回调据此跳过重复记账。
 */
@ExtendWith(MockitoExtension.class)
class MqFailRetryTaskTest {

    @Mock
    private MqFailLogMapper failLogMapper;

    @Mock
    private RabbitTemplate rabbitTemplate;

    @InjectMocks
    private MqFailRetryTask mqFailRetryTask;

    /**
     * 默认让 mock 的 convertAndSend 立刻回 ack。
     *
     * 为什么必须 stub：实现改成「发送后等 cd.getFuture().get(3s)」之后，
     * mock 的 RabbitTemplate 不会真的发消息、也不会真的回 confirm，
     * future 永远不完成 → 每条测试都真等满 3 秒超时 → markSuccess 不执行、断言失败。
     *
     * lenient：不是每条测试都同时走 4 参和 5 参两个重载，
     * 用 lenient 避免严格模式把「没用到的那个 stub」判成多余。
     */
    @BeforeEach
    void stubConfirmAck() {
        // 4 参版本：普通订单消息（correlationData 是第 4 个参数）
        lenient().doAnswer(inv -> {
            ((CorrelationData) inv.getArgument(3)).getFuture()
                    .complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class), any(CorrelationData.class));

        // 5 参版本：延迟消息（带 MessagePostProcessor，correlationData 是第 5 个参数）
        lenient().doAnswer(inv -> {
            ((CorrelationData) inv.getArgument(4)).getFuture()
                    .complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class),
                any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    @Test
    void delayMessage_shouldRecomputeTtlFromExpireAt() {
        long expireAt = System.currentTimeMillis() + 60_000;
        MqFailLog item = item(1L, OrderTimeoutMQConfig.SECKILL_DELAY_EXCHANGE,
                OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY,
                "8888:1:abc123:" + expireAt);
        when(failLogMapper.selectPending(anyInt(), anyInt())).thenReturn(List.of(item));

        mqFailRetryTask.retryFailedMessages();

        ArgumentCaptor<MessagePostProcessor> captor = ArgumentCaptor.forClass(MessagePostProcessor.class);
        verify(rabbitTemplate).convertAndSend(
                eq(OrderTimeoutMQConfig.SECKILL_DELAY_EXCHANGE),
                eq(OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY),
                eq(item.getMessageBody()), captor.capture(), any(CorrelationData.class));

        Message message = MessageBuilder.withBody(item.getMessageBody().getBytes()).build();
        captor.getValue().postProcessMessage(message);
        long ttl = Long.parseLong(message.getMessageProperties().getExpiration());
        assertTrue(ttl > 0 && ttl <= 60_000, "剩余 TTL 应落在 (0, 60s] 内，实际=" + ttl);
        verify(failLogMapper).markSuccess(1L);
    }

    @Test
    void expiredDelayMessage_shouldUseOneMillisecond() {
        long expireAt = System.currentTimeMillis() - 5_000;
        MqFailLog item = item(2L, OrderTimeoutMQConfig.SECKILL_DELAY_EXCHANGE,
                OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY,
                "8888:1:abc123:" + expireAt);
        when(failLogMapper.selectPending(anyInt(), anyInt())).thenReturn(List.of(item));

        mqFailRetryTask.retryFailedMessages();

        ArgumentCaptor<MessagePostProcessor> captor = ArgumentCaptor.forClass(MessagePostProcessor.class);
        verify(rabbitTemplate).convertAndSend(
                eq(OrderTimeoutMQConfig.SECKILL_DELAY_EXCHANGE),
                eq(OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY),
                eq(item.getMessageBody()), captor.capture(), any(CorrelationData.class));

        Message message = MessageBuilder.withBody(item.getMessageBody().getBytes()).build();
        captor.getValue().postProcessMessage(message);
        assertEquals("1", message.getMessageProperties().getExpiration());
    }

    @Test
    void orderMessage_shouldNotSetTtl() {
        MqFailLog item = item(3L, "", RabbitMQConfig.SECKILL_ORDER_QUEUE, "8888:1:abc123");
        when(failLogMapper.selectPending(anyInt(), anyInt())).thenReturn(List.of(item));

        mqFailRetryTask.retryFailedMessages();

        verify(rabbitTemplate).convertAndSend(
                eq(""), eq(RabbitMQConfig.SECKILL_ORDER_QUEUE),
                eq(item.getMessageBody()), any(CorrelationData.class));
        verify(rabbitTemplate, never()).convertAndSend(
                anyString(), anyString(), any(Object.class),
                any(MessagePostProcessor.class), any(CorrelationData.class));
        verify(failLogMapper).markSuccess(3L);
    }

    /**
     * I10 核心分支：broker 回 nack 时不能标成功，必须累计失败次数。
     * 旧实现（convertAndSend 返回就 markSuccess）在这条用例下会失败 —— 这正是要修的问题。
     */
    @Test
    void nack_shouldMarkRetryFailedInsteadOfSuccess() {
        MqFailLog item = item(4L, "", RabbitMQConfig.SECKILL_ORDER_QUEUE, "8888:1:abc123");
        when(failLogMapper.selectPending(anyInt(), anyInt())).thenReturn(List.of(item));

        // 覆盖 @BeforeEach 里的 ack stub：这一条回 nack
        doAnswer(inv -> {
            ((CorrelationData) inv.getArgument(3)).getFuture()
                    .complete(new CorrelationData.Confirm(false, "test nack"));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class), any(CorrelationData.class));

        mqFailRetryTask.retryFailedMessages();

        verify(failLogMapper, never()).markSuccess(4L);
        verify(failLogMapper).markRetryFailed(eq(4L), anyInt());
    }

    /**
     * 面单必须带 failLogId：这是 MqConfirmCallback 认出「这条是重投」的唯一依据。
     * 不带的话回调会再 insert 一行，重投计数永远不累计。
     */
    @Test
    void retryEnvelope_shouldCarryFailLogId() {
        MqFailLog item = item(5L, "", RabbitMQConfig.SECKILL_ORDER_QUEUE, "8888:1:abc123");
        when(failLogMapper.selectPending(anyInt(), anyInt())).thenReturn(List.of(item));

        mqFailRetryTask.retryFailedMessages();

        ArgumentCaptor<CorrelationData> captor = ArgumentCaptor.forClass(CorrelationData.class);
        verify(rabbitTemplate).convertAndSend(eq(""), eq(RabbitMQConfig.SECKILL_ORDER_QUEUE),
                eq(item.getMessageBody()), captor.capture());

        assertTrue(captor.getValue() instanceof SeckillCorrelationData,
                "重投必须带面单，否则 confirm 回调认不出是重投消息");
        assertEquals(5L, (long) ((SeckillCorrelationData) captor.getValue()).getFailLogId());
    }

    /**
     * 同步发送抛异常时，失败只能记一次账。
     *
     * 典型 bug：catch 里记完失败不 return，继续往下等一个永远不会完成的 future
     * → 白等 3 秒超时 → 异常抛到外层 retryFailedMessages 又记一次 → retry_count 一次 +2。
     * 上限 3 次实际只剩 1.5 次，日志也会误导排障。
     */
    @Test
    void sendException_shouldMarkRetryFailedExactlyOnce() {
        MqFailLog item = item(6L, "", RabbitMQConfig.SECKILL_ORDER_QUEUE, "8888:1:abc123");
        when(failLogMapper.selectPending(anyInt(), anyInt())).thenReturn(List.of(item));

        // 覆盖 @BeforeEach 的 ack stub：这一条当场抛异常
        doThrow(new AmqpException("connect refused"))
                .when(rabbitTemplate).convertAndSend(anyString(), anyString(),
                        any(Object.class), any(CorrelationData.class));

        mqFailRetryTask.retryFailedMessages();

        verify(failLogMapper, times(1)).markRetryFailed(eq(6L), anyInt());
        verify(failLogMapper, never()).markSuccess(anyLong());
    }

    private MqFailLog item(Long id, String exchange, String routingKey, String body) {
        MqFailLog item = new MqFailLog();
        item.setId(id);
        item.setCorrelationId(id + ":test");
        item.setExchangeName(exchange);
        item.setRoutingKey(routingKey);
        item.setMessageBody(body);
        return item;
    }
}
