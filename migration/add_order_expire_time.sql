-- 订单表增加支付截止时刻 expire_time
--
-- 背景：
--   倒计时原来按 create_time 算，但延迟消息 TTL 从「发送时刻」起算。
--   MQ 积压时订单落库变晚，页面会显示比实际更长的剩余时间。
--   现在生产端在抢购成功时算好 expireAt，随 4 段消息传递，消费者落库写入 expire_time。
--
-- 说明：
--   sql/init.sql 只对首次建卷生效；已有库手动执行本补丁（只需执行一次）。
--   老订单没有 expire_time，回填为 create_time + 30 分钟（与旧行为一致）。
--
-- 执行：
--   docker cp migration/add_order_expire_time.sql seckill-mysql:/tmp/
--   docker exec -i seckill-mysql mysql -uroot -p<密码> --default-character-set=utf8mb4 seckill -e "source /tmp/add_order_expire_time.sql"

ALTER TABLE seckill_order
    ADD COLUMN expire_time DATETIME DEFAULT NULL COMMENT '支付截止时刻（抢购成功时刻 + 超时配置）' AFTER create_time;

UPDATE seckill_order
   SET expire_time = DATE_ADD(create_time, INTERVAL 30 MINUTE)
 WHERE expire_time IS NULL;
