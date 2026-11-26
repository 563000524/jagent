package com.fastagent.controller.agent.req;

import java.util.List;
import java.util.Map;

/**
 * 一轮对话的请求体（{@code POST /api/agent/run}）。
 *
 * <p>原生 AgentScope 事件没有 AG-UI 的 RunAgentInput 外壳，所以这里就是扁平的业务参数。
 * {@code text} 为空时后端会尝试从 {@code messages} 里取最后一条 user 消息；
 * {@code resume} 非空表示恢复被中断的那一轮（此时不带新消息）。
 */
public record RunReq(
        String threadId,
        String workspaceId,
        String modelId,
        String text,
        Map<String, Object> forwardedProps,
        List<Map<String, Object>> messages,
        List<Map<String, Object>> resume) {
}
