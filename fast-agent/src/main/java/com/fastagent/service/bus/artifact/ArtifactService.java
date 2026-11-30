package com.fastagent.service.bus.artifact;

import com.fastagent.entity.file.FileView;
import com.fastagent.service.biz.chat.ThreadStreamStore;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import com.fastagent.util.JsonFiles;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.harness.agent.artifact.ArtifactDeliveryRequest;
import io.agentscope.harness.agent.artifact.ArtifactDeliveryResult;
import io.agentscope.harness.agent.artifact.ArtifactDeliveryTarget;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * agent 产出的文件：落盘到 {@code ~/.jagent/<userId>/downloads/<threadId>/}，
 * 并在同一轮的事件流里追加一条 {@code CUSTOM(file)} 事件 —— 卡片与下载都只认这条事件。
 *
 * <p>本类实现 AgentScope harness 的 {@link ArtifactDeliveryTarget}：挂到
 * {@code HarnessAgent.Builder.artifactDeliveryTarget(...)} 上之后，harness 会注册
 * {@code deliver_artifact} 内置工具，模型产出成品后调用它，harness 先把文件读成字节再交过来。
 *
 * <p><b>没有索引文件</b>：哪个文件属于哪一轮，直接由落盘路径的 threadId 层和事件流本身表达。
 * 查历史时按 {@code flow.txt} 找到那一轮的 threadId、再读它的事件流即可，
 * 不需要再维护一份「id → 路径」的清单 —— 那份清单本来就是事件流的副本。
 *
 * <p><b>为什么存副本而不是引用原文件</b>：原文件可能被后续 {@code edit_file} 改掉、
 * 或被用户删掉；副本也让下载接口不必去碰用户的项目目录。
 *
 * <p><b>注意</b>：{@code deliver()} 只收到 {@link RuntimeContext}（userId + sessionId），
 * 拿不到 threadId。所以由 {@link #beginRun} 在每轮开始前登记，
 * {@code deliver()} 再按 {@code (userId, sessionId)} 查回来。
 */
@Service
public class ArtifactService implements ArtifactDeliveryTarget {

    /** 单文件上限。整份内容会先落到堆内存再写盘（harness 就是这么交过来的），必须设上限 */
    private static final long MAX_BYTES = 50L * 1024 * 1024;

    /** 事件里 {@code action} 的取值：交付成品 */
    public static final String ACTION_DELIVERED = "delivered";

    @Autowired
    private ThreadStreamStore streams;
    @Autowired
    private com.fastagent.service.biz.group.GroupService groupService;

    /** key = userId/sessionId -> 本轮归属 */
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    /** key = userId/sessionId/toolCallId -> 正在拼的参数（工具参数是逐字推来的） */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    /**
     * 一次运行期的归属：这一轮属于哪个分组、哪个 threadId，以及<b>项目目录</b>。
     *
     * <p>项目目录在这里算一次就够了 —— 相对路径要按它解析，而每张文件卡片都去查一遍
     * 分组登记（读文件 + 加锁）不值当。
     */
    private record Run(String groupId, String threadId, String projectDir) {
    }

    /** 一次工具调用的中间态：工具名 + 累积的参数 JSON */
    private static final class Pending {
        final String toolName;
        final StringBuilder args = new StringBuilder();

        Pending(String toolName) {
            this.toolName = toolName;
        }
    }

    // ---------- 工具事件（卡片上「读取/写入/编辑」那一类的来源） ----------

    /**
     * 工具开始：只记名字，参数随后逐段到。
     *
     * <p>为什么从事件流里取而不是包一层工具：文件工具是 harness 内置的，我们拿不到它的调用点；
     * 而 AgentScope 的 {@code TOOL_CALL_DELTA} 会把参数逐段推过来，攒齐后解析 {@code path} 即可。
     */
    public void toolCallStarted(String userId, String sessionId, String toolCallId, String toolName) {
        if (userId == null || sessionId == null || toolCallId == null || toolName == null) {
            return;
        }
        if (!"read_file".equals(toolName) && !"write_file".equals(toolName) && !"edit_file".equals(toolName)) {
            return;
        }
        pending.put(toolKey(userId, sessionId, toolCallId), new Pending(toolName));
    }

    /** 工具参数增量：逐字累加，等 END 时一次解析（增量本身不是合法 JSON） */
    public void toolCallArgs(String userId, String sessionId, String toolCallId, String delta) {
        Pending p = pending.get(toolKey(userId, sessionId, toolCallId));
        if (p != null && delta != null) {
            p.args.append(delta);
        }
    }

    /**
     * 工具执行完：解析出 path，往本轮事件流里发一条 {@code CUSTOM(file)}。
     *
     * <p><b>必须挂在 {@code TOOL_RESULT_END} 上，不能挂在 {@code TOOL_CALL_END} 上</b>：
     * TOOL_CALL_END 只表示「参数推完了」，此刻工具还没执行 —— 对 {@code write_file}
     * 来说文件还不存在，按那时去解析路径会一个都命中不了。
     */
    public void toolCallCompleted(String userId, String sessionId, String toolCallId) {
        if (userId == null || sessionId == null || toolCallId == null) {
            return;
        }
        Pending p = pending.remove(toolKey(userId, sessionId, toolCallId));
        if (p == null) {
            return;
        }
        String path = pathOf(p.args.toString());
        if (path == null) {
            AppLog.warn("工具参数里没有 path，跳过文件事件: session=%s tool=%s args=%s",
                    sessionId, p.toolName, trimTo(p.args.toString(), 200));
            return;
        }
        String action = switch (p.toolName) {
            case "write_file" -> "write";
            case "edit_file" -> "edit";
            default -> "read";
        };
        Path resolved = resolve(currentProjectDir(userId, sessionId), userId, path);
        if (resolved == null) {
            AppLog.info("文件路径未解析到真实文件（已忽略）: session=%s action=%s path=%s",
                    sessionId, action, path);
            return;
        }
        emitFile(userId, sessionId, resolved, action, null);
    }

    /** 从工具参数 JSON 里取路径；三种文件工具的字段都叫 path，另兼容两种写法 */
    private static String pathOf(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = JsonFiles.reader().readTree(json);
            for (String key : new String[]{"path", "filePath", "file_path"}) {
                com.fasterxml.jackson.databind.JsonNode v = node.get(key);
                if (v != null && !v.isNull() && !v.asText().isBlank()) {
                    return v.asText();
                }
            }
        } catch (Exception e) {
            AppLog.warn("工具参数不是合法 JSON（跳过文件事件）: %s", trimTo(json, 200));
        }
        return null;
    }

    private static String toolKey(String userId, String sessionId, String toolCallId) {
        return userId + "/" + sessionId + "/" + toolCallId;
    }

    // ---------- 运行期登记 ----------

    /** 每轮对话开始前登记「这一轮属于哪个分组、哪个 threadId」 */
    public void beginRun(String userId, String groupId, String sessionId, String threadId) {
        if (userId == null || sessionId == null || threadId == null) {
            return;
        }
        runs.put(key(userId, sessionId), new Run(groupId, threadId, projectDirOfGroup(userId, groupId)));
    }

    /** 一轮结束，摘掉登记与没走完的工具参数（例如生成被中断），避免无限增长 */
    public void endRun(String userId, String sessionId) {
        if (userId == null || sessionId == null) {
            return;
        }
        runs.remove(key(userId, sessionId));
        String prefix = userId + "/" + sessionId + "/";
        pending.keySet().removeIf((k) -> k.startsWith(prefix));
    }

    // ---------- 交付 ----------

    /**
     * 模型调用 {@code deliver_artifact} 后由 harness 回调到这里（交付**工作空间里已有的文件**）。
     *
     * <p>返回值会被 harness 包成工具结果给模型看，所以失败原因要写清楚、可读，
     * 让模型知道该怎么办（例如超限、内容为空）。
     */
    @Override
    public ArtifactDeliveryResult deliver(RuntimeContext ctx, ArtifactDeliveryRequest req) {
        if (req == null) {
            return ArtifactDeliveryResult.fail("交付请求为空");
        }
        String userId = ctx == null ? null : ctx.getUserId();
        String sessionId = ctx == null ? null : ctx.getSessionId();
        if (userId == null || userId.isBlank()) {
            return ArtifactDeliveryResult.fail("无法确定交付用户，本次未交付");
        }
        byte[] content = req.content();
        String name = safeName(firstNonBlank(req.fileName(), baseName(req.filePath())));
        String problem = check(content, name);
        if (problem != null) {
            return ArtifactDeliveryResult.fail(problem);
        }
        try {
            Path file = save(userId, sessionId, name, content);
            emitFile(userId, sessionId, file, ACTION_DELIVERED, req.description());
            return ArtifactDeliveryResult.success("已交付：" + name);
        } catch (Exception e) {
            AppLog.error(e, "交付文件失败: user=%s session=%s %s", userId, sessionId, name);
            return ArtifactDeliveryResult.fail("交付失败：" + name + "（" + e.getMessage() + "）");
        }
    }

    /**
     * 我们自己的 {@code deliver_file} 工具的实现：模型**直接给内容**，不落工作空间的盘。
     *
     * <p>这是「成品放哪儿」的正解 —— 见 {@code ArtifactTool} 的注释：harness 自带的
     * {@code deliver_artifact} 只能交付工作空间里的文件，逼着模型先把成品写进用户的项目目录，
     * 用户看到自己的仓库里凭空多出一堆产物。走这条路，成品只存在于用户自己的下载目录里。
     *
     * @return 给模型看的一句话（会作为工具结果回灌）
     */
    public String saveContent(String userId, String sessionId, String fileName,
                              String content, String description) {
        if (userId == null || userId.isBlank()) {
            return "交付失败：无法确定用户";
        }
        String name = safeName(fileName);
        byte[] bytes = content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8);
        String problem = check(bytes, name);
        if (problem != null) {
            return problem;
        }
        try {
            Path file = save(userId, sessionId, name, bytes);
            emitFile(userId, sessionId, file, ACTION_DELIVERED, description);
            return "已保存到用户的下载目录：" + name + "（" + bytes.length + " 字节）";
        } catch (Exception e) {
            AppLog.error(e, "保存交付物失败: user=%s session=%s %s", userId, sessionId, name);
            return "保存失败：" + name + "（" + e.getMessage() + "）";
        }
    }

    /**
     * {@code present_files} 的实现：模型给绝对路径，我们读盘、复制到下载目录再发卡片。
     *
     * <p>与 {@link #deliver} 的分工：那个是 harness 的调用入口（内容由框架读好递过来），
     * 这个是我们自己的工具入口，模型手上往往只有路径。复制而不是引用，原因同类注释。
     *
     * @return 给模型看的一句话（会作为工具结果回灌）
     */
    public String presentFiles(String userId, String sessionId, List<String> paths, String description) {
        if (userId == null || userId.isBlank()) {
            return "交付失败：无法确定用户";
        }
        if (paths == null || paths.isEmpty()) {
            return "没有可交付的文件：paths 为空";
        }
        List<String> done = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String raw : paths) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Path src;
            try {
                src = Paths.get(raw.trim());
            } catch (Exception e) {
                failed.add(raw + "（路径不合法）");
                continue;
            }
            try {
                if (!Files.isRegularFile(src)) {
                    failed.add(raw + "（文件不存在）");
                    continue;
                }
                if (Files.size(src) > MAX_BYTES) {
                    failed.add(raw + "（超过 " + (MAX_BYTES / 1024 / 1024) + "MB）");
                    continue;
                }
                String name = safeName(src.getFileName().toString());
                Path file = save(userId, sessionId, name, Files.readAllBytes(src));
                emitFile(userId, sessionId, file, ACTION_DELIVERED, description);
                done.add(name);
            } catch (Exception e) {
                failed.add(raw + "（" + e.getMessage() + "）");
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!done.isEmpty()) {
            sb.append("已交付 ").append(done.size()).append(" 个文件：").append(String.join("、", done));
        }
        if (!failed.isEmpty()) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append("未交付：").append(String.join("、", failed));
        }
        return sb.length() == 0 ? "没有可交付的文件" : sb.toString();
    }

    /** 落盘：{@code downloads/<threadId>/<文件名>}，同名覆盖（同一轮重跑产出同名文件就是新版本） */    private Path save(String userId, String sessionId, String name, byte[] content) throws IOException {
        Path dir = UserPaths.of(userId).downloadsDir().resolve(threadOf(userId, sessionId));
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        Files.write(file, content);
        AppLog.info("产出文件: user=%s session=%s %s（%d 字节）", userId, sessionId, file, content.length);
        return file;
    }

    /** 落盘前的检查，返回可读的问题描述；没问题返回 null */
    private static String check(byte[] content, String name) {
        if (content == null) {
            return "读不到文件内容，本次未交付：" + name;
        }
        if (content.length > MAX_BYTES) {
            return "文件超过 " + (MAX_BYTES / 1024 / 1024) + "MB 上限，本次未交付：" + name
                    + "。请改为把文件写在工作空间里，再用 deliver_artifact 交付。";
        }
        return null;
    }

    /**
     * {@code show_widget} 的实现：往本轮事件流追加一条 {@code CUSTOM(widget)}，
     * 前端收到即渲染卡片；刷新回看时事件流重放也能还原。
     *
     * <p>只对「当前正在跑的这一轮」有效（靠 beginRun 登记的 threadId）；
     * 没有登记就只返回提示，不会写到别轮去。
     */
    public String showWidget(String userId, String sessionId, String title,
                             String widgetCode, String loadingMessages) {
        if (userId == null || userId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return "无法渲染组件：缺少用户或会话";
        }
        Run run = runs.get(key(userId, sessionId));
        if (run == null) {
            return "无法渲染组件：当前没有运行中的回合";
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("title", title == null ? "组件" : trimTo(title, 80));
        value.put("code", widgetCode == null ? "" : widgetCode);
        value.put("loading", loadingMessages == null ? "" : trimTo(loadingMessages, 500));
        streams.append(userId, run.groupId(), sessionId, run.threadId(), new CustomEvent("widget", value));
        return "组件已渲染";
    }

    // ---------- 事件 ----------

    /**
     * 往本轮事件流追加一条 {@code CUSTOM(file)}：前端收到即在回答下方显示文件卡片，
     * 刷新回看时重放同一份 JSONL 也能还原 —— 事件流是唯一事实来源。
     */
    private void emitFile(String userId, String sessionId, Path file, String action, String description) {
        Run run = runs.get(key(userId, sessionId));
        if (run == null) {
            // 没有登记就发不出去（这一轮不属于任何 threadId），落盘已完成，只影响卡片
            AppLog.warn("没有运行期登记，文件事件未发送: user=%s session=%s %s", userId, sessionId, file);
            return;
        }
        FileView view = FileView.of(file, action, trimTo(description, 300));
        if (view == null) {
            return;
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("path", view.path());
        value.put("name", view.name());
        value.put("size", view.size());
        value.put("action", view.action());
        value.put("preview", view.preview());
        if (view.description() != null) {
            value.put("description", view.description());
        }
        streams.append(userId, run.groupId(), sessionId, run.threadId(), new CustomEvent("file", value));
    }

    private String threadOf(String userId, String sessionId) {
        Run run = runs.get(key(userId, sessionId));
        return run == null ? "misc" : run.threadId();
    }

    private static String key(String userId, String sessionId) {
        return userId + "/" + sessionId;
    }

    /**
     * 本轮所属分组的项目目录；查不到（例如这一轮的登记已经摘掉）回落用户数据根。
     *
     * <p>相对路径是相对<b>项目目录</b>的：agent 的 cwd 就是那里，{@code write_file}
     * 传 {@code src/Main.java} 落到 {@code <项目>/src/Main.java}，不是落在 .jagent 里。
     */
    private Path currentProjectDir(String userId, String sessionId) {
        Run run = runs.get(key(userId, sessionId));
        if (run == null || run.projectDir() == null) {
            return UserPaths.of(userId).root();
        }
        return Path.of(run.projectDir());
    }

    private String projectDirOfGroup(String userId, String groupId) {
        try {
            return groupService.projectDir(userId, groupService.require(userId, groupId)).toString();
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- 路径解析 ----------

    /**
     * 把模型给的路径解析成真实文件，<b>返回绝对路径</b>。
     *
     * <p>绝对路径直接用，<b>不限制在数据根之内</b>：agent 改动的是用户自己的项目文件，
     * 可能分布在任何目录，甚至不在 {@code ~/.jagent} 下。
     * 相对路径是相对<b>项目目录</b>的（agent 的 cwd 就是那里），再依次试
     * 「项目目录 / 项目目录下与 userId 同名的子目录」，命中即止。
     *
     * <p>为什么必须存绝对路径：卡片和「另存为」拿到的就是这个字符串，相对路径一旦离开
     * 当时的 cwd 就不成立；而事件流是历史回看的唯一来源，不能依赖读取时的工作目录。
     *
     * @param project 分组的项目目录
     */
    private static Path resolve(Path project, String userId, String rawPath) {
        java.util.List<Path> candidates = new java.util.ArrayList<>();
        Path raw;
        try {
            raw = Path.of(rawPath.trim().replace('\\', '/'));
        } catch (Exception e) {
            return null;
        }
        if (raw.isAbsolute()) {
            candidates.add(raw);
        } else {
            candidates.add(project.resolve(raw));
            candidates.add(project.resolve(userId).resolve(raw));
        }
        // AgentState 落在 AgentScope 工作空间里（~/.jagent/.agentscope/.state/<uid>），不是项目目录
        Path stateDir = UserPaths.workspaceRoot().resolve(".state")
                .toAbsolutePath().normalize();
        for (Path c : candidates) {
            try {
                if (!Files.isRegularFile(c)) {
                    continue;
                }
                Path abs = c.toAbsolutePath().normalize();
                // .state 是自己的会话状态文件，不该出现在卡片上
                if (abs.startsWith(stateDir)) {
                    continue;
                }
                return abs;
            } catch (Exception ignored) {
                // 候选不可用就试下一个
            }
        }
        return null;
    }

    // ---------- 小工具 ----------

    private static String baseName(String path) {
        if (path == null) {
            return "";
        }
        String p = path.replace('\\', '/');
        int i = p.lastIndexOf('/');
        return i >= 0 ? p.substring(i + 1) : p;
    }

    /**
     * 净化文件名：去掉路径成分与 Windows 不允许的字符。
     *
     * <p>harness 侧已经拦了路径分隔符，但那是它的约定，这里不能依赖 —— 这个名字会直接
     * 拼进我们落盘的路径，净化是最后一道闸。
     */
    private static String safeName(String raw) {
        String n = baseName(raw).trim();
        n = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        if (n.isBlank() || ".".equals(n) || "..".equals(n)) {
            n = "file";
        }
        if (n.length() > 120) {
            int dot = n.lastIndexOf('.');
            String ext = dot > 0 && n.length() - dot <= 12 ? n.substring(dot) : "";
            n = n.substring(0, 120 - ext.length()) + ext;
        }
        return n;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private static String trimTo(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}
