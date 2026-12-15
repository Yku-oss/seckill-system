# Flash Sale · 高并发秒杀系统

> 一个从零手写的**高并发电商秒杀系统**，聚焦「防超卖、削峰限流、消息可靠性」三大核心难点。
> Spring Boot 3.4 + Java 21 + Redis 7 + RabbitMQ 3 + MySQL 8 + Vue 3 + Docker Compose + nginx + JWT
> 仓库：https://github.com/Yku-oss/seckill-system ｜ 已部署云服务器（2 核 2G，全栈 Compose + nginx 反代）

---

## 📖 项目简介

秒杀场景的本质是：**瞬时高并发流量**冲击一个**库存有限的商品**。

如果不做任何处理，会出现三类经典问题：

| 问题 | 后果 |
|---|---|
| **超卖** | 库存 100 件，卖出 120 单 → 商家亏钱 |
| **系统被打爆** | 数据库连接耗尽、服务雪崩 |
| **订单丢失** | 用户付款了但系统没订单 → 客诉 |

本项目逐层解决这三个问题，实现 **11 项业务能力 + JWT 登录鉴权（共 12 项）**，并在本地做过多轮**并发压测验证**。

> 📌 功能数量的唯一口径以本文「核心功能」章节为准。`docs/全流程导图.md` 是逐行拆解，`AGENTS.md` 是协作与环境约定。

---

## 🏗️ 整体架构

```mermaid
flowchart TB
    U[用户请求] --> A{⓪ JWT 鉴权<br/>LoginInterceptor}
    A -->|无 token / 签名错| E0[401 未登录]
    A -->|通过| L{① 令牌桶限流<br/>Redis Lua}
    L -->|令牌不足| E1[429 请求过于频繁]
    L -->|通过| C{② 一人一单标记<br/>Lua HEXISTS}
    C -->|已抢过| E2[400 每人限购一件]
    C -->|通过| R{③ Redis 预减库存<br/>五步 Lua 原子闸门}
    R -->|未开始/已结束/售罄| E3[400 业务拒绝]
    R -->|成功| D[④ MySQL 兜底扣减<br/>条件更新防超卖]
    D -->|rows=0| E4[400 库存不足]
    D -->|扣减成功| MQ[⑤ 发 MQ 消息<br/>带完整面单]
    MQ --> Q1[(订单队列)]
    MQ --> Q2[(延迟队列<br/>TTL 30min)]
    Q1 --> OC[OrderConsumer<br/>异步落单]
    Q2 -->|过期变死信| DLX[死信交换机]
    DLX --> TC[OrderTimeoutConsumer<br/>超时取消 + 双写回补]
    OC --> DB[(MySQL)]
    TC --> DB
    TC --> RD[(Redis 回补)]
    MQ -.confirm/returns 失败.-> FL[(mq_fail_log)]
    FL -.60s 定时重投.-> MQ
```

> 📐 **一次完整请求的逐行拆解**（含限流、异步落单、超时取消、失败补偿、库存对账）见 [`docs/全流程导图.md`](docs/全流程导图.md)

---

## ✨ 核心功能（12 项）

### 1. 防超卖 —— 双层防线

**问题**：`SELECT stock → 判断 >0 → UPDATE stock-1` 是典型的 **check-then-act**。
两个并发请求都读到 `stock=1`，都通过判断，都执行 UPDATE → **库存变成 -1**。

**解决**：

```java
// 第一层：Redis + Lua 原子闸门（五步一个脚本，Redis 单线程保证原子）
// KEYS[1]=库存 key  KEYS[2]=用户标记 Hash  KEYS[3]=时间窗 Hash
// ARGV[1]=userId  ARGV[2]=orderNo  ARGV[3]=goodsId
// 返回：1 成功 / 0 售罄 / -1 未预热 / -2 已抢过 / -3 未开始 / -4 已结束 / -5 时间缺失
private static final String STOCK_LUA_ACK =
    "local now = tonumber(redis.call('TIME')[1]) " +
    "local startT = tonumber(redis.call('HGET', KEYS[3], ARGV[3] .. ':start')) " +
    "local endT = tonumber(redis.call('HGET', KEYS[3], ARGV[3] .. ':end')) " +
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
    "if redis.call('TTL', KEYS[2]) == -1 then redis.call('EXPIRE', KEYS[2], endT - now + 86400) end " +
    "return 1";
```

> 早期版本只有「扣库存」一个动作，同一用户并发请求会重复扣减，产生**无主扣减**。
> 现在是**五步**：查时间窗 → 查标记 → 查库存 → 扣减 → 写标记并补 TTL，全在一个 Lua 里原子完成。
> TTL 只在 `-1`（永久 key）时设一次，锚定「第一个抢到的人 → 活动结束 + 1 天」，给支付/取消留缓冲。

```java
// 第二层：MySQL 条件更新兜底（行锁保证原子）
@Update("UPDATE seckill_goods SET stock = stock - 1, version = version + 1 " +
        "WHERE id = #{id} AND stock > 0")   // ← 关键：AND stock > 0
int deductStock(@Param("id") Long id);
```

> **为什么"一条 UPDATE"能防超卖？**
> MySQL 会对该行加**写锁**。并发的第二条 UPDATE 会**阻塞等待**，
> 等第一条提交后再执行 —— 此时 `stock` 已为 0，`WHERE` 不匹配，返回 0 行。
> 这叫**悲观锁 / 原子条件更新**（不是乐观锁，乐观锁需要 `version = #{version}` 判断）。

---

### 2. 一人一单

| 层 | 手段 | 作用 |
|---|---|---|
| 业务层 | `selectByUserAndGoods` 预检 | 挡住重复请求，省资源（订单异步落库，所以不是最终依据） |
| Redis 层 | `STOCK_LUA_ACK` 的 `HEXISTS` 标记 | **并发下的原子拦截**，标记 value 存 `orderNo` 作撤回凭证 |
| 数据库 | `UNIQUE KEY uk_user_goods (user_id, goods_id)` | **并发下的最终兜底** |
| 消费者层 | `OrderConsumer` 捕获 `DuplicateKeyException` 分流 | 撞 `uk_order_no` 当幂等成功；撞 `uk_user_goods` 做 DB+Redis 双回补 |

> **关键设计决策**：用户主动取消订单后，**库存会释放，但一人一单标记不释放**（防黄牛取消重抢）。
> 只有系统自身失败走 `rollbackSeckill` 时才删标记 + 回补库存。对账 D 等式把 `status=2` 计入人数，口径是「抢了就是抢了」。

---

### 3. 令牌桶限流

```java
private static final String TOKEN_BUCKET_LUA =
    "local capacity = tonumber(ARGV[1]) " +      // 桶容量
    "local rate = tonumber(ARGV[2]) " +          // 每秒补充速率
    "local time = redis.call('TIME') " +
    "local now = tonumber(time[1]) " +
    "local bucket = redis.call('HMGET', key, 'tokens', 'last_refill') " +
    // ... 按经过时间补充令牌，够 1 个就放行
```

Lua 保证「读令牌 → 判断 → 扣令牌」原子，避免并发下把令牌扣成负数。

> ⚠️ **限流值以配置为准，不要背本文档里的数字**：
> `application.yml`（本机）`capacity=10000 / rate=100`，`application-cloud.yml`（线上）`capacity=100 / rate=20`。
> 压测要打到库存那一层时，临时把这两个值调大并重启应用。

---

### 4. MQ 异步削峰

**下单时不再同步写数据库**，而是发一条消息，由消费者异步落单。

```java
rabbitTemplate.convertAndSend(
        "",                                  // 默认交换机
        RabbitMQConfig.SECKILL_ORDER_QUEUE,  // routingKey = 队列名
        body,                                // "userId:goodsId:orderNo"
        new SeckillCorrelationData(orderNo + ":order", body,
                "", RabbitMQConfig.SECKILL_ORDER_QUEUE));  // 消息身份证 + 完整面单
```

> ⚠️ **踩坑记录**：加 `CorrelationData` 时必须用 **4 参版**（显式写交换机+routingKey），
> 不能用 `convertAndSend(队列名, 消息)` 这种 2 参简化写法 —— 会**重载歧义**。
> 用 `SeckillCorrelationData` 而不是裸 `CorrelationData`，是因为 confirm 回调只给 `ack/cause`，
> **拿不到消息体**；把 `body/exchange/routingKey` 当时就贴在消息上，失败落库后才能原样重投。

> ⚠️ **前端体验**：下单成功只返回 `orderNo`，订单此时**还在 MQ 里、尚未落库**。
> 立刻跳「我的订单」可能看到空列表，所以文案写「订单处理中」而不是「订单已创建」。

**效果**：接口响应从「等数据库写」变成「发个消息就返回」，RT 大幅下降。

---

### 5. MQ 可靠性 —— 两回调 + 落库 + 重投

| 层 | 机制 | 防止 |
|---|---|---|
| 生产者 → Broker | `publisher-confirm-type: correlated` + `MqConfirmCallback` | 消息没到 Broker（nack） |
| Broker → 队列 | `publisher-returns: true` + `MqReturnsCallback` | ack 为真但 routingKey 错、消息无处可去 |
| 失败落库 | `mq_fail_log` 表 + `SeckillCorrelationData` 面单 | 回调只给 id、拿不到消息体无法重投 |
| 定时重投 | `MqFailRetryTask` 每 60s 扫 `status=0`，最多 3 次 | 一次性失败无人问津；同时防毒消息无限重试 |
| 消费者 → 业务 | 重试 3 次（指数退避）→ 死信队列 | 消费失败静默丢失 |

**关键认知**：confirm/returns 失败的消息，**队列和 DLQ 里都没有**，只能自己落库重投 —— 这就是 `mq_fail_log` 存在的理由。两个回调覆盖不同失败位置，**不是二选一，必须同时配**。

```java
@Component
public class MqConfirmCallback implements RabbitTemplate.ConfirmCallback {
    @Override
    public void confirm(CorrelationData correlationData, boolean ack, String cause) {
        // ack=false → 从 SeckillCorrelationData 取回 body/exchange/routingKey
        //            写进 mq_fail_log，交给 MqFailRetryTask 重投
    }
}
```

> ✅ **同步发送失败的兜底（B1 / K6）**：`convertAndSend` **同步抛异常**（建连超时 / broker 宕机）时，
> confirm/returns 不会触发——这时靠 `sendWithFallback` 在**发送方自己落 `mq_fail_log`**（类型 `SEND_EXCEPTION`），
> 由重投任务每 60s 补发。关键是**不往外抛异常、不回滚**：DB 库存正常提交、Redis 预减与标记保持不变，
> 订单靠重投最终落库，三处数据一致。若此时再 `rollbackSeckill`（删标记+库存+1），重投的订单照样落库，反而多出一件（超卖）。
> 唯一兜不住的双重故障：MQ 挂的同时 DB 也写不进——只能靠日志告警 + 对账发现。

---

### 6. 订单超时自动取消（延迟队列）

**方案**：TTL + 死信队列（**没有引入额外插件**）

```java
@Bean
public Queue seckillOrderDelayQueue() {
    Map<String, Object> args = new HashMap<>();
    args.put("x-message-ttl", ORDER_TIMEOUT_MS);                        // 30 分钟
    args.put("x-dead-letter-exchange", RabbitMQConfig.SECKILL_DLX);     // 过期去死信交换机
    args.put("x-dead-letter-routing-key", SECKILL_ORDER_TIMEOUT_ROUTING_KEY);
    return new Queue(SECKILL_ORDER_DELAY_QUEUE, true, false, false, args);
}
```

**流程**：

```
下单 → 发延迟消息 → 延迟队列（无消费者，躺 30 分钟）
  → 过期变死信 → seckill.dlx → 超时处理队列
  → OrderTimeoutConsumer：查订单 → status=0 才取消 + DB/Redis 双回补
```

**为什么必须再查一次订单状态？**
消息是 30 分钟前发的，这期间**用户可能已经付款了**！所以消费者先看当前状态：

| 当前状态 | 动作 | 目标 |
|---|---|---|
| `0` 待支付 | 支付 / 取消 / 超时取消 | `1` 已支付 / `2` 已取消 |
| `1` 已支付 | 取消、超时取消 | 不变（条件更新返回 0） |
| `2` 已取消 | 支付、再取消 | 不变（条件更新返回 0） |

支付和取消都带 `WHERE status=0`，靠 DB 行锁收敛并发，天然幂等。

> ⚠️ 延迟消息一旦丢失（未落 `mq_fail_log` 的那类同步失败），没有任何定时任务扫「超时但未取消」的订单，这一单会永久停在待支付。

---

### 7. 库存预热 + 标记重建

应用启动时把 DB 状态一次性同步到 Redis，共三件事：

1. **库存**：`seckill:stock:{goodsId}` = DB 的 `stock`
2. **一人一单标记重建**：遍历订单表，把 `userId → orderNo` 写回 `seckill:user:{goodsId}` Hash
3. **时间窗**：`seckill:time` Hash 写 `{goodsId}:start` / `:end`（按 +08:00 转 Unix 秒）；已有标记补 TTL，活动结束超过缓冲期的 key 直接删

**为什么需要？** 否则第一个请求来时 Redis 没这个 key，Lua 直接返回 `-1`。

> ⚠️ 当前实现是全表读订单、**只 put 不先删**：能补回丢失的标记，但清不掉已经失效的残留标记（对应待办 `[审查11]`）。

---

### 8. 支付 / 主动取消 / 我的订单

三个接口都从 JWT 里取 `userId`，**不接受前端传 userId**。

- **支付**：`makePaid(orderNo, userId)` 把 `user_id` 下沉到 SQL 的 `WHERE ... AND status=0`，归属校验和影响行数判断合在一条语句里。
- **主动取消**：先 `selectByOrderNo` 判归属，再条件取消，然后 **DB + Redis 双回补库存**。
- **我的订单**：按 token 里的 userId 查询；`remainSeconds` 由 SQL 用 `NOW()` 与 `create_time` 同源算出，前端只负责每秒递减。

> **一处时钟原则**：时间差一律让 MySQL 的 `NOW()` 和 `create_time` 同算，不把 JVM 的 `LocalDateTime.now()` 混进来 —— 两个时刻出自同一时钟，时区怎么配都不影响差值。
> 前端拿到的 `LocalDateTime` 字符串不带时区，按浏览器本地时区解析，跨时区会有偏移（已知限制）。

---

### 9. 重复购买回补（主打链路）

这是本项目**真实踩坑踩出来**的功能，不是教程模板。

同一用户重复抢同一商品时，`uk_user_goods` 唯一键会拦住第二次落单 —— 但此时 **Redis 和 DB 的库存都已经扣过一次**。如果不回补，就凭空少一件（少卖）。

`OrderConsumer` 撞唯一键后分流：

- 撞 `uk_order_no` → 同一条消息重复投递，这单本来就没重复扣，**幂等跳过**
- 撞 `uk_user_goods` → **按 orderNo 查库判断**（不靠异常文本），查不到就调可重入补偿单元做 **DB + Redis 双回补**

> 撞唯一键必须 `return` 不能 `throw`：唯一键冲突 = 订单已落过库 = 本次消费**成功**。`throw` 会把数据没错的消息灌进 DLQ。

> 🔒 **补偿是可重入单元**（`StockCompensationService`）：超时取消（I1）和重复购买（I6）共用 `seckill_compensation` 表按 orderNo 判完成——DB 侧用条件 `UPDATE ... WHERE db_done=0` 抢占（与加库同事务），Redis 侧用 Lua 把「INCR + 完成标记」做成原子。任一边失败重投都只补未完成的那边，不会漏补也不会重复补。这修掉了原 `setIfAbsent`「先占位后做事」的假成功、TTL 过期重复补两个问题。
>
> 判断重复类型也从 `e.getMessage().contains("uk_user_goods")` 改为**按 orderNo 查库**：异常文本一变（索引改名/换驱动/消息截断）就会误判，查库只看数据事实。

---

### 10. 库存对账 —— 四等式

定时任务每 60 秒自查 DB 与 Redis 的库存是否一致。**只读报警，不自动修复。**

| 校验 | 等式 | 能发现什么 |
|---|---|---|
| A（DB 侧） | `stock + occupied == initial_stock` | DB 内部对不上：扣减丢了 / 占用数算错 |
| B（Redis 侧） | `redis_stock + occupied == initial_stock` | Redis 内部对不上：Lua 扣了但业务没走完 |
| C（两边一致） | `redis_stock == stock` | 双写不同步：一边扣了另一边没扣 |
| D（名单一致） | `HLEN(seckill:user:{id}) == COUNT(DISTINCT user_id)` | 标记残留（少卖）/ 标记丢失（防线失效） |

> **A 的右端为什么是 `initial_stock` 而不是当前库存？**
> 因为它是一条**固定基准**。库存只会越扣越少，事后无法反推期初值；用动态值，两边一起错的时候反而测不出来。

**四个设计要点**：

1. **四条独立 `if`，不用 `else if`** —— 一次暴露全部问题，而不是改完一个才发现下一个
2. **在途窗口跳过** —— Lua 已扣 Redis、订单还没落库的那几秒，A/B 各差 1、C 平属于正常，用 5 分钟窗口过滤
3. **第一版只读** —— 判定逻辑没经过验证就自动修，等于自动破坏。演进路径：只读报警 → 连续 N 轮去抖 → 定向修复
4. **D 等式含 `status=2`** —— 口径是「抢了就是抢了」，与「取消不释放标记」的业务决策一致

> ⚠️ 5 分钟窗口的副作用：热门商品秒杀期间每轮都被跳过；活动结束 1 天后标记 Hash 因 TTL 消失、订单表还在，D 每轮必报且无法恢复（对应待办 `[审查11]`）。

---

### 11. JWT 登录鉴权

**为什么用 JWT 而不是 Session**：多机部署不用共享状态；代价是无法主动踢人（讲稿里要主动说明）。

| 环节 | 实现 |
|---|---|
| 用户表 | `seckill_user`：username / password(BCrypt) / email / phone / status，三个唯一键 |
| 签发 | `JwtUtil.generateToken(userId)`，JJWT 0.12.5，`signWith` 按密钥长度自动选 HS256/HS512，有效期 2 小时 |
| 密钥 | `${JWT_SECRET}` 从 `.env` / 环境变量读；`@PostConstruct` 校验 ≥32 字节，配错直接启动失败 |
| 校验 | `LoginInterceptor` 拦 `/api/**`：取 `Authorization: Bearer xxx` → 验签 → `request.setAttribute("userId", ...)` |
| 放行 | `/api/user/login`、`/api/user/register`、`/api/seckill/goods`、`/api/seckill/goods/**`（游客可看商品） |
| 归属 | 所有按订单号的操作都校验归属；查别人的单和查伪造单号**返回完全相同的 404**，防订单号探测 |
| 前端 | `user.js` 存 token；`api.js` 请求拦截器自动带头，401 清 token 跳登录页 |

**已知限制（面试要主动讲）**：

- token 存 `localStorage`，受 XSS 影响，属于简化选择
- JWT 签出去在过期前一直有效，踢人只能换密钥（全员失效）或加 Redis 黑名单（退回有状态）
- 前端路由守卫不是安全边界，真正的门是后端拦截器
- CORS 只允许本地开发源（5173/5500），线上前后端同源、不触发跨域

> 📄 完整验收记录与部署过程见 [`docs/features/auth-jwt.md`](docs/features/auth-jwt.md)。

---

### 12. 分布式锁对照实验（教学 demo）

两个 Lock Controller 提供 `bug` / `fix` / 手写 SETNX+uuid+Lua / Redisson 四种写法对照。

> **面试说法**：主链路**没有用分布式锁** —— 是把临界区压成一条 Lua 原子指令，从根上不需要锁；
> 但 SETNX+uuid+Lua 与 Redisson 都亲手写过对照实验，知道锁错在哪（误删别人的锁、过期时间难估）。

> ✅ 这几个 demo 接口（含 `/api/seckill/mq/test`）类上都加了 `@Profile("!cloud")`：本地默认 profile 下可用，线上 cloud profile 下**不注册 Bean、请求直接 404**，不会被外部注册用户拿去发垃圾消息或占满 Tomcat 线程。`/bug` 有 5 秒 sleep、`/reset` 能删 key，只适合本地演示。

---

## 🐛 关键 Bug 修复记录

### 取消/超时订单未回补 Redis → 少卖

**现象**：商品 `stock=1`，用户抢到后未支付，30 分钟后自动取消。
DB 库存回到 1，但 **Redis 库存仍是 0** → 后续所有请求在 Lua 就被拦下 → **商品再也卖不出去**。

**根因**：只回补了 DB，漏了 Redis。

**修复**：新增 `ADD_STOCK_LUA`，在取消路径同步回补：

```java
private static final String ADD_STOCK_LUA =
    "if redis.call('EXISTS', KEYS[1]) == 0 then return -1 end " +  // ★ 关键判断
    "return redis.call('INCR', KEYS[1])";
```

> **为什么要 `EXISTS` 判断？**
> 如果 key 已过期或从未预热，无脑 `INCR` 会**凭空造出库存**。
> 判断存在才回补，保证只修补真实预减过的商品。

---

## 📡 接口清单

**除标注「免登录」的接口（注册 / 登录 / 商品列表 / 商品详情）外，其余全部需要请求头 `Authorization: Bearer <token>`。**

| 接口 | 方法 | 参数 | 鉴权 | 说明 |
|---|---|---|---|---|
| `/api/user/register` | POST | `username`, `password`, `email`, `phone` | 免登录 | 注册，密码 BCrypt 哈希入库 |
| `/api/user/login` | POST | `username`, `password` | 免登录 | 返回 token |
| `/api/seckill/goods` | GET | — | 免登录 | 商品列表 |
| `/api/seckill/goods/{id}` | GET | `id`（路径） | 免登录 | 商品详情 |
| `/api/seckill/redis` | POST | `goodsId` | 需要 | **秒杀唯一入口**（限流 + Lua 闸门 + DB 扣减 + 双 MQ） |
| `/api/seckill/orders` | GET | `status`（可选：0/1/2/3）、`page`（默认1）、`pageSize`（默认20，限幅1~50） | 需要 | 我的订单，按下单时间倒序、可筛选状态 + 分页（userId 来自 token） |
| `/api/seckill/order` | GET | `orderNo` | 需要 | 按单号查，校验归属 |
| `/api/seckill/pay` | POST | `orderNo` | 需要 | 支付（status 0→1） |
| `/api/seckill/cancel` | POST | `orderNo` | 需要 | 主动取消 + 双写回补 |
| `/api/seckill/mq/test` | POST | `msg` | 需要 | 演示：MQ 连通性测试——**仅非 cloud profile 存在** |
| `/api/lock/*` | GET | — | 需要 | 分布式锁 demo（bug/fix/reset）——**仅非 cloud profile 存在** |
| `/api/mylock/*` | GET | — | 需要 | 手写锁 / Redisson demo——**仅非 cloud profile 存在** |

可直接用仓库里的 [`api.http`](api.http) 在 IDEA 里点（内含登录取 token 的步骤）。

**HTTP 状态码**：业务码已映射成真实 HTTP 状态（`ResultStatusAdvice` 统一处理）——200 成功 / 400 业务校验失败 / 401 未登录 / 404 订单或商品不存在 / 429 限流 / 500 系统异常。body 里仍是 `{code, message, data}`，前端按 HTTP 状态走 catch 分支读 `message`。

**订单状态机**：

| 当前状态 | 允许动作 | 目标 |
|---|---|---|
| 0 待支付 | 支付 | 1 已支付 |
| 0 待支付 | 手动取消 / 超时取消 | 2 已取消 |
| 1 / 2 | 任何写操作 | 不变（条件更新返回 0，天然幂等） |

---

## 🚀 快速开始

### 前置要求

- JDK 21（本机 `C:/Program Files/Java/jdk-21.0.10`）
- Maven 3.x（本机仓库 `D:\develop\maven-repository`）
- Docker Desktop（本地只起中间件）

### 步骤

```bash
# 0. 准备密钥：复制 .env.example 为 .env，填好 JWT_SECRET / MYSQL_ROOT_PASSWORD /
#    RABBITMQ_DEFAULT_USER / RABBITMQ_DEFAULT_PASS（.env 已被 gitignore，不会入库）
cp .env.example .env

# 1. 启动依赖容器（MySQL 3307 / Redis 6380 / RabbitMQ 5672）
docker compose up -d mysql redis rabbitmq

# 2. 编译打包（会自动跑 9 条单元测试：JwtUtil / MQ 兜底 / 补偿幂等，不需要连中间件）
mvn clean package

# 3. 启动应用（在 IDEA 里跑，连 3307/6380）
mvn spring-boot:run
```

**调用顺序**（不能再直接传 userId）：

```bash
# 1) 注册并登录，拿到 token
curl -X POST http://localhost:8081/api/user/register \
  -H 'Content-Type: application/json' \
  -d '{"username":"alice","password":"password123","email":"a@x.com","phone":"13800000000"}'

TOKEN=$(curl -s -X POST http://localhost:8081/api/user/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"alice","password":"password123"}' | jq -r .data)

# 2) 带 token 抢购（userId 由服务端从 token 里解出）
curl -X POST "http://localhost:8081/api/seckill/redis?goodsId=1" \
  -H "Authorization: Bearer $TOKEN"
```

**RabbitMQ 管理台**：http://localhost:25672 （账号密码见 `.env` 里的 `RABBITMQ_DEFAULT_USER` / `RABBITMQ_DEFAULT_PASS`）

### 容器化运行（本机）

```bash
mvn clean package                      # 必须先打包：Dockerfile 是 COPY target/*.jar（单测会一起跑）
docker compose -f docker-compose.prod.yml up -d --build
```

> 用 `docker-compose.yml` 只起中间件 + 单独 `docker run` 的旧写法**跑不通**：Dockerfile 默认 `SPRING_PROFILES_ACTIVE=cloud`，cloud profile 连的是 compose 服务名（`mysql` / `redis` / `rabbitmq`），单独 run 的容器不在该网络里。本机要跑全栈就用 prod 编排。

### 上云部署（单机全栈）

生产编排见 `docker-compose.prod.yml`（app + nginx + mysql + redis + rabbitmq，中间件不映射宿主机端口，公网只暴露 80），
完整步骤、防火墙配置、镜像加速、排错表见 **[DEPLOY.md](DEPLOY.md)**。

> 线上新增的 `sql/*.sql` 不会自动执行 —— `docker-entrypoint-initdb.d` 只在**首次建卷**时跑。
> 后来加的表（如 `seckill_user`）要手动 `docker exec -i ... mysql ... < file.sql`。

---

## 📁 项目结构

```
seckill/
├── src/main/java/com/example/seckill/
│   ├── SeckillApplication.java
│   ├── controller/
│   │   ├── SeckillController.java      # 秒杀业务接口
│   │   ├── UserController.java          # 注册 / 登录
│   │   └── LockDemoController.java, MyLockController.java  # 教学 demo
│   ├── service/
│   │   ├── SeckillService.java          # 核心业务 + 4 段 Lua 脚本
│   │   └── UserService.java             # 注册 / 登录 + BCrypt
│   ├── interceptor/LoginInterceptor.java
│   ├── util/JwtUtil.java
│   ├── mapper/
│   │   ├── SeckillGoodsMapper.java
│   │   ├── SeckillOrderMapper.java
│   │   ├── SeckillUserMapper.java
│   │   └── MqFailLogMapper.java
│   ├── entity/                          # Goods / Order / User / MqFailLog + dto/vo
│   ├── config/                          # MQ 拓扑、两个回调、CORS、拦截器注册
│   ├── consumer/                        # 异步落单 / 超时取消
│   ├── task/                            # 库存对账 / MQ 失败重投
│   ├── runner/StockPreheatRunner.java   # 库存预热 + 标记重建
│   └── common/                          # Result / 全局异常
├── src/main/resources/application*.yml  # 本机 / 单容器 / 云端三套 profile
├── sql/init.sql, seckilluser.sql        # 建表 + 初始数据
├── docs/全流程导图.md                    # 一次请求的完整拆解
├── docs/features/auth-jwt.md            # JWT 功能进度与验收记录
├── 审查/项目全景与代码审查-2026-12-05.md  # 38 条静态审查问题清单（只读结论）
├── 审查/项目增量审查-2026-12-10.md        # 12-05→12-10 增量复核 + 审查任务进度
├── AGENTS.md                            # 协作约定与环境硬约束
├── Dockerfile, docker-compose*.yml, nginx.conf, DEPLOY.md
├── api.http                             # IDEA 可点接口清单（含登录取 token）
├── stress_test.py / test_concurrent.py / quick_stress.py / wrk_*.lua
└── frontend/                            # Vue 3 + Vite（登录页 / 商品 / 订单页）
```

---

## 🗄️ 数据库设计

**唯一事实来源是 [`sql/init.sql`](sql/init.sql) 与 [`sql/seckilluser.sql`](sql/seckilluser.sql)**，下面只是速览。

```sql
-- 1. 商品：initial_stock 是固定基准，库存只会越扣越少，事后无法反推期初值
CREATE TABLE seckill_goods (
    id            BIGINT PRIMARY KEY AUTO_INCREMENT,
    goods_name    VARCHAR(100),
    stock         INT NOT NULL,
    initial_stock INT NOT NULL,              -- ★ 对账基准
    version       INT DEFAULT 0,
    start_time    DATETIME,
    end_time      DATETIME,
    create_time   DATETIME DEFAULT CURRENT_TIMESTAMP,
    update_time   DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_seckill_time (start_time, end_time)
);

-- 2. 订单：两个唯一键分别兜「一人一单」和「消息重投幂等」
CREATE TABLE seckill_order (
    id          BIGINT PRIMARY KEY AUTO_INCREMENT,
    order_no    VARCHAR(32) NOT NULL,        -- UUID 去横线，32 位
    user_id     BIGINT NOT NULL,
    goods_id    BIGINT NOT NULL,
    status      TINYINT DEFAULT 0,           -- 0待支付 1已支付 2已取消
    create_time DATETIME DEFAULT CURRENT_TIMESTAMP,
    pay_time    DATETIME DEFAULT NULL,
    close_time  DATETIME DEFAULT NULL,
    UNIQUE KEY uk_user_goods (user_id, goods_id),
    UNIQUE KEY uk_order_no (order_no)
);

-- 3. MQ 失败消息（生产者侧兜底，confirm/returns 失败时队列和 DLQ 都没有）
CREATE TABLE mq_fail_log (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    correlation_id VARCHAR(128),
    exchange_name VARCHAR(128),
    routing_key VARCHAR(255),
    message_body TEXT,
    fail_type VARCHAR(32) NOT NULL,
    fail_reason VARCHAR(512),
    retry_count INT NOT NULL DEFAULT 0,
    status TINYINT NOT NULL DEFAULT 0,       -- 0待重投 1重投成功 2放弃
    create_time DATETIME DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_status_retry (status, retry_count),
    KEY idx_create_time (create_time)
);

-- 4. 用户（JWT 鉴权）
CREATE TABLE seckill_user (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    username VARCHAR(20) NOT NULL,
    password VARCHAR(100) NOT NULL,          -- BCrypt
    email VARCHAR(100) DEFAULT NULL,
    phone VARCHAR(11) DEFAULT NULL,
    status TINYINT NOT NULL DEFAULT 0,       -- 0正常 1禁用
    create_time DATETIME DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_username (username),
    UNIQUE KEY uk_email (email),
    UNIQUE KEY uk_phone (phone)
);

-- 5. 库存补偿流水：按 orderNo 判完成，超时取消 / 重复购买两条回补路径共用的幂等锚点
--    为什么单独建表、不在订单表加字段：重复购买撞 uk_user_goods 那单根本没落库，订单表无行可标记
CREATE TABLE seckill_compensation (
    order_no    VARCHAR(32) PRIMARY KEY,     -- 幂等锚点
    goods_id    BIGINT NOT NULL,
    db_done     TINYINT NOT NULL DEFAULT 0,  -- DB 库存是否已回补（条件 UPDATE 抢占）
    create_time DATETIME DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);
```

> ℹ️ `mq_fail_log` 只在 `init.sql` 定义一次（旧的 `create_mq_fail_log.sql` 因带 `DROP TABLE` 且无 `USE seckill` 已删除，避免 initdb 目录下重复建表）。
> 已部署的老库要补新增的 `seckill_compensation` 表，执行 `migration/create_compensation.sql`（`CREATE TABLE IF NOT EXISTS`，可重复跑）。
> 老库还要补订单表的 3 个查询索引，执行 `migration/add_order_indexes.sql`（重复执行会报 duplicate key name，说明已存在、忽略即可）。
> 这两个补丁脚本放在 `migration/` 而不是 `sql/`：后者整个挂到 `docker-entrypoint-initdb.d`，会让补丁脚本在新库建表前就执行而报错。

---

## 📊 技术栈

| 技术 | 版本 | 用途 |
|---|---|---|
| Spring Boot | 3.4.0 | 基础框架 |
| Java | 21 | LTS |
| MyBatis | 纯注解（无 XML） | ORM |
| MySQL | 8.0 | 持久化 |
| Redis | 7.x | 缓存 + Lua 原子操作 |
| RabbitMQ | 3.x | 异步削峰 + 延迟队列 + 死信 |
| JJWT | 0.12.5 | JWT 签发与验签 |
| Spring Security Crypto | — | BCrypt 密码哈希（未引入完整 Security） |
| Vue 3 + Vite + axios | — | 前端（登录 / 商品 / 订单） |
| nginx | alpine | 静态托管 + `/api/` 反代 |
| Docker / Compose | 29.x | 容器化 |
| Lombok | 1.18.46 | 简化代码 |

---

## 📝 并发测试

> ✅ **压测脚本已适配 JWT**：所有请求带 `Authorization: Bearer <token>`，userId 由服务端从 token 解出，不再走请求参数。
> 脚本会先批量注册/登录测试用户（`stress_00001`…）拿 token，按请求轮换以绕过「一人一单」、压到真实库存扣减链路。首次运行注册较慢，之后命中 `.stress_tokens.json` 缓存；token 有效期由后端控制，过期自动重登。

```bash
# 1) Python 脚本：内置 token 池，直接跑即可
python test_concurrent.py [并发数] [库存]
# 例：python test_concurrent.py 100 50   → 100 并发抢 50 件
python stress_test.py          # 四档并发梯度，报 QPS / P95
python quick_stress.py         # 同上，精简输出

# 2) wrk 脚本：Lua 不擅长注册登录，需先导出 token 文件
python stress_token.py 2000    # 生成 stress_tokens.txt（一行一个 token）
wrk -t2 -c100 -d30s -s wrk_seckill.lua http://127.0.0.1/api/seckill/redis
wrk -t2 -c100 -d10s -s wrk_stat.lua  http://127.0.0.1
```

> token 池导出文件 `stress_tokens.txt` 与缓存 `.stress_tokens.json` 都不入库（含凭据，虽是本地测试用户）。

脚本会**自动重置环境 → 压测 → 校验 6 项指标 → 输出 PASS/FAIL**：

| 校验项 | 说明 |
|---|---|
| 无超卖 | DB 库存 >= 0 |
| 订单数 <= 库存 | 卖出量不超库存 |
| Redis 与 DB 库存一致 | 双写一致性 |
| 一人一单 | 无重复用户订单 |
| 成功数 == 售出数 | 返回值与实际一致 |
| 成功数 == 落单数 | MQ 异步落单无丢失 |

### 实测结果（JWT 改造前）

> 早期口径 508 QPS 是 Python 客户端上限，**已作废**。
> 现行口径用 wrk 实测：健康并发 **142 QPS / 平均 210ms / 零超时**（2 核 2G、库存 5000、走完整下单链路）。
> 瓶颈定位为同一行库存 `UPDATE` 的排他锁串行 → 占满 Tomcat 工作线程，**不是**令牌桶限速。

**不限流模式：100 并发抢 50 件库存**

```
返回码分布：
  200 抢购成功        50 条
  400 业务拒绝        50 条   （示例：已售罄）

校验结果：
  ✅ 无超卖（DB 库存 >= 0）         （DB 库存 = 0）
  ✅ 订单数 <= 库存                （订单数 = 50, 库存 = 50）
  ✅ Redis 与 DB 库存一致          （Redis = 0, DB = 0）
  ✅ 一人一单（无重复用户）           （重复用户 = 无）
  ✅ 成功返回数 == 实际售出数        （成功 = 50, 售出 = 50）
  ✅ 成功返回数 == 落单数            （成功 = 50, 订单 = 50）

结论：🎉 PASS
```

**结论**：100 个并发请求打入，**恰好 50 个成功、50 个"已售罄"**，库存精确归零，无超卖、无重复下单、无丢单。

### 压测过程发现的一个坑

脚本**必须等 MQ 消费者落单完成**再校验，否则会读到「成功 50 但订单只有 13」的**假不一致** —— 这是异步落单的固有延迟，不是 bug。脚本里已加轮询等待处理。

---

## 📄 License

MIT
