package com.fastagent.web.auth.req;

/** 登录请求体。 */
public record LoginReq(String username, String password, Boolean rememberMe) {
}
