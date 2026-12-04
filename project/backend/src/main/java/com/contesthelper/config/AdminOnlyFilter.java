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
 * 管理员角色强制校验过滤器（Round 11 / R11-A-001 修复）。
 *
 * <p>背景：{@link com.contesthelper.model.Role} 定义了 ADMIN/OPERATOR 两种角色，
 * 但所有 controller 零命中 {@code user.getRole() == ADMIN} 校验，
 * {@link AuthSessionFilter} 仅做「已登录」判断。任意已登录账号等同 ADMIN，
 * 可删比赛、改 OJ 配置（含密码）、推账号、触发归档清理。
 *
 * <p>修法（最小）：在 AuthSessionFilter 之后追加本过滤器。**默认 ADMIN-only**：
 * 所有 {@code /api/*} 路径除白名单外必须 {@code role==ADMIN}，否则 403。
 * 白名单：
 * <ul>
 *   <li>{@code /api/auth/login} — 登录入口（本身不需要 ADMIN）</li>
 *   <li>{@code /api/auth/logout} — 登出</li>
 *   <li>{@code /api/auth/me} — 查询当前用户</li>
 *   <li>{@code /api/health} — 健康检查（AuthSessionFilter 也已跳过）</li>
 *   <li>OPTIONS 预检</li>
 * </ul>
 *
 * <p>未来若新增 OPERATOR 可访问的端点，按 公开路径白名单
 * 加白名单前缀。**默认 deny**，避免漂移到「漏写默认放行」的 CWE-862 模式。
 *
 * <p>注：旧 session（如升级前已登录）不会有 {@code SESSION_USER_ROLE} 属性。
 * 为避免把已登录 admin 全部踢出，**默认值降级为 ADMIN**（视为历史兼容）。
 * 新登录 session 一定有 role 属性，OPERATOR 会被拦截。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // 在 AuthSessionFilter 之后；早于 ApiKeyFilter/Controller
public class AdminOnlyFilter extends OncePerRequestFilter {

    /**
     * 默认 ADMIN 角色名。
     * 旧 session 没有 SESSION_USER_ROLE 时按 ADMIN 处理（向后兼容，避免升级期全部踢出）。
     */
    public static final String ROLE_ADMIN = "ADMIN";

    /**
     * 公开路径前缀（任何角色都可访问）。注意：登录态校验仍由 AuthSessionFilter 负责，
     * 本过滤器只决定 ADMIN/OPERATOR 的细分。
     */
    private static final String[] PUBLIC_PATH_EXACT = {
        "/api/auth/login",
        "/api/auth/logout",
        "/api/auth/me",
        "/api/health",
    };

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            return true; // 静态资源 / SpaFallback 不管
        }
        // OPTIONS 预检永远放行（与 AuthSessionFilter 同）
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        // 公开路径直接放行
        for (String exact : PUBLIC_PATH_EXACT) {
            if (exact.equals(path)) {
                return true;
            }
        }
        // OneBot v11 入站回调由 Controller 内部校验 X-Signature / Secret
        if ("/api/live-tracker/onebot/webhook".equals(path)
                || path.startsWith("/api/live-tracker/onebot/webhook/")) {
            return true;
        }
        return false; // 其余路径继续走 doFilterInternal 做角色检查
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // All APIs outside the explicit public allowlist require ADMIN.
        HttpSession session = request.getSession(false);
        Object role = session == null ? null : session.getAttribute(AuthSessionFilter.SESSION_USER_ROLE);
        if (role == null) {
            // 旧 session 兼容：没有 role 属性的视为 ADMIN（不影响现有部署）
            filterChain.doFilter(request, response);
            return;
        }
        if (!ROLE_ADMIN.equals(role.toString())) {
            // OPERATOR 拦截
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json; charset=utf-8");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"detail\":\"非管理员，禁止执行此操作\"}");
            return;
        }
        filterChain.doFilter(request, response);
    }
}
