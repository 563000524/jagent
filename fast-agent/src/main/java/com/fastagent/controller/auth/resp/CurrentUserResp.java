package com.fastagent.controller.auth.resp;

/** 当前登录用户（前端启动时用它判断是否已登录）。 */
public record CurrentUserResp(String userId, String username) {
}
