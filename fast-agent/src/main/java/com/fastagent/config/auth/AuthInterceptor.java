package com.fastagent.config.auth;

import com.fastagent.constant.AppConstants;

import cn.dev33.satoken.stp.StpUtil;
import com.fastagent.util.AppLog;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;

/**
 * 鉴权拦截器：除登录接口与健康检查外，所有 {@code /api/**} 都必须带有效令牌。
 *
 * <p>令牌的读取、有效期、活跃续期、登出都由 Sa-Token 负责；这里只做一件事：
 * 校验通过后把当前用户放进 request attribute（后台推理不能用 ThreadLocal）。
 *
 * <p>不再兼容 {@code ?token=}：前端所有接口都走 {@code Authorization: Bearer} 头，
 * 文件预览/下载也已改成 POST + blob，没有需要 URL 带令牌的场景。URL 里的 token
 * 会进访问日志与浏览器历史，没必要留这条弱路径。
 */
public class AuthInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            return true; // CORS 预检不带鉴权头
        }
        if (!StpUtil.isLogin()) {
            AppLog.warn("拒绝未授权请求: %s %s", req.getMethod(), req.getRequestURI());
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setCharacterEncoding(StandardCharsets.UTF_8.name());
            res.setContentType("application/json;charset=UTF-8");
            res.getWriter().write("{\"status\":401,\"message\":\"未登录或登录已过期\"}");
            return false;
        }
        req.setAttribute(AppConstants.ATTR_USER, StpUtil.getLoginIdAsString());
        return true;
    }
}
