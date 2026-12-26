-- 老库订单表补索引（I3-B 超时兜底扫描）
--
-- 背景：OrderTimeoutSweepTask 每 5 分钟执行一次：
--   SELECT * FROM seckill_order
--   WHERE status = 0 AND expire_time IS NOT NULL AND expire_time < NOW()
--   ORDER BY expire_time ASC LIMIT 100
--
-- 现有索引都不覆盖这个查询条件：
--   · uk_user_goods(user_id, goods_id)      —— 最左前缀是 user_id
--   · uk_order_no(order_no)                 —— 单列，用不上
--   · idx_user_id_id(user_id, id)           —— 最左前缀是 user_id
--   · idx_goods_status(goods_id, status)    —— 最左前缀是 goods_id
--   · idx_goods_create_time(goods_id, create_time) —— 同上
-- 不加索引 → 每 5 分钟一次全表扫，订单涨到几万行后定时任务自己拖慢 DB。
--
-- 索引选择：
--   (status, expire_time) —— status 做等值过滤，expire_time 做范围扫描 + 排序，
--   两个条件 + ORDER BY 全部走索引，不需要 filesort。
--
-- 注意：MySQL 的 ALTER TABLE ADD INDEX 没有 IF NOT EXISTS。
--   重复执行会报 duplicate key name，属于正常现象，说明索引已存在、跳过即可。
--   生产库建议在业务低峰执行（本语句默认 inplace，不锁表）。
--
-- 新库不用执行本脚本：sql/ 里的建表脚本已包含该索引。

ALTER TABLE seckill_order
    ADD INDEX idx_status_expire (status, expire_time);
