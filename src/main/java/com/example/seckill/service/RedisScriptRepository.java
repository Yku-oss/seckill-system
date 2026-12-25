package com.example.seckill.service;

import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis Lua 脚本仓库 —— 秒杀链路所有脚本的唯一存放处（遗漏4 拆出）。
 *
 * 为什么单独一个类：
 *   · 脚本是「被 Redis 原子执行的一段程序」，和 Java 编排逻辑的改动理由不同：
 *     调业务不该碰脚本，改脚本也不该动业务；
 *   · 5 段脚本集中一处（限流 / 主闸门 / 撤回 / 回补 / 补偿），
 *     问「用了哪些 Lua」只需要翻这一个文件；
 *   · Service 侧只看到语义方法（tryAcquireStock / rollbackStock / ...），
 *     不再各自 new DefaultRedisScript、各自拼 KEYS/ARGV。
 */
@Component
public class RedisScriptRepository {

    private final StringRedisTemplate stringRedisTemplate;

    public RedisScriptRepository(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /* ============================================================
     * ① 令牌桶限流 Lua 脚本
     * ============================================================
     *
     * 【它是干什么的】
     *   挡住瞬间涌入的请求，保护后面的 Redis 库存和 MySQL 不被流量打爆。
     *   它是整个秒杀链路【最外层】的闸门。
     *
     * 【一句话原理】
     *   桶里装令牌，每个请求要拿走 1 个令牌才能过关；
     *   桶空了就返回 0（拒绝）；令牌按固定速率往回补。
     *
     * 【为什么用 Lua 而不用 Java 代码】
     *   因为"取令牌"这件事是【读-算-写】三步：
     *     读 tokens → 算补多少 → 写回 tokens
     *   如果用 Java 写，两个线程可能同时读到 tokens=1，
     *   都判断"够用"，都减 1 → 变成 -1（和超卖一模一样的并发 bug）。
     *   Redis 执行 Lua 是【单线程原子】的，中途不会被打断，天然解决这个问题。
     *
     * 【变量速查】（面试问"每个变量是什么"时直接背这段）
     *   key       = KEYS[1]                → Redis Hash 的键名，如 "seckill:limit:all"
     *   capacity  = ARGV[1]                → 桶的最大容量（最多攒几个令牌），如 10
     *   rate      = ARGV[2]                → 每秒补几个令牌，如 5
     *   time      = redis.call('TIME')     → Redis 服务器当前时间，返回 {秒, 微秒}
     *   now       = time[1]                → 只取"秒"（精度到秒，够用）
     *   bucket    = HMGET 的结果          → {tokens的值, last_refill的值}
     *   tokens    = bucket[1]              → 桶里现在有几个令牌
     *   last      = bucket[2]              → 上次补充令牌的时间（秒）
     *   elapsed   = now - last             → 距上次补充过了多少秒
     *
     * 【Redis 里存的数据长什么样】
     *   HSET seckill:limit:all tokens 7 last_refill 1760668800
     *   → 用 Hash 一次取两个值，少一次网络往返
     *
     * 【返回值】
     *   1 = 拿到令牌，放行
     *   0 = 桶空了，拒绝（Controller 转成 429）
     * ============================================================ */
    private static final String TOKEN_BUCKET_LUA =
            // ---------- 第 1 步：取参数 ----------
            // 这三个都是 Java 侧 tryTokenBucket(key, capacity, rate) 传进来的
            "local key = KEYS[1] " +                        // Hash 键名，如 "seckill:limit:all"
                    "local capacity = tonumber(ARGV[1]) " +   // 桶容量：最多攒几个令牌（如 10）
                    "local rate = tonumber(ARGV[2]) " +       // 补充速率：每秒补几个（如 5）

                    // ---------- 第 2 步：取当前时间 ----------
                    // 为什么用 Redis 的 TIME 而不是 Lua 的 os.time()？
                    //   因为 Redis 是有状态的，用 Redis 服务器的时间才能保证
                    //   多个节点/多次调用之间"补令牌"的基准一致
                    "local time = redis.call('TIME') " +       // 返回 {秒, 微秒}，如 {"1760668800", "500123"}
                    "local now = tonumber(time[1]) " +          // 只取秒数：1760668800

                    // ---------- 第 3 步：从 Hash 里取出桶的当前状态 ----------
                    // HMGET key 'tokens' 'last_refill' → 一次取两个字段，返回数组
                    "local bucket = redis.call('HMGET', key, 'tokens', 'last_refill') " +
                    "local tokens = tonumber(bucket[1]) " +     // 桶里现有令牌数（首次为 nil）
                    "local last = tonumber(bucket[2]) " +       // 上次补充时间（首次为 nil）

                    // ---------- 第 4 步：处理"第一次访问"（懒初始化）----------
                    // 第一次请求时 Redis 里还没有这个 Hash，HMGET 返回 {nil, nil}
                    // 不判空的话：elapsed = now - nil 直接报错
                    "if tokens == nil then tokens = capacity end " +   // 首次：桶是满的（capacity 个）
                    "if last == nil then last = now end " +            // 首次：上次补充时间 = 现在

                    // ---------- 第 5 步：按流逝的时间补令牌 ----------
                    // 例：capacity=10, rate=5, 过了 2 秒, 原来有 3 个
                    //     tokens = min(10, 3 + 2*5) = min(10, 13) = 10（封顶）
                    // math.min(capacity, ...) 是"封顶"：袋子最多装 capacity 个，
                    // 不会因为闲置很久就攒出 100 个（这就是"桶容量"的意义：限制突发上限）
                    "local elapsed = now - last " +                                   // 距上次补充过了几秒
                    "tokens = math.min(capacity, tokens + (elapsed * rate)) " +        // 补令牌，但不超过容量

                    // ---------- 第 6 步：尝试取 1 个令牌 ----------
                    "if tokens >= 1 then " +
                    "  tokens = tokens - 1 " +                                        // 拿走 1 个
                    // ⚠️ 注意：last_refill 必须更新成 now（不是 last！）
                    //   因为刚才已经按 elapsed 补过令牌了，下次要【从现在开始】重新算，
                    //   否则会把同一段时间重复补两次
                    "  redis.call('HSET', key, 'tokens', tokens, 'last_refill', now) " +  // 写回桶的新状态
                    "  return 1 " +                                                   // 1 = 放行
                    "else " +
                    "  return 0 " +                                                   // 0 = 桶空了，拒绝
                    "end";

    /**
     * 从令牌桶里取一个令牌（限流检查）。
     *
     * 【三个参数的对应关系】—— 这就是 KEYS/ARGV 的"数据源"
     *   第 2 个参数 List.of(key)                      → 变成 Lua 里的 KEYS[1]
     *   第 3 个参数开始 String.valueOf(capacity), ...  → 依次变成 ARGV[1], ARGV[2]
     *
     * ⚠️ 为什么 key 必须单独放 List，不能塞进 ARGV？
     *   Redis 集群模式下，key 分散在不同节点。脚本要操作哪些 key 必须【提前声明】，
     *   集群才能把脚本路由到正确的节点。塞进 ARGV 语法能过，但集群下会报错。
     *
     * @return 1 = 放行；0 = 被限流；null = 脚本执行异常
     */
    public Long tryTokenBucket(String key, long capacity, long rate) {
        return stringRedisTemplate.execute(
                new DefaultRedisScript<>(TOKEN_BUCKET_LUA, Long.class),  // 脚本本体 + 返回值类型
                List.of(key),                                            // → KEYS[1]
                String.valueOf(capacity), String.valueOf(rate)           // → ARGV[1], ARGV[2]
        );
    }

    /* ============================================================
     * ② 主闸门：查时间窗 → 查标记 → 查库存 → 扣减 + 写标记，五步同一个脚本
     * ============================================================
     *    KEYS[1] = "seckill:stock:{goodsId}"   库存 key
     *    KEYS[2] = "seckill:user:{goodsId}"    用户标记 Hash
     *    KEYS[3] = "seckill:time"               时间表 Hash（field = {goodsId}:start / :end，value = Unix 秒）
     *    ARGV[1] = userId
     *    ARGV[2] = orderNo
     *    ARGV[3] = goodsId
     *    返回：1 成功 / 0 售罄 / -1 商品不存在（或没预热） / -2 已抢过 / -3 未开始 / -4 已结束 / -5 时间信息缺失
     * ============================================================ */
    private static final String STOCK_LUA_ACK =
            "local now = tonumber(redis.call('TIME')[1]) " +
                    "local startT = tonumber(redis.call('HGET', KEYS[3], ARGV[3] .. ':start')) " +  // tonumber 必须有：HGET 返回的是字符串，不转数字没法比大小
                    "local endT   = tonumber(redis.call('HGET', KEYS[3], ARGV[3] .. ':end')) " +
                    "if startT == nil or endT == nil then return -5 end " +
                    "if now < startT then return -3 end " +
                    "if now > endT then return -4 end " +
                    "local exist = redis.call('HEXISTS', KEYS[2], ARGV[1]) " +
                    "if(exist == 1) then return -2 end " +
                    "local stock = tonumber(redis.call('GET',KEYS[1])) " +
                    "if(stock == nil) then return -1 end " +
                    "if(stock < 1) then return 0 end " +
                    "redis.call('DECRBY',KEYS[1],1) " +
                    "redis.call('HSET',KEYS[2],ARGV[1],ARGV[2]) " +
                    // 补 TTL：只在「永久 key」（TTL==-1）时设一次，之后 TTL>=0 不再重置；
                    // 过期时间锚定在第一个抢到的人身上，往后推「距离活动结束 + 1 天缓冲」（缓冲给支付/取消留时间）
                    "if redis.call('TTL', KEYS[2]) == -1 then redis.call('EXPIRE', KEYS[2], endT - now + 86400) end " +
                    "return 1";

    /**
     * 执行主闸门：成功时 Redis 已扣库存并写好一人一单标记。
     * 返回值原样透传脚本结果，由调用方翻译成业务码（脚本是协议，不掺业务文案）。
     */
    public Long tryAcquireStock(Long goodsId, Long userId, String orderNo) {
        return stringRedisTemplate.execute(
                new DefaultRedisScript<>(STOCK_LUA_ACK, Long.class),
                List.of("seckill:stock:" + goodsId, "seckill:user:" + goodsId, "seckill:time"),  // KEYS[1]=库存 KEYS[2]=标记 KEYS[3]=时间表
                userId.toString(), orderNo, goodsId.toString());                                 // ARGV[1]=userId ARGV[2]=orderNo ARGV[3]=goodsId（必须 toString：脚本参数只吃字符串）
    }

    /* ============================================================
     * ③ 撤回 LUA（Redis 已经扣了、但后面没走成时用，目前是 DB 扣减失败那一支）
     * ============================================================
     *    KEYS[1] 库存 key / KEYS[2] 用户标记 Hash / ARGV[1] userId / ARGV[2] orderNo
     *    返回：1 撤回成功 / 0 已经撤回过（幂等）/ -1 标记属于用户后来新下的那单，不能动 / -2 库存 key 不存在
     *    为什么用 orderNo 当凭证：标记的 value 存的是 orderNo，对不上就说明不是「我这一单」
     * ============================================================ */
    private static final String ROLLBACK_LUA =
            "local cur = redis.call('HGET', KEYS[2], ARGV[1]) " +
                    "if cur == false then return 0 end " +                                   // 标记已没了 = 上一次已经撤回过
                    "if cur ~= ARGV[2] then return -1 end " +                                // 标记是别人（新单）的
                    "if redis.call('EXISTS', KEYS[1]) == 0 then return -2 end " +            // 防止凭空造库存
                    "redis.call('HDEL', KEYS[2], ARGV[1]) " +
                    "redis.call('INCR', KEYS[1]) " +
                    "return 1";

    /** 撤回一次秒杀：删标记 + 库存 +1，两步原子完成；按 orderNo 幂等 */
    public Long rollbackStock(Long goodsId, Long userId, String orderNo) {
        return stringRedisTemplate.execute(
                new DefaultRedisScript<>(ROLLBACK_LUA, Long.class),
                List.of("seckill:stock:" + goodsId, "seckill:user:" + goodsId),
                userId.toString(), orderNo);
    }

    /* ============================================================
     * ④ 库存回补 LUA（取消/超时订单时用）
     * ============================================================
     * 逻辑：key 存在 → 库存 +1；key 不存在 → 什么都不做（返回 -1）
     * 为什么加 EXISTS 判断？防止给「未预热 / key 已过期」的商品凭空造出库存
     * ============================================================ */
    private static final String ADD_STOCK_LUA =
            "if redis.call('EXISTS', KEYS[1]) == 0 then return -1 end " +
                    "return redis.call('INCR', KEYS[1])";

    /** Redis 侧回补 +1（key 不存在则不动，防凭空造库存） */
    public Long addStockIfPresent(Long goodsId) {
        return stringRedisTemplate.execute(
                new DefaultRedisScript<>(ADD_STOCK_LUA, Long.class),
                List.of("seckill:stock:" + goodsId));
    }

    /* ============================================================
     * ⑤ 补偿回补 LUA（成交后退单：DB 与 Redis 各自幂等的那一半）
     * ============================================================
     *    KEYS[1]=库存 key，KEYS[2]=完成标记 key
     *    返回 1 = 本次补成功 / 0 = 已补过（幂等跳过）/ -1 = 库存 key 不存在（防凭空造库存）
     *
     *    完成标记为什么不带 TTL：
     *      带了 TTL 就有「DB 流水还在、Redis 标记却过期」的窗口，DLQ 重投时会重复加 Redis 库存。
     *      标记与 DB 流水同生命周期最稳；订单号量级可控，内存开销可接受。
     * ============================================================ */
    private static final String COMPENSATE_REDIS_LUA =
            "if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end " +
                    "if redis.call('EXISTS', KEYS[1]) == 0 then return -1 end " +
                    "redis.call('INCR', KEYS[1]) " +
                    "redis.call('SET', KEYS[2], '1') " +
                    "return 1";

    /** 补偿链的 Redis 侧：Lua 原子「判断完成标记 → INCR → 打标记」 */
    public Long compensateStock(Long goodsId, String orderNo) {
        return stringRedisTemplate.execute(
                new DefaultRedisScript<>(COMPENSATE_REDIS_LUA, Long.class),
                List.of("seckill:stock:" + goodsId, "seckill:compensated:redis:" + orderNo));
    }
}
