package com.example.seckill.controller;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 手写锁 vs Redisson 对照实验（教学 demo）
 *
 * fix()：SETNX + uuid + Lua 校验持有者，手写分布式锁的正确写法
 * redisson()：同样场景用 Redisson，看框架帮我们省掉哪些坑
 *
 * 锁的三要素：key 唯一、value 用 uuid 防误删别人的锁、解锁用 Lua 原子校验持有者。
 */
/**
 * ⚠️ 教学 demo 接口（内含 5s sleep）：仅本地可用，线上 cloud profile 不注册。
 * 同 LockDemoController 的隔离理由。
 */
@RestController
@Profile("!cloud")
@RequestMapping("/api/mylock")
public class MyLockController {

    private static final String LOCK_KEY = "seckill:lock:";
    private static final long HOLD_SECONDS = 3;
    private static final long BUSY_MILLIS = 5000;

    /** 解锁脚本：只有 value 匹配（是自己加的锁）才删，防误删别人的锁 */
    private final DefaultRedisScript<Long> unlockScript = new DefaultRedisScript<>(
            "if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redis;
    private final RedissonClient redissonClient;

    public MyLockController(StringRedisTemplate redis, RedissonClient redissonClient) {
        this.redis = redis;
        this.redissonClient = redissonClient;
    }

    /** 手写锁：SETNX + uuid + Lua 校验持有者 */
    @GetMapping("/fix")
    public String fix() throws InterruptedException {
        String uuid = UUID.randomUUID().toString();
        Boolean locked = redis.opsForValue().setIfAbsent(LOCK_KEY, uuid, HOLD_SECONDS, TimeUnit.SECONDS);
        if (!Boolean.TRUE.equals(locked)) {
            return "抢锁失败";
        }

        try {
            Thread.sleep(BUSY_MILLIS);
        } finally {
            redis.execute(unlockScript, Collections.singletonList(LOCK_KEY), uuid);
        }
        return "完成";
    }

    /** Redisson 锁：同样的场景，看框架替我们处理了什么 */
    @GetMapping("/redisson")
    public String redisson() throws InterruptedException {
        RLock lock = redissonClient.getLock(LOCK_KEY + "redisson");
        if (!lock.tryLock()) {
            return "获取锁失败";
        }
        try {
            Thread.sleep(BUSY_MILLIS);
        } finally {
            lock.unlock();
        }
        return "完成";
    }
}
