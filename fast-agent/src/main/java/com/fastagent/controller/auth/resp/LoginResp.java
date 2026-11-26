package com.fastagent.controller.auth.resp;

/** 登录成功的令牌与用户标识。 */
public record LoginResp(String token, String userId, String username, boolean rememberMe) {
}
