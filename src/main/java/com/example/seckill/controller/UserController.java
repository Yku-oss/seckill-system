package com.example.seckill.controller;

import com.example.seckill.common.Result;
import com.example.seckill.entity.dto.LoginRequest;
import com.example.seckill.entity.dto.RegisterRequest;
import com.example.seckill.service.SeckillService;
import com.example.seckill.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/user")
public class UserController {
    private final UserService userService;
    private final SeckillService seckillService;

    public UserController(UserService userService, SeckillService seckillService)
    {
        this.seckillService = seckillService;
        this.userService = userService;
    }

    // POST /api/user/register  @RequestBody LoginRequest（注册要多两个字段，可以单独建 RegisterRequest）
    // POST /api/user/login     @RequestBody LoginRequest
    @PostMapping("/register")
    public Result<?> register(@RequestBody RegisterRequest req) {
        // TODO: 调 userService.register(...)
        return userService.register(req.getUsername(), req.getPassword(),req.getEmail(), req.getPhone());
    }






    @PostMapping("/login")
    public Result<String> login(@RequestBody LoginRequest req) {
        // TODO: 调 userService.login(...)，成功就返回 token
        return userService.login(req.getUsername(), req.getPassword());
    }


}
