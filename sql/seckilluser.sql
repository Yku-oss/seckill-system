SET NAMES utf8mb4;

CREATE DATABASE IF NOT EXISTS seckill DEFAULT CHARACTER SET utf8mb4;
USE seckill;


CREATE TABLE IF NOT EXISTS seckill_user (
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '用户ID',
    username   VARCHAR(20)  NOT NULL COMMENT '用户名',
    password   VARCHAR(100) NOT NULL COMMENT '密码（BCrypt,最短60字节的长度 哈希）',
    email      VARCHAR(100) DEFAULT NULL COMMENT '邮箱',
    phone      VARCHAR(11)  DEFAULT NULL COMMENT '手机号',
    status     TINYINT      NOT NULL DEFAULT 0 COMMENT '0正常 1禁用',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_username (username),
    UNIQUE KEY uk_email (email),
    UNIQUE KEY uk_phone (phone)
    ) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '用户表';















