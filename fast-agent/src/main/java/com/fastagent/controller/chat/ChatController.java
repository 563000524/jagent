package com.fastagent.controller.chat;

import com.fastagent.controller.agent.AgentEventController;

import com.fastagent.controller.agent.AgentEventController;
import com.fastagent.controller.chat.req.StopReq;
import com.fastagent.service.auth.AuthSupport;
import com.fastagent.service.chat.ChatService;
import com.fastagent.entity.chat.StreamState;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 对话的辅助接口：停止生成、状态快照。
 *
 * <p><b>对话本身不在这里</b>：推理由 AgentScope 的 HarnessAgent 完成，原生事件流的入口是
 * {@link AgentEventController}（{@code POST /api/agent/run}）。
 * 本控制器只补事件通道之外的两件事：
 * <ul>
 *   <li>{@code /stop} —— 停止按钮，转发到 AgentScope 的 per-session interrupt；</li>
 *   <li>{@code /snapshot} —— 状态快照，事件通道失效时的轮询兜底，也是切回老会话时
 *       恢复「待答复的中断表单」的依据。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /** 停止某会话正在进行的生成 */
    @PostMapping("/stop")
    public Map<String, Object> stop(@RequestBody StopReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        chatService.stop(body.workspaceId(), userId, body.sessionId());
        return Map.of("ok", true);
    }

    /** 状态快照，前端轮询兜底用 */
    @GetMapping("/snapshot")
    public StreamState snapshot(@RequestParam String workspaceId, @RequestParam String sessionId,
                                HttpServletRequest req) {
        return chatService.snapshot(AuthSupport.requireUserId(req), workspaceId, sessionId);
    }
}
