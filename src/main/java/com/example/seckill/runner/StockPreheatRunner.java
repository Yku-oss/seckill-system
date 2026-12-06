package com.example.seckill.runner;

import com.example.seckill.entity.SeckillGoods;
import com.example.seckill.entity.SeckillOrder;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.mapper.SeckillGoodsMapper;
import org.springframework.boot.CommandLineRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

// 这个类的作用就是将DB里面的数据重新Redis中，更新数据，保证数据为最新
// 需要的类 ： 商品访问类 + Redis工具 ， 后面就是将类构造器注入
// 然后重写Redis中的原生写入接口CommandLineRunner
// 遍历里面的商品，然后用Redis中的set中的opsForValue()方法注入
// 所以就是预热商品


@Component
public class StockPreheatRunner implements CommandLineRunner {

    private final SeckillGoodsMapper goodsMapper;
    private final StringRedisTemplate redisTemplate;
    private final SeckillOrderMapper orderMapper;
    private final StringRedisTemplate stringRedisTemplate;

    public StockPreheatRunner(SeckillGoodsMapper goodsMapper, StringRedisTemplate redisTemplate,
                              SeckillOrderMapper orderMapper, StringRedisTemplate stringRedisTemplate) {
        this.goodsMapper = goodsMapper;
        this.redisTemplate = redisTemplate;
        this.orderMapper = orderMapper;
        this.stringRedisTemplate = stringRedisTemplate;
    }
    // 构造器注入（写过的）

    // String... args是表示可变参数，将传入这些的参数进行包装，统一打包成args
    @Override
    public void run(String... args) {
        // 1. 从 DB 查所有商品
        List<SeckillGoods> goodsList = goodsMapper.selectAll();

        // 2. 遍历，把每个商品的库存写入 Redis
        for (SeckillGoods goods : goodsList) {
            // key 必须和 STOCK_LUA_ACK 里用的一致：seckill:stock:{goodsId}
            String key = "seckill:stock:" + goods.getId();
            // value 用字符串（StringRedisTemplate 只能存 String）
            String value = String.valueOf(goods.getStock());

            redisTemplate.opsForValue().set(key, value);
            System.out.println("【库存预热】" + key + " = " + value);
        }
        // 3. 标记重建：从订单表把「谁抢过」写回 Redis
        //    List<SeckillOrder> 里每个元素是一「行」订单（一个对象含三列），
        //    不是按列拆开的 —— 所以用 getter 拿字段，用循环遍历每一行
        List<SeckillOrder> orders = orderMapper.selectAllOrders();
        for (SeckillOrder order : orders) {
            String hashKey = "seckill:user:" + order.getGoodsId();  // key 前缀是 user 不是 stock！
            String field = order.getUserId().toString();            // field=谁（toString 保证和 Lua 传入格式一致）
            String value = order.getOrderNo();// value=哪一次（回滚凭证 orderNo）
            redisTemplate.opsForHash().put(hashKey, field, value);
        }

        for(SeckillGoods goods : goodsList) {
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
        System.out.println("【时间预热】完成，共写入 " + goodsList.size() + " 个商品的时间窗");
        System.out.println("【标记重建】完成，共重建 " + orders.size() + " 个标记");
        System.out.println("【库存预热】完成，共预热 " + goodsList.size() + " 个商品");
    }


}