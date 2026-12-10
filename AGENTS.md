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
| 限流（令牌桶） | 已完成，配置三处不一致待统一 | — |
| README / api.http 校准 | 未开始 | — |

## 环境硬约束（踩过坑，别重蹈）

- **端口不是默认值**：MySQL `3307`、Redis `6380`、RabbitMQ `5672`（管理台 `25672`）、应用 `8081`
- **本地开发只起中间件**：`docker compose up -d mysql redis rabbitmq`，应用在 IDEA 里跑
- **打镜像前必须先打包**：`mvn clean package -DskipTests`。Dockerfile 是 `COPY target/*.jar`，只跑 `docker build` 会把旧 jar 打进镜像
- **IDEA 会跑不过容器**：`docker-compose.prod.yml` 已改为 `restart: unless-stopped`——Docker 重启后容器自动起，但手动 stop 过的不会被拉起。
- **JAVA_HOME**：`C:/Program Files/Java/jdk-21.0.10`
- **Maven 本地仓库**：`D:\develop\maven-repository`（不是默认 `~/.m2`）
- **时区统一东八区**：两份 compose 都设 `TZ=Asia/Shanghai`，前端时间不加 `'Z'`
- **密钥不入库**：`JWT_SECRET`、数据库密码走 `.env`（已 gitignore）。本地与线上各有一份 `.env`；Docker Compose 自动读，Spring Boot 通过 `spring.config.import` 读
- **线上 MySQL 建表脚本不会自动跑**：`docker-entrypoint-initdb.d` 只在**首次建卷**时执行。后来新增的 `sql/*.sql` 必须手动 `docker exec -i ... mysql ... < file.sql`

## 协作约定

- **默认不代写业务代码**：只给方法签名 + TODO 步骤，实现由项目作者本人完成。他明确说"你帮我写"时才动手。
- **卡住时先问"试了什么、报什么错"**，同一处连卡两次以上才给完整实现。
- **部署 / 验收不代跑**：给 checklist，命令本人敲。
- 例外（可直接做）：生成素材图、改文案、写文档、查日志、只读查询、数据库只读与建表。

## 关键设计决策（不要当 bug "修"）

- **取消订单不释放一人一单标记**：防黄牛取消重抢。只有系统失败 `rollbackSeckill` 时才释放。
- `remainSeconds` 由 SQL 用 `NOW()` 与 `create_time` 同源计算，前端只负责每秒递减。
- JWT 而非 Session：多机部署不用共享状态；代价是无法主动踢人，讲稿里主动说明。

## 文档分工

| 位置 | 内容 |
|---|---|
| `后端笔记/01~16-*.md` | 学习笔记：原理、自测题、面试话术 |
| `docs/features/*.md` | 功能进度：做了什么、怎么验、已知限制 |
| `docs/项目全景与代码审查-2026-12-05.md` | 38 条代码审查问题清单 |
