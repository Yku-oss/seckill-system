package com.example.seckill.service;

import com.example.seckill.common.Result;
import com.example.seckill.common.SeckillResult;
import com.example.seckill.config.OrderTimeoutMQConfig;
import com.example.seckill.config.RabbitMQConfig;
import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.MqFailLogMapper;
import com.example.seckill.mapper.SeckillGoodsMapper;
import com.example.seckill.mapper.SeckillOrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 主链路行为锁定测试 —— 重构（拆 Service）前先补，拆完必须原样绿。
 *
 * 锁的是「行为」不是「实现」：
 *   · 令牌桶拦截 → 429，且不碰 DB / MQ
 *   · Lua 闸门各返回码 → 对应业务码，且不碰 DB / MQ
 *   · DB 扣减 0 行 → 必须撤回 Redis，且不发 MQ
 *   · 成功 → DB 扣减 1 次 + 顺序发两条 MQ（订单消息、延迟消息）
 *   · 取消订单成功 → 走补偿；取消失败 → 不补偿
 *
 * 纯 Mockito：不加载 Spring、不连 Redis/MySQL/RabbitMQ。
 */
class SeckillServiceMainChainTest {

    private static final Long USER_ID = 8888L;
    private static final Long GOODS_ID = 1L;
    /** 固定时钟：让 expireAt / TTL 的断言变成确定值，不用 sleep */
    private static final long FIXED_NOW = 1_798_000_000_000L;
    private static final long TIMEOUT_MS = 1_800_000L;

    private SeckillGoodsMapper goodsMapper;
    private SeckillOrderMapper orderMapper;
    private RedisScriptRepository scriptRepository;
    private RabbitTemplate rabbitTemplate;
    private StockCompensationService stockCompensationService;
    private SeckillService seckillService;

    @BeforeEach
    void setUp() {
        goodsMapper = mock(SeckillGoodsMapper.class);
        orderMapper = mock(SeckillOrderMapper.class);
        scriptRepository = mock(RedisScriptRepository.class);
        rabbitTemplate = mock(RabbitTemplate.class);
        stockCompensationService = mock(StockCompensationService.class);
        seckillService = new SeckillService(
                goodsMapper,
                orderMapper,
                rabbitTemplate,
                mock(MqFailLogMapper.class),
                stockCompensationService,
                scriptRepository,
                new SeckillRateLimitPolicy(10000, 100),
                Clock.fixed(Instant.ofEpochMilli(FIXED_NOW), ZoneOffset.UTC),
                TIMEOUT_MS
        );
    }

    /** 令牌桶放行 + Lua 主闸门返回指定码 */
    private void givenLuaGateReturns(long gateCode) {
        when(scriptRepository.tryTokenBucket(anyString(), anyLong(), anyLong()))
                .thenReturn(1L);            // 令牌桶：放行
        when(scriptRepository.tryAcquireStock(anyLong(), anyLong(), anyString()))
                .thenReturn(gateCode);      // 主闸门：按用例返回
    }

    /** 验证一条 MQ 都没发：4 参（订单）和 5 参（延迟）两个重载都要查 */
    private void verifyNoSend() {
        verify(rabbitTemplate, never()).convertAndSend(
                anyString(), anyString(), any(Object.class), any(CorrelationData.class));
        verify(rabbitTemplate, never()).convertAndSend(
                anyString(), anyString(), any(Object.class),
                any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    @Test
    void rateLimited_shouldReturn429_andSkipDbAndMq() {
        when(scriptRepository.tryTokenBucket(anyString(), anyLong(), anyLong()))
                .thenReturn(0L);            // 桶空

        Result<?> r = seckillService.doSeckillByRedis(USER_ID, GOODS_ID);

        assertEquals(429, r.getCode());
        verifyNoInteractions(orderMapper);
        verify(goodsMapper, never()).deductStock(anyLong());
        verifyNoSend();
    }

    @Test
    void soldOut_shouldReturn400_andSkipDbAndMq() {
        givenLuaGateReturns(0L);            // 0 = 售罄

        Result<?> r = seckillService.doSeckillByRedis(USER_ID, GOODS_ID);

        assertEquals(400, r.getCode());
        assertEquals("已售罄", r.getMessage());
        verify(goodsMapper, never()).deductStock(anyLong());
        verifyNoSend();
    }

    @Test
    void duplicateUser_shouldReturn400() {
        givenLuaGateReturns(-2L);           // -2 = 标记已存在

        Result<?> r = seckillService.doSeckillByRedis(USER_ID, GOODS_ID);

        assertEquals(400, r.getCode());
        assertEquals("每人限购一件", r.getMessage());
        verify(goodsMapper, never()).deductStock(anyLong());
    }

    @Test
    void timeWindowMissing_shouldReturn500() {
        givenLuaGateReturns(-5L);           // -5 = 时间窗数据缺失

        Result<?> r = seckillService.doSeckillByRedis(USER_ID, GOODS_ID);

        assertEquals(500, r.getCode());
        verify(goodsMapper, never()).deductStock(anyLong());
    }

    @Test
    void dbDeductFails_shouldRollbackRedis_andNotSendMq() {
        givenLuaGateReturns(1L);            // Redis 闸门已扣
        when(goodsMapper.deductStock(GOODS_ID)).thenReturn(0);

        Result<?> r = seckillService.doSeckillByRedis(USER_ID, GOODS_ID);

        assertEquals(400, r.getCode());
        assertEquals("库存不足", r.getMessage());
        // DB 没扣成，必须把 Redis 那一步整体撤回（否则用户被自己的标记永久挡住）
        verify(stockCompensationService, times(1))
                .rollbackSeckill(eq(USER_ID), eq(GOODS_ID), anyString());
        verifyNoSend();
    }

    @Test
    void success_shouldDeductDb_andSendOrderAndDelayMessages() {
        givenLuaGateReturns(1L);
        when(goodsMapper.deductStock(GOODS_ID)).thenReturn(1);

        Result<?> r = seckillService.doSeckillByRedis(USER_ID, GOODS_ID);

        assertEquals(200, r.getCode());
        SeckillResult data = (SeckillResult) r.getData();
        assertNotNull(data.getOrderNo());
        String body = USER_ID + ":" + GOODS_ID + ":" + data.getOrderNo() + ":" + (FIXED_NOW + TIMEOUT_MS);

        verify(goodsMapper, times(1)).deductStock(GOODS_ID);
        // 订单消息：4 参重载，不设 TTL
        verify(rabbitTemplate, times(1)).convertAndSend(
                eq(""), eq(RabbitMQConfig.SECKILL_ORDER_QUEUE), eq(body), any(CorrelationData.class));

        // 延迟消息：5 参重载，TTL = expireAt - 固定时钟 = TIMEOUT_MS
        ArgumentCaptor<MessagePostProcessor> ttlCaptor = ArgumentCaptor.forClass(MessagePostProcessor.class);
        verify(rabbitTemplate, times(1)).convertAndSend(
                eq(OrderTimeoutMQConfig.SECKILL_DELAY_EXCHANGE),
                eq(OrderTimeoutMQConfig.SECKILL_ORDER_DELAY_ROUTING_KEY),
                eq(body), ttlCaptor.capture(), any(CorrelationData.class));

        Message delayMessage = MessageBuilder.withBody(body.getBytes()).build();
        ttlCaptor.getValue().postProcessMessage(delayMessage);
        assertEquals(String.valueOf(TIMEOUT_MS), delayMessage.getMessageProperties().getExpiration());

        verify(stockCompensationService, never()).rollbackSeckill(any(), any(), any());
    }

    @Test
    void precheckDuplicate_shouldReturn400_beforeLuaGate() {
        // 令牌桶放行，但一人一单预检就命中 —— 主闸门根本不该执行
        when(scriptRepository.tryTokenBucket(anyString(), anyLong(), anyLong()))
                .thenReturn(1L);
        when(orderMapper.selectByUserAndGoods(USER_ID, GOODS_ID)).thenReturn(new SeckillOrder());

        Result<?> r = seckillService.doSeckillByRedis(USER_ID, GOODS_ID);

        assertEquals(400, r.getCode());
        assertEquals("每人限购一件", r.getMessage());
        // 只走了令牌桶，没有执行主闸门脚本
        verify(scriptRepository, times(1)).tryTokenBucket(anyString(), anyLong(), anyLong());
        verify(scriptRepository, never()).tryAcquireStock(anyLong(), anyLong(), anyString());
    }

    @Test
    void cancelSuccess_shouldCompensateStock() {
        SeckillOrder order = new SeckillOrder();
        order.setOrderNo("order-1");
        order.setUserId(USER_ID);
        order.setGoodsId(GOODS_ID);
        when(orderMapper.selectByOrderNo("order-1")).thenReturn(order);
        when(orderMapper.cancel("order-1", USER_ID)).thenReturn(1);

        Result<?> r = seckillService.cancelOrder("order-1", USER_ID);

        assertEquals(200, r.getCode());
        verify(stockCompensationService, times(1)).compensate("order-1", GOODS_ID);
    }

    @Test
    void cancelNotPending_shouldNotCompensate() {
        SeckillOrder order = new SeckillOrder();
        order.setOrderNo("order-1");
        order.setUserId(USER_ID);
        order.setGoodsId(GOODS_ID);
        when(orderMapper.selectByOrderNo("order-1")).thenReturn(order);
        when(orderMapper.cancel("order-1", USER_ID)).thenReturn(0);

        Result<?> r = seckillService.cancelOrder("order-1", USER_ID);

        assertEquals(400, r.getCode());
        verify(stockCompensationService, never()).compensate(anyString(), anyLong());
    }

    @Test
    void cancelUnknownOrder_shouldReturn404_andNotCompensate() {
        when(orderMapper.selectByOrderNo("order-x")).thenReturn(null);

        Result<?> r = seckillService.cancelOrder("order-x", USER_ID);

        assertEquals(404, r.getCode());
        verify(stockCompensationService, never()).compensate(anyString(), anyLong());
    }
}
