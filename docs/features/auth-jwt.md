# JWT 鉴权

## 状态

- **后端：完成**，2026-12-10 验收 14 项全过
- **前端：完成**，`npm run build` 通过（`✓ built in 1.08s`）

## 怎么做的

1. **用户表** `seckill_user`：username / password(BCrypt 哈希) / email / phone / status / 时间戳，三个唯一键。
2. **`JwtUtil`**：`generateToken(Long userId)` 签发，`parseUserId(String token)` 验签取 userId。算法不写死——`signWith(getKey())` 按密钥字节数自动选 HS256 / HS384 / HS512（≥32 / ≥48 / ≥64 字节），当前 `.env` 的 `JWT_SECRET` 是 64 字节，所以实际签发 HS512。`@PostConstruct` 只校验密钥 ≥32 字节，配错直接启动失败。
3. **`UserService`**：`register` 查重 + BCrypt encode + 兜 `DuplicateKeyException`；`login` 查库 + `matches` + 签发 token。两种登录失败返回同一文案，防用户名枚举。
4. **`LoginInterceptor`**：`preHandle` 里 OPTIONS 直接放行 → 取 `Authorization: Bearer xxx` → 切前缀 → `parseUserId` → 塞 `request.setAttribute("userId", ...)` → 失败走 `reject()` 返回 401。
5. **`WebConfig`**：拦 `/api/**`，放行 `/api/user/login`、`/api/user/register`、`/api/seckill/goods`、`/api/seckill/goods/**`。
6. **Controller 改造**：`/redis`、`/orders`、`/pay`、`/cancel`、`/order` 的 userId 全部改为从 request attribute 取，不再接受前端传参。
7. **归属校验**：`payOrder` 把 `user_id` 下沉到 SQL 的 WHERE（按影响行数判断）；`cancelOrder` / `queryOrderByNo` 用 `order == null || !userId.equals(order.getUserId())` 合并判断。

8. **前端**：
   - `user.js`：`getToken` / `setToken` / `clearToken` / `getUserId`（从 JWT 载荷 Base64 解出，**仅用于展示**）
   - `api.js`：请求拦截器自动加 `Authorization: Bearer`；响应拦截器 401 → 清 token + 跳登录；`doSeckill(goodsId)` / `getMyOrders()` 去掉 userId 参数
   - `router/index.js`：加 `/login` 与 `meta.requiresAuth` 守卫（只拦 `/orders`，商品页游客可看）
   - `App.vue`：顶部登录 / 退出入口
   - `Login.vue`：登录 / 注册双 tab
   - `GoodsDetail.vue` / `OrderList.vue`：去掉 userId 传参

## 验收记录（2026-12-10，可复现）

| # | 场景 | 预期 | 实测 |
|---|---|---|---|
| 1 | 无 token `GET /api/seckill/orders` | 401 | 401 ✓ |
| 2 | 无 token `GET /api/seckill/goods` | 200（游客可看） | 200 ✓ |
| 3 | 无 token `POST /api/seckill/cancel` | 401 | 401 ✓ |
| 4 | alice 登录 | 200 + 三段 JWT | 200，168 字符 ✓ |
| 5 | alice 查自己的订单 | 200 | 200，空数组 ✓ |
| 6 | alice 取消**别人的**单 | 404「订单不存在或无权操作」 | 一致 ✓ |
| 7 | alice 取消**伪造**单号 | 与 #6 **完全相同的响应** | 一致 ✓ |
| 8 | alice 查**别人的**订单详情 | 404 同上 | 一致 ✓ |
| 9 | alice 查**伪造**单号 | 与 #8 完全相同 | 一致 ✓ |
| 10 | 篡改签名后请求 | 401（验签生效） | 401 ✓ |
| 11 | alice 抢购商品 5 | 成功，订单 `userId` 来自 token | 200，userId=3 ✓ |
| 12 | alice 取消自己的单 | 成功 + 库存回补 | DB/Redis 99→100 ✓ |
| 13 | alice 重复抢商品 5 | 400「每人限购一件」 | 400 ✓ |
| 14 | Redis 一人一单标记 | field = token 里的 userId | `seckill:user:5` → field `3` ✓ |

**#6 与 #7、#8 与 #9 必须响应完全一致**——这是防"订单号探测器"的核心，改动时别拆回两个 `if`。

### 前端验证

`npm run build` 通过。浏览器实测待补：登录 → 进订单页显示 `#3` → Network 里有 `Authorization` 头 → 删 `fs_token` 后跳登录页。

## 已知限制

- **JWT 无法主动失效**：签出去在过期前一直有效。要踢人只能换 `JWT_SECRET`（全员失效）或加 Redis 黑名单（验签后再查一次，退回有状态）。
- **token 存 localStorage**：简单但受 XSS 影响，属于简化选择，讲稿里要说明。
- **CORS 白名单写死在 `WebConfig.addCorsMappings`**：只放行本地开发的 5173 / 5500 四个源（原 `WebCorsConfig` 已并入 `WebConfig`）。线上前后端同源、不触发跨域，但换端口或另加域名要改代码。
- **前端守卫不是安全边界**：改 localStorage 或用 curl 都能绕过，真正的门是后端 `LoginInterceptor`。

## 待办

- [x] CORS 收紧（`WebConfig` 只允许本地开发地址，线上同源不需要 CORS）
- [x] `docker-compose.prod.yml` 的 restart 改为 `unless-stopped`
- [x] 浏览器实测（2026-12-10 本地 5500 通过：登录 → 守卫跳转 → 订单页显示 #3 → Network 带 Authorization → 清 token 后跳登录）
- [x] 压测脚本适配 token（2026-12-10 完成：`stress_token.py` 注册/登录拿 token，5 个脚本改带 Bearer；2026-12-23 压测实跑通过）
- [ ] 线上浏览器实测（接口层已验证，页面未点过）

## 部署记录（2026-12-10）

线上 47.112.213.229 已更新为带鉴权的版本，同时完成密码轮换。

执行内容：

1. 上传 `mvn clean package` 产出 + `npm run build` 的 dist + 新版 `docker-compose.prod.yml`
2. 服务器 `/opt/seckill/.env` 补齐 `MYSQL_ROOT_PASSWORD` / `RABBITMQ_DEFAULT_USER` / `RABBITMQ_DEFAULT_PASS` / `JWT_SECRET`（密钥在服务器上现场生成，不经本地传输；文件权限 600）
3. `ALTER USER 'root'@'%'` 与 `'root'@'localhost'` 改为新随机密码，旧密码已失效
4. `docker compose -f docker-compose.prod.yml build app`（不影响运行）→ `up -d app`（秒级切换）
5. 手动执行 `sql/seckilluser.sql` 建 `seckill_user` 表

线上验收：

| 场景 | 结果 |
|---|---|
| 游客看商品 | 200 |
| 无 token 查订单 | 401 |
| 注册 / 登录 | 200，返回三段 HS512 JWT |
| 带 token 查订单 | 200 |
| 篡改签名 | 401 |

**踩到的坑**：线上 MySQL 数据卷是早期初始化的，`sql/` 里的建表脚本只在**首次建卷**时由 `docker-entrypoint-initdb.d` 执行。后来新增的 `seckilluser.sql` 不会自动跑，导致注册报 `Table 'seckill.seckill_user' doesn't exist`。解决：手动 `docker exec -i ... mysql ... < sql/seckilluser.sql`。

备份文件（可回滚）：已于 2026-12-10 16:10 删除（浏览器本地实测通过 + 线上接口验证通过）。删除项：`/opt/seckill/.env.bak-20261210`、`/opt/seckill/target/jar.bak-20261210`、`/root/html-backup-20261210.tar.gz`、`/opt/seckill/dist.tar.gz`。
