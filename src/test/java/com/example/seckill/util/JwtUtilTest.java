package com.example.seckill.util;

import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JwtUtil 纯逻辑单测 —— 不加载 Spring 容器、不连任何中间件。
 * 用 ReflectionTestUtils 注入 @Value 字段，直接测签发/验签的核心行为。
 */
class JwtUtilTest {

    private JwtUtil jwtUtil;

    @BeforeEach
    void setUp() {
        jwtUtil = new JwtUtil();
        // secret 至少 32 字节（validateSecret 的硬性要求）
        ReflectionTestUtils.setField(jwtUtil, "secret", "this-is-a-test-secret-key-with-32bytes-minimum!");
        ReflectionTestUtils.setField(jwtUtil, "expiration", 7_200_000L); // 2 小时
        jwtUtil.validateSecret();
    }

    @Test
    void generateAndParse_roundTrip_shouldReturnSameUserId() {
        String token = jwtUtil.generateToken(12345L);

        assertNotNull(token);
        assertEquals(3, token.split("\\.").length, "JWT 必须是 header.payload.signature 三段式");
        assertEquals(12345L, jwtUtil.parseUserId(token));
    }

    @Test
    void parseUserId_tamperedPayload_shouldThrow() {
        // 用另一个 token 的 payload 替换本 token 的 payload，签名对不上 → 必须拒绝
        String[] a = jwtUtil.generateToken(12345L).split("\\.");
        String[] b = jwtUtil.generateToken(999L).split("\\.");
        String tampered = a[0] + "." + b[1] + "." + a[2];

        assertThrows(JwtException.class, () -> jwtUtil.parseUserId(tampered));
    }

    @Test
    void parseUserId_expiredToken_shouldThrow() {
        // 过期时间设成负数 → 签出来的 token 立刻过期
        ReflectionTestUtils.setField(jwtUtil, "expiration", -1000L);
        String expired = jwtUtil.generateToken(999L);

        assertThrows(JwtException.class, () -> jwtUtil.parseUserId(expired));
    }

    @Test
    void validateSecret_tooShort_shouldThrow() {
        ReflectionTestUtils.setField(jwtUtil, "secret", "short");
        assertThrows(IllegalStateException.class, () -> jwtUtil.validateSecret());
    }
}
