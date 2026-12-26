package com.example.seckill.task;

import com.example.seckill.config.mq.RabbitMQConfig;
import com.rabbitmq.client.AMQP;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.example.seckill.entity.SeckillGoods;
import com.example.seckill.mapper.SeckillGoodsMapper;
import com.example.seckill.mapper.SeckillOrderMapper;
import com.example.seckill.runner.StockPreheatService;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * 库存对账任务 —— 定时巡检「DB 库存 / Redis 库存 / 订单占用」三份账是否一致
 *
 * ========== 它在解决什么问题？ ==========
 *   秒杀链路的库存被写在两个地方：
 *     · Redis  seckill:stock:{goodsId}  —— 挡流量的第一道闸门（Lua 原子扣减）
 *     · MySQL  seckill_goods.stock      —— 最终真相
 *   两条路各走各的，任何一边出错都会造成「少卖」或「超卖」：
 *     · Redis 回补失败  → 缓存显示售罄，DB 还有货 → 商品再也卖不出去（少卖）
 *     · DB 扣减失败     → 缓存扣了、订单也有了，DB 库存却没减 → 账不平
 *
 *   本类不做修复，只负责【发现】。先保证判定逻辑没有误报，再谈自动修复。
 *
 * ========== 四条独立等式（核心） ==========
 *   设 occupied = countOccupied(goodsId)，即 status IN (0,1) 的订单数
 *
 *     A  DB 账平衡：    stock + occupied      == initialStock
 *     B  Redis 账平衡： redisStock + occupied == initialStock
 *     C  两边一致：     redisStock            == stock
 *     D  名单一致：     HLEN(seckill:user:{goodsId}) == 订单去重人数
 *
 *   分开判定是为了定位坏在哪一侧：
 *     A 破 → 数据库侧（漏扣 / 订单状态流转错）
 *     B 破 → 缓存侧（key 丢失 / 取消时 INCR 失败）
 *     C 破 → 最直观的"两边对不上"冒烟信号
 *     D 破 → Redis 一人一单标记名单与订单表对不上：
 *            HLEN > 订单人数 = 标记残留（少卖风险，取消不释放标记是业务决策）
 *            HLEN < 订单人数 = 标记丢失（防线失效）
 *
 * ========== 一轮巡检的大概流程 ==========
 *   reconcile()（每 60 秒，上一轮跑完再等 60 秒）：
 *     查全部商品 → for 每个商品 checkOne(goods)，单个商品异常不影响其他商品
 *
 *   checkOne(goods)：
 *     ① ensureWarm(goods)：先补缺失的 Redis 库存 key / 时间窗 / 标记 Hash
 *        （SETNX / HSETNX，只补不覆盖；必须在所有判断之前，保证 key 尽量存在）
 *     ② 读 Redis 库存：key 不存在 → warn 后跳过本轮；值不是数字 → error 后跳过
 *     ③ 判「账是否还在变动」：
 *           recentCount = countRecent(goodsId)   5 分钟内有没有订单落库
 *           backlog     = readBacklog()          MQ 订单队列里还压着多少条没消费
 *         两者任一命中（recentCount > 0 或 backlog > 500）→ 进入【降级】：
 *           · 只跑 C 校验（Redis 预减与 DB 扣减同步，不受在途消息影响）
 *           · skipStreak + 1；连续 3 轮降级 → 升级 ERROR 告警（盲区持续存在）
 *           · 本轮结束，A / B / D 不判定
 *     ④ 没命中降级 → skipStreak 清零，取 occupied，全量校验 A / B / C / D
 *     ⑤ 全平才打一条 info「通过」，任何一条不平就 warn
 *
 *   降级（跳过）本身不是 bug：订单还在 MQ 里没落库时，occupied / dbUsers 天然偏小，
 *   硬判只会刷假警。真正要防的是「一直降级还没人知道」——这就是 skipStreak 的作用。
 *
 * ========== readBacklog() 怎么取积压数 ==========
 *   通过 rabbitTemplate.execute 借一个 Channel，发 queueDeclarePassive（只查不改），
 *   读 getMessageCount()（Ready 消息数，不含 unacked）。
 *   返回 -1 表示「未知」（队列不存在 / 连不上 MQ 等），调用方按未知处理：
 *   -1 > 500 为 false 不会误触发降级，但仍靠 recentCount 兜住另一半判断。
 *
 * ========== 为什么必须跳过 5 分钟内的商品 ==========
 *
 *   一次下单，库存在三个地方各改一次，但【节奏不同】：
 *     ① Redis  DECR        —— 请求线程，同步
 *     ② DB     deductStock —— 请求线程，同步（SeckillService.java:111）
 *     ③ 订单行 insert      —— 消费者，异步（OrderConsumer.java:66）
 *
 *   ①② 在同一个请求里完成，③ 要绕一圈 MQ 才落库。
 *   在 ②③ 之间那几毫秒里：stock 已减、redisStock 已减、occupied 还没 +
 *     → A（stock+occupied）和 B（redis+occupied）同时差 1，是【正常中间态】，不是 bug。
 *   订单行一落库，四条立刻全平。
 *
 *   所以跳过规则挡的不是"订单状态"，而是"这个商品的账还在变动"：
 *   recentCount > 0 或 backlog > 500 —— 本轮降级只跑 C，等数据落定后下一轮再全量看。
 *
 * ========== 一处时钟原则 ==========
 *   5 分钟窗口由 MySQL 的 NOW() 计算（见 SeckillOrderMapper.countRecent）。
 *   绝不在 Java 里用 LocalDateTime.now() 拼边界传进去 —— 两边时钟可能不同步。
 */
@Slf4j
@Component
public class StockReconcileTask {

    /** Redis 库存 key 前缀，必须和 STOCK_LUA_ACK / StockPreheatRunner 里保持一致 */
    private static final String STOCK_KEY_PREFIX = "seckill:stock:";
    private static final String USER_KEY_PREFIX = "seckill:user:";

    private final SeckillGoodsMapper goodsMapper;
    private final SeckillOrderMapper orderMapper;
    private final StringRedisTemplate stringRedisTemplate;
    private final StockPreheatService stockPreheatService;
    private final RabbitTemplate rabbitTemplate;

    /** 队列积压超过这个数，就认为「在途订单」还没落完，A/B/D 本轮不判定 */
    private static final long BACKLOG_THRESHOLD = 500;

    /** 连续多少轮只跑 C 校验后升级为 ERROR */
    private static final int SKIP_ALARM_ROUNDS = 3;

    /** 每个商品连续被降级的轮数，用于把「静默跳过」变成「有告警的降级」,主要是记录降级了多少次，也就是跳过了多少次对账
     * 如果不发现的话MQ就会越积越多*/
    private final Map<Long, Integer> skipStreak = new ConcurrentHashMap<>();

    public StockReconcileTask(SeckillGoodsMapper goodsMapper,
                              SeckillOrderMapper orderMapper,
                              StringRedisTemplate stringRedisTemplate,StockPreheatService stockPreheatService,
                              RabbitTemplate rabbitTemplate) {
        this.goodsMapper = goodsMapper;
        this.orderMapper = orderMapper;
        this.stringRedisTemplate = stringRedisTemplate;
        this.stockPreheatService = stockPreheatService;
        this.rabbitTemplate = rabbitTemplate;
    }

    /**
     * 定时对账。
     *
     * fixedDelay：上一轮【执行完】之后再等 60 秒，避免上一轮没跑完下一轮又压上来。
     *
     * 最外层必须 try-catch：@Scheduled 的线程一旦被未捕获异常打断，后面的调度就再也不跑了。
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void reconcile() {

        List<SeckillGoods> goodsList;
        try {
            goodsList = goodsMapper.selectAll();
        } catch (Exception e) {
            // DB 挂了：本轮放弃，等下一轮
            log.error("【对账】查询商品列表失败，本轮跳过", e);
            return;
        }

        if (goodsList == null || goodsList.isEmpty()) {
            return;
        }

        for (SeckillGoods goods : goodsList) {
            // 单个商品异常不能影响其他商品
            try {
                checkOne(goods);
            } catch (Exception e) {
                log.error("【对账】商品 {} 校验异常", goods.getId(), e);
            }
        }

    }


    /**
     * 校验单个商品，不平则告警。
     *
     * 执行顺序（和类注释「一轮巡检的大概流程」一致）：
     *   ① ensureWarm：先补缺失的 Redis 库存 key / 时间窗 / 标记 Hash
     *   ② 读 Redis 库存：key 不存在或值非法 → 记录后退出本轮
     *   ③ 判账是否落定：recentCount > 0 或 backlog > 500 → 降级只跑 C + skipStreak 计数
     *   ④ 账已落定：取 occupied，全量校验 A / B / C / D
     *   ⑤ 全平才打 info，否则逐条 warn
     */
    private void checkOne(SeckillGoods goods) {

        Long goodsId = goods.getId();
        stockPreheatService.ensureWarm(goods);
        // ===== ① 读 Redis 库存 =====
        String redisVal = stringRedisTemplate.opsForValue().get(STOCK_KEY_PREFIX + goodsId);
        if (redisVal == null) {
            // key 不存在：没有 Redis 账可对，A/B/C 全无意义 → 单独告警后退出
            log.warn("【对账】商品 {} 的库存 key 不存在（未预热或已过期），本轮跳过", goodsId);
            skipStreak.remove(goodsId);
            return;
        }

        int redisStock;
        try {
            redisStock = Integer.parseInt(redisVal); // 从String中提取Integer值
        } catch (NumberFormatException e) {
            // Redis 里的值被人写坏了，别让一个脏数据把整个商品的对账炸掉
            log.error("【对账】商品 {} 的 Redis 库存值不是合法数字：{}", goodsId, redisVal);
            return;
        }

        int stock = goods.getStock();
        int initialStock = goods.getInitialStock();

        // ===== ② 有在途消息 → 降级只跑 C，不再静默跳过 =====
        // A/B/D 都依赖「订单已经落库」：occupied 和 dbUsers 都要查订单表，
        // 消息还压在队列里时这三条必然不平，强行跑只会刷假警。
        // 但 C 不受影响 —— Redis 预减和 DB 扣减在同一个请求线程里同步完成，MQ 是之后才发的。
        int recentCount = orderMapper.countRecent(goodsId);
        long backlog = readBacklog();
        if (recentCount > 0 || backlog > BACKLOG_THRESHOLD) {
            // C：两边一致性，唯一和在途消息无关的等式
            if (redisStock != stock) {
                log.warn("【对账】商品 {} 校验C不平（两边不一致）：redisStock({}) != stock({})",
                        goodsId, redisStock, stock);
            }
            // 查看goodsId在不在，不在就返回1，如果存在就直接按原来的值 + 1，主要是记录降级了多少次，也就是跳过了多少次对账
            int streak = skipStreak.merge(goodsId, 1, Integer::sum);
            if (streak >= SKIP_ALARM_ROUNDS) {
                log.error("【对账】商品 {} 已连续 {} 轮只做 C 校验：在途订单 {} 条、队列积压 {} 条。"
                                + "A/B/D 这段时间不判定，若有不平不会被发现",
                        goodsId, streak, recentCount, backlog);
            }
            return;
        }
        skipStreak.remove(goodsId);

        // ===== ③ 账已落定，四个数全量校验 =====
        int occupied = orderMapper.countOccupied(goodsId);

        // ===== ④ 三条独立判定：不平就报警，全平才打一条通过 =====
        boolean allBalanced = true;

        // A：DB 侧 —— 扣掉的库存 + 占用中的订单，应当正好等于期初
        if (stock + occupied != initialStock) {
            allBalanced = false;
            log.warn("【对账】商品 {} 校验A不平（DB侧）：stock({}) + occupied({}) = {}，应为 initialStock({})",
                    goodsId, stock, occupied, stock + occupied, initialStock);
        }

        // B：缓存侧
        if (redisStock + occupied != initialStock) {
            allBalanced = false;
            log.warn("【对账】商品 {} 校验B不平（Redis侧）：redisStock({}) + occupied({}) = {}，应为 initialStock({})",
                    goodsId, redisStock, occupied, redisStock + occupied, initialStock);
        }

        // C：两边一致性 —— 最简单直接的"对不上"信号
        if (redisStock != stock) {
            allBalanced = false;
            log.warn("【对账】商品 {} 校验C不平（两边不一致）：redisStock({}) != stock({})",
                    goodsId, redisStock, stock);
        }
        // D：标记名单 vs 订单名单 —— 人数必须一致（含 status=2，业务决策「抢了就是抢了」）
        Long redisUsers = stringRedisTemplate.opsForHash().size(USER_KEY_PREFIX + goodsId);
        int dbUsers = orderMapper.countAllUsersByGoods(goodsId);
        if (redisUsers != dbUsers) {
            allBalanced = false;
            if (redisUsers > dbUsers) {
                log.warn("【对账】商品 {} 校验D不平（标记残留，少卖风险）：HLEN({}) > 订单人数({})",
                        goodsId, redisUsers, dbUsers);
            } else {
                log.warn("【对账】商品 {} 校验D不平（标记丢失，防线失效）：HLEN({}) < 订单人数({})",
                        goodsId, redisUsers, dbUsers);
            }
        }

        if (allBalanced) {
            log.info("【对账】商品 {} 通过：stock={} redis={} occupied={} initial={} redisUsers={} dbUsers={}",
                    goodsId, stock, redisStock, occupied, initialStock, redisUsers, dbUsers);
        }
    }

    /**
     * 读订单队列待消费条数，用来判断是否还有一大笔订单没落库。
     *
     * <p>用 passive declare 而不是 RabbitAdmin：本项目的连接工厂是自定义的，
     * RabbitAdmin 没有自动装配。队列不存在时这里会抛异常。
     *
     * <p>查询失败返回 -1（未知）。未知不能当作「没积压」，但也不该因此硬判——
     * 此时仍靠 countRecent 兜住「最近有写入」这一半条件。
     */
    private long readBacklog() {
        try {
            Object result = rabbitTemplate.execute(channel -> {
                AMQP.Queue.DeclareOk ok = channel.queueDeclarePassive(RabbitMQConfig.SECKILL_ORDER_QUEUE);
                return (long) ok.getMessageCount();
            });
            return (result instanceof Long) ? (Long) result : -1;
        } catch (Exception e) {
            log.warn("【对账】查询订单队列积压失败，按未知处理: {}", e.getMessage());
            return -1;
        }
    }
}
