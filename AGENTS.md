# AGENTS.md — 项目状态与协作约定

> 任何 AI 助手进入本仓库，先读这一份。需要某个功能的细节，再点开 `docs/features/` 对应文件；要理解「事情怎么发生的、决策为什么这么定」，读 `docs/项目记忆交接-2026-12-06.md` 和 `.workbuddy/memory/` 逐日日志。

## 项目是什么

秒杀系统练习项目，目标是做到可用于投递 Java 后端实习的程度。

- 技术栈：Spring Boot 3.4 + Redis 7 + RabbitMQ + MySQL 8 + Vue3/Vite
- 服务器：47.112.213.229，项目在 `/opt/seckill`
- 仓库：https://github.com/Yku-oss/seckill-system（Public）

## 功能索引

| 功能 | 状态 | 详情 |
|---|---|---|
| 秒杀主链路（Lua 闸门 + DB 条件扣减 + MQ 落单） | 已完成 | — |
| **Service 层拆分（遗漏4 / 全景审查 I14）** | 已完成，已提交 `9d03721`：`SeckillService` 432→240 行只留交易编排；拆出 `SeckillQueryService`（只读查询：商品列表/详情、单笔订单、我的订单）、`RedisScriptRepository`（令牌桶 / 主闸门 / 撤回 / 回补 / 补偿 5 段 Lua + 语义方法），`rollbackSeckill` / `addStockToRedis` 归入 `StockCompensationService`。先补 10 条主链路行为测试再动手（当时 21 条全绿，现 26 条） | `src/main/java/com/example/seckill/service/` |
| 订单：我的订单 / 支付 / 取消 | 已完成 | — |
| **超时取消（TTL + 死信，12-26 收口）** | 已完成，已提交 `fd97db3`：支付截止时刻统一为 `expire_time`（= 抢购成功时刻 + `seckill.order.timeout-ms`，随 4 段消息体 `userId:goodsId:orderNo:expireAt` 传递）；倒计时改按 `expire_time - NOW()`，老订单 `COALESCE` 回退到 `create_time + timeout`；延迟队列去掉 `x-message-ttl`，改消息级 `expiration = expireAt - now`；`MqFailRetryTask` 重投时按第 4 段重算 TTL（已过期给 1ms）；`OrderConsumer` 兼容 3/4 段，`OrderTimeoutConsumer` 只收 4 段；60 秒实测：库存 100→99→到期 `status=2`→100，补偿 `db_done=1`，`mq_fail_log` 0 | `OrderTimeoutMQConfig` / `OrderConsumer` / `OrderTimeoutConsumer` / `MqFailRetryTask` |
| **I10 重投以 confirm 为准（面单 + 户号）** | 已完成：`SeckillCorrelationData` 加 `failLogId`（首投 null、重投 `item.getId()`）；`MqFailRetryTask` 重投后用 `cd.getFuture().get(3s)` 等 broker 回执，`isAck()` 才 `markSuccess`，nack/超时/同步异常统一走同一个 catch 记一次账；`MqConfirmCallback` 对 `failLogId != null` 的重投消息直接短路，避免重复 insert 导致记录指数增殖。`/mq/test` 与其控制器已删除 | `MqFailRetryTask` / `MqConfirmCallback` / `SeckillCorrelationData` |
| **I3 超时注册不漏（A 消费者发延迟 + B 兜底扫表）** | 已完成：A——主链路只发一条订单消息，`OrderConsumer` 落单成功后自己发延迟消息（先 insert 后发；撞 `uk_order_no` 也继续补发），发失败抛异常走 listener retry→DLQ，靠 ack 保护区兜住「insert 后、发延迟前」的窗口；B——`OrderTimeoutSweepTask` 每 5 分钟扫 `status=0 AND expire_time < NOW()`，取消 + 幂等补偿，单轮 >10 条告警 | `OrderConsumer` / `OrderTimeoutSweepTask` / `migration/add_status_expire_index.sql` |
| **对账降级 + 告警（补 5 分钟窗口盲区）** | 已完成：`reconcile` 60s 一轮 → `checkOne` 先 `ensureWarm` → 读 Redis 库存 → 若 `countRecent > 0` 或 `readBacklog() > 500` 则降级只跑 C + `skipStreak` 计数（连续 3 轮升 ERROR）；否则全量校验 A / B / C / D（A DB平衡 · B Redis平衡 · C 两边一致 · D 标记名单 vs 订单去重人数） | `src/main/java/com/example/seckill/task/StockReconcileTask.java` |
| 库存预减、回补、标记重建、对账任务 | 已完成 | — |
| **库存 key 缺失自愈（预热重构）** | 已完成：`preheatAll` 启动时全量预热（库存 / 标记 / 时间窗 / 标记 TTL）；对账每轮先调 `ensureWarm`，用 `SETNX`/`HSETNX` 只补缺失、不覆盖已有值，标记 Hash 缺失时按订单表（`selectAllOrdersByGoodsId`）重建 | `src/main/java/com/example/seckill/runner/StockPreheatService.java` |
| 商品图与前端页面（列表 / 详情 / 订单页） | 已完成 | — |
| **JWT 鉴权** | **已完成，已部署线上（含密码轮换）** | `docs/features/auth-jwt.md` |
| 限流（令牌桶） | 已完成，口径已统一：本机 application.yml 压测档放宽、线上 cloud profile 100/20、README 以配置为准 | — |
| **MQ 背压（AIMD 闭环降档）** | 已完成：`SeckillRateLimitPolicy` 持运行时档位，`MqBackpressureTask` 每 3 秒读队列深度，按「增长斜率 + 低水位恢复门槛 + 绝对兜底」降档、逐档恢复；Lua 一行未改 | `src/main/java/com/example/seckill/task/MqBackpressureTask.java` |
| **删事务（行锁不再覆盖 MQ 发送）** | 已完成：`doSeckillByRedis` 去掉 `@Transactional`，实测吞吐 181→234、c100 延迟 579→417ms | `SeckillService.java` |
| **可靠性整改：MQ 发送兜底 + 补偿链可重入** | 已完成：发送失败落 `mq_fail_log` 由 `MqFailRetryTask` 重投；超时取消 / 重复购买 / 手动取消共用 `StockCompensationService`（按 `order_no` 幂等） | `审查/今日改动与Git操作清单-2026-12-10.md` |
| **端到端 MQ 故障注入（12-26 实跑）** | 已完成，四条路径全过：① 停 broker → 落 `SEND_EXCEPTION` → 重启后重投落单（首次未确认 retry_count=1，第二轮 ack）；② 队列策略 `max-length=0 + reject-publish` 触发真实 nack → 落 `CONFIRM_NACK` → 清策略后重投落单；③ 删队列触发 `RETURN 312 NO_ROUTE` → 首轮暴露 `correlation_id=NULL` 重投必败（`CorrelationData` 构造断言），修 `MqFailRetryTask` 空值兜底 `failLog-{id}` 后复跑通过；④ 重复购买撞 `uk_user_goods` → DB/Redis 各补一次 → 原样重投幂等（库存不变、`db_done` 仍 1）。注入方式与证据见 `审查/项目增量审查-2026-12-10.md`「12-26 故障注入实录」 | `MqFailRetryTask` |
| 单元测试（37 条纯 Mockito） | 已完成：JWT 4 / 发送兜底 3 / 补偿 4 / 主链路 10 / OrderConsumer 5 / MqFailRetryTask 6 / 超时兜底扫描 5，`mvn test` 自动跑、不连中间件 | `src/test/` |
| 订单分页+状态 / 真实 HTTP 码 / demo 接口隔离 | 已完成：`/orders?status=&page=&pageSize=`（pageSize 1~50）；`ResultStatusAdvice` 按业务码映射 400/404/429/500；demo 控制器 `@Profile("!cloud")` | `审查/今日改动与Git操作清单-2026-12-10.md` |
| README / api.http 校准 | 已完成（鉴权/接口/建表/四等式已对齐代码） | `审查/项目增量审查-2026-12-10.md` |
| 压测脚本 JWT 适配 | 代码已完成、**未实跑**：`stress_token.py` 注册登录拿 token，5 个脚本改 Bearer；142 QPS 仍待复现 | `审查/项目增量审查-2026-12-10.md` 4c |
| Tomcat 学习与线程模型实测（jcmd 抓栈） | 已完成，无代码/配置改动 | `后端笔记/17-Tomcat.md` |

## 环境硬约束（踩过坑，别重蹈）

- **端口不是默认值**：MySQL `3307`、Redis `6380`、RabbitMQ `5672`（管理台 `25672`）、应用 `8081`
- **本地开发只起中间件**：`docker compose up -d mysql redis rabbitmq`，应用在 IDEA 里跑
- **打镜像前必须先打包**：`mvn clean package`（26 条单测会自动跑，都是纯 Mockito、不连中间件；只有真连不上的极端情况才临时加 `-DskipTests`）。Dockerfile 是 `COPY target/*.jar`，只跑 `docker build` 会把旧 jar 打进镜像
- **IDEA 会跑不过容器**：`docker-compose.prod.yml` 已改为 `restart: unless-stopped`——Docker 重启后容器自动起，但手动 stop 过的不会被拉起。
- **JAVA_HOME 必须显式指定 JDK21**：`C:/Program Files/Java/jdk-21.0.10`。本机默认是 JDK11，Git Bash 里直接 `mvn` 会报「不支持发行版本 21」，先 `export JAVA_HOME="/c/Program Files/Java/jdk-21.0.10"`
- **Maven 本地仓库**：`D:\develop\maven-repository`（不是默认 `~/.m2`）
- **时区统一东八区**：两份 compose 都设 `TZ=Asia/Shanghai`，前端时间不加 `'Z'`
- **密钥不入库**：`JWT_SECRET`、数据库密码走 `.env`（已 gitignore）。本地与线上各有一份 `.env`；Docker Compose 自动读，Spring Boot 通过 `spring.config.import` 读
- **线上 MySQL 建表脚本不会自动跑**：`docker-entrypoint-initdb.d` 只在**首次建卷**时执行（且挂载的是 `sql/`，里面只放会被自动执行的新库建表脚本，必须带 `USE seckill`）。老库补丁另放 `migration/`，不进 initdb 目录。PowerShell 不支持 `<` 重定向，带中文注释的 SQL 要按字节送进去：先 `docker cp migration/xxx.sql seckill-mysql:/tmp/xxx.sql`，再 `docker exec -i seckill-mysql mysql -uroot -p"$dbPass" --default-character-set=utf8mb4 seckill -e "source /tmp/xxx.sql"`；用 `Get-Content | docker exec` 会因编码问题报 `1064`。
- **压测前先备 token**：JWT 之后脚本不能再传 userId（服务端只从 token 取）。`python stress_token.py 200` 会并发注册/登录一批 `stress_*` 用户并缓存到 `.stress_tokens.json`（已 gitignore，100 分钟有效）；Python 脚本自动调 `get_tokens()`，wrk 用导出的 `stress_tokens.txt`。重置环境时**必须清 `seckill:user:{goodsId}` 这个一人一单 Hash**（key 是商品 ID、field 是 userId），否则固定 token 池第二轮起全被「已抢过」拦下，测不到库存链路。
- **本地库必须跑过 `migration/` 才完整**：`seckill_compensation` 表就漏建过，后果是任何一次重复购买都让消费者抛 `Table doesn't exist`、重试 3 次后进死信。`sql/` 只在首次建卷时自动执行，老库补丁得手动执行 `migration/` 下的脚本。12-26 新增 `add_order_expire_time.sql`（`expire_time` 列 + 老订单回填）、`widen_order_no.sql`（`order_no` 32→40，yku 前缀后 35 位）和 `add_status_expire_index.sql`（`idx_status_expire`，给超时兜底扫描用）。
- **延迟队列参数变更必须先删旧队列**：12-26 把 `seckill.order.delay.queue` 的 `x-message-ttl` 去掉后，旧队列参数对不上，应用启动会 `PRECONDITION_FAILED`。本地确认队列为空后 `docker exec seckill-rabbitmq rabbitmqctl delete_queue seckill.order.delay.queue`，启动时自动按新参数重建；线上不要直接删，建 v2 队列/交换机/routingKey 迁移，旧队列排空后再删。
- **故障注入测 `return` 要先关自动声明**：Spring AMQP 在发布方新建连接时由 `RabbitAdmin` 把 `Queue` Bean 重新声明，单删队列后消息照样入队。必须带 `--spring.rabbitmq.listener.simple.auto-startup=false --spring.rabbitmq.dynamic=false` 起应用再删 `seckill.order.queue`，才能稳定抓到 `NO_ROUTE`；测完正常重启应用即可按 Bean 重建队列。
- **压测必须 `-t1`**：wrk 每个线程有独立 Lua 状态，`-t2` 会让两个线程都从 `tokens[1]` 开始轮换，同一个 token 被同时用两次、后到的那次被判「每人限购一件」。实测 `-t2` 会凭空产生约 50% 的假失败、并把 QPS 抬高（廉价短路请求占比变高）。
- **每轮压测之间必须等 MQ 排空再重置**：只清 DB + Redis 不够，上一轮的订单消息会在新一轮开始后才落库，占掉那批用户的「一人一单」，让下一轮凭空出现一批 400。
- **QPS 必须附成功率和失败类型**：库存或 token 少于总请求数时，测到的是「已售罄/限购短路速度」而不是扣减链路；c100 那次 239 QPS 里 95% 是 429。

## 协作约定

- **默认不代写业务代码**：只给方法签名 + TODO 步骤，实现由项目作者本人完成。他明确说"你帮我写"时才动手。
- **卡住时先问"试了什么、报什么错"**，同一处连卡两次以上才给完整实现。
- **部署 / 验收不代跑**：给 checklist，命令本人敲。
- 例外（可直接做）：生成素材图、改文案、写文档、查日志、只读查询、数据库只读与建表。

## 当前主线：面试补答（2026-12-26 更新）

代码侧本轮已收官：待办 42 条里审查 1–11 全部 done。最新提交 `fd97db3`（12-26，已推送 `origin/main`）；之前记的未提交改动（`StockPreheatService` + `ensureWarm`、删事务、MQ 背压）都已提交。12-26 又收口了超时口径（`expire_time` + 消息级 TTL），见功能索引。12-23 完成了一轮完整压测，口径与结论见下。[面试3]–[面试11] 共 9 条补答待办来自 12-06 一次面试复盘的「待答 / 复盘第 N 节」，**待办系统 12-17 前已由本人全部标 `done`**。逐题追问过程与纠正点已移到记忆文件（见下），这里只留状态，别照着重新派一遍工。12-24 又补做了遗漏4：Service 层拆分（见功能索引）。

**12-26 补完全景审查的 I10 + I3（B1 边界外遗留的三条里的两条，I2 已由删事务解决）**：I10 让重投以 publisher confirm 为准（`SeckillCorrelationData.failLogId` + `getFuture().get(3s)` + `MqConfirmCallback` 短路），`/mq/test` 及其控制器已删除；I3 用 A（`OrderConsumer` 落单后自己发延迟消息，撞 `uk_order_no` 也继续补发）+ B（`OrderTimeoutSweepTask` 每 5 分钟扫过期未支付订单）兜住「订单在、超时没注册」的静默缺口。单测 26 → 37 条全绿。**这批改动尚未提交**，主要涉及 `MqFailRetryTask` / `MqConfirmCallback` / `SeckillCorrelationData` / `OrderConsumer` / `SeckillService` / 新增 `OrderTimeoutSweepTask` + `migration/add_status_expire_index.sql`（本地库已执行，索引已验证）。

同日又做了两处结构整理：`config/` 按领域拆成 `config/mq/`（`RabbitMQConfig`、`OrderTimeoutMQConfig`、`MqConfirmCallback`、`MqReturnsCallback`、`SeckillCorrelationData` 五个）与根目录（`TimeConfig` + `WebConfig`），`WebCorsConfig` 并进 `WebConfig`（都是 `WebMvcConfigurer`，原来拆两个没必要）；`SeckillOrderMapper` 的 SQL 全部从 `+` 拼接改成 Java 21 文本块，消掉 IDEA 对注入 SQL 的告警。

同日还实跑了四条端到端 MQ 故障注入（①建连失败 ②confirm nack ③return ④补偿重投），全部通过；③ 首轮暴露 `RETURN` 记录 `correlation_id` 为 NULL 导致重投构造 `CorrelationData` 抛 `IllegalArgumentException` 的缺陷，已在 `MqFailRetryTask.doRetry` 用 `failLog-{id}` 兜底并复跑通过。这批改动（含该修复）同样**尚未提交**。

- 优先级：**面试3 urgent**（简历「MySQL 条件更新兜底」与代码对齐——同步扣减、异步落单别混）；面试4/5/6/7 high（2000 并发与压测自洽、两个唯一键分支与幂等、对账 5 分钟跳过窗口盲区、P95 与平均值陷阱）；面试8/9/10/11 medium（自我介绍、只留 Redis 一层的三条后果、1 分钟项目介绍、对账+回补 2 分钟版）。
- **面试复盘原文档在仓库和桌面都找不到**，待办描述是唯一的题目与要点来源；别假装读过全文。
- 这 9 条是「练讲」不是「写代码」：标准是脱稿讲出来、能接追问，把答案整理成文档不算过。按追问式推进，一次只问一题、先不给答案；讲稿与笔记由本人自己写。
- **状态（12-17）**：面试3/5/6/7/9/10/11 已过；面试4 半过（剩「2000 口径」「142 QPS × 限流」两块）；面试8 本人决定不练。
- **逐题能讲到什么程度、被纠正过哪些说法** → `.workbuddy/memory/2026-12-17.md`「面试3–11 追问记录」。
- **还差什么（6 项未闭环口径）、待修缺口（12-26 更新）** → 同文件「收尾计划」「待修缺口」。

### 收尾计划（12-17 起：只收口，不开新战线）

6 项未闭环口径，按「先口径 → 再压测证据 → 最后讲稿」推进，不排日期：

1. 简历「2000 并发」口径（改简历 or 补数据来源，本人说"后面再说"）
2. 142 QPS 与限流自洽（先分清本机 `rate: 100` 压测档 vs 线上 cloud `100/20`，别混着说）
3. c50 < c30 的原因（已定顺序：先失败率区分 429/500，再看 GC；没证据就说是候选原因）
4. [面试5] 字符串匹配三个脆弱点复述（索引改名 / 换驱动文案变 / 异常消息截断）
5. 142 QPS 复现实跑（JWT 适配后未跑过，命令本人敲）
6. 三处讲稿：1 分钟项目介绍、对账+回补 2 分钟版、[记录7] 第 2 段

验收标准、推进顺序与勾选项 → `.workbuddy/memory/2026-12-17.md`「收尾计划」。

## 待修缺口（12-26 更新）

**原有缺口已清零。** 12-22 记的那条「对账 5 分钟窗口在 MQ 积压时恒跳过 → 永不校验、无告警」已由 `StockReconcileTask` 的降级改造关掉：

- 积压/在途时不再静默 `return`，改为**降级只跑 C**（`redisStock == stock`，同步扣减，不受 MQ 影响）
- `skipStreak` 按商品记连续降级轮数，连续 3 轮升 `log.error`，把「静默跳过」变成「有告警的降级」
- 原来缺的 `ensureWarm` 仍在 `checkOne` 第一行，积压期间缺失的 key / 标记照样能补回

（更早的「Redis 单独宕机后库存 key 无人重建」已由 `StockPreheatService.ensureWarm` 补齐，见功能索引。）

**12-26 超时链路留下的已知缺口（按本人决定暂不修）：**

- `payOrder` / `makePaid` 只校验 `status=0`，没有校验 `expire_time > NOW()`：TTL 晚到时，截止后仍可支付。
- `OrderTimeoutConsumer` 没有「早到不取消」保护：生产端与 broker 时钟偏差时可能提前取消。

（原第 3 条「没有兜底扫表」已由 `OrderTimeoutSweepTask` 补上，见功能索引 I3-B。）

（延迟消息重投丢 TTL 的根因已在 `MqFailRetryTask` 修掉。）

## 压测口径（12-23 本机实测，`-t1` / token 与库存均大于总请求数 / 每轮前等队列排空）

| 并发 | 删事务前 QPS | 删事务后 QPS | 前延迟 | 后延迟 |
|---|---|---|---|---|
| c10 | 157.0 | 188.2 | 63 ms | 57 ms |
| c30 | 181.8 | 222.3 | 163 ms | 134 ms |
| c50 | 180.1 | 225.9 | 272 ms | 205 ms |
| c100 | 167.1 | 233.9 | 579 ms | 417 ms |

- **吞吐封顶 ~234/s**，`1/234 ≈ 4.3ms` 就是单次扣减被行锁串行化后的服务时间。延迟随并发线性增长、吞吐不动 = 纯排队，**2000 并发 ≠ 2000 QPS**。
- **「c50 < c30」有答案了**：改前 c30 181.8 → c100 167.1（并发越高吞吐越低），改后 222 → 234（单调上升）。异常来自事务把行锁持有时间拖长，并发一高排队代价被放大；删事务后消失。
- **142 QPS 是 2 核 2G 服务器上测的**，本机 234，两者不可直接对比。
- **μ 实测**：空闲 110/s；被 100 并发压着时约 4/s。消费者与请求线程争抢 Hikari 的 20 个连接。

## 关键设计决策（不要当 bug "修"）

- **取消订单不释放一人一单标记**：防黄牛取消重抢。只有系统失败 `rollbackSeckill` 时才释放。
- `remainSeconds` 由 SQL 用 `NOW()` 与 `expire_time` 计算（老订单 `COALESCE(expire_time, create_time + timeout)`），前端只负责每秒递减；`create_time` 保持「落库时刻」语义，不要改成发送时刻，否则对账 5 分钟窗口会误判。
- JWT 而非 Session：多机部署不用共享状态；代价是无法主动踢人。**现状**：只有 `exp` 2 小时兜底（`application.yml`），没有黑名单。**讲法**：「纯 JWT 无法主动失效，这是拿无状态换来的代价；要踢人有三种补法——缩短有效期 + refresh token、Redis 存 `jti` 黑名单（等于回到有状态）、用户表存 `tokenVersion` 版本号（推荐，只多一次主键查缓存）」。另：JWT 是「带签名」不是「加密」，payload 可被 base64 解开看，防篡改靠 HS256 + `JWT_SECRET`（≥32 字节，走 `.env`）；验签是重算签名比对，不是「检查 userId 字段是否正确」。
- **MQ 同步发送失败不回滚**：`sendWithFallback` 捕获异常后只落 `mq_fail_log`，不抛异常、也不撤回 Redis。撤回会删标记 + 库存 +1，而重投的订单照样落库 → 反而超卖。正确状态是 DB 库存正常提交、Redis 保持预减，靠 `MqFailRetryTask` 重投 + 对账收敛。
- **补偿流水按 `order_no` 幂等、不写在订单表上**：重复购买撞 `uk_user_goods` 那一单根本没落库，订单表无行可标记，所以单独建 `seckill_compensation` 表。DB 侧 `UPDATE ... WHERE db_done=0` 条件抢占、Redis 侧用 Lua 把「INCR + 完成标记」做成原子，两边各自幂等，重投只补未完成的那边。
- **Tomcat 线程参数保持默认（max-threads 200 / accept-count 100）**：瓶颈是同一行库存 `UPDATE` 的行锁串行，调大线程只会让更多请求一起等锁，不提高吞吐；线上 2 核 2G 也没必要调。
- **背压不要用「μ × 可容忍延迟」算阈值，μ 不是常数**：实测同一台机器，空闲时 μ≈110 条/秒，被 100 并发压着时 μ≈**4 条/秒**（请求线程占满 Hikari 的 20 个连接，消费者排队拿不到连接）。用 μ 算阈值等于拿「取决于负载的量」去控制负载，是循环依赖。改用 AIMD 闭环：只看队列涨不涨。五个边界不能省——① 采样周期 3 秒（实测积压 3.7 秒就能从 0 涨到 700，采样慢了每轮都在追尾）；② 必须有绝对水位兜底（撞 `x-max-length` 后深度不再涨，AIMD 会误判为「稳住了」）；③ `rate` 最小取 1 不能取 0（Lua 只在放行时更新 `last_refill`，rate=0 会让恢复瞬间补满整桶）；④ 恢复要逐档（1→5→20→50→正常），直接跳回正常档会立刻再打爆；⑤ **深度高只能「阻止恢复」，不能「触发降档」——降档只看增长斜率**。第 ⑤ 条是实测打出来的：曾出现「队列 919 条、正以 101 条/秒排空，却因 919 ≥ 高水位又减半」的过冲，白白多限流十几秒。看代码会觉得「超水位就降档」很合理，只有真跑才会暴露。
- **背压的上限就是 μ，不是万能药**：它只能把入口压到消费者跟得上的水平，压不出更高吞吐。想提上限得**隔离**——给消费者单独的数据源/连接池（调大共享池没用，只会让两边抢得更凶），其次是扩 `concurrency`/`prefetch`。顺序：隔离 > 背压 > 扩消费者。
- **对账和背压都读同一个队列深度，但职责不能混**：`MqBackpressureTask`（3 秒一轮，AIMD 状态机）拿深度去**调入口**（改 `SeckillRateLimitPolicy` 令牌桶，有写副作用）；`StockReconcileTask`（60 秒一轮）拿深度只判断**这轮能不能信订单表**（积压 → 订单未落库、`occupied` 偏小 → 只跑 C），纯只读、不修数据不限流。不要在审计任务里顺手改限流：时间尺度（3.7 秒就能从 0 堆到 700）和控制策略（斜率 + 双水位 + 兜底 + 逐档恢复）都对不上，还会把「只发现不修复」的职责绑死。两边的 500 阈值是对齐的巧合（都取高水位直觉），不是同一套东西。`readBacklog()` 返回 `-1` 表示「未知」，`-1 > 500` 为 false 不会误触发降级，但仍靠 `recentCount` 兜底。
- **Service 分层按「变化原因」切，不按技术层切**（遗漏4 拆分后）：`SeckillService` 只留交易编排（主链路顺序 + 业务码翻译 + MQ 发送兜底）；Lua 是「被 Redis 原子执行的程序」，改脚本和改 Java 的理由不同，集中到 `RedisScriptRepository`；只读查询无副作用，放 `SeckillQueryService`；撤回（未成交）与回补（成交后退单）方向相反但同属库存补偿，都放 `StockCompensationService`。拆之前先用 10 条纯 Mockito 主链路测试锁住行为（返回码 / 只发一条订单消息 / DB 失败撤回），每拆一块跑一次 `mvn test`。被问「怎么分层」直接按这四个变化原因答，不要再说「都在 Service 里」。
- **超时口径只认 `expire_time`，TTL 只是触发器**（12-26）：`expireAt = 抢购成功时刻 + timeout` 只算一次，随 4 段消息体传给订单消费者落库；延迟消息的 TTL = `expireAt - 发送时刻`，写在消息属性 `expiration` 上，不再用队列级 `x-message-ttl`。这样 MQ 积压时倒计时仍从抢购成功起算，改超时配置也不用删队列。重投必须按 body 第 4 段重算 TTL（已过期给 1ms），否则会重新计时或永久滞留。`create_time` 仍是落库时刻，别动；`OrderConsumer` 兼容 3 段老消息，`OrderTimeoutConsumer` 只收 4 段。
- **超时注册不能挂在生产者手上：靠「同一个 ack 保护区」+ 兜底扫表**（I3，12-26）：主链路发完订单消息就返回，延迟消息改由 `OrderConsumer` 落单成功后自己发——消费者方法返回前不 ack，所以「insert 成功、还没发延迟消息就死掉」的消息会被 broker 重投；重投时 insert 撞 `uk_order_no` **必须继续补发延迟消息**（不能直接 return），这是整个方案的关键。A 收窄窗口但没归零（DLQ 无人处理、消费者没启动、binding 被人改），所以配 B：`OrderTimeoutSweepTask` 每 5 分钟只查订单表 `status=0 AND expire_time < NOW()`，不看消息、不看 `mq_fail_log`；取消走条件更新、补偿按 `order_no` 幂等，和 `OrderTimeoutConsumer` 撞上也不会重复取消。这个缺口对账**看不见**：A/B 用 `countOccupied(status IN (0,1))`，永远待支付的订单算「占用中」，四项全平——所以必须独立兜底，不能指望对账告警。
- **returns 消息的 `correlation_id` 为 NULL 是协议限制，不是 bug**：`returnedMessage(ReturnedMessage)` 回调签名不带 `CorrelationData`（`basic.return` 帧本来就没有），落库为 NULL 是正确的；不要改回调签名或塞假 id。兜底放在重投侧：`MqFailRetryTask.doRetry` 在 `correlationId` 为空时用 `failLog-{id}` 构造 `CorrelationData`（其构造函数断言 id 非空，否则直接抛 `IllegalArgumentException`，这类消息将永远无法重投）。

## 文档分工

| 位置 | 内容 |
|---|---|
| `后端笔记/00~17-*.md` | 学习笔记：原理、自测题、面试话术（另有 `storybank/`；`讲稿.md`、`实操升级计划.md` 是个人材料，只在本地、不入库） |
| `docs/features/*.md` | 功能进度：做了什么、怎么验、已知限制 |
| `docs/代码索引速查.md` | **先查这里再读代码**：关键逻辑的文件:行号索引，避免整读大文件烧 token |
| `审查/项目全景与代码审查-2026-12-05.md` | 38 条代码审查问题清单（原始基线） |
| `审查/项目增量审查-2026-12-10.md` | 12-05→12-10 增量复核 + 审查任务进度 |
| `审查/今日改动与Git操作清单-2026-12-10.md` | 12-10 全部改动清单（文件级说明）+ 提交 checklist |
| `docs/项目记忆交接-2026-12-06.md` | 过程记忆交接（12-08 更新）：时间线、五个代码任务、决策理由、踩坑史、压测 508→142、用户怎么学会的、简历演进、计划版块 |
| `.workbuddy/memory/YYYY-MM-DD.md` | 逐日会话日志；最新 `2026-12-17.md` 记面试3–11 追问记录、收尾计划、待修缺口 |
