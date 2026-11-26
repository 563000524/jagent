package com.fastagent.service.biz.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fastagent.entity.file.FileView;
import com.fastagent.util.AppLog;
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
 * 每次提问的对话消息流文件（AgentScope 自己的会话记录照旧，这里只多写一份可重复读的副本）。
 *
 * <p>路径固定 {@code ~/.jagent/<userId>/group/<groupId>/<sessionId>/<threadId>}：
 * 一行一个 AgentEvent 的 JSON，尾部补 {@code sessionId} / {@code threadId}。
 * 同一 threadId 的 resume 直接往后追加，所以从头读能还原「这一次提问」的完整过程。
 *
 * <p>读取用字节偏移 {@code pos}：SSE 从该处追平已有事件后继续跟随追加，每帧带自己的 pos。
 * cursor 只推进到完整换行处 —— 不会把 UTF-8 字符或一行 JSON 截成半截。
 * 结束状态写在同级 {@code <threadId>.done} 标记里。
 */
@Service
public class ThreadStreamStore {

    private final ObjectMapper mapper = JsonFiles.reader();

    /** 新提问：建空文件，清掉旧的结束标记 */
    public void begin(String userId, String groupId, String sessionId, String threadId) {
        prepare(userId, groupId, sessionId, threadId);
    }

    /** 一个原生事件 → 一行 JSON */
    public synchronized void append(String userId, String groupId, String sessionId,
                                    String threadId, AgentEvent ev) {
        Path path = pathOf(userId, groupId, sessionId, threadId);
        try {
            ObjectNode node = (ObjectNode) mapper.valueToTree(ev);
            node.put("sessionId", sessionId);
            node.put("threadId", threadId);
            Files.writeString(path, mapper.writeValueAsString(node) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            // 落盘失败不能把正在跑的 agent 废掉：AgentScope 自己的会话记录照旧，这里只记日志
            AppLog.warn("对话消息流写入失败（thread=%s）: %s", threadId, e.getMessage());
        }
    }

    /** 流异常补一帧 CUSTOM(stream_error)，和原来的 SSE 错误帧语义一致 */
    public void error(String userId, String groupId, String sessionId, String threadId, Throwable err) {
        String message = err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage();
        append(userId, groupId, sessionId, threadId,
                new CustomEvent("stream_error", Map.of("message", message)));
        finish(userId, groupId, sessionId, threadId);
    }

    /** 标记该 threadId 的事件流结束（成功 / 失败 / 停止） */
    public synchronized void finish(String userId, String groupId, String sessionId, String threadId) {
        Path marker = doneMarker(pathOf(userId, groupId, sessionId, threadId));
        try {
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, "done\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            AppLog.warn("对话消息流结束标记写入失败（thread=%s）: %s", threadId, e.getMessage());
        }
    }

    /**
     * 从 pos 字节处开始订阅事件流：先把文件里已有的事件追平，再跟着新追加的事件推，
     * 看到 {@code <threadId>.done} 后结束。同一个 threadId 可以从任意 pos 重复订阅。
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
            long cursor = Math.max(0, pos);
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

    // ---------- 读取：某会话每一轮涉及的文件 ----------

    /**
     * 一次提问涉及的文件。
     *
     * @param threadId 这一轮的 threadId（时间戳生成，天然有序）
     * @param files    本轮 {@code CUSTOM(file)} 事件里的文件，按出现顺序
     */
    public record Round(String threadId, List<FileView> files) {
    }

    /**
     * 按轮次取文件：扫该会话目录下的所有 thread 文件（文件名就是时间戳，排序即时间序），
     * 逐个抽 {@code CUSTOM(file)} 事件。
     *
     * <p>这就是「历史回看时文件挂在哪条回答下面」的全部依据 —— 不另存索引，
     * 会话记录本身就是索引。
     */
    public List<Round> filesByRound(String userId, String groupId, String sessionId) {
        Path dir = sessionDir(userId, groupId, sessionId);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Path> threads;
        try (Stream<Path> list = Files.list(dir)) {
            threads = list.filter(Files::isRegularFile)
                    .filter((p) -> !p.getFileName().toString().endsWith(AppConstants.DONE_SUFFIX))
                    .sorted(java.util.Comparator.comparing((Path p) -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            AppLog.warn("读取会话事件文件失败: %s — %s", dir, e.getMessage());
            return List.of();
        }
        List<Round> out = new ArrayList<>();
        for (Path t : threads) {
            out.add(new Round(t.getFileName().toString(), filesOf(t)));
        }
        return out;
    }

    /** 一个 thread 文件里的文件事件；同一路径只留最后一条（重跑会产出同名文件） */
    private List<FileView> filesOf(Path thread) {
        Map<String, FileView> byPath = new java.util.LinkedHashMap<>();
        try (Stream<String> lines = Files.lines(thread, StandardCharsets.UTF_8)) {
            lines.forEach((line) -> {
                if (line.isBlank()) {
                    return;
                }
                try {
                    ObjectNode n = (ObjectNode) mapper.readTree(line);
                    if (!"CUSTOM".equals(n.path("type").asText()) || !"file".equals(n.path("name").asText())) {
                        return;
                    }
                    com.fasterxml.jackson.databind.JsonNode v = n.path("value");
                    String path = v.path("path").asText("");
                    if (path.isBlank()) {
                        return;
                    }
                    FileView view = new FileView(path,
                            v.path("name").asText(""),
                            v.path("size").asLong(0),
                            v.path("action").asText(""),
                            v.path("preview").asText("none"),
                            v.hasNonNull("description") ? v.path("description").asText() : null);
                    byPath.remove(path);
                    byPath.put(path, view);
                } catch (Exception ignored) {
                    // 单行坏了不影响其余事件
                }
            });
        } catch (IOException e) {
            AppLog.warn("读取一轮事件失败: %s — %s", thread, e.getMessage());
        }
        return new ArrayList<>(byPath.values());
    }

    // ---------- 内部 ----------


    /** 从 pos 起取完整行；每个事件补一个 pos（该行之后的字节偏移），供前端续读 */
    private StreamPage slice(Path path, long pos) {
        try {
            byte[] all = Files.readAllBytes(path);
            long from = Math.max(0, Math.min(pos, all.length));
            byte[] bytes = Arrays.copyOfRange(all, (int) from, all.length);
            int lastNl = -1;
            for (int i = bytes.length - 1; i >= 0; i--) {
                if (bytes[i] == '\n') {
                    lastNl = i;
                    break;
                }
            }
            if (lastNl < 0) {
                return new StreamPage(from, List.of(), Files.exists(doneMarker(path)));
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
            return new StreamPage(cursor, events, Files.exists(doneMarker(path)));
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
            Files.deleteIfExists(doneMarker(path));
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

    private static Path doneMarker(Path path) {
        return path.resolveSibling(path.getFileName() + AppConstants.DONE_SUFFIX);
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
