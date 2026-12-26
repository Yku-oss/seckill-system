package com.example.seckill.entity;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 秒杀订单
 */
@Data
public class SeckillOrder {

    private Long id; // 订单编号

    /** 订单号（唯一，幂等键） */
    private String orderNo;

    private Long userId;

    private Long goodsId;

    /** 0待支付 1已支付 2已取消 3已关闭 */
    private Integer status;

    private LocalDateTime createTime;

    /** 支付截止时刻：生产端抢购成功时算好，随消息传递、消费者落库；老订单为 null */
    private LocalDateTime expireTime;

    private LocalDateTime payTime;

    private LocalDateTime closeTime;

    /**
     * 商品名 —— 不是 seckill_order 表里的列，由查询时 LEFT JOIN seckill_goods 带出来。
     * MyBatis 会把 goods_name 映射到这个字段（已开启 map-underscore-to-camel-case）。
     */
    private String goodsName;

    /**
     * 待支付订单剩余秒数 —— 不是表里的列。
     * 由 SQL 用 NOW() 与 expire_time 现算（老订单回退到 create_time + timeout）。
     * 只有 status=0（待支付）的订单才有值，其它状态为 null。
     */
    private Long remainSeconds;
}
