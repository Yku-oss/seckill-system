package com.example.seckill.task;

import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.service.StockCompensationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 超时兜底扫描：
 *   ① 扫到过期待支付订单 → 取消 + 回补；
 *   ② cancel 返回 0（期间已付款 / 被并发取消）→ 不回补；
 *   ③ 没有过期订单 → 什么都不做；
 *   ④ 单条处理抛异常不影响后续；
 *   ⑤ 查询失败不把调度线程干掉。
 */
@ExtendWith(MockitoExtension.class)
class OrderTimeoutSweepTaskTest {

    @Mock
    private SeckillOrderMapper orderMapper;

    @Mock
    private StockCompensationService stockCompensationService;

    @InjectMocks
    private OrderTimeoutSweepTask sweepTask;

    @Test
    void expiredOrder_shouldCancelAndCompensate() {
        when(orderMapper.selectExpiredPending(anyInt()))
                .thenReturn(List.of(order("abc123", 1L, 2L)));
        when(orderMapper.cancel("abc123", 1L)).thenReturn(1);

        sweepTask.sweepExpiredOrders();

        verify(orderMapper).cancel("abc123", 1L);
        verify(stockCompensationService).compensate("abc123", 2L);
    }

    @Test
    void cancelReturnsZero_shouldNotCompensate() {
        when(orderMapper.selectExpiredPending(anyInt()))
                .thenReturn(List.of(order("abc123", 1L, 2L)));
        when(orderMapper.cancel("abc123", 1L)).thenReturn(0);

        sweepTask.sweepExpiredOrders();

        verify(stockCompensationService, never()).compensate(anyString(), anyLong());
    }

    @Test
    void nothingExpired_shouldDoNothing() {
        when(orderMapper.selectExpiredPending(anyInt())).thenReturn(List.of());

        sweepTask.sweepExpiredOrders();

        verify(orderMapper, never()).cancel(anyString(), anyLong());
        verifyNoInteractions(stockCompensationService);
    }

    @Test
    void oneOrderFails_shouldContinueWithOthers() {
        when(orderMapper.selectExpiredPending(anyInt()))
                .thenReturn(List.of(order("bad", 1L, 2L), order("good", 1L, 2L)));
        when(orderMapper.cancel("bad", 1L)).thenThrow(new RuntimeException("db error"));
        when(orderMapper.cancel("good", 1L)).thenReturn(1);

        sweepTask.sweepExpiredOrders();

        // 前一条炸了，后一条照样处理
        verify(stockCompensationService).compensate("good", 2L);
    }

    @Test
    void queryFails_shouldNotThrow() {
        when(orderMapper.selectExpiredPending(anyInt())).thenThrow(new RuntimeException("db down"));

        assertDoesNotThrow(() -> sweepTask.sweepExpiredOrders());
        verifyNoInteractions(stockCompensationService);
    }

    private SeckillOrder order(String orderNo, Long userId, Long goodsId) {
        SeckillOrder o = new SeckillOrder();
        o.setOrderNo(orderNo);
        o.setUserId(userId);
        o.setGoodsId(goodsId);
        o.setStatus(0);
        return o;
    }
}
