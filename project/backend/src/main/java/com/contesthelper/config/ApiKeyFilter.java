package com.contesthelper.config;

import com.contesthelper.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 可选 API 鉴权过滤器（W1）。
 *
 * <p>仅当配置了 {@code contesthelper.api-key}（环境变量 {@code CONTESTHELPER_API_KEY}）时启用：
 * 所有 /api/* 请求必须携带 {@code X-API-Key} 请求头且与配置一致，否则返回 401。
 * 未配置密钥时不做任何拦截（保持当前开发/内网使用方式）。
 *
 * <p>放行规则：/api/health（健康检查）、CORS 预检 OPTIONS。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // M2：会话鉴权（HIGHEST_PRECEDENCE）之后执行
public class ApiKeyFilter extends OncePerRequestFilter {

    private final AppProperties props;

    public ApiKeyFilter(AppProperties props) {
        this.props = props;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            return true;
        }
        // R11-C-002 修复：login 必须在白名单——否则客户端没 X-API-Key
        // 也无法登录拿到登录态去确认身份（session-cookie 鉴权依赖登录
        // 端点不被 ApiKey 拦截）。me 与 logout 不在本白名单：me 可走
        // session-cookie 鉴权（未配置 apiKey 时全放行；配置后必须带 key
        // 才能查 me，与「密钥保护」的语义一致）。
        if ("/api/health".equals(path)
                || path.startsWith("/api/auth/login")
                || "/api/live-tracker/onebot/webhook".equals(path)
                || path.startsWith("/api/live-tracker/onebot/webhook/")) {
            return true;
        }
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String expected = props.getApiKey();
        if (expected == null || expected.isBlank()) {
            filterChain.doFilter(request, response);
            return;
        }
        String provided = request.getHeader("X-API-Key");
        if (provided == null || !constantTimeEquals(expected, provided)) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json; charset=utf-8");
            response.getWriter().write("{\"detail\":\"Unauthorized: 缺少或错误的 X-API-Key\"}");
            return;
        }
        filterChain.doFilter(request, response);
    }

    /** 常量时间比较，避免时序侧信道 */
    private static boolean constantTimeEquals(String a, String b) {
        byte[] ba = a.getBytes(StandardCharsets.UTF_8);
        byte[] bb = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(ba, bb);
    }
}
