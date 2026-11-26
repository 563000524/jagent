package com.fastagent.web.chat.req;

/** 停止某会话的生成。 */
public record StopReq(String groupId, String sessionId) {
}
