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

    @Insert("""
            INSERT INTO seckill_order(order_no, user_id, goods_id, status, expire_time)
            VALUES(#{orderNo}, #{userId}, #{goodsId}, #{status}, #{expireTime})
            """)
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

    @Select("""
            SELECT COUNT(*) FROM seckill_order
            WHERE goods_id = #{goodsId}
            AND status IN (0, 1)
            """)
    int countOccupied(@Param("goodsId") Long goodsId);

    @Select("""
            SELECT COUNT(*) FROM seckill_order
            WHERE goods_id = #{goodsId}
            AND create_time >= NOW() - INTERVAL 5 MINUTE
            """)
    int countRecent(@Param("goodsId") Long goodsId);

    @Select("SELECT goods_id, user_id, order_no FROM seckill_order")
    List<SeckillOrder> selectAllOrders();

    @Select("SELECT user_id, order_no FROM seckill_order WHERE goods_id = #{goodsId}")
    List<SeckillOrder> selectAllOrdersByGoodsId(@Param("goodsId") Long goodsId);

    /**
     * 超时兜底扫描（OrderTimeoutSweepTask，每 5 分钟一轮）。
     *
     * 只扫 expire_time 非空的行 —— 老订单的 expire_time 已由 12-26 的迁移脚本回填，
     * 这里不重复 COALESCE，让查询能完整走 idx_status_expire(status, expire_time)：
     * status 等值 + expire_time 范围 + ORDER BY 排序，不需要 filesort。
     */
    @Select("""
            SELECT * FROM seckill_order
            WHERE status = 0 AND expire_time IS NOT NULL AND expire_time < NOW()
            ORDER BY expire_time ASC LIMIT #{limit}
            """)
    List<SeckillOrder> selectExpiredPending(@Param("limit") int limit);
    /**
     * 我的订单（订单页用：分页 + 可选状态筛选），按下单时间倒序。
     *
     * LEFT JOIN 而不是 INNER JOIN：万一商品被下架/删除，订单记录还得能显示出来，
     * 只是 goodsName 为 null —— 总比整条订单凭空消失好。
     *
     * remain_seconds 为什么在 SQL 里算，而不是捞回 Java 再减：
     *   expire_time / create_time 都是 MySQL 存的时间，NOW() 也是 MySQL 的时钟 —— 同源，差值永远准。
     *   换成 Java 的 LocalDateTime.now() 去减，用的是 JVM 的时钟，与 MySQL 未必一致；
     *   一旦两边时区/时钟不同，差值就算错。「两个时刻的差」只要来自同一个时钟，就与时区无关。
     *
     * 老订单没有 expire_time（本次改造前落的库），用 create_time + timeout 兜底；
     * GREATEST(0, ...)：已经超时的订单算出负数会让前端显示成 -00:03，掐到 0。
     * CASE WHEN status = 0：只有待支付才需要倒计时，其它状态给 null。
     *
     * 为什么不用 SELECT o.*：显式列能让覆盖索引生效、且表加列时不会把内部字段漏给前端。
     * status 可选（null = 全部状态）：前端订单页按 tab 筛选时用；查询走 idx_user_id_id
     * （user_id 前缀过滤 + id 排序），status 只是附加条件。
     * LIMIT offset,size：订单再多也不会一次全捞，配合 idx_user_id_id 避免 filesort。
     */
    @Select("""
            <script>
            SELECT o.id, o.order_no, o.user_id, o.goods_id, o.status,
                   o.create_time, o.expire_time, o.pay_time, o.close_time, g.goods_name,
                   CASE WHEN o.status = 0 THEN GREATEST(0, TIMESTAMPDIFF(SECOND, NOW(),
                        COALESCE(o.expire_time, DATE_ADD(o.create_time, INTERVAL #{timeout} SECOND)))) END AS remain_seconds
            FROM seckill_order o
            LEFT JOIN seckill_goods g ON o.goods_id = g.id
            WHERE o.user_id = #{userId}
            <if test='status != null'> AND o.status = #{status} </if>
            ORDER BY o.id DESC
            LIMIT #{offset}, #{pageSize}
            </script>
            """)
    List<SeckillOrder> selectByUserId(@Param("userId") Long userId,
                                      @Param("timeout") long timeoutSeconds,
                                      @Param("status") Integer status,
                                      @Param("offset") int offset,
                                      @Param("pageSize") int pageSize);

    // TODO：统计该商品「全部订单人数」
// 提示：COUNT(DISTINCT user_id) —— 同一用户理论上只有一单（uk_user_goods 保证），
//       但 DISTINCT 是防御式写法，防历史脏数据重复计数
    @Select("SELECT COUNT(DISTINCT user_id) FROM seckill_order WHERE goods_id = #{goodsId}")
    int countAllUsersByGoods(@Param("goodsId") Long goodsId);


}
