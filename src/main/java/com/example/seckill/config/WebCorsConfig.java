package com.example.seckill.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;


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
@Configuration
public class WebCorsConfig implements WebMvcConfigurer {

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
