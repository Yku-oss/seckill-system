package com.example.seckill.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import com.example.seckill.common.Result;
import com.example.seckill.service.SeckillService;
/**
 * 秒杀接口 — 模块1
 */
@RestController
@RequestMapping("/api/seckill")
public class SeckillController {

    private final SeckillService seckillService;

    public SeckillController(SeckillService seckillService) {
        this.seckillService = seckillService;
    }

    @PostMapping("/pay")
    public Result<?> paySeckill(HttpServletRequest request, @RequestParam String orderNo) {
        Long userId = (Long)request.getAttribute("userId");
        return seckillService.payOrder(orderNo,userId);
    }


    @PostMapping("/redis")
    public Result<?> doSeckillByRedis(HttpServletRequest request, @RequestParam Long goodsId) {
        Long userId = (Long) request.getAttribute("userId");   // 唯一的 userId 来源
        return seckillService.doSeckillByRedis(userId, goodsId);
    }

    // MQ 测试接口：发一条消息到队列，验证消费者是否收到
    @PostMapping("/mq/test")
    public Result<?> mqTest(@RequestParam String msg) {
        seckillService.sendOrderMessage(msg);
        return Result.success("消息已发送: " + msg);
    }

    @GetMapping("/goods")
    public Result<?> listGoods(){
        return seckillService.selectAllGoods();
    }

    @GetMapping("/order")
    public Result<?> queryOrder(HttpServletRequest request, @RequestParam String orderNo){
        Long userId = (Long) request.getAttribute("userId");
        return seckillService.queryOrderByNo(orderNo, userId);
    }

    // 我的订单列表：订单页用，按 userId 查全部订单（含商品名、待支付剩余秒数）
    @GetMapping("/orders")
    public Result<?> myorders(HttpServletRequest request) {
        Long userId  =  (Long)request.getAttribute("userId");
        return seckillService.queryMyOrders(userId);
    }
    @GetMapping("/goods/{id}")                      // 填路径（带 {id}）
    public Result<?> getGoodsById(@PathVariable("id") Long id) {   // 填注解
        return seckillService.selectGoodsById(id);   // 调 Service
    }

    @PostMapping("/cancel")
    public Result<?> cancelSeckill(HttpServletRequest request, @RequestParam String orderNo) {
        Long userId = (Long) request.getAttribute("userId");
        return seckillService.cancelOrder(orderNo, userId);
    }

}
