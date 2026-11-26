package com.fastagent.service.bus.agent;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import com.fastagent.constant.AppConstants;
import com.fastagent.web.group.resp.MessageView;
import com.fastagent.entity.group.SessionInfo;
import com.fastagent.service.biz.group.SessionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.transcript.FilesystemTranscriptStore;
import io.agentscope.harness.agent.transcript.ObjectStoreTranscriptStore;
import io.agentscope.harness.agent.transcript.TranscriptRef;
import io.agentscope.harness.agent.transcript.TranscriptStore;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 会话历史的「投影」服务：把 AgentScope 落盘的 transcript 事件流还原成聊天气泡。
 *
 * <p>为什么不直接读 {@code AgentState}：上下文会在 40 条时压缩到 12 条，
 * 用户回看历史时早期提问会消失。transcript（{@code events/*.jsonl}）是 append-only 的
 * 全量事件日志，压缩也不会丢，才是「完整对话」的可靠来源。
 *
 * <p>事件格式（实测 2.0.4）：
 * <pre>
 * {"type":"message","id":"...","parentId":"...","timestamp":1791430192.914,
 *  "role":"USER","content":"..."}
 * {"type":"tool_use",...}
 * {"type":"tool_result",...}
 * </pre>
 * 这里只投影 {@code message} 事件，工具调用与结果不进气泡（流式展示时也没有它们）；
 * 同一轮里模型可能输出多段 ASSISTANT（中间夹工具），按连续同角色合并成一条，
 * 与前端流式期间「一条回答」的口径一致。
 *
 * <p>读取走 AgentScope 自己的 {@link TranscriptStore}，不手工拼路径：
 * 构建 agent 时显式设了 {@code transcriptTenant("agents")}，而本地文件系统模式下
 * harness 用的是 {@link ObjectStoreTranscriptStore}（经工作空间 overlay 解析路径），
 * 直接用它的 {@code listSegments/readSegment} 才能保证「读到的正是写进去的那份」。
 */
@Service
public class TranscriptProjectionService {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private AgentService agents;
    @Autowired
    private SessionService sessions;


    /**
     * 取某会话的全量历史；没有 transcript（老数据 / 还没对话）时返回空列表。
     *
     * <p>调用方据此决定是否回退到 {@code AgentState.getContext()}：
     * 有日志就用日志，没有才用状态里那截压缩后的上下文。
     */
    public List<MessageView> messages(String userId, String groupId, String sessionId) {
        SessionInfo info = sessions.require(userId, groupId, sessionId);
        HarnessAgent agent = agents.agentFor(userId, groupId,
                info == null ? null : info.getModelId(), info != null && info.isFullAccess());

        RuntimeContext rc = RuntimeContext.builder()
                .userId(userId)
                .sessionId(sessionId)
                .put("groupId", groupId)
                .put("modelId", info == null || info.getModelId() == null ? "" : info.getModelId())
                .build();

        TranscriptStore store = storeFor(agent, rc, userId, groupId);
        TranscriptRef ref = new TranscriptRef(AppConstants.TRANSCRIPT_TENANT, "ws-" + groupId, sessionId);
        List<TranscriptStore.SegmentInfo> segments;
        try {
            segments = new ArrayList<>(store.listSegments(ref));
        } catch (RuntimeException e) {
            AppLog.warn("读取会话 transcript 段列表失败: workspace=%s session=%s %s",
                    groupId, sessionId, e.getMessage());
            return List.of();
        }
        // 段名形如 0-7-xxx.jsonl；按起始序号排，避免文件系统返回顺序不稳定
        segments.sort(Comparator.comparingLong(TranscriptStore.SegmentInfo::seqStart)
                .thenComparing(TranscriptStore.SegmentInfo::key));

        List<MessageView> out = new ArrayList<>();
        for (TranscriptStore.SegmentInfo seg : segments) {
            appendSegment(store, seg, out);
        }
        return out;
    }

    private TranscriptStore storeFor(HarnessAgent agent, RuntimeContext rc,
                                     String userId, String groupId) {
        WorkspaceManager wm = agent == null ? null : agent.getWorkspaceManager();
        if (wm != null && wm.getFilesystem() != null) {
            // 本项目给 agent 挂了 LocalFilesystemSpec，所以运行时实际用的就是这一类
            return new ObjectStoreTranscriptStore(wm.getFilesystem()).withRuntimeContext(rc);
        }
        // 兜底：未挂文件系统时 harness 自己会建 FilesystemTranscriptStore，路径同它。
        // transcript 跟着 AgentScope 数据空间走（按用户隔离），不是分组的 group/。
        Path root = wm == null ? UserPaths.of(userId).workspaceDir() : wm.getWorkspace();
        return new FilesystemTranscriptStore(root.resolve(".agentscope/transcripts"));
    }

    private void appendSegment(TranscriptStore store, TranscriptStore.SegmentInfo seg,
                               List<MessageView> out) {
        try (InputStream in = store.readSegment(seg.key());
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode ev;
                try {
                    ev = JSON.readTree(line);
                } catch (IOException e) {
                    // 正在写入的段最后一行可能只有半截，跳过即可，不影响前面已落盘的内容
                    continue;
                }
                if (ev == null || !"message".equals(ev.path("type").asText())) {
                    continue;
                }
                String role = roleOf(ev.path("role").asText());
                if (role == null) {
                    continue;
                }
                String content = ev.path("content").asText("");
                if (content.isBlank()) {
                    continue;
                }
                // 文件不在这里挂：transcript 里只有消息，文件由会话接口按轮次从事件流补上
                MessageView v = new MessageView(role, content, "", timestampOf(ev), 0, 0, 0, 0L, List.of());
                MessageView last = out.isEmpty() ? null : out.get(out.size() - 1);
                if (last != null && "assistant".equals(last.role()) && "assistant".equals(role)) {
                    out.set(out.size() - 1, last.merge(v));
                } else {
                    out.add(v);
                }
            }
        } catch (IOException | RuntimeException e) {
            AppLog.warn("读取 transcript 段失败: %s %s", seg.key(), e.getMessage());
        }
    }

    private static String roleOf(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.toUpperCase()) {
            case "USER" -> "user";
            case "ASSISTANT" -> "assistant";
            case "SYSTEM" -> "system";
            default -> null;
        };
    }

    /** 事件里是 epoch 秒（带小数），转成和 AgentState 消息一致的可读时间串 */
    private static String timestampOf(JsonNode ev) {
        JsonNode ts = ev.get("timestamp");
        if (ts == null || !ts.isNumber()) {
            return "";
        }
        return Instant.ofEpochMilli(Math.round(ts.asDouble() * 1000)).toString();
    }
}
