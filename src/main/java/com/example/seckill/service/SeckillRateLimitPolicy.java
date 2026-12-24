package com.example.seckill.service;


import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 令牌桶档位策略：正常档来自配置，积压时可被 MqBackpressureTask 动态收紧/恢复。
 *
 * <p>单独抽成一个 Bean 是因为：SeckillService 每个请求都要读档位，
 * 而背压任务要改档位，两边必须看到同一份值。current 用 volatile 保证可见性。
 */
@Component
public class SeckillRateLimitPolicy {
    // 设置令牌桶数量以及补充令牌是速率
    // record的作用就是DTO中的纯数据传输对象，天然不可修改，是直接以规定的数据进行输出,可以通过调用这个方法来进行输出
    // 也就是自动生成构造器，并设置了两个取值方法（也就是他们的参数），将传输进来的数据打包成对象，后面再进行调用
    public record limit(long capacity, long rate){}

    /** 正常档：恢复时回到这两个值 */
    private final long normalCapacity;
    private final long normalRate;

    /** 当前生效档位 */
    private volatile limit current;

    public SeckillRateLimitPolicy(@Value("${seckill.limit.capacity:10}") long capacity,
                                  @Value("${seckill.limit.rate:5}") long rate) {
        this.normalCapacity = capacity;
        this.normalRate = rate;
        this.current = new limit(capacity, rate);
    }

    /** 这是正常的令牌桶以及补充速率的大小，是平常使用 */
    public limit current(){
        return current;
    }

    public long normalCapacity() {
        return normalCapacity;
    }

    public long normalRate() {
        return normalRate;
    }

    /**
     * 积压时切到收紧档。
     * 容量必须跟着速率一起降：桶里已经攒下的旧令牌不会因为 rate 调小而消失，
     * 只降 rate 的话下一波突发照样能一次性放出去。
     */
    public void tighten(long capacity, long rate) {
        this.current = new limit(capacity, rate);
    }

    /** 积压恢复后切回配置里的正常档 */
    public void restore() {
        this.current = new limit(normalCapacity, normalRate);
    }

    public boolean isTightened() {
        limit now = current;
        return now.rate() < normalRate || now.capacity() < normalCapacity;
    }
}
