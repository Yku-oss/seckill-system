# AGENTS.md — 项目状态与协作约定

> 任何 AI 助手进入本仓库，先读这一份。需要某个功能的细节，再点开 `docs/features/` 对应文件。

## 项目是什么

秒杀系统练习项目，目标是做到可用于投递 Java 后端实习的程度。

- 技术栈：Spring Boot 3.4 + Redis 7 + RabbitMQ + MySQL 8 + Vue3/Vite
- 服务器：47.112.213.229，项目在 `/opt/seckill`
- 仓库：https://github.com/Yku-oss/seckill-system（Public）

## 功能索引

| 功能 | 状态 | 详情 |
|---|---|---|
| 秒杀主链路（Lua 闸门 + DB 条件扣减 + MQ 落单） | 已完成 | — |
| 订单：我的订单 / 支付 / 取消 | 已完成 | — |
| 超时取消（TTL + 死信） | 已完成 | — |
| 库存预减、回补、标记重建、对账任务 | 已完成 | — |
| 商品图与前端页面（列表 / 详情 / 订单页） | 已完成 | — |
| **JWT 鉴权** | **已完成，已部署线上（含密码轮换）** | `docs/features/auth-jwt.md` |
| 限流（令牌桶） | 已完成，口径已统一：本机 application.yml 压测档放宽、线上 cloud profile 100/20、README 以配置为准 | — |
| **可靠性整改：MQ 发送兜底 + 补偿链可重入** | 已完成：发送失败落 `mq_fail_log` 由 `MqFailRetryTask` 重投；超时取消 / 重复购买 / 手动取消共用 `StockCompensationService`（按 `order_no` 幂等） | `审查/今日改动与Git操作清单-2026-12-10.md` |
| 单元测试（9 条纯 Mockito） | 已完成：JWT 4 / 发送兜底 3 / 补偿 2，`mvn test` 自动跑、不连中间件 | `src/test/` |
| 订单分页+状态 / 真实 HTTP 码 / demo 接口隔离 | 已完成：`/orders?status=&page=&pageSize=`（pageSize 1~50）；`ResultStatusAdvice` 按业务码映射 400/404/429/500；demo 控制器 `@Profile("!cloud")` | `审查/今日改动与Git操作清单-2026-12-10.md` |
| README / api.http 校准 | 已完成（鉴权/接口/建表/四等式已对齐代码） | `审查/项目增量审查-2026-12-10.md` |
| 压测脚本 JWT 适配 | 代码已完成、**未实跑**：`stress_token.py` 注册登录拿 token，5 个脚本改 Bearer；142 QPS 仍待复现 | `审查/项目增量审查-2026-12-10.md` 4c |
| Tomcat 学习与线程模型实测（jcmd 抓栈） | 已完成，无代码/配置改动 | `后端笔记/17-Tomcat.md` |

## 环境硬约束（踩过坑，别重蹈）

- **端口不是默认值**：MySQL `3307`、Redis `6380`、RabbitMQ `5672`（管理台 `25672`）、应用 `8081`
- **本地开发只起中间件**：`docker compose up -d mysql redis rabbitmq`，应用在 IDEA 里跑
- **打镜像前必须先打包**：`mvn clean package`（9 条单测会自动跑，都是纯 Mockito、不连中间件；只有真连不上的极端情况才临时加 `-DskipTests`）。Dockerfile 是 `COPY target/*.jar`，只跑 `docker build` 会把旧 jar 打进镜像
- **IDEA 会跑不过容器**：`docker-compose.prod.yml` 已改为 `restart: unless-stopped`——Docker 重启后容器自动起，但手动 stop 过的不会被拉起。
- **JAVA_HOME 必须显式指定 JDK21**：`C:/Program Files/Java/jdk-21.0.10`。本机默认是 JDK11，Git Bash 里直接 `mvn` 会报「不支持发行版本 21」，先 `export JAVA_HOME="/c/Program Files/Java/jdk-21.0.10"`
- **Maven 本地仓库**：`D:\develop\maven-repository`（不是默认 `~/.m2`）
- **时区统一东八区**：两份 compose 都设 `TZ=Asia/Shanghai`，前端时间不加 `'Z'`
- **密钥不入库**：`JWT_SECRET`、数据库密码走 `.env`（已 gitignore）。本地与线上各有一份 `.env`；Docker Compose 自动读，Spring Boot 通过 `spring.config.import` 读
- **线上 MySQL 建表脚本不会自动跑**：`docker-entrypoint-initdb.d` 只在**首次建卷**时执行（且挂载的是 `sql/`，里面只放会被自动执行的新库建表脚本，必须带 `USE seckill`）。老库补丁另放 `migration/`，不进 initdb 目录；手动执行 `docker exec -i ... mysql ... < migration/xxx.sql`
- **压测前先备 token**：JWT 之后脚本不能再传 userId（服务端只从 token 取）。`python stress_token.py 200` 会并发注册/登录一批 `stress_*` 用户并缓存到 `.stress_tokens.json`（已 gitignore，100 分钟有效）；Python 脚本自动调 `get_tokens()`，wrk 用导出的 `stress_tokens.txt`。重置环境时**必须清 `seckill:user:{goodsId}` 这个一人一单 Hash**（key 是商品 ID、field 是 userId），否则固定 token 池第二轮起全被「已抢过」拦下，测不到库存链路。

## 协作约定

- **默认不代写业务代码**：只给方法签名 + TODO 步骤，实现由项目作者本人完成。他明确说"你帮我写"时才动手。
- **卡住时先问"试了什么、报什么错"**，同一处连卡两次以上才给完整实现。
- **部署 / 验收不代跑**：给 checklist，命令本人敲。
- 例外（可直接做）：生成素材图、改文案、写文档、查日志、只读查询、数据库只读与建表。

## 关键设计决策（不要当 bug "修"）

- **取消订单不释放一人一单标记**：防黄牛取消重抢。只有系统失败 `rollbackSeckill` 时才释放。
- `remainSeconds` 由 SQL 用 `NOW()` 与 `create_time` 同源计算，前端只负责每秒递减。
- JWT 而非 Session：多机部署不用共享状态；代价是无法主动踢人，讲稿里主动说明。
- **MQ 同步发送失败不回滚**：`sendWithFallback` 捕获异常后只落 `mq_fail_log`，不抛异常、也不撤回 Redis。撤回会删标记 + 库存 +1，而重投的订单照样落库 → 反而超卖。正确状态是 DB 库存正常提交、Redis 保持预减，靠 `MqFailRetryTask` 重投 + 对账收敛。
- **补偿流水按 `order_no` 幂等、不写在订单表上**：重复购买撞 `uk_user_goods` 那一单根本没落库，订单表无行可标记，所以单独建 `seckill_compensation` 表。DB 侧 `UPDATE ... WHERE db_done=0` 条件抢占、Redis 侧用 Lua 把「INCR + 完成标记」做成原子，两边各自幂等，重投只补未完成的那边。
- **Tomcat 线程参数保持默认（max-threads 200 / accept-count 100）**：瓶颈是同一行库存 `UPDATE` 的行锁串行，调大线程只会让更多请求一起等锁，不提高吞吐；线上 2 核 2G 也没必要调。

## 文档分工

| 位置 | 内容 |
|---|---|
| `后端笔记/01~17-*.md` | 学习笔记：原理、自测题、面试话术 |
| `docs/features/*.md` | 功能进度：做了什么、怎么验、已知限制 |
| `审查/项目全景与代码审查-2026-12-05.md` | 38 条代码审查问题清单（原始基线） |
| `审查/项目增量审查-2026-12-10.md` | 12-05→12-10 增量复核 + 审查任务进度 |
| `审查/今日改动与Git操作清单-2026-12-10.md` | 12-10 全部改动清单（文件级说明）+ 提交 checklist |
