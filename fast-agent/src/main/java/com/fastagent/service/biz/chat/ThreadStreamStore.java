package com.fastagent.service.biz.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fastagent.entity.file.FileView;
import com.fastagent.util.AppLog;
import com.fastagent.util.ErrorTexts;
import com.fastagent.util.UserPaths;
import com.fastagent.constant.AppConstants;
import com.fastagent.service.biz.chat.resp.StreamPage;
import com.fastagent.util.ApiException;
import com.fastagent.util.JsonFiles;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * 会话目录下的一次「发言」记录（AgentScope 自己的会话记录照旧，这里只多写一份可重复读的副本）。
 *
 * <p>路径固定 {@code ~/.jagent/<userId>/group/<groupId>/<sessionId>/<threadId>}：
 * 一行一个 AgentEvent 的 JSON，尾部补 {@code sessionId} / {@code threadId}。
 * <b>一次提问与它的回答各有自己的 threadId 和文件</b>，两者的先后顺序由同目录的
 * {@code flow.txt} 记录（一行 {@code {"threadId","kind","createdAt"}}），
 * 历史回看 = 读这份流水 + 逐个打开 threadId 文件，像瀑布流一样淌下来。
 *
 * <p>读取用字节偏移 {@code pos}：SSE 从该处追平已有事件后继续跟随追加，每帧带自己的 pos。
 * cursor 只推进到完整换行处 —— 不会把 UTF-8 字符或一行 JSON 截成半截。
 *
 * <p><b>结束不靠旁挂文件</b>：一条记录写完（成功 / 失败 / 用户停止，即 {@code doFinally}）时，
 * 往同一个文件尾部补一行 {@code CUSTOM(stream_end)}，它是文件的最后一行。
 * 读者（{@link #stream}、{@link #itemOf}）看到这行就知道「不会再有新事件了」，
 * 文件本身是自洽的，不需要额外的状态文件去跟数据同步。
 */
@Service
public class ThreadStreamStore {

    private final ObjectMapper mapper = JsonFiles.reader();

    /** 新提问：建空文件 */
    public void begin(String userId, String groupId, String sessionId, String threadId) {
        prepare(userId, groupId, sessionId, threadId);
    }

    /**
     * 用户提问也是一条独立记录：自己的 threadId、自己一个文件，写完就结束。
     *
     * <p>这样一次问答在磁盘上是「两个 threadId、两个文件」，靠 {@code flow.txt} 的
     * 追加顺序连起来 —— 恢复历史时逐条打开就行，不必再猜哪条是问、哪条是答。
     */
    public void userMessage(String userId, String groupId, String sessionId,
                            String threadId, String text) {
        userMessage(userId, groupId, sessionId, threadId, text, java.util.List.of());
    }

    /** 带附件落盘记录的用户消息（附件 chip 历史回看用） */
    public void userMessage(String userId, String groupId, String sessionId,
                            String threadId, String text, java.util.List<?> files) {
        prepare(userId, groupId, sessionId, threadId);
        java.util.Map<String, Object> value = new java.util.LinkedHashMap<>();
        value.put("text", text);
        if (files != null && !files.isEmpty()) value.put("files", files);
        append(userId, groupId, sessionId, threadId,
                new CustomEvent("user_message", value));
        finish(userId, groupId, sessionId, threadId);
    }

    /**
     * 往会话流水 {@code flow.txt} 追加一行索引（threadId + 谁说的 + 时间）。
     *
     * <p>它是这个会话唯一的顺序来源：不去改 {@code sessions.json}（那是会话列表的元数据），
     * 也不靠扫描目录排序 —— 那个在跨盘/拷贝之后就不可靠了。
     */
    public synchronized void appendFlow(String userId, String groupId, String sessionId,
                                        String threadId, String kind) {
        Path file = flowFile(userId, groupId, sessionId);
        try {
            Files.createDirectories(file.getParent());
            ObjectNode n = mapper.createObjectNode();
            n.put("threadId", threadId);
            n.put("kind", kind);
            n.put("createdAt", java.time.OffsetDateTime.now().toString());
            Files.writeString(file, mapper.writeValueAsString(n) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            // 流水写不进去也不能废掉这一轮：内容仍在 thread 文件里，只是这次历史缺一条索引
            AppLog.warn("会话流水写入失败（thread=%s）: %s", threadId, e.getMessage());
        }
    }

    private Path flowFile(String userId, String groupId, String sessionId) {
        return sessionDir(userId, groupId, sessionId).resolve(AppConstants.FLOW_FILE);
    }

    /** 一个原生事件 → 一行 JSON */
    public synchronized void append(String userId, String groupId, String sessionId,
                                    String threadId, AgentEvent ev) {
        Path path = pathOf(userId, groupId, sessionId, threadId);
        try {
            ObjectNode node = (ObjectNode) mapper.valueToTree(ev);
            node.put("sessionId", sessionId);
            node.put("threadId", threadId);
            // 落盘时刻（epoch ms）。AgentEvent 自己不带时间，而「这一轮跑了多久」只能靠它算 ——
            // 取本文件首末两条的差，见 itemOf()。老文件没这个字段，耗时按 0 处理（界面不显示）。
            node.put("ts", System.currentTimeMillis());
            Files.writeString(path, mapper.writeValueAsString(node) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            // 落盘失败不能把正在跑的 agent 废掉：AgentScope 自己的会话记录照旧，这里只记日志
            AppLog.warn("对话消息流写入失败（thread=%s）: %s", threadId, e.getMessage());
        }
    }

    /**
     * 流异常补一帧 CUSTOM(stream_error)，和原来的 SSE 错误帧语义一致。
     *
     * <p>文案在这里就翻译成人话：原始异常（含模型服务返回的 JSON）只进日志，
     * 界面上不能铺英文堆栈，见 {@link ErrorTexts}。
     */
    public void error(String userId, String groupId, String sessionId, String threadId, Throwable err) {
        String message = ErrorTexts.of(err);
        append(userId, groupId, sessionId, threadId,
                new CustomEvent("stream_error", Map.of("message", message)));
        finish(userId, groupId, sessionId, threadId);
    }

    /**
     * 标记该 threadId 的事件流结束（成功 / 失败 / 停止）。
     *
     * <p>写的是文件最后一行 {@code CUSTOM(stream_end)}，不是同级标记文件 ——
     * 一轮的记录自闭合，拷走/删除都只涉及这一个文件。
     * 重复调用（{@code stream_error} 之后 {@code doFinally} 还会再调一次）不会重复写。
     */
    public synchronized void finish(String userId, String groupId, String sessionId, String threadId) {
        Path path = pathOf(userId, groupId, sessionId, threadId);
        if (ended(path)) {
            return;
        }
        append(userId, groupId, sessionId, threadId,
                new CustomEvent(AppConstants.STREAM_END, Map.of()));
    }

    // ---------- 人机确认：thread 文件既是事件流，也是 pending 的唯一事实来源 ----------

    /**
     * 读一个 thread 文件的全部事件（未补 pos）。确认恢复靠它重建 ToolUseBlock、
     * 判断某个 replyId 是否已经有结果。
     */
    public List<ObjectNode> events(String userId, String groupId, String sessionId, String threadId) {
        Path path = sessionDir(userId, groupId, sessionId).resolve(threadId);
        List<ObjectNode> out = new ArrayList<>();
        if (!Files.isRegularFile(path)) {
            return out;
        }
        try (Stream<String> lines = Files.lines(path, StandardCharsets.UTF_8)) {
            lines.filter(l -> !l.isBlank()).forEach(l -> {
                try {
                    out.add((ObjectNode) mapper.readTree(l));
                } catch (Exception ignored) {
                    // 半截行：跳过
                }
            });
        } catch (IOException e) {
            AppLog.warn("读取事件文件失败（thread=%s）: %s", threadId, e.getMessage());
        }
        return out;
    }

    /** 记一条 confirm_result：用户决策落进同一个 thread 事件流，历史回看能重建表单快照 */
    public synchronized void confirmResult(String userId, String groupId, String sessionId,
                                           String threadId, Map<String, Object> value) {
        append(userId, groupId, sessionId, threadId, new CustomEvent("confirm_result", value));
    }

    /**
     * 恢复前删掉文件末尾的 {@code CUSTOM(stream_end)}。
     *
     * <p>首轮挂起时 finish() 已经写了结束标记；不删的话新事件会被追加到结束标记之后，
     * 而 slice() 只认最后一行 —— 虽然追加后最后一行变了能继续推，但前端从旧 pos
     * 重订阅时会在中途读到那条过期的 stream_end 误判结束。删掉最干净。
     */
    public synchronized void reopen(String userId, String groupId, String sessionId, String threadId) {
        Path path = sessionDir(userId, groupId, sessionId).resolve(threadId);
        if (!Files.isRegularFile(path) || !ended(path)) {
            return;
        }
        try {
            List<String> lines = new ArrayList<>(Files.readAllLines(path, StandardCharsets.UTF_8));
            while (!lines.isEmpty()) {
                String last = lines.get(lines.size() - 1).trim();
                if (last.isEmpty()) {
                    lines.remove(lines.size() - 1);
                    continue;
                }
                ObjectNode n = (ObjectNode) mapper.readTree(last);
                if ("CUSTOM".equals(n.path("type").asText())
                        && AppConstants.STREAM_END.equals(n.path("name").asText())) {
                    lines.remove(lines.size() - 1);
                }
                break;
            }
            Files.write(path, (String.join("\n", lines) + (lines.isEmpty() ? "" : "\n"))
                    .getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            AppLog.warn("重开事件流失败（thread=%s）: %s", threadId, e.getMessage());
        }
    }

    /** 文件最后一行是不是结束事件（不存在 / 空文件 都算没结束） */
    private boolean ended(Path path) {
        if (!Files.isRegularFile(path)) {
            return false;
        }
        try {
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i);
                if (line.isBlank()) {
                    continue;
                }
                ObjectNode n = (ObjectNode) mapper.readTree(line);
                return "CUSTOM".equals(n.path("type").asText())
                        && AppConstants.STREAM_END.equals(n.path("name").asText());
            }
            return false;
        } catch (Exception e) {
            // 半截行 / 读写竞态：当作还没结束，交给下一轮 finish
            return false;
        }
    }

    /**
     * 从 pos 字节处开始订阅事件流：先把文件里已有的事件追平，再跟着新追加的事件推，
     * 文件的最后一行是 {@code CUSTOM(stream_end)} 时结束。同一个 threadId 可以从任意 pos 重复订阅
     * （哪怕 pos 已经越过结束事件，也照样立刻收尾）。
     */
    public SseEmitter stream(String userId, String threadId, long pos) {
        Path path = find(userId, threadId);
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onError(e -> closed.set(true));
        emitter.onTimeout(() -> {
            closed.set(true);
            emitter.complete();
        });

        Thread tailer = new Thread(() -> {
            // pos < 0 = 从文件当前末尾订阅（只推此后的新事件）。
            // 用于确认恢复：前端不关心本轮已写过的旧事件，更不能重放 REQUIRE_USER_CONFIRM
            // ——否则用户填完表单会被旧的 ASK 事件再次触发，填两遍。
            long cursor;
            if (pos < 0) {
                try {
                    cursor = Files.size(path);
                } catch (Exception e) {
                    cursor = 0;
                }
            } else {
                cursor = Math.max(0, pos);
            }
            try {
                while (!closed.get()) {
                    StreamPage page = slice(path, cursor);
                    cursor = page.pos();
                    for (ObjectNode ev : page.events()) {
                        if (closed.get()) {
                            break;
                        }
                        send(emitter, ev);
                    }
                    if (page.done()) {
                        break;
                    }
                    if (page.events().isEmpty()) {
                        Thread.sleep(50);
                    }
                }
                emitter.complete();
            } catch (Exception e) {
                AppLog.warn("对话消息流订阅异常（thread=%s）: %s", threadId, e.getMessage());
                emitter.completeWithError(e);
            }
        }, "thread-stream-" + threadId);
        tailer.setDaemon(true);
        tailer.start();
        return emitter;
    }

    /**
     * 一条历史气泡（{@code flow.txt} 的一行投影出来的）。
     *
     * <p>提问和回答是<b>两条独立的记录、两个 threadId</b>：提问只有文本，回答才带思考、
     * 用量与文件。界面按 {@code flow.txt} 的顺序把它们排成瀑布流。
     *
     * @param durationMs 这一轮实际耗时（毫秒），只有回答侧有值（提问恒为 0）。取该 thread 事件文件里
     *                   首末两条的落盘时间差 —— 也就是 agent 真正干了多久（含模型调用与工具执行）。
     *                   老的事件文件没有 {@code ts} 字段，此时为 0，界面不显示。
     */
    /** 一轮里的某次人机确认（历史回看据此重建表单快照） */
    public record ConfirmView(String replyId, List<Map<String, Object>> toolCalls,
                              boolean answered, Map<String, Object> decisions) {
    }

    public record Item(String role, String threadId, String text, String reasoning,
                       List<FileView> files, List<Map<String, Object>> widgets, String createdAt,
                       int inputTokens, int outputTokens, int totalTokens,
                       long durationMs, List<ConfirmView> confirmations) {
    }

    /** {@code flow.txt} 的一行：一次「发言」的索引（threadId + 谁说的 + 时间） */
    public record FlowItem(String threadId, String kind, String createdAt) {
    }

    /**
     * 一页历史（从最新往旧取，按轮切分）。
     *
     * @param items   这一页的气泡，按时间<b>正序</b>（界面直接顺序渲染）
     * @param hasMore 更早的还有没有
     * @param count   本页轮数
     * @param before  下一页的游标：本页最早那一轮的 threadId；没更多时为 {@code null}
     */
    public record HistoryPage(List<Item> items, boolean hasMore, int count, String before) {
    }

    /**
     * 按 {@code flow.txt} 的顺序投影一页会话历史。
     *
     * <p>顺序不靠文件名猜、也不塞进 {@code sessions.json}：会话目录里的 {@code flow.txt}
     * 就是流水账，一行一条（{@code {"threadId","kind","createdAt"}}），提问与回答各占一行。
     * 恢复历史 = 读这个索引 + 逐个打开它指向的 thread 文件，像瀑布流一样往下淌。
     *
     * <p>分页<b>按轮切</b>（一次提问 + 紧跟的那条回答算一轮），所以翻页不会把问答拆到两页。
     * 从最新往旧数：不给 {@code before} 就是最后 {@code limit} 轮。
     */
    public HistoryPage history(String userId, String groupId, String sessionId,
                              String before, int limit) {
        Path dir = sessionDir(userId, groupId, sessionId);
        List<FlowItem> flow = readFlow(dir);
        if (flow.isEmpty()) {
            return new HistoryPage(List.of(), false, 0, null);
        }
        List<int[]> rounds = roundsOf(flow);
        int end = rounds.size();
        if (before != null && !before.isBlank()) {
            int idx = roundOf(flow, rounds, before);
            end = idx < 0 ? 0 : idx; // 游标已不在（被删/改了）：当作没有更早的
        }
        int cap = Math.max(1, limit);
        int from = Math.max(0, end - cap);
        List<Item> out = new ArrayList<>();
        for (int i = from; i < end; i++) {
            int[] r = rounds.get(i);
            for (int j = r[0]; j < r[1]; j++) {
                FlowItem meta = flow.get(j);
                Item it = itemOf(dir.resolve(segment(meta.threadId())), meta);
                if (it != null) {
                    out.add(it);
                }
            }
        }
        boolean hasMore = from > 0;
        return new HistoryPage(out, hasMore, end - from,
                hasMore ? flow.get(rounds.get(from)[0]).threadId() : null);
    }

    /** 把流水按轮分组：一条提问 + 紧跟它的那条回答 = 一轮；孤立的条目自己算一轮 */
    private List<int[]> roundsOf(List<FlowItem> flow) {
        List<int[]> rounds = new ArrayList<>();
        int i = 0;
        while (i < flow.size()) {
            int start = i;
            int end = i + 1;
            if ("user".equals(flow.get(i).kind())
                    && end < flow.size() && "assistant".equals(flow.get(end).kind())) {
                end++;
            }
            rounds.add(new int[]{start, end});
            i = end;
        }
        return rounds;
    }

    /** 游标 threadId 属于第几轮（找不到返回 -1） */
    private int roundOf(List<FlowItem> flow, List<int[]> rounds, String threadId) {
        for (int i = 0; i < rounds.size(); i++) {
            int[] r = rounds.get(i);
            for (int j = r[0]; j < r[1]; j++) {
                if (threadId.equals(flow.get(j).threadId())) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 读会话流水（供确认服务扫描所有回答 thread） */
    public List<FlowItem> flow(String userId, String groupId, String sessionId) {
        return readFlow(sessionDir(userId, groupId, sessionId));
    }

    /** 读 {@code flow.txt}；被删了 / 空 / 半截行都按能读多少算多少 */
    private List<FlowItem> readFlow(Path dir) {
        Path file = dir.resolve(AppConstants.FLOW_FILE);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<FlowItem> out = new ArrayList<>();
        try (Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
            lines.forEach((line) -> {
                if (line.isBlank()) {
                    return;
                }
                try {
                    ObjectNode n = (ObjectNode) mapper.readTree(line);
                    String threadId = n.path("threadId").asText("");
                    if (threadId.isBlank()) {
                        return;
                    }
                    out.add(new FlowItem(threadId,
                            n.path("kind").asText("assistant"),
                            n.path("createdAt").asText("")));
                } catch (Exception ignored) {
                    // 进程被杀时可能留下半截行：跳过这一行，不影响前面
                }
            });
        } catch (IOException e) {
            AppLog.warn("读取会话流水失败: %s — %s", file, e.getMessage());
            return List.of();
        }
        return out;
    }


    /**
     * 一个 thread 文件 → 一条气泡。
     *
     * <p><b>正文与思考必须分开取</b>：{@code TEXT_BLOCK_DELTA} 才是回答，
     * {@code THINKING_BLOCK_DELTA} 是思考。AgentScope 自己的 transcript 把思考也写成了
     * ASSISTANT 消息的正文，直接投影会让历史里的回答多出一大段英文独白，
     * 而且和流式期间的正文对不上（界面于是多出一条重复气泡）—— 所以我们改用这份事件流。
     */
    private Item itemOf(Path thread, FlowItem meta) {
        boolean isUser = "user".equals(meta.kind());
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        String[] userText = {null};
        int[] tokens = {0, 0, 0};
        // 首末事件的落盘时刻：差就是这一轮实际跑了多久
        long[] span = {0L, 0L};
        Map<String, FileView> files = new java.util.LinkedHashMap<>();
        // 一轮里生成的卡片（show_widget），按出现顺序收集；纯 Map 保证 Jackson3 能正常序列化
        List<Map<String, Object>> widgets = new java.util.ArrayList<>();
        // 一轮里可能多次 ASK，按 replyId 建索引；结果事件把对应那条标记 answered
        Map<String, ConfirmView> confirms = new java.util.LinkedHashMap<>();
        boolean[] any = {false};
        try (Stream<String> lines = Files.lines(thread, StandardCharsets.UTF_8)) {
            lines.forEach((line) -> {
                if (line.isBlank()) {
                    return;
                }
                ObjectNode n;
                try {
                    n = (ObjectNode) mapper.readTree(line);
                } catch (Exception e) {
                    return; // 正在写入的最后一行可能是半截
                }
                // 子 agent 的事件不算这一轮的正文，否则会把子任务的输出混进回答里
                if (!n.path("source").asText("").isBlank()) {
                    return;
                }
                any[0] = true;
                long ts = n.path("ts").asLong(0);
                if (ts > 0) {
                    if (span[0] == 0) {
                        span[0] = ts;
                    }
                    span[1] = ts;
                }
                String type = n.path("type").asText("");
                switch (type) {
                    case "TEXT_BLOCK_DELTA" -> content.append(n.path("delta").asText(""));
                    case "THINKING_BLOCK_DELTA" -> reasoning.append(n.path("delta").asText(""));
                    case "MODEL_CALL_END" -> {
                        com.fasterxml.jackson.databind.JsonNode u = n.path("usage");
                        tokens[0] += u.path("inputTokens").asInt(0);
                        tokens[1] += u.path("outputTokens").asInt(0);
                        tokens[2] += u.path("totalTokens").asInt(0);
                    }
                    case "CUSTOM" -> {
                        String name = n.path("name").asText("");
                        com.fasterxml.jackson.databind.JsonNode v = n.path("value");
                        if ("user_message".equals(name)) {
                            userText[0] = v.path("text").asText("");
                        } else if ("file".equals(name)) {
                            String path = v.path("path").asText("");
                            if (!path.isBlank()) {
                                files.remove(path);
                                files.put(path, new FileView(path,
                                        v.path("name").asText(""),
                                        v.path("size").asLong(0),
                                        v.path("action").asText(""),
                                        v.path("preview").asText("none"),
                                        v.hasNonNull("description") ? v.path("description").asText() : null));
                            }
                        } else if ("widget".equals(name)) {
                            // 模型生成的 SVG/HTML 卡片（show_widget）。前端实时渲染靠 SSE，
                            // 历史回看靠这里投影出来 —— 两者字段要一致：{key,title,code}
                            String code = v.path("code").asText("");
                            if (!code.isBlank()) {
                                Map<String, Object> w = new java.util.LinkedHashMap<>();
                                w.put("key", "w-" + widgets.size());
                                w.put("title", v.path("title").asText(""));
                                w.put("code", code);
                                widgets.add(w);
                            }
                        } else if ("confirm_result".equals(name)) {
                            String rid = v.path("replyId").asText("");
                            ConfirmView old = confirms.get(rid);
                            Map<String, Object> decisions = new java.util.LinkedHashMap<>();
                            v.path("decisions").fields().forEachRemaining(e ->
                                    decisions.put(e.getKey(), mapper.convertValue(e.getValue(), Object.class)));
                            // 正常请求先落盘、结果后落盘，old 里带着 toolCalls。
                            // 但若结果事件先到 / 请求事件被覆盖，old 为空 —— 此时从 decisions
                            // 的 editedArgs 反推一个 ask_user 调用，避免历史快照只剩 {} / 拒绝。
                            List<Map<String, Object>> calls = old == null || old.toolCalls().isEmpty()
                                    ? askCallsFromDecisions(decisions) : old.toolCalls();
                            confirms.put(rid, new ConfirmView(rid, calls, true, decisions));
                        }
                    }
                    case "REQUIRE_USER_CONFIRM" -> {
                        String rid = n.path("replyId").asText("");
                        List<Map<String, Object>> calls = new java.util.ArrayList<>();
                        n.path("toolCalls").forEach(c -> {
                            if (c.isObject()) {
                                // 必须转成纯 Map：Jackson2 ObjectNode 经 Jackson3 序列化会展开成 getter 垃圾
                                calls.add(mapper.convertValue(c, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
                            }
                        });
                        ConfirmView old = confirms.get(rid);
                        confirms.put(rid, new ConfirmView(rid, calls,
                                old != null && old.answered(),
                                old == null ? Map.of() : old.decisions()));
                    }
                    case "USER_CONFIRM_RESULT" -> {
                        String rid = n.path("replyId").asText("");
                        ConfirmView old = confirms.get(rid);
                        if (old != null) {
                            confirms.put(rid, new ConfirmView(rid, old.toolCalls(), true, old.decisions()));
                        }
                    }
                    default -> {
                        // 其余事件（工具调用等）不进历史气泡
                    }
                }
            });
        } catch (IOException e) {
            AppLog.warn("读取一条对话记录失败: %s — %s", thread, e.getMessage());
            return null;
        }
        if (!any[0]) {
            return null;
        }
        if (isUser) {
            if (userText[0] == null || userText[0].isBlank()) {
                return null; // 提问文件里没有内容（写失败 / 半截），这条流水跳过
            }
            return new Item("user", meta.threadId(), userText[0], "", List.of(), List.of(),
                    meta.createdAt(), 0, 0, 0, 0, List.of());
        }
        if (content.isEmpty() && reasoning.isEmpty() && files.isEmpty() && widgets.isEmpty() && confirms.isEmpty()) {
            // 这一轮失败了（只有 stream_error，没有任何输出）：不显示空回答气泡
            return null;
        }
        return new Item("assistant", meta.threadId(), content.toString(), reasoning.toString(),
                finalFiles(files), widgets, meta.createdAt(),
                tokens[0], tokens[1], tokens[2],
                span[0] > 0 && span[1] >= span[0] ? span[1] - span[0] : 0,
                new ArrayList<>(confirms.values()));
    }

    /**
     * 从 confirm_result 的 decisions 反推 ask_user 的 toolCalls。
     *
     * <p>正常情况下 toolCalls 来自先落盘的 REQUIRE_USER_CONFIRM 事件；但当结果事件先到、
     * 或请求事件被别的原因覆盖时，历史快照里 toolCalls 会是空的，前端「查看确认结果」
     * 就只剩 {} / 拒绝。decisions 的 editedArgs 里保留着题目与参数，据此重建即可。
     */
    private List<Map<String, Object>> askCallsFromDecisions(Map<String, Object> decisions) {
        for (Map.Entry<String, Object> e : decisions.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> d)) continue;
            Object edited = d.get("editedArgs");
            if (!(edited instanceof Map<?, ?> args)) continue;
            if (!args.containsKey("questions") && !args.containsKey("answers")) continue;
            Map<String, Object> call = new java.util.LinkedHashMap<>();
            call.put("type", "tool_use");
            call.put("id", e.getKey());
            call.put("name", "ask_user");
            Map<String, Object> input = new java.util.LinkedHashMap<>();
            args.forEach((k, v) -> input.put(String.valueOf(k), v));
            call.put("input", input);
            return List.of(call);
        }
        return List.of();
    }

    /**
     * 制品区只留「最终结果」，中间产物不显示。
     *
     * <p>规则（与前端实时渲染保持一致）：
     * <ul>
     *   <li>本轮有显式交付（{@code action=delivered}，即模型调了交付工具）→ 只保留它们；</li>
     *   <li>否则退化为<b>最后一次写入/编辑</b>的文件 —— 有些 skill 直接用 write_file 写成品、
     *       不调交付工具，全丢掉会让用户看不到任何产物；</li>
     *   <li>{@code read} 一律不算制品（读文件本来就不该出现在产物里）。</li>
     * </ul>
     * 事件流本身不裁剪：中间文件仍完整留在 JSONL 里，回看/排查时都还在。
     */
    private static List<FileView> finalFiles(Map<String, FileView> files) {
        List<FileView> delivered = new ArrayList<>();
        FileView lastWrite = null;
        for (FileView f : files.values()) {
            String action = f.action() == null ? "" : f.action();
            if ("delivered".equals(action)) {
                delivered.add(f);
            } else if ("write".equals(action) || "edit".equals(action)) {
                lastWrite = f;
            }
        }
        if (!delivered.isEmpty()) {
            return delivered;
        }
        return lastWrite == null ? List.of() : List.of(lastWrite);
    }

    // ---------- 内部 ----------


    /** 从 pos 起取完整行；每个事件补一个 pos（该行之后的字节偏移），供前端续读 */
    private StreamPage slice(Path path, long pos) {
        try {
            byte[] all = Files.readAllBytes(path);
            long from = Math.max(0, Math.min(pos, all.length));
            // 结束与否只看「文件的最后一行」：结束事件一定是最后写入的那行，
            // 与当前从哪个 pos 开始读无关 —— 从任意位置续订都能立刻知道这一轮已经结束。
            boolean done = false;
            byte[] bytes = Arrays.copyOfRange(all, (int) from, all.length);
            int lastNl = -1;
            for (int i = bytes.length - 1; i >= 0; i--) {
                if (bytes[i] == '\n') {
                    lastNl = i;
                    break;
                }
            }
            if (lastNl < 0) {
                // 从 pos 到文件尾没有完整的行：可能只有半截新行；此时以整份文件判断是否已结束
                return new StreamPage(from, List.of(), ended(path));
            }
            String chunk = new String(bytes, 0, lastNl, StandardCharsets.UTF_8);
            List<ObjectNode> events = new ArrayList<>();
            long cursor = from;
            for (String line : chunk.split("\n")) {
                cursor += line.getBytes(StandardCharsets.UTF_8).length + 1;
                if (line.isBlank()) {
                    continue;
                }
                ObjectNode node = (ObjectNode) mapper.readTree(line);
                node.put("pos", cursor);
                events.add(node);
            }
            if (!events.isEmpty()) {
                ObjectNode last = events.get(events.size() - 1);
                done = "CUSTOM".equals(last.path("type").asText())
                        && AppConstants.STREAM_END.equals(last.path("name").asText());
            } else {
                done = ended(path);
            }
            return new StreamPage(cursor, events, done);
        } catch (IOException e) {
            throw new ApiException(500, "读取对话消息流失败: " + e.getMessage());
        }
    }

    private void send(SseEmitter emitter, ObjectNode node) {
        try {
            emitter.send(SseEmitter.event()
                    .data(mapper.writeValueAsString(node), MediaType.TEXT_PLAIN));
        } catch (Exception e) {
            AppLog.warn("事件推送失败: %s", e.getMessage());
        }
    }

    private void prepare(String userId, String groupId, String sessionId, String threadId) {
        Path path = pathOf(userId, groupId, sessionId, threadId);
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, "", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            throw new ApiException(500, "创建对话消息流文件失败: " + e.getMessage());
        }
    }

    private Path pathOf(String userId, String groupId, String sessionId, String threadId) {
        return sessionDir(userId, groupId, sessionId).resolve(segment(threadId));
    }

    /** 某会话的事件目录：{@code group/<groupId>/<sessionId>/}，里面一个 thread 一个文件 */
    private Path sessionDir(String userId, String groupId, String sessionId) {
        return UserPaths.of(userId).root().resolve(AppConstants.GROUP_DIR)
                .resolve(segment(groupId))
                .resolve(segment(sessionId));
    }

    /** 只凭 threadId + 登录用户定位文件（不向前端暴露 groupId / sessionId） */
    private Path find(String userId, String threadId) {
        Path base = UserPaths.of(userId).root().resolve(AppConstants.GROUP_DIR);
        String name = segment(threadId);
        if (!Files.isDirectory(base)) {
            throw new ApiException(404, "threadId 不存在: " + threadId);
        }
        try (Stream<Path> walk = Files.walk(base, 4)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equals(name))
                    .findFirst()
                    .orElseThrow(() -> new ApiException(404, "threadId 不存在: " + threadId));
        } catch (IOException e) {
            throw new ApiException(500, "查找对话消息流失败: " + e.getMessage());
        }
    }

    /** 每段都净化，防止 id 里的 / 或 .. 跳出 group 目录 */
    private static String segment(String id) {
        if (id == null || id.isBlank()) {
            return "_";
        }
        String s = id.trim().replaceAll("[^A-Za-z0-9_.-]", "_");
        return s.replace(".", "").isEmpty() ? "_" : s;
    }
}
