package com.fastagent.controller.auth.req;

/** 登录请求体。 */
public record LoginReq(String username, String password, Boolean rememberMe) {
}
