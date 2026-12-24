package com.example.seckill.runner;


import com.example.seckill.entity.SeckillGoods;
import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillGoodsMapper;
import com.example.seckill.mapper.SeckillOrderMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class StockPreheatService {

    public static final String STOCK_KEY_PREFIX = "seckill:stock:";
    public static final String USER_KEY_PREFIX  = "seckill:user:";
    public static final String TIME_KEY         = "seckill:time";

    private StringRedisTemplate stringRedisTemplate;
    private SeckillGoodsMapper seckillGoodsMapper;
    private SeckillOrderMapper seckillOrderMapper;

    public StockPreheatService(SeckillGoodsMapper goodsMapper,
                               SeckillOrderMapper orderMapper,
                               StringRedisTemplate redisTemplate) {
        this.seckillGoodsMapper = goodsMapper;
        this.seckillOrderMapper = orderMapper;
        this.stringRedisTemplate = redisTemplate;
    }

    /** 启动时全量预热；原 StockPreheatRunner.run 的逻辑搬到这里 */
    public void preheatAll() {
        List<SeckillGoods> seckillGoodsList = seckillGoodsMapper.selectAll();
        for (SeckillGoods seckillGoods : seckillGoodsList) {
            String key = STOCK_KEY_PREFIX + seckillGoods.getId();
            String value = String.valueOf(seckillGoods.getStock());
            stringRedisTemplate.opsForValue().set(key, value);
            log.info("【库存预热】{} = {}", key, value);
        }

        List<SeckillOrder>seckillOrders = seckillOrderMapper.selectAllOrders();
        for (SeckillOrder seckillOrder : seckillOrders) {
            String key = USER_KEY_PREFIX + seckillOrder.getGoodsId();
            String field = seckillOrder.getUserId().toString();
            String value = seckillOrder.getOrderNo();
            stringRedisTemplate.opsForHash().put(key, field, value);
        }
        for(SeckillGoods goods : seckillGoodsList) {
            long start = goods.getStartTime().toEpochSecond(ZoneOffset.of("+08:00"));
            long end   = goods.getEndTime().toEpochSecond(ZoneOffset.of("+08:00"));
            stringRedisTemplate.opsForHash().put("seckill:time", goods.getId() + ":start", String.valueOf(start));
            stringRedisTemplate.opsForHash().put("seckill:time", goods.getId() + ":end",   String.valueOf(end));

            // 给「已存在」的用户标记补 TTL（Lua 只管新建的 key，这里管存量的老 key）
            // key 不存在时 expire 返回 false，什么也不做，无害
            long ttl = end - System.currentTimeMillis() / 1000 + 86400;
            String userKey = "seckill:user:" + goods.getId();
            if (ttl > 0) {
                stringRedisTemplate.expire("seckill:user:" + goods.getId(), ttl, TimeUnit.SECONDS);
            }else{
                stringRedisTemplate.delete(userKey);   // 活动结束超过缓冲期，一人一单已无意义，清掉
            }
        }
        log.info("【时间预热】完成，共写入 {} 个商品的时间窗", seckillGoodsList.size());
        log.info("【标记重建】完成，共重建 {} 个标记", seckillOrders.size());
        log.info("【库存预热】完成，共预热 {} 个商品", seckillGoodsList.size());

    }

    /**
     * 对账时调用：检查并补齐该商品缺失的库存 key、时间窗、标记 Hash。
     * 只补缺失，不覆盖已有值（SETNX / HSETNX）。
     * @return true=已就绪；false=商品不存在或 Redis 侧补不齐
     */
    public boolean ensureWarm(SeckillGoods goods) {
        Long goodsId = goods.getId();

        stringRedisTemplate.opsForValue()
                .setIfAbsent(STOCK_KEY_PREFIX + goodsId, String.valueOf(goods.getStock()));

        long start = goods.getStartTime().toEpochSecond(ZoneOffset.of("+08:00"));
        long end = goods.getEndTime().toEpochSecond(ZoneOffset.of("+08:00"));

        stringRedisTemplate.opsForHash()
                .putIfAbsent(TIME_KEY, goodsId + ":start", String.valueOf(start));
        stringRedisTemplate.opsForHash()
                .putIfAbsent(TIME_KEY, goodsId + ":end", String.valueOf(end));

        // TODO: 标记 Hash 的重建
        long ttl = end - System.currentTimeMillis() / 1000 + 86400;
        if (ttl <= 0) {
            return true; // 过期的标记不重建
        }
        String userKey = USER_KEY_PREFIX + goodsId;
        if (Boolean.FALSE.equals(stringRedisTemplate.hasKey(userKey))) {
            // TODO: 查该商品订单
            List<SeckillOrder> orders = seckillOrderMapper.selectAllOrdersByGoodsId(goodsId);

            for (SeckillOrder order : orders) {
                // 用 putIfAbsent → HSETNX，不覆盖并发期间新写进来的标记
                stringRedisTemplate.opsForHash().putIfAbsent(
                        userKey,
                        order.getUserId().toString(),
                        order.getOrderNo());
            }
            if (!orders.isEmpty()) {
                stringRedisTemplate.expire(userKey, ttl, TimeUnit.SECONDS);
            }
            }
        return true;
       }
}