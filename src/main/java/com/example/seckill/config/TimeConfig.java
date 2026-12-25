package com.example.seckill.config;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 时间源配置 —— 把「现在几点」变成可注入的依赖。
 *
 * 为什么不用 System.currentTimeMillis()：
 *   静态调用没法在单测里控制。注入 Clock 后，测试可以传 Clock.fixed(...)，
 *   精确断言 expireAt / 剩余 TTL，不用 sleep 等 30 分钟。
 *
 * 生产用系统时钟；millis() 是 epoch 毫秒，与时区无关。
 */
@Configuration
public class TimeConfig {

    @Bean
    public Clock clock() {
        return Clock.systemDefaultZone();
    }
}
