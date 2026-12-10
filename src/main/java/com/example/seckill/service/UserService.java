package com.example.seckill.service;

import com.example.seckill.entity.SeckillUser;
import com.example.seckill.mapper.SeckillUserMapper;
import com.example.seckill.util.JwtUtil;
import com.example.seckill.common.Result;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class UserService {

    // TODO: 构造器注入 SeckillUserMapper 和 JwtUtil
    // （照你 SeckillService 的写法来，它已经用构造器注入了）
    private final SeckillUserMapper seckillUserMapper;
    private final JwtUtil jwtUtil;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(); // 这个是对密码的保护，将密码包装成BCrypt哈希密文


    public UserService(SeckillUserMapper seckillUserMapper, JwtUtil jwtUtil) {
        this.seckillUserMapper = seckillUserMapper;
        this.jwtUtil = jwtUtil;
    }

    // 注册
    public Result<?> register(String username, String password, String email, String phone) {
        if (username == null || username.isBlank()) {
            return Result.error(400, "用户名不能为空");
        }
        if (password == null || password.length() < 8) {
            return Result.error(400, "密码至少 8 位");
        }

        // TODO 1: 先查 selectByUsername，已有同名用户就返回失败
        if (seckillUserMapper.selectByUsername(username) != null) {
            return Result.error(400, "用户名已存在");
        }
        // TODO 2: 密码用 BCrypt 哈希
        // TODO 3: 组装 SeckillUser 对象，调 mapper.insert
        SeckillUser user = new SeckillUser();
        user.setUsername(username);
        user.setPassword(encoder.encode(password));
        user.setEmail(email);
        user.setPhone(phone);
        // TODO 4: 返回成功
        try {
            seckillUserMapper.insert(user);
        } catch (DuplicateKeyException e) {
            return Result.error(400, "用户名、邮箱或手机号已被占用");
        }
        return Result.success("注册成功");
    }

    // 登录
    public Result<String> login(String username, String password) {
        // TODO 1: selectByUsername 查用户，查不到返回"用户名或密码错误"
        // TODO 2: 用 BCrypt 校验密码
        // TODO 3: 校验通过，调 jwtUtil.generateToken(user.getId()) 生成 token
        // TODO 4: 返回 token
        SeckillUser user =  seckillUserMapper.selectByUsername(username);
        if (user == null) {
            return Result.error(400, "用户名或密码错误");
        }

        if (!encoder.matches(password, user.getPassword())) {
            return Result.error(400, "用户名或密码错误");
        }

        String token = jwtUtil.generateToken(user.getId());
        return Result.success(token);

    }
}

