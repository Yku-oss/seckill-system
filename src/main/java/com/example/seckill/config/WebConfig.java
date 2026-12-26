package com.example.seckill.config;

import com.example.seckill.interceptor.LoginInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 层统一配置：登录拦截器 + 跨域规则。
 *
 * 原来拆成 WebConfig / WebCorsConfig 两个类、都 implements WebMvcConfigurer，
 * 配的其实是同一层的东西；合成一个类少一个文件，改 Web 配置不用两头找。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final LoginInterceptor loginInterceptor;

    public WebConfig(LoginInterceptor loginInterceptor) {
        this.loginInterceptor = loginInterceptor;
    }

    /**
     * 登录拦截：/api/** 默认都要 token，只放行登录、注册、商品列表与详情。
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(loginInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/user/login",
                        "/api/user/register",
                        "/api/seckill/goods",
                        "/api/seckill/goods/**"
                );
    }

    /**
     * 跨域规则。
     *
     * 为什么只列本地开发地址、不放 "*"：
     *   线上是「nginx 80 同时提供前端静态文件和反代 /api」，前后端同源，
     *   浏览器根本不会触发跨域，所以线上不需要任何 CORS 配置。
     *   真正需要跨域的只有本地开发：vite(5173) / Live Server(5500) → 后端(8081)。
     *
     * 注意不能写 allowedOrigins("*") + allowCredentials(true)：
     *   Spring 会直接抛异常（带凭证时不允许通配）。要精确列出源。
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOrigins(
                        "http://localhost:5173",
                        "http://127.0.0.1:5173",
                        "http://localhost:5500",
                        "http://127.0.0.1:5500"
                )
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true);
    }
}
