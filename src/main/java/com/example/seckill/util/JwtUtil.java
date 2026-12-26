package com.example.seckill.util;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

@Component
public class JwtUtil {

    // 密钥从配置读，不硬编码（.env 里放 JWT_SECRET）
    @Value("${jwt.secret}")
    private String secret;

    // 过期时间，比如 2 小时（7200000 毫秒），也放配置里
    @Value("${jwt.expiration}")
    private long expiration;

    @PostConstruct
    void validateSecret() {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(
                    "jwt.secret 未配置或长度不足 32 字节（32 字节是能签名的最小长度；算法由密钥长度自动选：≥32 HS256、≥48 HS384、≥64 HS512），请检查 .env 中的 JWT_SECRET");
        }
    }

    private SecretKey getKey() {
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    // 登录时用：把 userId 打包成 token
    public String generateToken(Long userId) {
        // TODO 1: 算出过期时间 = 当前时间 + expiration
        Date now = new Date();
        Date expiry = new Date(now.getTime() + expiration);
        // TODO 2: 把 userId 放进载荷
        // TODO 3: 用 secret 签名
        // TODO 4: 拼成 token 字符串返回
         // 载荷存储过期时间，userid
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .issuedAt(now) // 记录签发时间
                .expiration(expiry) // 设置过期时间，到期后 API 自动判定失效
                .signWith(getKey()) // 用密钥签名——这一步产生第三段
                .compact(); // 把三段拼成 xxx.yyy.zzz 的字符串
    }

    // 拦截器里用：验签 + 取出 userId
    public Long parseUserId(String token) {
        // TODO 1: 用 secret 验签（签名不对 / 过期会抛异常）
        // TODO 2: 从载荷里取出 userId
        // TODO 3: 返回 userId
        Claims claims = Jwts.parser() // 创建解析器
                .verifyWith(getKey())// 解析器获取密钥
                .build()// 将解析器转变成固有的解析对象
                .parseSignedClaims(token) // 拆三段、验签、查过期，失败抛异常
                .getPayload(); // 取出载荷的中的userld
        return Long.valueOf(claims.getSubject());
    }
}

