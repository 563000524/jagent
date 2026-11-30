package com.fastagent.service.external.tool;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 任务板：{@code task_create / task_get / task_update / task_list}。
 *
 * <p>落盘于 {@code ~/.jagent/<userId>/tasks.json}，按用户隔离。多步任务的进度就记在这里，
 * 模型自己维护；界面暂不渲染（属下一步）。
 *
 * <p>与 harness 的 {@code task_list}/{@code task_output} <b>不是一回事</b>：那两个是
 * 「后台异步任务」，这里是人写的待办清单。两条命名各自独立，别合并。
 */
@Component
public class TaskBoardTool {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();

    private Object lock(String userId) {
        return LOCKS.computeIfAbsent(userId, k -> new Object());
    }

    private Path file(String userId) {
        return UserPaths.of(userId).root().resolve("tasks.json");
    }

    private ObjectNode read(String userId) {
        Path f = file(userId);
        if (!Files.exists(f)) {
            ObjectNode empty = JSON.createObjectNode();
            empty.set("tasks", JSON.createArrayNode());
            empty.put("nextId", 1);
            return empty;
        }
        try {
            JsonNode n = JSON.readTree(Files.readString(f));
            return n.isObject() ? (ObjectNode) n : JSON.createObjectNode();
        } catch (Exception e) {
            AppLog.warn("读取任务板失败: %s", e.getMessage());
            ObjectNode empty = JSON.createObjectNode();
            empty.set("tasks", JSON.createArrayNode());
            empty.put("nextId", 1);
            return empty;
        }
    }

    private void write(String userId, ObjectNode root) {
        try {
            Path f = file(userId);
            Files.createDirectories(f.getParent());
            Files.writeString(f, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        } catch (Exception e) {
            AppLog.error(e, "写入任务板失败: %s", e.getMessage());
        }
    }

    private static ObjectNode find(ObjectNode root, String id) {
        for (JsonNode t : root.withArray("tasks")) {
            if (id.equals(t.path("id").asText())) {
                return (ObjectNode) t;
            }
        }
        return null;
    }

    @Tool(name = "todo_create", description = """
            新建一条任务（待办）。多步任务开工前先登记，执行中逐条更新状态，
            用户就能看到进度。返回新建任务的 id。""")
    public String create(
            RuntimeContext ctx,
            @ToolParam(name = "subject", required = true, description = "任务标题，祈使句，如「补充登录页表单校验」")
            String subject,
            @ToolParam(name = "description", required = false, description = "详细说明与验收标准")
            String description,
            @ToolParam(name = "activeForm", required = false, description = "进行中时显示的说法，如「正在补充表单校验」")
            String activeForm) {
        String userId = ctx == null ? null : ctx.getUserId();
        if (userId == null || userId.isBlank()) {
            return "无法确定用户";
        }
        synchronized (lock(userId)) {
            ObjectNode root = read(userId);
            int next = root.path("nextId").asInt(1);
            ObjectNode t = JSON.createObjectNode();
            String id = String.valueOf(next);
            t.put("id", id);
            t.put("subject", subject == null ? "" : subject);
            t.put("description", description == null ? "" : description);
            t.put("activeForm", activeForm == null ? "" : activeForm);
            t.put("status", "pending");
            t.put("updatedAt", System.currentTimeMillis());
            root.withArray("tasks").add(t);
            root.put("nextId", next + 1);
            write(userId, root);
            return "已创建任务 #" + id + "：" + subject;
        }
    }

    @Tool(name = "todo_get", description = "按 id 查看一条任务的完整内容。")
    public String get(
            RuntimeContext ctx,
            @ToolParam(name = "taskId", required = true, description = "任务 id（task_create 返回的数字）")
            String taskId) {
        String userId = ctx == null ? null : ctx.getUserId();
        if (userId == null || userId.isBlank()) {
            return "无法确定用户";
        }
        synchronized (lock(userId)) {
            ObjectNode root = read(userId);
            ObjectNode t = find(root, taskId);
            if (t == null) {
                return "没有 id 为 " + taskId + " 的任务";
            }
            return t.toPrettyString();
        }
    }

    @Tool(name = "todo_update", description = """
            更新任务：改状态（pending / in_progress / completed / deleted）、标题、说明，
            或补充 blockedBy / blocks 依赖（传任务 id 数组，与已有值合并）。""")
    public String update(
            RuntimeContext ctx,
            @ToolParam(name = "taskId", required = true, description = "任务 id")
            String taskId,
            @ToolParam(name = "status", required = false, description = "pending / in_progress / completed / deleted")
            String status,
            @ToolParam(name = "subject", required = false, description = "新的标题")
            String subject,
            @ToolParam(name = "description", required = false, description = "新的说明")
            String description,
            @ToolParam(name = "activeForm", required = false, description = "新的进行中文案")
            String activeForm,
            @ToolParam(name = "owner", required = false, description = "负责人")
            String owner) {
        String userId = ctx == null ? null : ctx.getUserId();
        if (userId == null || userId.isBlank()) {
            return "无法确定用户";
        }
        synchronized (lock(userId)) {
            ObjectNode root = read(userId);
            ObjectNode t = find(root, taskId);
            if (t == null) {
                return "没有 id 为 " + taskId + " 的任务";
            }
            if (status != null && !status.isBlank()) {
                String s = status.trim();
                if (!s.equals("pending") && !s.equals("in_progress")
                        && !s.equals("completed") && !s.equals("deleted")) {
                    return "状态只能是 pending / in_progress / completed / deleted";
                }
                t.put("status", s);
            }
            if (subject != null && !subject.isBlank()) {
                t.put("subject", subject);
            }
            if (description != null) {
                t.put("description", description);
            }
            if (activeForm != null) {
                t.put("activeForm", activeForm);
            }
            if (owner != null) {
                t.put("owner", owner);
            }
            t.put("updatedAt", System.currentTimeMillis());
            write(userId, root);
            return "已更新任务 #" + taskId;
        }
    }

    @Tool(name = "todo_list", description = "列出全部任务及状态。")
    public String list(RuntimeContext ctx) {
        String userId = ctx == null ? null : ctx.getUserId();
        if (userId == null || userId.isBlank()) {
            return "无法确定用户";
        }
        synchronized (lock(userId)) {
            ObjectNode root = read(userId);
            ArrayNode tasks = root.withArray("tasks");
            if (tasks.isEmpty()) {
                return "任务板是空的";
            }
            StringBuilder sb = new StringBuilder();
            for (JsonNode t : tasks) {
                sb.append("#").append(t.path("id").asText())
                        .append(" [").append(t.path("status").asText()).append("] ")
                        .append(t.path("subject").asText());
                String af = t.path("activeForm").asText("");
                if (!af.isBlank()) {
                    sb.append("（").append(af).append("）");
                }
                sb.append('\n');
            }
            return sb.toString().trim();
        }
    }
}
