package com.example.seckill.entity;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class SeckillUser {

    private Long id; // 用户ID（自增主键）

    private String username; // 用户名（唯一，登录凭证）

    private String password; // 密码（BCrypt 哈希，60 字符起）

    private String email; // 邮箱（唯一，可为空）

    private String phone; // 手机号（唯一，可为空）

    /** 0正常 1禁用 */
    private Integer status;

    private LocalDateTime createTime; // 创建时间

    private LocalDateTime updateTime; // 更新时间
}
