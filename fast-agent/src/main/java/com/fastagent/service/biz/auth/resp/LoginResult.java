package com.fastagent.service.biz.auth.resp;

/**
 * 登录成功后的签发结果。
 *
 * @param token  Sa-Token 令牌
 * @param userId 登录用户名（同时也是数据目录名）
 */
public record LoginResult(String token, String userId) {
}
