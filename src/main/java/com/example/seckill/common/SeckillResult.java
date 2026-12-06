package com.example.seckill.common;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 秒杀下单返回体
 *
 * 为什么不用"拼接字符串"？
 *   ❌ return Result.success("抢购成功，订单号：" + orderNo);
 *      前端只能靠正则从字符串里抠订单号，改一个标点就崩。
 *   ✅ 返回结构化对象，字段分开，前端直接取 data.orderNo。
 *
 * 契约说明：
 *   - @NoArgsConstructor：Jackson 反序列化需要无参构造，否则抛 InvalidDefinitionException。
 *   - @AllArgsConstructor：保留全参构造，供 SeckillService 调用方使用。
 *   - implements Serializable + serialVersionUID：启用 JVM 原生序列化路径，
 *     为未来缓存/RPC 扩展就绪；首次显式定义无历史字节流兼容负担，取 1L。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SeckillResult implements Serializable {
    private static final long serialVersionUID = 1L;

    /** 订单号 */
    private String orderNo;
    /** 提示信息 */
    private String message;
}
