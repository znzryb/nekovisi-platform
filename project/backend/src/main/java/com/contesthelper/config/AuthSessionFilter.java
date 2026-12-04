package com.contesthelper.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 会话鉴权过滤器（登录态保护）。
 *
 * <p>保护除 {@code /api/health}、{@code /api/auth/login}、CORS 预检 OPTIONS 外的所有 {@code /api/*} 路径：
 * 请求未携带有效会话（session 中无 userId 属性）时统一返回 401 {@code {"detail":"未登录"}}，
 * 包括 {@code /api/auth/logout} 与 {@code /api/auth/me}（未登录同样 401）。
 *
 * <p>与 {@link ApiKeyFilter} 共存：本过滤器负责登录态，ApiKeyFilter 负责可选 API 密钥。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE) // 会话鉴权先于 ApiKeyFilter 执行（M2：明确过滤器顺序）
public class AuthSessionFilter extends OncePerRequestFilter {

    /** 会话中保存当前登录用户 id 的属性名 */
    public static final String SESSION_USER_ID = "userId";
    /**
     * 会话中保存当前登录用户角色（"ADMIN" / "OPERATOR"）的属性名。
     * **Round 11 / R11-A-001 修复**：
     * OPERATOR 角色已建模但 controller 零命中角色校验，任何登录用户
     * 等同 ADMIN 可删比赛 / 改 OJ 密码 / 推账号。现在 AdminOnlyFilter
     * 据此强制 ADMIN-only 路径拦截 OPERATOR（403）。
     */
    public static final String SESSION_USER_ROLE = "userRole";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            return true;
        }
        if ("/api/health".equals(path) || "/api/auth/login".equals(path)
                || "/api/live-tracker/onebot/webhook".equals(path)
                || path.startsWith("/api/live-tracker/onebot/webhook/")) {
            return true;
        }
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        HttpSession session = request.getSession(false);
        if (session != null && session.getAttribute(SESSION_USER_ID) != null) {
            filterChain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json; charset=utf-8");
        response.getWriter().write("{\"detail\":\"未登录\"}");
    }
}
