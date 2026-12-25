package com.example.seckill.service;

import com.example.seckill.mapper.SeckillCompensationMapper;
import com.example.seckill.mapper.SeckillGoodsMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 库存补偿单测（I1/I6）—— 核心不变量：一单只补一次，重入不加倍。
 *
 * DB 侧幂等锚点是 claimDb 的条件更新（WHERE db_done=0）：
 *   · 返回 1 = 抢到回补权 → 必须 addStock 一次
 *   · 返回 0 = 之前已补过 → 绝不能再 addStock（否则超卖）
 * 本测试锁死这条分支逻辑。Redis 侧是 Lua 原子（现在在 RedisScriptRepository），
 * 纯 Mockito 测不到脚本内部，这里把仓库 mock 掉，只验证调用与不抛异常。
 *
 * 撤回（rollbackSeckill）也归本类：只能吞异常、把问题交给对账。
 *
 * 纯 Mockito：不加载 Spring、不连 DB/Redis。
 */
class StockCompensationServiceTest {

    private SeckillCompensationMapper compensationMapper;
    private SeckillGoodsMapper goodsMapper;
    private RedisScriptRepository scriptRepository;
    private StockCompensationService service;

    @BeforeEach
    void setUp() {
        compensationMapper = mock(SeckillCompensationMapper.class);
        goodsMapper = mock(SeckillGoodsMapper.class);
        scriptRepository = mock(RedisScriptRepository.class);
        service = new StockCompensationService(compensationMapper, goodsMapper, scriptRepository);
    }

    @Test
    void firstClaim_shouldAddStockOnce() {
        when(compensationMapper.claimDb("order-1")).thenReturn(1);

        service.compensate("order-1", 100L);

        // 占位 + 抢占 + 加库存，各一次
        verify(compensationMapper, times(1)).init("order-1", 100L);
        verify(compensationMapper, times(1)).claimDb("order-1");
        verify(goodsMapper, times(1)).addStock(100L);
    }

    @Test
    void reentrantClaim_shouldNotAddStockAgain() {
        // 重入：db_done 已经是 1 → claimDb 返回 0
        when(compensationMapper.claimDb("order-1")).thenReturn(0);

        service.compensate("order-1", 100L);

        // 占位照常（INSERT IGNORE 撞主键返回 0，无害），但绝不能加库存
        verify(compensationMapper, times(1)).init("order-1", 100L);
        verify(goodsMapper, never()).addStock(anyLong());
    }

    @Test
    void rollback_shouldDeleteMarkerAndRestoreStockViaScript() {
        when(scriptRepository.rollbackStock(100L, 8888L, "order-1")).thenReturn(1L);

        service.rollbackSeckill(8888L, 100L, "order-1");

        verify(scriptRepository, times(1)).rollbackStock(100L, 8888L, "order-1");
    }

    @Test
    void rollback_scriptFailure_shouldNotThrow() {
        // 撤回失败不能盖掉原始错误（原始错误在上层），只能记日志交给对账
        when(scriptRepository.rollbackStock(anyLong(), anyLong(), anyString()))
                .thenThrow(new RuntimeException("redis down"));

        assertDoesNotThrow(() -> service.rollbackSeckill(8888L, 100L, "order-1"));
    }
}
