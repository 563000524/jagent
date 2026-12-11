package com.fastagent.web.group;

import com.fastagent.web.group.req.MessagesReq;
import com.fastagent.web.group.req.SetModelReq;
import com.fastagent.web.group.resp.MessagesPage;
import com.fastagent.web.group.resp.ConfirmView;
import com.fastagent.web.group.resp.MessageView;

import com.fastagent.util.AuthSupport;
import com.fastagent.service.biz.chat.ThreadStreamStore;
import com.fastagent.service.biz.group.SessionService;
import com.fastagent.service.biz.group.GroupService;
import com.fastagent.service.bus.agent.AgentService;
import com.fastagent.util.ApiException;
import com.fastagent.entity.group.SessionInfo;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 会话接口（分组下）：列表 / 新建 / 删除 / 历史消息。
 *
 * <p>会话索引由 {@link SessionService} 维护（列表与标题）；
 * 对话正文由我们自己的「会话流水」维护（{@code group/<gid>/<sid>/}），
 * 不读 AgentScope 的 transcript。
 */
@RestController
@RequestMapping("/api/groups/{groupId}/sessions")
public class SessionController {

    /** 打开会话时默认恢复几轮（用户往上滚再继续加载） */
    private static final int DEFAULT_PAGE = 10;


    @Autowired
    private GroupService groups;
    @Autowired
    private SessionService sessions;
    @Autowired
    private AgentService agents;
    @Autowired
    private ThreadStreamStore streams;


    @PostMapping("/list")
    public List<SessionInfo> list(@PathVariable String groupId, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        groups.require(userId, groupId);
        return sessions.list(userId, groupId);
    }

    @PostMapping
    public SessionInfo create(@PathVariable String groupId, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        groups.require(userId, groupId);
        return sessions.create(userId, groupId);
    }

    @PostMapping("/{sessionId}/delete")
    public Map<String, Object> delete(@PathVariable String groupId,
                                      @PathVariable String sessionId,
                                      HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        groups.require(userId, groupId);
        // 连 agent 侧的对话状态一并清掉，否则重建同名会话还能读到旧上下文。
        // 实例缓存键带模型，所以要用该会话记的那个模型去找它
        try {
            SessionInfo info = sessions.require(userId, groupId, sessionId);
            agents.agentFor(userId, groupId, info == null ? null : info.getModelId())
                    .clearContext(userId, sessionId);
        } catch (Exception e) {
            // 状态清理失败不应阻止索引删除
        }
        sessions.delete(userId, groupId, sessionId);
        return Map.of("ok", true);
    }

    /**
     * 记录该会话使用的模型 —— 输入框下方的模型选择走这里。
     *
     * <p>记进会话索引后，下次进入该会话即恢复；传空表示清除记录、回到该用户的默认模型。
     */
    @PostMapping("/{sessionId}/model")
    public SessionInfo setModel(@PathVariable String groupId,
                                @PathVariable String sessionId,
                                @RequestBody(required = false) SetModelReq body,
                                HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        groups.require(userId, groupId);
        String modelId = body == null ? null : body.modelId();
        SessionInfo s = sessions.setModel(userId, groupId, sessionId, modelId);
        if (s == null) {
            throw new ApiException(404, "会话不存在");
        }
        return s;
    }

    /**
     * 会话级记录：该会话的历史，<b>从最新往旧分页</b>。
     *
     * <p>打开会话只取最后若干轮（默认 10），用户往上滚再取更早的一页 —— 长会话不必
     * 每次把整段历史都解析一遍。顺序的唯一来源是会话目录里的 {@code flow.txt}：
     * 一行一次「发言」（{@code threadId + kind + createdAt}），提问与回答各占一行，
     * 按 append 顺序读出来就是瀑布流。
     *
     * <p>正文与思考都从那个 threadId 自己的事件文件投影（回答来自 {@code TEXT_BLOCK_DELTA}、
     * 思考来自 {@code THINKING_BLOCK_DELTA}），与流式期间看到的是同一份口径；
     * 文件与用量也在同一份文件里，投影时顺手带出来。
     */
    @PostMapping("/{sessionId}/messages")
    public MessagesPage messages(@PathVariable String groupId,
                                 @PathVariable String sessionId,
                                 @RequestBody(required = false) MessagesReq body,
                                 HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        groups.require(userId, groupId);
        String before = body == null ? null : body.before();
        int limit = body == null || body.limit() == null ? DEFAULT_PAGE : body.limit();

        ThreadStreamStore.HistoryPage page = streams.history(userId, groupId, sessionId, before, limit);
        return new MessagesPage(fromItems(page.items()), page.hasMore(), page.count(), page.before());
    }

    /** 流水投影 → 聊天气泡：一条提问一个气泡、一条回答一个气泡（文件挂在回答上） */
    private static List<MessageView> fromItems(List<ThreadStreamStore.Item> items) {
        List<MessageView> out = new ArrayList<>();
        for (ThreadStreamStore.Item it : items) {
            if ("user".equals(it.role())) {
                out.add(new MessageView("user", it.text(), "", it.createdAt(),
                        0, 0, 0, 0L, List.of(), List.of(), List.of(), it.threadId()));
                continue;
            }
            out.add(new MessageView("assistant", it.text(), it.reasoning(), it.createdAt(),
                    it.inputTokens(), it.outputTokens(), it.totalTokens(), it.durationMs(),
                    it.files(), it.widgets(), it.confirmations().stream()
                            .map(c -> new ConfirmView(c.replyId(), c.toolCalls(), c.answered(), c.decisions()))
                            .toList(), it.threadId()));
        }
        return out;
    }
}
