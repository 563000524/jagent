package com.fastagent.service.bus.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fastagent.service.biz.chat.ThreadStreamStore;
import com.fastagent.service.biz.group.GroupService;
import com.fastagent.service.bus.agent.AgentRunner;
import com.fastagent.service.bus.agent.AgentService;
import com.fastagent.util.AppLog;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.UserConfirmResultEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 人机确认：pending 查询 + 决策恢复。
 *
 * <p><b>唯一事实来源是 threadId 事件文件</b>，不另建状态文件：
 * <ul>
 *   <li>{@code REQUIRE_USER_CONFIRM} 由框架落盘（replyId + toolCalls）；</li>
 *   <li>用户决策落 {@code CUSTOM(confirm_result)}，框架恢复时另发 {@code USER_CONFIRM_RESULT}；</li>
 *   <li>两者按 replyId 配对，判断 pending / resolved。</li>
 * </ul>
 * 重启后扫文件即可重建，天然支持一轮多次 ASK、多 thread 并发 pending。
 */
@Service
public class ConfirmService {

    @Autowired
    private ThreadStreamStore streams;
    @Autowired
    private GroupService groups;
    @Autowired
    private AgentService agents;
    @Autowired
    private ChatService chatService;

    private final ObjectMapper mapper = new ObjectMapper();

    /** 一条待确认请求 */
    public record Pending(String threadId, String replyId, List<ToolUseBlock> toolCalls) {
    }

    /**
     * 列出该会话仍待确认的请求：扫 flow 的每个 thread 文件，
     * 每个 REQUIRE_USER_CONFIRM 若没有同 replyId 的结果就算 pending。
     */
    public List<Pending> pending(String userId, String groupId, String sessionId) {
        List<Pending> out = new ArrayList<>();
        for (ThreadStreamStore.FlowItem f : streams.flow(userId, groupId, sessionId)) {
            if (!"assistant".equals(f.kind())) {
                continue;
            }
            List<ObjectNode> events = streams.events(userId, groupId, sessionId, f.threadId());
            Set<String> answered = new LinkedHashSet<>();
            List<ObjectNode> asks = new ArrayList<>();
            for (ObjectNode n : events) {
                String type = n.path("type").asText("");
                if ("REQUIRE_USER_CONFIRM".equals(type)) {
                    asks.add(n);
                } else if ("USER_CONFIRM_RESULT".equals(type)
                        || ("CUSTOM".equals(type) && "confirm_result".equals(n.path("name").asText()))) {
                    String rid = firstReplyId(n);
                    if (!rid.isBlank()) {
                        answered.add(rid);
                    }
                }
            }
            for (ObjectNode ask : asks) {
                String replyId = ask.path("replyId").asText("");
                if (replyId.isBlank() || answered.contains(replyId)) {
                    continue;
                }
                List<ToolUseBlock> calls = new ArrayList<>();
                JsonNode arr = ask.path("toolCalls");
                if (arr.isArray()) {
                    arr.forEach(n -> {
                        try {
                            calls.add(mapper.treeToValue(n, ToolUseBlock.class));
                        } catch (Exception e) {
                            AppLog.warn("解析待确认工具调用失败: %s", e.getMessage());
                        }
                    });
                }
                if (!calls.isEmpty()) {
                    out.add(new Pending(f.threadId(), replyId, calls));
                }
            }
        }
        return out;
    }

    /**
     * 用户决策 → 恢复原 thread。
     *
     * @param decisions toolCallId -> {approved:boolean, editedArgs:Map, reason:String}
     */
    public void confirm(String userId, String groupId, String sessionId, String threadId,
                        String replyId, Map<String, Map<String, Object>> decisions,
                        String modelId) {
        Pending target = pending(userId, groupId, sessionId).stream()
                .filter(p -> p.threadId().equals(threadId) && p.replyId().equals(replyId))
                .findFirst()
                .orElse(null);
        if (target == null) {
            // 幂等：同一个 replyId 只恢复一次。重复提交（重试 / 双触发）直接成功返回，
            // 前端关掉表单即可；真正不存在的 id 也走这里，不打断用户当前操作。
            AppLog.warn("确认请求已处理或不存在，忽略本次提交: thread=%s reply=%s", threadId, replyId);
            return;
        }

        List<ConfirmResult> results = new ArrayList<>();
        for (ToolUseBlock call : target.toolCalls()) {
            Map<String, Object> d = decisions == null ? null : decisions.get(call.getId());
            if (d == null) {
                d = Map.of("approved", false, "reason", "用户未作答");
            }
            boolean approved = Boolean.TRUE.equals(d.get("approved"));
            String reason = d.get("reason") == null ? "" : d.get("reason").toString();
            if (approved) {
                Object edited = d.get("editedArgs");
                ToolUseBlock use = call;
                if (edited instanceof Map<?, ?> m) {
                    Map<String, Object> input = new HashMap<>(call.getInput() == null
                            ? Map.of() : call.getInput());
                    m.forEach((k, v) -> input.put(String.valueOf(k), v));
                    // 必须保留原始 content + state：框架在恢复执行时会校验 content 非空，
                    // 丢掉它会导致 "Schema validation error: argument \"content\" is null"，
                    // 工具调用失败 → 模型以为用户没作答 → 又发一次 ask_user（表单填两遍）。
                    use = new ToolUseBlock(call.getId(), call.getName(), input,
                            call.getContent(), call.getMetadata(), call.getState());
                }
                results.add(new ConfirmResult(true, use));
            } else {
                results.add(new ConfirmResult(false, call, null, reason));
            }
        }

        // 决策写进同一个 thread 事件流（历史回看能重建表单快照）
        Map<String, Object> value = new HashMap<>();
        value.put("replyId", replyId);
        value.put("decisions", decisions == null ? Map.of() : decisions);
        streams.confirmResult(userId, groupId, sessionId, threadId, value);

        // 恢复：删掉旧的结束标记 → 同一个 threadId 追加后续事件
        streams.reopen(userId, groupId, sessionId, threadId);

        HarnessAgent agent = agents.agentFor(userId, groupId, modelId);
        Map<String, Object> meta = new HashMap<>();
        meta.put(Msg.METADATA_CONFIRM_RESULTS, results);
        Msg resumeMsg = Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .textContent("用户已作答")
                .metadata(meta)
                .build();
        Map<String, Object> extra = Map.of(
                "groupId", groupId,
                "modelId", modelId == null ? "" : modelId);

        Flux<io.agentscope.core.event.AgentEvent> events =
                AgentRunner.resume(agent, sessionId, resumeMsg, userId, extra);
        chatService.launchResume(groupId, userId, sessionId, threadId, events);
    }

    private static String firstReplyId(ObjectNode n) {
        String rid = n.path("replyId").asText("");
        if (!rid.isBlank()) {
            return rid;
        }
        JsonNode results = n.path("value").path("replyId");
        return results.isTextual() ? results.asText() : "";
    }
}
