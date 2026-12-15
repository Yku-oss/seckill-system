package com.example.seckill.service;

import com.example.seckill.mapper.SeckillCompensationMapper;
import com.example.seckill.mapper.SeckillGoodsMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 库存补偿可重入单测（I1/I6）—— 核心不变量：一单只补一次，重入不加倍。
 *
 * DB 侧幂等锚点是 claimDb 的条件更新（WHERE db_done=0）：
 *   · 返回 1 = 抢到回补权 → 必须 addStock 一次
 *   · 返回 0 = 之前已补过 → 绝不能再 addStock（否则超卖）
 * 本测试锁死这条分支逻辑。Redis 侧是 Lua 原子，纯 Mockito 测不到脚本内部，
 * 这里只验证「Lua 返回 0（已补过）时不会重复记日志/不影响 DB 分支」。
 *
 * 纯 Mockito：不加载 Spring、不连 DB/Redis。
 */
class StockCompensationServiceTest {

    private SeckillCompensationMapper compensationMapper;
    private SeckillGoodsMapper goodsMapper;
    private StringRedisTemplate stringRedisTemplate;
    private StockCompensationService service;

    @BeforeEach
    void setUp() {
        compensationMapper = mock(SeckillCompensationMapper.class);
        goodsMapper = mock(SeckillGoodsMapper.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        service = new StockCompensationService(compensationMapper, goodsMapper, stringRedisTemplate);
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
}
