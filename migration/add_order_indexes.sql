-- 老库订单表补索引（I15 / I20）
--
-- 背景：init.sql 已给 seckill_order 加了 3 个索引，但已部署的老库不会自动生效。
-- 新库不用执行本脚本（init.sql 里已包含）；老库执行一次即可。
--
-- 加索引的理由：
--   1. idx_user_id_id (user_id, id)
--      「我的订单」按 user_id 过滤 + id 倒序 + LIMIT 分页。
--      uk_user_goods(user_id, goods_id) 的第二列是 goods_id，排序用不上 → filesort；
--      (user_id, id) 让过滤和排序都走索引。
--   2. idx_goods_status (goods_id, status)
--      对账任务每 60s 按 goods_id 做 countOccupied / countAllUsers。
--      goods_id 在 uk_user_goods 里是第二列、当不了最左前缀 → 全表扫。
--      此索引的最左前缀也覆盖纯 goods_id 查询。
--   3. idx_goods_create_time (goods_id, create_time)
--      对账的 countRecent 带「近 5 分钟」时间范围，走这个索引做范围扫描。
--
-- 注意：MySQL 的 ALTER TABLE ADD INDEX 没有 IF NOT EXISTS。
--   重复执行会报 duplicate key name，属于正常现象，说明索引已存在、跳过即可。
--   生产库加索引建议用在线 DDL（本语句默认 inplace，不锁表）在业务低峰执行。

ALTER TABLE seckill_order
    ADD INDEX idx_user_id_id (user_id, id),
    ADD INDEX idx_goods_status (goods_id, status),
    ADD INDEX idx_goods_create_time (goods_id, create_time);
