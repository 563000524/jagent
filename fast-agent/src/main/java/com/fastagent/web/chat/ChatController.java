package com.fastagent.web.chat;

import com.fastagent.config.GlobalExceptionHandler;
import com.fastagent.web.chat.req.RunReq;
import com.fastagent.web.chat.req.StopReq;
import com.fastagent.util.AuthSupport;
import com.fastagent.service.biz.chat.ThreadStreamStore;
import com.fastagent.service.bus.chat.ChatService;
import com.fastagent.service.bus.chat.ConfirmService;
import com.fastagent.service.bus.chat.resp.RunHandle;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * 对话入口：发起 / 读取消息流 / 停止生成。
 *
 * <p>{@code POST /run} 只做同步校验、生成 threadId、建好消息流文件就返回，
 * 推理在后台跑。原生 AgentEvent 一行一条写进
 * {@code ~/.jagent/<userId>/group/<groupId>/<sessionId>/<threadId>}，
 * 并补两个关联字段：{@code sessionId}（同一上下文窗口的多轮会话）与
 * {@code threadId}（单次提问）。
 *
 * <p>{@code POST /stream?threadId&pos} 是 SSE：从 pos 字节处把已有事件追平，再跟随新事件；
 * 每帧都带 pos（该事件之后的字节偏移），同一 threadId 可以从任意 pos 重复订阅。
 * AgentScope 自己的会话记录不受影响。
 *
 * <p>请求体：
 * <pre>
 * {
 *   "sessionId": "会话 id，空串表示新建",
 *   "groupId": "...", "modelId": "...",
 *   "text": "..."
 * }
 * </pre>
 * 校验失败时同步抛异常，由 {@link GlobalExceptionHandler} 返回 400 + JSON。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    @Autowired
    private ChatService chatService;
    @Autowired
    private ThreadStreamStore streams;
    @Autowired
    private ConfirmService confirmService;

    /**
     * 受理一轮对话（普通 JSON）：附件只带磁盘路径，不带文件字节。
     * 立即返回 sessionId / threadId，推理在后台跑。
     *
     * <p>为什么不用 multipart：界面跑在 JavaFX WebView 里，它的 FormData 一旦含 File
     * 就把整个 body 丢掉（实测服务端收到 0 字节），浏览器端上传文件在这个壳里做不到。
     * 而文件本来就已在磁盘（Ctrl+V 由 JavaFX 落盘、+ 按钮由原生文件框给路径），
     * 所以前端只回传路径，后端按路径复制到用户数据根。
     */
    @PostMapping("/run")
    public RunHandle run(@RequestBody RunReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        return chatService.startRun(body.groupId(), userId, body.sessionId(),
                body.text(), body.modelId(), body.attachments());
    }

    /** 可重复读的对话消息流：从 pos 字节处开始推 SSE，追平后继续跟随新事件 */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam String threadId,
                             @RequestParam(defaultValue = "0") long pos,
                             HttpServletRequest req) {
        return streams.stream(AuthSupport.requireUserId(req), threadId, pos);
    }

    /** 列出该会话仍待用户确认的请求（重启后靠它重建表单） */
    @PostMapping("/interrupts")
    public java.util.List<ConfirmService.Pending> interrupts(@RequestParam String groupId,
                                                             @RequestParam String sessionId,
                                                             HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        return confirmService.pending(userId, groupId, sessionId);
    }

    /** 用户决策：按 replyId 恢复被 ASK 挂起的那一轮 */
    @PostMapping("/confirm")
    public Map<String, Object> confirm(@RequestBody ConfirmReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        confirmService.confirm(userId, body.groupId(), body.sessionId(), body.threadId(),
                body.replyId(), body.decisions(), body.modelId());
        return Map.of("ok", true, "threadId", body.threadId());
    }

    public record ConfirmReq(String groupId, String sessionId, String threadId,
                             String replyId, String modelId,
                             Map<String, Map<String, Object>> decisions) {
    }

    /** 停止某会话正在进行的生成 */
    @PostMapping("/stop")
    public Map<String, Object> stop(@RequestBody StopReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        chatService.stop(body.groupId(), userId, body.sessionId());
        return Map.of("ok", true);
    }
}
