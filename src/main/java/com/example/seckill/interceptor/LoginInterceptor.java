package com.example.seckill.interceptor;

import com.example.seckill.common.Result;
import com.example.seckill.util.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;

@Component
public class LoginInterceptor implements HandlerInterceptor {

    private final JwtUtil jwtUtil;
    private final ObjectMapper objectMapper;

    // 构造器注入 JwtUtil + ObjectMapper（Spring Boot 自带 ObjectMapper Bean）

    public LoginInterceptor(JwtUtil jwtUtil, ObjectMapper objectMapper) {
        this.jwtUtil = jwtUtil;
        this.objectMapper = objectMapper;
    }

    // 鉴权的流程：
    // 先查看请求头是否是 Authorization，如果不是或者已经过期，就返回
    // 然后只取token，然后进行验证是否为当初发送的通行证
    // 返回


    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) throws Exception {
        // ① OPTIONS 预检直接放行（否则 CORS 跨域先被拦死）
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        // ② 取 Authorization 头，没有或以 "Bearer " 开头以外 → 401
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return reject(response, "未登录或登录已过期");
        }
        // ③ token = 头里去掉 "Bearer " 的部分，也就是只取前7部分
        String token = header.substring(7);
        // ④ try { userId = jwtUtil.parseUserId(token); } catch (JwtException | IllegalArgumentException e) { → 401 }
        Long userId;
        try {
            // 取token
            userId = jwtUtil.parseUserId(token);
        } catch (JwtException | IllegalArgumentException e) {
            return reject(response, "未登录或登录已过期");
        }
        // ⑤ request.setAttribute("userId", userId);
        // 返回token，返回流量
        request.setAttribute("userId", userId);
          return true;
    }

    // 统一写 401 响应（返回 false 表示请求到此为止）
    private boolean reject(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(
                objectMapper.writeValueAsString(Result.error(401, message)));
        return false;
    }
}
