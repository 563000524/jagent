package com.fastagent.service.agent;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

/**
 * 直接消费 HarnessAgent 的 {@link AgentEvent} 事件流 —— 不再有协议适配层。
 *
 * <p>两类调用共用同一个 {@link RuntimeContext}（userId / sessionId + 业务参数），
 * 会话历史与工作空间状态都由 AgentScope 自己维护，这里只负责：
 * <ol>
 *   <li>普通轮：只下发本轮用户消息，不把前端历史重复喂给 agent；</li>
 *   <li>恢复轮：不带新正文，把用户对 {@code REQUIRE_USER_CONFIRM} 的答复
 *       以 {@code Msg.METADATA_CONFIRM_RESULTS} 回灌，核心层从挂起处继续。</li>
 * </ol>
 *
 * <p>事件类型与字段见 AgentScope 官方文档「消息与事件」。
 */
public final class AgentRunner {

    private AgentRunner() {
    }

    /** 发起普通一轮，返回的 Flux 冷启动：订阅时才真正调用 agent。 */
    public static Flux<AgentEvent> start(HarnessAgent agent, String sessionId, String text,
                                         String userId, Map<String, Object> extra) {
        Msg userMsg = new UserMessage("user", text);
        return agent.streamEvents(List.of(userMsg), context(userId, sessionId, extra));
    }

    /**
     * 恢复被 {@code REQUIRE_USER_CONFIRM} 挂起的那一轮。
     *
     * <p>核心层只认消息元数据里的 {@code List<ConfirmResult>}；事件
     * {@code USER_CONFIRM_RESULT} 由核心层在进入恢复流程时自己发出，不需要我们构造。
     */
    public static Flux<AgentEvent> resume(HarnessAgent agent, String sessionId, String userId,
                                          Map<String, Object> extra, List<ConfirmResult> results) {
        Msg resumeMsg = Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .textContent(results.stream().anyMatch(ConfirmResult::isConfirmed) ? "approved" : "denied")
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, List.copyOf(results)))
                .build();
        return agent.streamEvents(List.of(resumeMsg), context(userId, sessionId, extra));
    }

    private static RuntimeContext context(String userId, String sessionId,
                                          Map<String, Object> extra) {
        RuntimeContext.Builder ctx = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId);
        if (extra != null) {
            extra.forEach(ctx::put);
        }
        return ctx.build();
    }
}
