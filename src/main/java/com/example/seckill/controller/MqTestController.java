package com.example.seckill.controller;

import com.example.seckill.common.Result;
import com.example.seckill.service.SeckillService;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * MQ 测试接口（教学 demo）—— 从 SeckillController 拆出，仅本地可用。
 *
 * ⚠️ 为什么必须隔离：
 *   这个接口能把任意字符串当订单消息灌进业务队列。线上若开放，
 *   任何人（注册即可登录）都能伪造订单、把非法格式消息塞进 OrderConsumer
 *   触发越界/异常 → 污染业务队列、灌满死信队列。
 *
 * 用 @Profile("!cloud") 隔离：
 *   · 本地默认 profile（无 active）→ 接口存在，方便演示 MQ 链路
 *   · 线上 cloud profile（compose/Dockerfile 已设）→ 类不注册，公网请求 404
 *
 * 测试时请用合法三段格式：orderNo,userId,goodsId（详见 api.http）。
 */
@RestController
@Profile("!cloud")
@RequestMapping("/api/seckill")
public class MqTestController {

    private final SeckillService seckillService;

    public MqTestController(SeckillService seckillService) {
        this.seckillService = seckillService;
    }

    @PostMapping("/mq/test")
    public Result<?> mqTest(@RequestParam String msg) {
        seckillService.sendOrderMessage(msg);
        return Result.success("消息已发送: " + msg);
    }
}
