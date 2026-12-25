package com.example.seckill.service;

import com.example.seckill.mapper.SeckillCompensationMapper;
import com.example.seckill.mapper.SeckillGoodsMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
    private final RedisScriptRepository scriptRepository;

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

    /** Redis 侧：Lua 原子「判断完成标记 → INCR → 打标记」（脚本在 RedisScriptRepository） */
    private void compensateRedis(String orderNo, Long goodsId) {
        Long r = scriptRepository.compensateStock(goodsId, orderNo);
        if (r != null && r == 1L) {
            log.warn("【库存补偿】Redis 已回补：orderNo={}, goodsId={}", orderNo, goodsId);
        }
    }

    /**
     * 撤回一次秒杀：删标记 + 库存 +1，两步在同一个 Lua 里做完
     * 只用于「Redis 已经扣了，但后面没走成」——目前是 DB 扣减失败那一支
     * 幂等：靠标记里存的 orderNo 当凭证，重复调用不会多还一件
     */
    public void rollbackSeckill(Long userId, Long goodsId, String orderNo) {
        try {
            Long r = scriptRepository.rollbackStock(goodsId, userId, orderNo);
            if (r == null || r <= 0) {
                // 0=已撤回过  -1=标记是新单的  -2=库存 key 不在，都不该硬补
                log.warn("撤回跳过：goodsId={}, userId={}, orderNo={}, lua={}", goodsId, userId, orderNo, r);
            } else {
                log.info("已撤回（删标记+库存+1）：goodsId={}, userId={}, orderNo={}", goodsId, userId, orderNo);
            }
        } catch (Exception e) {
            // 撤回本身失败不能盖掉原始错误，剩下的交给对账
            log.error("撤回失败，交给对账兜底：goodsId={}, userId={}, orderNo={}", goodsId, userId, orderNo, e);
        }
    }

    /**
     * 【库存回补】取消 / 超时订单时，把 Redis 库存 +1。
     *
     * 为什么必须单独做这件事？
     *   预减库存是【Redis 先扣】的。如果取消时只加 DB 库存、不管 Redis，
     *   就会出现「Redis 显示 0（已售罄），DB 实际还有 1」—— 后续所有请求
     *   都在 Lua 第一步就被拦下，商品再也卖不出去（少卖 bug）。
     *
     * 为什么不用 increment() 而用 Lua？
     *   increment 无脑 +1，如果 key 已过期/未预热，就会【凭空造出库存】。
     *   Lua 里先 EXISTS 判断：key 不存在就不动，保证只回补真实预减过的商品。
     */
    public void addStockToRedis(Long goodsId) {
        scriptRepository.addStockIfPresent(goodsId);
    }
}
