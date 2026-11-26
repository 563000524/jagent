package com.fastagent.web.group;

import com.fastagent.constant.AppConstants;
import com.fastagent.web.group.req.SetModelReq;
import com.fastagent.web.group.resp.MessageView;

import com.fastagent.util.AuthSupport;
import com.fastagent.service.biz.chat.ThreadStreamStore;
import com.fastagent.service.biz.group.SessionService;
import com.fastagent.service.biz.group.GroupService;
import com.fastagent.service.bus.agent.AgentService;
import com.fastagent.service.bus.agent.TranscriptProjectionService;
import com.fastagent.util.ApiException;
import com.fastagent.entity.file.FileView;
import com.fastagent.entity.group.SessionInfo;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.HarnessAgent;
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
 * 会话接口（分组下）：列表 / 新建 / 删除 / 会话级记录。
 *
 * <p>会话索引由 {@link SessionService} 维护（列表与标题）；
 * 对话正文由 AgentScope 按 {@code (userId, sessionId)} 持久化，
 * 这里通过 HarnessAgent 内部的 ReActAgent 取回。
 */
@RestController
@RequestMapping("/api/groups/{groupId}/sessions")
public class SessionController {

    @Autowired
    private GroupService groups;
    @Autowired
    private SessionService sessions;
    @Autowired
    private AgentService agents;
    @Autowired
    private TranscriptProjectionService transcript;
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
            agents.agentFor(userId, groupId, info == null ? null : info.getModelId(),
                            info != null && info.isFullAccess())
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
     * 会话级记录：该会话的完整对话。
     *
     * <p>优先读 transcript（events/*.jsonl）—— 它是 append-only 的全量事件日志，
     * 上下文压缩也不会丢早期提问。只有还没有 transcript 的老会话才回退到 AgentState。
     *
     * <p>每条回答下面挂上「那一轮相关的文件」：轮次以 threadId 的时间戳顺序为准，
     * 事件流是唯一来源，不另存索引。
     */
    @PostMapping("/{sessionId}/messages")
    public List<MessageView> messages(@PathVariable String groupId,
                                      @PathVariable String sessionId,
                                      HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        groups.require(userId, groupId);
        List<MessageView> fromLog = transcript.messages(userId, groupId, sessionId);
        return attachFiles(userId, groupId, sessionId,
                fromLog.isEmpty() ? fromAgentState(userId, groupId, sessionId) : fromLog);
    }

    /**
     * 按轮次把文件挂到回答上。
     *
     * <p>轮次口径：每条「用户提问」开启一轮，其后的第一条回答就是这一轮的回答；
     * 第 N 轮对应会话目录下第 N 个 thread 文件（threadId 是时间戳，文件名排序即时间序）。
     * 压缩摘要那类系统提示不是提问，不计轮次。
     *
     * <p>数量对不上时不硬凑（例如早期会话没有事件文件）：多出来的轮次没有文件，
     * 多出来的文件也不会挂到别的回答下面 —— 宁缺勿错。
     */
    private List<MessageView> attachFiles(String userId, String groupId, String sessionId,
                                          List<MessageView> views) {
        List<ThreadStreamStore.Round> rounds = streams.filesByRound(userId, groupId, sessionId);
        if (rounds.isEmpty() || views == null || views.isEmpty()) {
            return views;
        }
        List<MessageView> out = new ArrayList<>(views);
        int round = 0;
        for (int i = 0; i < out.size() && round < rounds.size(); i++) {
            if (!"user".equals(out.get(i).role())) {
                continue;
            }
            List<FileView> files = rounds.get(round++).files();
            if (files.isEmpty()) {
                continue;
            }
            for (int j = i + 1; j < out.size(); j++) {
                if ("assistant".equals(out.get(j).role())) {
                    out.set(j, out.get(j).withFiles(files));
                    break;
                }
            }
        }
        return out;
    }

    /** 老会话兜底：从压缩后的 AgentState 上下文里取（早期消息可能已被摘要替代） */
    private List<MessageView> fromAgentState(String userId, String groupId, String sessionId) {
        List<MessageView> out = new ArrayList<>();
        // 对话状态按 (userId, sessionId) 存在 AgentScope 数据空间里，与模型无关；
        // 但实例缓存键带模型（与完全访问开关），所以按该会话记的那套去找实例 ——
        // 找错了会白建一个 agent（状态是共享的，读上下文不受影响）
        SessionInfo info = sessions.require(userId, groupId, sessionId);
        HarnessAgent agent = agents.agentFor(userId, groupId,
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
            if (AppConstants.COMPACTION_SUMMARY.equals(m.getName())) {
                out.add(MessageView.notice("较早的对话已压缩为摘要，这里只保留最近若干条；"
                        + "完整记录见分组目录下的 " + transcriptLog(groupId, sessionId)));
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

    /** transcript 事件日志目录，相对 AgentScope 数据空间（用于提示用户完整记录在哪） */
    private static String transcriptLog(String groupId, String sessionId) {
        return AppConstants.TRANSCRIPT_TENANT + "/ws-" + groupId
                + "/" + sessionId + "/events/";
    }
}
