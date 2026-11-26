package com.fastagent.controller.chat.req;

/** 停止某会话的生成。 */
public record StopReq(String workspaceId, String sessionId) {
}
