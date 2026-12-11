package com.fastagent.web.group.resp;

import java.util.List;
import java.util.Map;

/**
 * 历史消息上挂的一次人机确认（前端据此把表单重建成只读快照或可继续作答）。
 *
 * <p>toolCalls 必须是纯 Map/List/标量，不能是 Jackson2 的 ObjectNode：
 * Spring Boot 4 用 Jackson3 序列化 HTTP 响应，不认识 Jackson2 节点，会把它当普通
 * JavaBean 反射，展开成 array/bigDecimal/nodeType… 一堆 getter，丢掉 name/input/id，
 * 前端就显示成「模型请求执行工具 {} / 拒绝」。
 *
 * @param toolCalls 待确认的工具调用（{id,name,input} 的纯 Map）
 * @param answered  用户是否已作答；false 时前端显示可交互表单
 * @param decisions 用户决策，key 是 toolCall id
 */
public record ConfirmView(String replyId, List<Map<String, Object>> toolCalls,
                          boolean answered, Map<String, Object> decisions) {
}
