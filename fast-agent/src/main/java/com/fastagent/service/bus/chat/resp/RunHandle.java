package com.fastagent.service.bus.chat.resp;

/**
 * run 接口的同步返回值。
 *
 * @param sessionId 会话 id（新建会话时这里就是后端生成的真实 id）
 * @param threadId  本次提问 id（后端生成）
 */
public record RunHandle(String sessionId, String threadId) {
}
