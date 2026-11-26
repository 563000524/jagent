package com.fastagent.config.auth;

import com.fastagent.service.auth.AuthSupport;

import cn.dev33.satoken.stp.StpUtil;
import com.fastagent.AppLog;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;

/**
 * 鉴权拦截器：除登录接口与健康检查外，所有 {@code /api/**} 都必须带有效令牌。
 *
 * <p>令牌的读取、有效期、活跃续期、登出都由 Sa-Token 负责；这里只做两件事：
 * 把 {@code ?token=} 的直链请求接进 Sa-Token 上下文，以及把当前用户放进 request
 * attribute（SSE 异步请求不能用 ThreadLocal）。
 */
public class AuthInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            return true; // CORS 预检不带鉴权头
        }
        // <img src> / 文件直链没法带 Authorization 头，历史上一直用 ?token=。
        // 只在没有头令牌时补进去，避免覆盖 Sa-Token 从 Header/Cookie 读到的值。
        String queryToken = req.getParameter("token");
        if (queryToken != null && !queryToken.isBlank() && StpUtil.getTokenValue() == null) {
            StpUtil.setTokenValue(queryToken.trim());
        }
        if (!StpUtil.isLogin()) {
            AppLog.warn("拒绝未授权请求: %s %s", req.getMethod(), req.getRequestURI());
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setCharacterEncoding(StandardCharsets.UTF_8.name());
            res.setContentType("application/json;charset=UTF-8");
            res.getWriter().write("{\"status\":401,\"message\":\"未登录或登录已过期\"}");
            return false;
        }
        req.setAttribute(AuthSupport.ATTR_USER, StpUtil.getLoginIdAsString());
        req.setAttribute(AuthSupport.ATTR_TOKEN, StpUtil.getTokenValue());
        return true;
    }
}
