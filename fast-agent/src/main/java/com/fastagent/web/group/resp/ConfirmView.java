package com.fastagent.web.group.resp;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * 历史消息上挂的一次人机确认（前端据此把表单重建成只读快照或可继续作答）。
 *
 * @param toolCalls 待确认的工具调用（AgentScope 原生 ToolUseBlock JSON）
 * @param answered  用户是否已作答；false 时前端显示可交互表单
 * @param decisions 用户决策，key 是 toolCall id
 */
public record ConfirmView(String replyId, List<ObjectNode> toolCalls,
                          boolean answered, Map<String, Object> decisions) {
}
