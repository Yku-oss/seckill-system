package com.example.seckill.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import com.example.seckill.common.Result;
import com.example.seckill.service.SeckillQueryService;
import com.example.seckill.service.SeckillService;
/**
 * 秒杀接口 — 模块1
 */
@RestController
@RequestMapping("/api/seckill")
public class SeckillController {

    private final SeckillService seckillService;
    private final SeckillQueryService seckillQueryService;

    public SeckillController(SeckillService seckillService, SeckillQueryService seckillQueryService) {
        this.seckillService = seckillService;
        this.seckillQueryService = seckillQueryService;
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

    // ⚠️ MQ 测试接口已迁到 MqTestController（@Profile("!cloud")）
    // 原因：它可直接伪造订单消息灌进业务队列，公网环境必须关闭；本地开发仍可用。

    @GetMapping("/goods")
    public Result<?> listGoods(){
        return seckillQueryService.selectAllGoods();
    }

    @GetMapping("/order")
    public Result<?> queryOrder(HttpServletRequest request, @RequestParam String orderNo){
        Long userId = (Long) request.getAttribute("userId");
        return seckillQueryService.queryOrderByNo(orderNo, userId);
    }

    // 我的订单列表：订单页用，支持按状态筛选 + 分页（含商品名、待支付剩余秒数）
    // status 可选：0待支付 1已支付 2已取消 3已关闭；不传=全部
    // page 从 1 起，pageSize 默认 20（Service 层限幅 1~50）
    @GetMapping("/orders")
    public Result<?> myorders(HttpServletRequest request,
                              @RequestParam(required = false) Integer status,
                              @RequestParam(defaultValue = "1") int page,
                              @RequestParam(defaultValue = "20") int pageSize) {
        Long userId  =  (Long)request.getAttribute("userId");
        return seckillQueryService.queryMyOrders(userId, status, page, pageSize);
    }
    @GetMapping("/goods/{id}")                      // 填路径（带 {id}）
    public Result<?> getGoodsById(@PathVariable("id") Long id) {   // 填注解
        return seckillQueryService.selectGoodsById(id);   // 调 Service
    }

    @PostMapping("/cancel")
    public Result<?> cancelSeckill(HttpServletRequest request, @RequestParam String orderNo) {
        Long userId = (Long) request.getAttribute("userId");
        return seckillService.cancelOrder(orderNo, userId);
    }

}
