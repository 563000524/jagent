package com.fastagent.service.biz.auth;

import com.fastagent.constant.AppConstants;
import com.fastagent.util.ApiException;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 当前登录用户的读取入口。
 *
 * <p>刻意用 request attribute 而不是 ThreadLocal：推理在后台线程跑，
 * Tomcat 线程会被复用，ThreadLocal 一旦残留，下一个请求就可能读到
 * 上一个请求的身份 —— 那是鉴权绕过。
 */
public final class AuthSupport {

    private AuthSupport() {
    }

    public static String userIdOf(HttpServletRequest req) {
        Object v = req.getAttribute(AppConstants.ATTR_USER);
        return v == null ? null : v.toString();
    }

    /** 取当前用户，未登录直接抛 401 */
    public static String requireUserId(HttpServletRequest req) {
        String u = userIdOf(req);
        if (u == null || u.isBlank()) {
            throw new ApiException(401, "未登录或登录已过期");
        }
        return u;
    }
}
