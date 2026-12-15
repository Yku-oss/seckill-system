package com.example.seckill.service;

import com.example.seckill.mapper.SeckillCompensationMapper;
import com.example.seckill.mapper.SeckillGoodsMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 库存回补的可重入单元（I1 / I6 根治）
 *
 * ========== 解决什么 ==========
 * 取消订单 / 重复购买回补库存时，要写两处：DB 库存 +1、Redis 库存 +1。
 * 原来的代码把两步裸着写，任一步成功后崩了，MQ 会因「status=2 直接跳过」或
 * 「占位标记已存在」而不再补 → 少卖；若补成功又被重入一次 → 超卖。
 *
 * ========== 怎么做到可重入 ==========
 * 两边【各自幂等】，任一边失败重入都能续上、且不会重复加：
 *   · DB 侧：流水表 db_done 用条件 UPDATE 抢占（WHERE db_done=0），
 *             只有抢到的那次才 addStock，且两者同一事务。
 *   · Redis 侧：Lua 把「检查完成标记 → INCR → 打完成标记」做成原子，
 *             完成标记不设 TTL，与 DB 流水同生命周期（避免过期后重投重复加）。
 *
 * ========== 为什么整体套 @Transactional ==========
 * Redis 不参与 Spring 事务，但把它放进同一方法仍有意义：
 *   · Redis 抛异常 → 异常传播 → DB 回滚（db_done 回 0）→ 重入时 DB 重新补
 *   · DB commit 失败 → 重入时 Redis 完成标记还在 → Redis 跳过、DB 补上
 * 两边各自幂等 + 同一事务包裹 → 任一组合的失败重入都能收敛到「两边都补且只补一次」。
 * 代价是补偿期间持有 DB 行锁略久；补偿是低频操作，可接受。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockCompensationService {

    private final SeckillCompensationMapper compensationMapper;
    private final SeckillGoodsMapper goodsMapper;
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * Redis 回补 Lua：KEYS[1]=库存 key，KEYS[2]=完成标记 key
     *   返回 1 = 本次补成功 / 0 = 已补过（幂等跳过）/ -1 = 库存 key 不存在（防凭空造库存）
     *
     * 完成标记为什么不带 TTL：
     *   带了 TTL 就有「DB 流水还在、Redis 标记却过期」的窗口，DLQ 重投时会重复加 Redis 库存。
     *   标记与 DB 流水同生命周期最稳；订单号量级可控，内存开销可接受。
     */
    private static final String COMPENSATE_REDIS_LUA =
            "if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end " +
            "if redis.call('EXISTS', KEYS[1]) == 0 then return -1 end " +
            "redis.call('INCR', KEYS[1]) " +
            "redis.call('SET', KEYS[2], '1') " +
            "return 1";

    /**
     * 回补库存（DB + Redis）—— 可重入，一单只补一次。
     * 超时取消（I1）和重复购买（I6）两条路径都调这个方法，共用同一个幂等锚点。
     */
    @Transactional
    public void compensate(String orderNo, Long goodsId) {
        compensateDb(orderNo, goodsId);
        compensateRedis(orderNo, goodsId);
        log.info("【库存补偿】完成：orderNo={}, goodsId={}", orderNo, goodsId);
    }

    /** DB 侧：条件占位 + 加库存，同一事务内完成 */
    private void compensateDb(String orderNo, Long goodsId) {
        // 占位：一个 orderNo 只插一次；撞主键返回 0，不影响后续判断
        compensationMapper.init(orderNo, goodsId);
        // 抢占回补权：只有 db_done=0 的那次返回 1
        if (compensationMapper.claimDb(orderNo) == 1) {
            goodsMapper.addStock(goodsId);
            log.warn("【库存补偿】DB 已回补：orderNo={}, goodsId={}", orderNo, goodsId);
        }
    }

    /** Redis 侧：Lua 原子「判断完成标记 → INCR → 打标记」 */
    private void compensateRedis(String orderNo, Long goodsId) {
        Long r = stringRedisTemplate.execute(
                new DefaultRedisScript<>(COMPENSATE_REDIS_LUA, Long.class),
                List.of("seckill:stock:" + goodsId, "seckill:compensated:redis:" + orderNo));
        if (r != null && r == 1L) {
            log.warn("【库存补偿】Redis 已回补：orderNo={}, goodsId={}", orderNo, goodsId);
        }
    }
}
