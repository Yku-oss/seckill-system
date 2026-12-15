package com.example.seckill.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 库存补偿流水 —— 按 orderNo 判完成的可重入单元（I1 / I6）
 *
 * 一单只补一次：order_no 是主键（幂等锚点），db_done 表示 DB 库存是否已回补。
 * Redis 侧的回补状态不在这张表里，而是用 Redis 完成标记 + Lua 原子保证（见 StockCompensationService）。
 */
@Data
public class SeckillCompensation {

    /** 订单号（幂等锚点） */
    private String orderNo;

    /** 商品ID */
    private Long goodsId;

    /** DB 库存是否已回补：0未补 1已补 */
    private Integer dbDone;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
