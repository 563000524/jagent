package com.fastagent.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fastagent.AppLog;
import com.fastagent.config.GlobalExceptionHandler;
import com.fastagent.controller.agent.req.RunReq;
import com.fastagent.service.auth.AuthSupport;
import com.fastagent.service.chat.ChatService;
import com.fastagent.util.JsonFiles;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.CustomEvent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 对话入口 —— 项目唯一的 SSE 通道。
 *
 * <p>推给前端的就是 AgentScope 原生 {@link AgentEvent}：事件 JSON 的 {@code type}
 * 是 {@code AGENT_START} / {@code TEXT_BLOCK_DELTA} / {@code TOOL_CALL_START} /
 * {@code REQUIRE_USER_CONFIRM} / {@code AGENT_END} …，没有中间协议转换。
 * 序列化直接用事件类自带的 Jackson 注解（{@code @JsonTypeInfo(property="type")}），
 * 再补一个 {@code sessionId} 作为传输关联字段 —— 原生事件除 AGENT_START 外不带会话 id，
 * 而同一用户可能同时跑多个会话，前端必须能认出每个事件属于哪一轮。
 *
 * <p>请求体（不再有 AG-UI 的 RunAgentInput / forwardedProps 形态）：
 * <pre>
 * {
 *   "threadId": "会话 id",
 *   "workspaceId": "...", "modelId": "...",
 *   "text": "...",                                  // 普通轮
 *   "resume": [{"interruptId":"...", "status":"resolved|cancelled", "payload":{...}}]  // 恢复轮
 * }
 * </pre>
 * 校验失败时同步抛异常，由 {@link GlobalExceptionHandler} 返回 400 + JSON。
 */
@RestController
@RequestMapping("/api/agent")
public class AgentEventController {

    private final ChatService chatService;
    private final ObjectMapper mapper = JsonFiles.reader();

    public AgentEventController(ChatService chatService) {
        this.chatService = chatService;
    }

    /** 发起一轮对话（或恢复被中断的那一轮），事件以 SSE 流式返回。 */
    @PostMapping(value = "/run", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter run(@RequestBody RunReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);

        String sessionId = body.threadId();
        Map<String, Object> props = body.forwardedProps() == null ? Map.of() : body.forwardedProps();
        String workspaceId = firstNonNull(body.workspaceId(), str(props.get("workspaceId")));
        String modelId = firstNonNull(body.modelId(), str(props.get("modelId")));
        String text = body.text();
        if (text == null || text.isBlank()) {
            text = lastUserText(body.messages());
        }
        List<Map<String, Object>> resume = resumes(body.resume());

        // 0L = 不超时。Spring 默认 30s 会强制断开长回答。
        SseEmitter emitter = new SseEmitter(0L);
        // 后续事件没有 sessionId，按本轮实际会话（AGENT_START 里给的那个）对齐
        AtomicReference<String> sid = new AtomicReference<>(sessionId);

        // 校验与准备同步完成，失败直接抛给 GlobalExceptionHandler
        Flux<AgentEvent> events = resume.isEmpty()
                ? chatService.startRun(workspaceId, userId, sessionId, text, modelId)
                : chatService.startResume(workspaceId, userId, sessionId, modelId, resume);

        Disposable disposable = events.subscribe(
                ev -> {
                    // 子 agent 转发的 AGENT_START 带 source，它的 sessionId 不是本轮会话
                    if (ev instanceof AgentStartEvent start
                            && start.getSessionId() != null
                            && (ev.getSource() == null || ev.getSource().isBlank())) {
                        sid.set(start.getSessionId());
                    }
                    send(emitter, ev, sid.get());
                },
                err -> {
                    AppLog.error(err, "AgentScope 事件流异常: session=%s", sid.get());
                    sendErrorFrame(emitter, sid.get(), err);
                    emitter.complete();
                },
                emitter::complete);

        // 前端断开 / 切会话 / 点停止时释放订阅，让 agent 停止继续推理
        emitter.onCompletion(disposable::dispose);
        emitter.onError(e -> {
            AppLog.warn("SSE 连接异常: %s", e.getMessage());
            disposable.dispose();
        });
        emitter.onTimeout(emitter::complete);
        return emitter;
    }

    // ---------- 内部 ----------

    /** 原生事件 → 一帧 SSE。sessionId 是传输层补的关联字段，其余全是 AgentScope 事件自己的字段。 */
    private void send(SseEmitter emitter, AgentEvent ev, String sessionId) {
        try {
            ObjectNode node = (ObjectNode) mapper.valueToTree(ev);
            if (sessionId != null && !sessionId.isBlank()) {
                node.put("sessionId", sessionId);
            }
            // TEXT_PLAIN 必须保留：交给 SseEmitter 补 data:，避免 JSON 字符串被再套一层引号
            emitter.send(SseEmitter.event().data(mapper.writeValueAsString(node), MediaType.TEXT_PLAIN));
        } catch (Exception e) {
            AppLog.warn("事件推送失败（事件=%s）: %s", ev.getType(), e.getMessage());
        }
    }

    /** 流本身异常时补一帧 CUSTOM(stream_error)，让前端能收尾（事件类型仍是原生 CUSTOM）。 */
    private void sendErrorFrame(SseEmitter emitter, String sessionId, Throwable err) {
        String message = err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage();
        send(emitter, new CustomEvent("stream_error", Map.of("message", message)), sessionId);
    }

    private static String lastUserText(Object messages) {
        if (!(messages instanceof List<?> list)) {
            return null;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) instanceof Map<?, ?> m && "user".equals(str(m.get("role")))) {
                String t = textOf(m.get("content"));
                if (t != null && !t.isBlank()) {
                    return t;
                }
            }
        }
        return null;
    }

    private static String textOf(Object content) {
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof Map<?, ?> m) {
            String t = str(m.get("text"));
            return t != null ? t : str(m.get("content"));
        }
        if (content instanceof List<?> blocks) {
            StringBuilder sb = new StringBuilder();
            for (Object b : blocks) {
                String t = textOf(b);
                if (t != null) {
                    sb.append(t);
                }
            }
            return sb.isEmpty() ? null : sb.toString();
        }
        return null;
    }

    private static List<Map<String, Object>> resumes(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m && str(m.get("interruptId")) != null) {
                out.add(castMap(m));
            }
        }
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String firstNonNull(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private static Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
