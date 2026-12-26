package com.example.seckill.consumer;

import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.service.StockCompensationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.verify;

/**
 * 订单消费者：4 段消息要落 expire_time，3 段老消息留空走查询兜底。
 */
@ExtendWith(MockitoExtension.class)
class OrderConsumerTest {

    @Mock
    private SeckillOrderMapper orderMapper;

    @Mock
    private StockCompensationService stockCompensationService;

    @InjectMocks
    private OrderConsumer orderConsumer;

    @Test
    void fourSegments_shouldStoreExpireTime() {
        orderConsumer.consume("8888:1:abc123:1798001800000");

        ArgumentCaptor<SeckillOrder> captor = ArgumentCaptor.forClass(SeckillOrder.class);
        verify(orderMapper).insert(captor.capture());

        SeckillOrder order = captor.getValue();
        assertEquals("abc123", order.getOrderNo());
        assertEquals(LocalDateTime.ofInstant(
                        Instant.ofEpochMilli(1798001800000L), ZoneId.systemDefault()),
                order.getExpireTime());
    }

    @Test
    void threeSegments_shouldLeaveExpireTimeNull() {
        orderConsumer.consume("8888:1:abc123");

        ArgumentCaptor<SeckillOrder> captor = ArgumentCaptor.forClass(SeckillOrder.class);
        verify(orderMapper).insert(captor.capture());

        assertNull(captor.getValue().getExpireTime());
    }
}
