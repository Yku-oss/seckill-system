package com.example.seckill.consumer;

import com.example.seckill.config.mq.OrderTimeoutMQConfig;
import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.service.StockCompensationService;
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
import org.springframework.dao.DuplicateKeyException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 订单消费者：
 *   ① 4 段消息要落 expire_time，3 段老消息留空走查询兜底；
 *   ② I3-A 之后，落单成功后由消费者补发延迟消息 —— 这是「超时取消」的唯一注册入口；
 *   ③ 撞 uk_order_no（订单已存在）必须继续补发延迟消息，否则重投永远补不上超时；
 *   ④ 撞 uk_user_goods（重复购买）只回补库存，不发延迟消息；
 *   ⑤ 发延迟消息失败必须往外抛，让 listener retry → 仍失败进 DLQ，不能吞。
 */
@ExtendWith(MockitoExtension.class)
class OrderConsumerTest {

    @Mock
    private SeckillOrderMapper orderMapper;

    @Mock
    private StockCompensationService stockCompensationService;

    @Mock
    private RabbitTemplate rabbitTemplate;

    @InjectMocks
    private OrderConsumer orderConsumer;

    @Test
    void fourSegments_shouldStoreExpireTime_andSendDelay() {
        long expireAt = System.currentTimeMillis() + 60_000;

        orderConsumer.consume("8888:1:abc123:" + expireAt);

        ArgumentCaptor<SeckillOrder> captor = ArgumentCaptor.forClass(SeckillOrder.class);
        verify(orderMapper).insert(captor.capture());

        SeckillOrder order = captor.getValue();
        assertEquals("abc123", order.getOrderNo());
        assertEquals(LocalDateTime.ofInstant(
                        Instant.ofEpochMilli(expireAt), ZoneId.systemDefault()),
                order.getExpireTime());

        long ttl = captureDelayTtl();
        assertTrue(ttl > 0 && ttl <= 60_000, "剩余 TTL 应落在 (0, 60s] 内，实际=" + ttl);
    }

    @Test
    void threeSegments_shouldLeaveExpireTimeNull_andUseDefaultTtl() {
        orderConsumer.consume("8888:1:abc123");

        ArgumentCaptor<SeckillOrder> captor = ArgumentCaptor.forClass(SeckillOrder.class);
        verify(orderMapper).insert(captor.capture());
        assertNull(captor.getValue().getExpireTime());

        long ttl = captureDelayTtl();
        assertTrue(ttl > 0 && ttl <= OrderTimeoutMQConfig.ORDER_TIMEOUT_MS,
                "3 段老消息应按默认超时兜底，实际=" + ttl);
    }

    @Test
    void existingOrder_shouldStillSendDelayMessage() {
        when(orderMapper.insert(any())).thenThrow(new DuplicateKeyException("uk_order_no"));
        when(orderMapper.selectByOrderNo("abc123")).thenReturn(new SeckillOrder());

        orderConsumer.consume("8888:1:abc123:" + (System.currentTimeMillis() + 60_000));

        // 关键：订单已存在也要补发延迟消息，否则重投永远补不上超时注册
        captureDelayTtl();
        verify(stockCompensationService, never()).compensate(anyString(), anyLong());
    }

    @Test
    void duplicateUserGoods_shouldCompensateAndNotSendDelay() {
        when(orderMapper.insert(any())).thenThrow(new DuplicateKeyException("uk_user_goods"));
        when(orderMapper.selectByOrderNo("abc456")).thenReturn(null);

        orderConsumer.consume("8888:1:abc456:" + (System.currentTimeMillis() + 60_000));

        verify(stockCompensationService).compensate("abc456", 1L);
        verify(rabbitTemplate, never()).convertAndSend(
                anyString(), anyString(), any(Object.class),
                any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    @Test
    void sendDelayFails_shouldPropagateForRetry() {
        doThrow(new AmqpException("broker down")).when(rabbitTemplate).convertAndSend(
                anyString(), anyString(), any(Object.class),
                any(MessagePostProcessor.class), any(CorrelationData.class));

        // 不能吞：吞掉就等于 ack 了一个「超时没注册」的订单，A 方案就失效了
        assertThrows(AmqpException.class,
                () -> orderConsumer.consume("8888:1:abc123:" + (System.currentTimeMillis() + 60_000)));
    }

    /**
     * 从 mock 的 convertAndSend 调用里取出延迟消息并算出真实 TTL。
     * body 用捕获值而不是字面量 —— 里面带时间戳，写死会脆。
     */
    private long captureDelayTtl() {
        ArgumentCaptor<MessagePostProcessor> mpp = ArgumentCaptor.forClass(MessagePostProcessor.class);
        ArgumentCaptor<Object> bodyCaptor = ArgumentCaptor.forClass(Object.class);
        verify(rabbitTemplate, times(1)).convertAndSend(
                eq(OrderTimeoutMQConfig.SECKILL_DELAY_EXCHANGE),
                eq(OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY),
                bodyCaptor.capture(), mpp.capture(), any(CorrelationData.class));

        Message message = MessageBuilder.withBody(String.valueOf(bodyCaptor.getValue()).getBytes()).build();
        mpp.getValue().postProcessMessage(message);
        return Long.parseLong(message.getMessageProperties().getExpiration());
    }
}
