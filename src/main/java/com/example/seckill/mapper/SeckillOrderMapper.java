package com.example.seckill.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import com.example.seckill.entity.SeckillOrder;

import java.util.List;

/**
 * 秒杀订单 Mapper
 *
 * 设计要点：
 *   1. insert 依赖表上的 uk_user_goods 唯一键 —— 一人一单的数据库兜底
 *      （重复下单会抛 DuplicateKeyException，业务层捕获后返回"已抢过"）
 *   2. order_no 唯一键保证幂等 —— MQ 消息重试不会产生重复订单（模块3）
 */
public interface SeckillOrderMapper {

    @Insert("INSERT INTO seckill_order(order_no, user_id, goods_id, status) " +
            "VALUES(#{orderNo}, #{userId}, #{goodsId}, #{status})")
    int insert(SeckillOrder order);

    @Select("SELECT * FROM seckill_order WHERE user_id = #{userId} AND goods_id = #{goodsId}")
    SeckillOrder selectByUserAndGoods(@Param("userId") Long userId, @Param("goodsId") Long goodsId);

    // 支付：状态置 1，同时记下支付时刻。
    // pay_time 不能漏 —— 订单页要显示「已于 xx:xx 支付」，少了这个字段只能显示「已于 — 支付」。
    @Update("UPDATE seckill_order SET status = 1, pay_time = NOW() WHERE order_no = #{orderNo} AND user_id = #{userId} AND status = 0")
    int makePaid(@Param("orderNo") String orderNo, @Param("userId") Long userId);

    // 取消：状态置 2，同时记下关闭时刻（超时取消和手动取消走同一条 SQL）
    @Update("UPDATE seckill_order SET status = 2, close_time = NOW() WHERE order_no = #{orderNo} AND user_id = #{userId} AND status = 0")
    int cancel(@Param("orderNo") String orderNo, @Param("userId") Long userId);

    @Select("SELECT * FROM seckill_order WHERE order_no = #{orderNo}")
    SeckillOrder selectByOrderNo(@Param("orderNo") String orderNo);

    @Select("SELECT COUNT(*) FROM seckill_order " +
            "WHERE goods_id = #{goodsId} " +
            "AND status IN (0, 1) ")
    int countOccupied(@Param("goodsId") Long goodsId);

    @Select("SELECT COUNT(*) FROM seckill_order " +
            "WHERE goods_id = #{goodsId} " +
            "AND create_time >= NOW() - INTERVAL 5 MINUTE")
    int countRecent(@Param("goodsId") Long goodsId);

    @Select("SELECT goods_id, user_id, order_no FROM seckill_order")
    List<SeckillOrder> selectAllOrders();

    /**
     * 查某个用户的全部订单（订单页用），按下单时间倒序。
     *
     * LEFT JOIN 而不是 INNER JOIN：万一商品被下架/删除，订单记录还得能显示出来，
     * 只是 goodsName 为 null —— 总比整条订单凭空消失好。
     *
     * remain_seconds 为什么在 SQL 里算，而不是捞回 Java 再减：
     *   create_time 是 MySQL 写的，NOW() 也是 MySQL 的时钟 —— 两者同源，差值永远准。
     *   换成 Java 的 LocalDateTime.now() 去减，一旦数据库容器时区和 JVM 不一致
     *   （本项目就是：MySQL 跑 UTC、JVM 跑东八区），差值直接差 8 小时。
     *   「两个时刻的差」只要来自同一个时钟，就与时区无关。
     *
     * GREATEST(0, ...)：已经超时的订单算出负数会让前端显示成 -00:03，掐到 0。
     * CASE WHEN status = 0：只有待支付才需要倒计时，其它状态给 null。
     */
    @Select("SELECT o.*, g.goods_name, " +
            "CASE WHEN o.status = 0 THEN GREATEST(0, #{timeout} - TIMESTAMPDIFF(SECOND, o.create_time, NOW())) END AS remain_seconds " +
            "FROM seckill_order o " +
            "LEFT JOIN seckill_goods g ON o.goods_id = g.id " +
            "WHERE o.user_id = #{userId} ORDER BY o.id DESC")
    List<SeckillOrder> selectByUserId(@Param("userId") Long userId, @Param("timeout") long timeoutSeconds);

    // TODO：统计该商品「全部订单人数」
// 提示：COUNT(DISTINCT user_id) —— 同一用户理论上只有一单（uk_user_goods 保证），
//       但 DISTINCT 是防御式写法，防历史脏数据重复计数
    @Select("select COUNT(DISTINCT user_id) from seckill_order " + "where goods_id = #{goodsId}")
    int countAllUsersByGoods(@Param("goodsId") Long goodsId);


}
