package com.example.seckill.task;

import com.example.seckill.config.OrderTimeoutMQConfig;
import com.example.seckill.config.RabbitMQConfig;
import com.example.seckill.entity.MqFailLog;
import com.example.seckill.mapper.MqFailLogMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 重投任务：延迟消息必须按 body 里的 expireAt 重算 TTL，普通消息不带 TTL。
 */
@ExtendWith(MockitoExtension.class)
class MqFailRetryTaskTest {

    @Mock
    private MqFailLogMapper failLogMapper;

    @Mock
    private RabbitTemplate rabbitTemplate;

    @InjectMocks
    private MqFailRetryTask mqFailRetryTask;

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
