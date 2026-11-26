package com.fastagent.service.biz.chat.resp;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * 消息流文件的一次切片读取结果（供 SSE 订阅内部使用）。
 *
 * @param pos    下次继续读的字节偏移（只落在完整行末尾，不会截断 UTF-8 字符）
 * @param events 这一批 AgentEvent 的 JSON（已补 sessionId / threadId / pos）
 * @param done   该 threadId 的事件流是否已结束（成功、失败或被停止）
 */
public record StreamPage(long pos, List<ObjectNode> events, boolean done) {
}
