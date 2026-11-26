package com.fastagent.controller.chat.req;

/**
 * 一轮对话的请求体（{@code POST /api/chat/run}）。
 *
 * <p>扁平业务参数：
 * <ul>
 *   <li>{@code sessionId} —— 会话 id，同一会话的多轮共用同一个上下文窗口；
 *       空串表示新建会话，真实 id 由 run 接口返回。</li>
 *   <li>{@code groupId} —— 分组 id（对应 AgentScope 工作空间）。</li>
 *   <li>{@code modelId} —— 本轮模型，空串表示按会话记录 / 默认模型解析。</li>
 *   <li>{@code text} —— 本轮用户消息。</li>
 * </ul>
 * threadId 由后端生成并从 run 接口返回，前端不用传。
 */
public record RunReq(
        String sessionId,
        String groupId,
        String modelId,
        String text) {
}
