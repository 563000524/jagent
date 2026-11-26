package com.fastagent.controller.workspace;

import com.fastagent.controller.workspace.req.SetFullAccessReq;
import com.fastagent.controller.workspace.req.SetModelReq;
import com.fastagent.controller.workspace.resp.MessageView;
import com.fastagent.entity.workspace.Workspace;

import com.fastagent.service.agent.AgentService;
import com.fastagent.service.auth.AuthSupport;
import com.fastagent.service.common.ApiException;
import com.fastagent.entity.workspace.SessionInfo;
import com.fastagent.service.workspace.SessionService;
import com.fastagent.service.workspace.WorkspaceService;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.HarnessAgent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 会话接口（工作空间下）：列表 / 新建 / 删除 / 会话级记录。
 *
 * <p>会话索引由 {@link SessionService} 维护（列表与标题）；
 * 对话正文由 AgentScope 按 {@code (userId, sessionId)} 持久化，
 * 这里通过 HarnessAgent 内部的 ReActAgent 取回。
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/sessions")
public class SessionController {

    private final WorkspaceService workspaces;
    private final SessionService sessions;
    private final AgentService agents;

    public SessionController(WorkspaceService workspaces, SessionService sessions, AgentService agents) {
        this.workspaces = workspaces;
        this.sessions = sessions;
        this.agents = agents;
    }

    @GetMapping
    public List<SessionInfo> list(@PathVariable String workspaceId, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        workspaces.require(userId, workspaceId);
        return sessions.list(userId, workspaceId);
    }

    @PostMapping
    public SessionInfo create(@PathVariable String workspaceId, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        workspaces.require(userId, workspaceId);
        return sessions.create(userId, workspaceId);
    }

    @DeleteMapping("/{sessionId}")
    public Map<String, Object> delete(@PathVariable String workspaceId,
                                      @PathVariable String sessionId,
                                      HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        workspaces.require(userId, workspaceId);
        // 连 agent 侧的对话状态一并清掉，否则重建同名会话还能读到旧上下文。
        // 实例缓存键带模型，所以要用该会话记的那个模型去找它
        try {
            SessionInfo info = sessions.require(userId, workspaceId, sessionId);
            agents.agentFor(userId, workspaceId, info == null ? null : info.getModelId(),
                            info != null && info.isFullAccess())
                    .clearContext(userId, sessionId);
        } catch (Exception e) {
            // 状态清理失败不应阻止索引删除
        }
        sessions.delete(userId, workspaceId, sessionId);
        return Map.of("ok", true);
    }

    /**
     * 记录该会话使用的模型 —— 输入框下方的模型选择走这里。
     *
     * <p>记进会话索引后，下次进入该会话即恢复；传空表示清除记录、回到该用户的默认模型。
     */
    @PostMapping("/{sessionId}/model")
    public SessionInfo setModel(@PathVariable String workspaceId,
                                @PathVariable String sessionId,
                                @RequestBody(required = false) SetModelReq body,
                                HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        workspaces.require(userId, workspaceId);
        String modelId = body == null ? null : body.modelId();
        SessionInfo s = sessions.setModel(userId, workspaceId, sessionId, modelId);
        if (s == null) {
            throw new ApiException(404, "会话不存在");
        }
        return s;
    }

    /**
     * 记录该会话是否「允许完全访问」—— 输入区模型选择旁边那个勾选框走这里。
     *
     * <p>开启后：所有工具不再弹授权确认、且模型不能再向用户提问（ask_user 工具被摘掉）。
     */
    @PostMapping("/{sessionId}/full-access")
    public SessionInfo setFullAccess(@PathVariable String workspaceId,
                                     @PathVariable String sessionId,
                                     @RequestBody(required = false) SetFullAccessReq body,
                                     HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        workspaces.require(userId, workspaceId);
        boolean fullAccess = body != null && Boolean.TRUE.equals(body.fullAccess());
        SessionInfo s = sessions.setFullAccess(userId, workspaceId, sessionId, fullAccess);
        if (s == null) {
            throw new ApiException(404, "会话不存在");
        }
        return s;
    }

    /** 会话级记录：该会话的完整对话 */
    @GetMapping("/{sessionId}/messages")
    public List<MessageView> messages(@PathVariable String workspaceId,
                                      @PathVariable String sessionId,
                                      HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        workspaces.require(userId, workspaceId);

        List<MessageView> out = new ArrayList<>();
        // 对话状态按 (userId, sessionId) 存在工作空间里，与模型无关；
        // 但实例缓存键带模型（与完全访问开关），所以按该会话记的那套去找实例 ——
        // 找错了会白建一个 agent（状态是共享的，读上下文不受影响）
        SessionInfo info = sessions.require(userId, workspaceId, sessionId);
        HarnessAgent agent = agents.agentFor(userId, workspaceId,
                info == null ? null : info.getModelId(), info != null && info.isFullAccess());
        AgentState state = agent.getDelegate().getAgentState(userId, sessionId);
        if (state == null || state.getContext() == null) {
            return out;
        }
        for (Msg m : state.getContext()) {
            // 上下文压缩后，AgentScope 会把摘要作为一条合成的 USER 消息插在上下文最前面。
            // 它不是用户说过的话：照原样返回，界面上就会出现「一段模型写的摘要顶掉了
            // 用户自己的提问」，而真正被压缩掉的早期提问反倒不见了。
            // 换成一句系统提示，至少让「早先的消息为什么不在」有个解释。
            if (MessageView.COMPACTION_SUMMARY.equals(m.getName())) {
                out.add(MessageView.notice("较早的对话已压缩为摘要，这里只保留最近若干条；"
                        + "完整记录：" + compactedLog(userId, workspaceId, sessionId)));
                continue;
            }
            MessageView v = MessageView.of(m);
            if (v == null || v.content() == null || v.content().isBlank()) {
                continue;
            }
            // 一轮对话在上下文里是「多条 ASSISTANT + 中间的 TOOL」：模型输出一段 →
            // 调工具 → 再输出一段。把连续的 ASSISTANT 合并成一条，
            // 否则界面上一条回答会显示成好几个气泡（流式时却是拼成一条，两边不一致）。
            MessageView last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && "assistant".equals(last.role()) && "assistant".equals(v.role())) {
                out.set(out.size() - 1, last.merge(v));
            } else {
                out.add(v);
            }
        }
        return out;
    }

    /**
     * 压缩时被归档的完整会话记录，路径相对工作空间下的 {@code .jagentspace}。
     *
     * <p>压缩那一刻 AgentScope 会把压缩前的完整历史另存一份（摘要正文里也是这么说的），
     * 落点就是 {@code <userId>/agents/ws-<workspaceId>/sessions/<sessionId>.jsonl}
     * （见 {@link com.fastagent.entity.workspace.Workspace} 顶部注释）。这里按同一规则拼一个
     * 相对路径给用户，至少让他知道被压缩掉的那段对话去哪找。
     */
    private static String compactedLog(String userId, String workspaceId, String sessionId) {
        return ".jagentspace/" + userId + "/agents/ws-" + workspaceId
                + "/sessions/" + sessionId + ".jsonl";
    }
}
