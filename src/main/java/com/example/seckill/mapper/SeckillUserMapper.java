package com.example.seckill.mapper;

import com.example.seckill.entity.SeckillUser;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;


public interface  SeckillUserMapper {

    @Insert("INSERT INTO seckill_user(username, password, email, phone) " +
            "VALUES(#{username}, #{password}, #{email}, #{phone})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(SeckillUser user);


    @Select("SELECT * FROM seckill_user WHERE username = #{username}")
    SeckillUser selectByUsername(@Param("username") String username);









}
