package com.example.seckill.mapper;

import com.example.seckill.entity.SeckillCompensation;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 库存补偿流水 Mapper —— 幂等的关键都在这两条写语句上。
 *
 * 设计：不用「先查再插」（有并发窗口），而是靠数据库唯一键 + 条件更新原子判定。
 */
public interface SeckillCompensationMapper {

    /**
     * 占位：一个 orderNo 只插一次，重复插入被主键挡住（返回 0）。
     * INSERT IGNORE 把「撞主键」变成「返回 0」，而不是抛异常。
     */
    @Insert("INSERT IGNORE INTO seckill_compensation(order_no, goods_id, db_done) " +
            "VALUES(#{orderNo}, #{goodsId}, 0)")
    int init(@Param("orderNo") String orderNo, @Param("goodsId") Long goodsId);

    /**
     * 抢占 DB 回补权：WHERE db_done=0 保证只有第一次返回 1，之后都返回 0。
     * 调用方只在返回 1 时才 addStock，且两者必须在【同一事务】——
     * 否则「标记成功、加库失败」就会漏补。见 StockCompensationService。
     */
    @Update("UPDATE seckill_compensation SET db_done = 1 " +
            "WHERE order_no = #{orderNo} AND db_done = 0")
    int claimDb(@Param("orderNo") String orderNo);

    @Select("SELECT * FROM seckill_compensation WHERE order_no = #{orderNo}")
    SeckillCompensation selectByOrderNo(@Param("orderNo") String orderNo);
}
