package com.example.seckill.service;

import com.example.seckill.entity.MqFailLog;
import com.example.seckill.mapper.MqFailLogMapper;
import com.example.seckill.mapper.SeckillGoodsMapper;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.config.mq.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B1 兜底单测 —— MQ 同步发送失败时必须落 mq_fail_log、且绝不把异常抛出去。
 *
 * 这个行为是「钱货两空」缺口的修复核心：一旦 sendWithFallback 往外抛异常，
 * @Transactional 就会回滚 DB 扣减，而 Redis 预减不回滚 → DB/Redis 不一致。
 * 本测试锁死「不抛 + 落库」这两条不变量。
 *
 * 纯 Mockito：不加载 Spring、不连 RabbitMQ/MySQL/Redis。
 * sendWithFallback 是 private，用反射调用（测的是这条私有兜底逻辑本身）。
 */
class SeckillServiceSendFallbackTest {

    private RabbitTemplate rabbitTemplate;
    private MqFailLogMapper failLogMapper;
    private SeckillService seckillService;

    @BeforeEach
    void setUp() {
        rabbitTemplate = mock(RabbitTemplate.class);
        failLogMapper = mock(MqFailLogMapper.class);
        seckillService = new SeckillService(
                mock(SeckillGoodsMapper.class),
                mock(SeckillOrderMapper.class),
                rabbitTemplate,
                failLogMapper,
                mock(StockCompensationService.class),
                mock(RedisScriptRepository.class),
                new SeckillRateLimitPolicy(10000, 100),
                Clock.systemDefaultZone(),
                1_800_000L
        );
    }

    @Test
    void sendFails_shouldRecordFailLogAndNotThrow() throws Exception {
        // 让 convertAndSend 同步抛异常（模拟 broker 宕机 / 建连超时，K6 场景）
        doThrow(new AmqpException("broker down"))
                .when(rabbitTemplate).convertAndSend(
                        anyString(), anyString(), any(Object.class), any(CorrelationData.class));

        // 反射调私有 sendWithFallback：关键是【不能抛异常】
        // 参数顺序按真实签名 (exchange, routingKey, body, id)
        assertDoesNotThrow(() -> invokeSend("", RabbitMQConfig.SECKILL_ORDER_QUEUE,
                "8888:1:prod-1", "order-123:order"));

        // 验证落了一条 mq_fail_log，且关键字段正确
        ArgumentCaptor<MqFailLog> captor = ArgumentCaptor.forClass(MqFailLog.class);
        verify(failLogMapper, times(1)).insert(captor.capture());
        MqFailLog log = captor.getValue();
        assertEquals("order-123:order", log.getCorrelationId());
        assertEquals(MqFailLog.TYPE_SEND_EXCEPTION, log.getFailType());
        assertEquals("8888:1:prod-1", log.getMessageBody());
        assertEquals(MqFailLog.STATUS_PENDING, log.getStatus());
        assertEquals(0, log.getRetryCount());
    }

    @Test
    void sendSucceeds_shouldNotRecordFailLog() throws Exception {
        // convertAndSend 正常（mock 默认什么都不做）
        invokeSend("", RabbitMQConfig.SECKILL_ORDER_QUEUE, "8888:1:prod-2", "order-456:order");

        verify(failLogMapper, never()).insert(any());
    }

    @Test
    void failLogInsertAlsoFails_shouldStillNotThrow() throws Exception {
        // 双重故障：MQ 发送失败 + 落库也失败（只剩日志 + 对账兜底）
        doThrow(new AmqpException("broker down"))
                .when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class), any(CorrelationData.class));
        doThrow(new RuntimeException("db down")).when(failLogMapper).insert(any());

        assertDoesNotThrow(() -> invokeSend("", RabbitMQConfig.SECKILL_ORDER_QUEUE,
                "8888:1:prod-3", "order-789:order"));
    }

    /** 反射调用私有 sendWithFallback，绕过可见性但测的是真实方法体 */
    private void invokeSend(String id, String exchange, String routingKey, String body) throws Exception {
        var method = SeckillService.class.getDeclaredMethod(
                "sendWithFallback", String.class, String.class, String.class, String.class);
        method.setAccessible(true);
        method.invoke(seckillService, id, exchange, routingKey, body);
    }
}
