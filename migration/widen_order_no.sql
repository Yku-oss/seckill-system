-- 订单号扩宽（yku 前缀）
--
-- 背景：
--   订单号从 32 位 UUID 改为 "yku" + 32 位 UUID（35 位），
--   seckill_order / seckill_compensation 的 order_no 原为 VARCHAR(32)，
--   不扩宽会报 Data too long for column 'order_no'。
--
-- 说明：
--   sql/init.sql 只对首次建卷生效；已有库必须手动执行本补丁。
--
-- 执行（幂等，可重复跑）：
--   docker exec -i <mysql容器> mysql -uroot -p<密码> seckill < migration/widen_order_no.sql

ALTER TABLE seckill_order
    MODIFY order_no VARCHAR(40) NOT NULL COMMENT '订单号（yku + 32 位 UUID）';

ALTER TABLE seckill_compensation
    MODIFY order_no VARCHAR(40) NOT NULL COMMENT '订单号（幂等锚点）';
