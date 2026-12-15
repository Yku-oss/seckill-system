package com.example.seckill.common;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * 统一把 Result.code 映射成真实 HTTP 状态码（I17）
 *
 * ========== 解决什么 ==========
 * 之前所有业务失败（400/404/429）都包在 HTTP 200 的 body 里，
 * 网关/前端按 HTTP 码做的重试、熔断、限流监控全部失效 —— 429 起不到限流语义，
 * 5xx 错误在监控看板上也看不见。
 *
 * ========== 为什么不改每处 Result.error ==========
 * 20+ 处散落在 Service 里，逐一改成抛异常或 ResponseEntity 改动面太大、
 * 容易漏。用 ResponseBodyAdvice 在【写出响应前】统一按 code 设 status：
 * Service 契约不变（仍然 return Result），只在 HTTP 层补上状态码，零侵入。
 *
 * ========== 与 LoginInterceptor 的 401 是否冲突 ==========
 * 不冲突：拦截器 401 是直接 write 响应、不走 Controller 返回值，
 * 因此不经过本 advice —— 它本来就设了真实 401，两边各管各的。
 */
@RestControllerAdvice
public class ResultStatusAdvice implements ResponseBodyAdvice<Object> {

    /** 只处理返回 Result 的接口，其它（如 demo 接口返回 String）原样放行 */
    @Override
    public boolean supports(MethodParameter returnType, Class converterType) {
        return Result.class.isAssignableFrom(returnType.getParameterType());
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class selectedConverterType, ServerHttpRequest request,
                                  ServerHttpResponse response) {
        if (body instanceof Result<?> result) {
            HttpStatus status = mapStatus(result.getCode());
            if (status != null) {
                response.setStatusCode(status);
            }
        }
        return body;
    }

    /** 业务码 → HTTP 状态码；未识别的码保持默认 200，避免误伤 */
    private HttpStatus mapStatus(int code) {
        return switch (code) {
            case 200 -> HttpStatus.OK;
            case 400 -> HttpStatus.BAD_REQUEST;
            case 401 -> HttpStatus.UNAUTHORIZED;
            case 404 -> HttpStatus.NOT_FOUND;
            case 429 -> HttpStatus.TOO_MANY_REQUESTS;
            case 500 -> HttpStatus.INTERNAL_SERVER_ERROR;
            default -> null;
        };
    }
}
