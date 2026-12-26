package com.example.seckill.service;

import java.util.List;

import com.example.seckill.common.Result;
import com.example.seckill.entity.SeckillGoods;
import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillGoodsMapper;
import com.example.seckill.mapper.SeckillOrderMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 查询服务 —— 商品列表 / 商品详情 / 单笔订单 / 我的订单。
 *
 * 从 SeckillService 拆出（遗漏4）：查询全是只读、无副作用，
 * 和秒杀交易编排的并发/一致性约束不是一回事；分开后改查询不用通读抢购链路。
 */
@Service
public class SeckillQueryService {

    private final SeckillGoodsMapper goodsMapper;
    private final SeckillOrderMapper orderMapper;
    /** 支付截止时长（毫秒），与生产端 seckill.order.timeout-ms 同源；只用于老订单兜底 */
    private final long timeoutMs;

    public SeckillQueryService(SeckillGoodsMapper goodsMapper, SeckillOrderMapper orderMapper,
                               @Value("${seckill.order.timeout-ms:1800000}") long timeoutMs) {
        this.goodsMapper = goodsMapper;
        this.orderMapper = orderMapper;
        this.timeoutMs = timeoutMs;
    }

    public Result<?> selectAllGoods() {
        List<SeckillGoods> goods = goodsMapper.selectAll();
        return Result.success(goods);
    }

    public Result<?> queryOrderByNo(String orderNo, Long userId) {
        SeckillOrder order = orderMapper.selectByOrderNo(orderNo);
        if (order == null || !userId.equals(order.getUserId())) {
            return Result.error(404, "订单不存在或无权操作");
        }
        return Result.success(order);
    }

    public Result<?> selectGoodsById(Long goodsId) {
        SeckillGoods goods = goodsMapper.selectById(goodsId);
        if (goods == null) {
            return Result.error(404, "商品不存在");
        }
        return Result.success(goods);
    }

    /**
     * 我的订单列表（订单页用）
     *
     * 待支付订单的 remainSeconds 由 SQL 算好（见 SeckillOrderMapper.selectByUserId），
     * 这里只负责把超时时长传下去。截止时刻优先用订单的 expire_time（生产端算好、随消息落库），
     * 老订单没有该值时 SQL 回退到 create_time + timeout。
     *
     * 为什么不让 Java 算：
     *   NOW() 与 expire_time / create_time 都出自 MySQL，是同一个时钟的时刻，
     *   相减不受时区配置影响；若混进 Java 的 LocalDateTime.now()，
     *   它的时钟与 MySQL 不一致，跨时区部署时差值就会算错。
     *   核心原则：算时间差，让两个时刻同源，而不是各自换算时区。
     *
     * 注意：这里给的是「算给人看」的剩余秒数，不是「判定过期」。
     *   真正取消订单的是延迟队列（TTL + 死信），前端倒计时归零只代表该刷新页面了，
     *   不代表订单已经取消 —— 所以前端归零后要重新拉接口，看后端状态。
     */
    public Result<?> queryMyOrders(Long userId, Integer status, int page, int pageSize) {
        // 分页参数兜底：page 从 1 起、pageSize 限 1~50，防止前端传 0 或超大值把库拖垮
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(pageSize, 1), 50);
        int offset = (safePage - 1) * safeSize;
        long timeoutSeconds = timeoutMs / 1000;
        List<SeckillOrder> orders = orderMapper.selectByUserId(userId, timeoutSeconds, status, offset, safeSize);
        return Result.success(orders);
    }
}
