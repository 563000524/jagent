package com.fastagent.service.bus.agent;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

/**
 * 直接消费 HarnessAgent 的 {@link AgentEvent} 事件流 —— 不再有协议适配层。
 *
 * <p>会话历史与工作空间状态都由 AgentScope 按 {@link RuntimeContext} 维护，
 * 这里只下发本轮用户消息，不把前端历史重复喂给 agent。事件类型与字段见
 * AgentScope 官方文档「消息与事件」。
 */
public final class AgentRunner {

    private AgentRunner() {
    }

    /** 发起普通一轮，返回的 Flux 冷启动：订阅时才真正调用 agent。 */
    public static Flux<AgentEvent> start(HarnessAgent agent, String sessionId, String text,
                                         String userId, Map<String, Object> extra) {
        Msg userMsg = new UserMessage("user", TextBlock.builder().text(text).build());
        return agent.streamEvents(List.of(userMsg), context(userId, sessionId, extra));
    }

    /**
     * 带内容块的一轮：文字 + 图片（ImageBlock）等一起下发。
     * blocks 里第一个通常是 TextBlock，由 AttachmentService 组装好。
     */
    public static Flux<AgentEvent> start(HarnessAgent agent, String sessionId,
                                         List<ContentBlock> blocks,
                                         String userId, Map<String, Object> extra) {
        Msg userMsg = new UserMessage("user", blocks.toArray(ContentBlock[]::new));
        return agent.streamEvents(List.of(userMsg), context(userId, sessionId, extra));
    }

    /**
     * 恢复被 ASK 挂起的一轮：不带上一次的用户问题，只带一条含 ConfirmResult 的消息。
     *
     * <p>框架从已持久化的 agent state 中找回 pending 工具调用，按 replyId 配对后继续执行。
     * 会话 id / userId 必须与挂起时一致。
     */
    public static Flux<AgentEvent> resume(HarnessAgent agent, String sessionId, Msg resumeMsg,
                                          String userId, Map<String, Object> extra) {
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
