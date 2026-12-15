-- 库存补偿流水表（I1 / I6 根治）
--
-- 解决什么：
--   取消订单 / 重复购买回补库存时，DB 加库和 Redis 加库是两次独立写。
--   任何一次成功后进程崩了，MQ 重试时如果不认账，就会漏补（少卖）或重补（超卖）。
--
-- 设计：按 order_no 做幂等锚点。
--   · db_done  = 1 表示「DB 库存已回补」，由一条条件 UPDATE 抢占（见 SeckillCompensationMapper.claimDb）
--   · Redis 侧不在此表记状态，而是用 Lua 把「INCR + 完成标记」做成原子（见 StockCompensationService）
--   两边各自幂等，任一边失败重入都能续上，且不会重复加库存。
--
-- 为什么单独建表、而不是在 seckill_order 加字段：
--   重复购买（撞 uk_user_goods）那一单根本没落库，订单表没有对应行可标记。
--   所以用独立的 order_no 流水表，让「超时取消」和「重复购买」两条补偿路径共用同一个锚点。
--
-- 线上执行（幂等，可重复跑）：
--   docker exec -i <mysql容器> mysql -uroot -p<密码> seckill < migration/create_compensation.sql

CREATE TABLE IF NOT EXISTS seckill_compensation (
    order_no    VARCHAR(32) NOT NULL COMMENT '订单号（幂等锚点；撞 uk_user_goods 那单也有 orderNo）',
    goods_id    BIGINT      NOT NULL COMMENT '商品ID（回补哪个商品的库存）',
    db_done     TINYINT     NOT NULL DEFAULT 0 COMMENT 'DB 库存是否已回补：0未补 1已补',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (order_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='库存补偿流水表（按订单号幂等）';
