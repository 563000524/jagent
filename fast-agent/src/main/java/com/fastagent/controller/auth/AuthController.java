package com.fastagent.controller.auth;

import com.fastagent.controller.auth.req.LoginReq;
import com.fastagent.controller.auth.resp.CurrentUserResp;
import com.fastagent.controller.auth.resp.LoginResp;
import com.fastagent.service.auth.AuthService;
import com.fastagent.service.auth.AuthSupport;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 登录相关接口（账号写死在 {@link AuthService}，会话由 Sa-Token 管理）。 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public LoginResp login(@RequestBody LoginReq body) {
        boolean rememberMe = Boolean.TRUE.equals(body.rememberMe());
        AuthService.LoginResult r = authService.login(body.username(), body.password(), rememberMe);
        return new LoginResp(r.token(), r.userId(), r.userId(), rememberMe);
    }

    @PostMapping("/logout")
    public Map<String, Object> logout() {
        authService.logout();
        return Map.of("ok", true);
    }

    /** 前端启动时用它判断是否已登录 */
    @GetMapping("/me")
    public CurrentUserResp me(HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        return new CurrentUserResp(userId, userId);
    }
}
