package com.fastagent.service.bus.chat;

import com.fastagent.util.ApiException;

import com.fastagent.util.AppLog;
import com.fastagent.entity.model.ModelEntry;
import com.fastagent.entity.group.SessionInfo;
import com.fastagent.service.biz.model.ModelsService;
import com.fastagent.service.biz.group.SessionService;
import com.fastagent.service.biz.chat.ThreadStreamStore;
import com.fastagent.service.biz.group.GroupService;
import com.fastagent.service.bus.agent.AgentRunner;
import com.fastagent.service.bus.agent.AgentService;
import com.fastagent.service.bus.artifact.ArtifactService;
import com.fastagent.service.bus.chat.resp.RunHandle;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.harness.agent.HarnessAgent;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 对话编排：会话准备 → HarnessAgent 推理 → AgentScope 事件 → 落盘消息流。
 *
 * <p>推理完全交给 AgentScope 的 HarnessAgent：
 * <ul>
 *   <li>会话隔离与持久化由 {@code RuntimeContext(userId, sessionId)} 驱动；</li>
 *   <li>工作空间级记忆（AGENTS.md / MEMORY.md / memory）由 harness 自己维护；</li>
 *   <li>停止生成走 {@code agent.interrupt(userId, sessionId)}。</li>
 * </ul>
 *
 * <p>本类只做三件事：校验入参、直接下发 {@link AgentRunner} 的原生事件流、
 * 旁路维护交付物引用（{@link #track}）。正文与 token 不再另存快照 ——
 * 完整事件流就在 threadId 文件里，前端按需订阅。没有 AG-UI 或任何中间协议。
 */
@Service
public class ChatService {

    @Autowired
    private ModelsService modelsService;
    @Autowired
    private AgentService agents;
    @Autowired
    private SessionService sessions;
    @Autowired
    private GroupService groups;
    @Autowired
    private ArtifactService artifacts;
    @Autowired
    private ThreadStreamStore streams;
    @Autowired
    private com.fastagent.service.biz.chat.AttachmentService attachments;

    /** 正在生成中的会话 key，用于「同一会话先停旧轮再开新轮」 */
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    /** 被用户主动停止的会话 key，用于把「中断」与「失败」区分开 */
    private final Set<String> stopping = ConcurrentHashMap.newKeySet();

    /** 模型配置是按用户存的，启动时还不知道谁来登录，因此这里不打具体模型 */
    @PostConstruct
    public void logReady() {
        AppLog.info("ChatService 就绪");
    }


    /** 模型 / 技能 / 工具 / 记忆变更后调用：丢弃该用户的 agent，下次对话按新配置重建 */
    public void invalidateAgents(String userId) {
        agents.invalidateUser(userId);
    }

    // ---------- 对话事件通道 ----------

    /**
     * 普通一轮，对应 {@code POST /api/chat/run}。
     *
     * <p>校验（消息为空、没配模型、分组不属于该用户）在本方法内同步完成并抛 400；
     * 通过后生成本次提问的 threadId、建好消息流文件，立刻返回，推理在后台跑。
     * 前端随后用 {@code /api/chat/stream?threadId&pos} 从头读事件，可重复读。
     *
     * @param sessionId 业务会话 id，同一上下文窗口的多轮共用；空串时新建
     */
    public RunHandle startRun(String groupId, String userId, String sessionId,
                              String text, String modelId,
                              java.util.List<com.fastagent.web.chat.req.RunReq.Attachment> attachList) {
        // 未指定分组（前端新建任务默认落在 default，也可能老客户端传空）→ 建并回落默认分组
        groupId = groups.resolve(userId, groupId);

        // 附件：按路径复制到用户数据根 + 按模型能力分流（图片 ImageBlock / 其他路径注入上下文）
        boolean supportsImages = false;
        com.fastagent.entity.model.ModelEntry modelEntry = resolveModelEntry(userId, groupId, sessionId, modelId);
        if (modelEntry != null) supportsImages = modelEntry.isSupportsImages();
        java.util.List<com.fastagent.service.biz.chat.AttachmentService.Source> sources =
                new java.util.ArrayList<>();
        if (attachList != null) {
            for (com.fastagent.web.chat.req.RunReq.Attachment a : attachList) {
                if (a == null || a.path() == null) continue;
                sources.add(new com.fastagent.service.biz.chat.AttachmentService.Source(
                        a.path(), a.name(), a.type()));
            }
        }
        com.fastagent.service.biz.chat.AttachmentService.Prepared ap = attachments.prepare(
                userId, sessionId, text, sources, supportsImages);
        text = ap.contextText();

        Prepared p = prepare(groupId, userId, sessionId, text, modelId);
        String realId = p.sessionId();
        // 一次问答两条记录、两个 threadId：提问一条、回答一条（见 flow.txt 的追加顺序）
        String askThreadId = newThreadId();
        String threadId = newThreadId();
        AppLog.info("受理 run: group=%s user=%s session=%s ask=%s answer=%s model=%s text长度=%d",
                groupId, userId, realId, askThreadId, threadId, p.modelId(), text.length());

        // 同一会话若在生成中，先中断
        stopIfRunning(groupId, userId, realId);

        String key = key(userId, groupId, realId);
        running.add(key);
        // 登记「本轮属于哪个分组、哪个 threadId」：交付文件时只有 (userId, sessionId)，靠这条查回来
        artifacts.beginRun(userId, groupId, realId, threadId);

        HarnessAgent agent = agents.agentFor(userId, groupId, p.modelId());
        // 存量会话落盘的旧授权规则要现场迁移成「全放行」（落盘状态优先于构建配置）
        agents.ensurePermissionContext(agent, userId, realId);
        long start = System.currentTimeMillis();
        Map<String, Object> extra = Map.of(
                "groupId", groupId,
                "modelId", p.modelId() == null ? "" : p.modelId());

        // 提问先落一条自己的记录（自己的 threadId，一个文件，写完就结束），
        // 再开回答的事件流；两者都往会话流水 flow.txt 追加一行，顺序即对话顺序。
        streams.userMessage(userId, groupId, realId, askThreadId, text, ap.files());
        streams.begin(userId, groupId, realId, threadId);
        streams.appendFlow(userId, groupId, realId, askThreadId, "user");
        streams.appendFlow(userId, groupId, realId, threadId, "assistant");
        launch(groupId, userId, realId, threadId, key, start,
                AgentRunner.start(agent, realId, ap.blocks(), userId, extra));
        return new RunHandle(realId, threadId);
    }

    /**
     * ASK 确认后的恢复：沿用原 threadId 追加事件，不生成新 thread、不写 flow。
     *
     * <p>只有 doFinally 的 finish 是共用的 —— 它负责在恢复这一轮真正结束后补一个
     * stream_end；首轮挂起留下的旧 stream_end 由 ConfirmService 在恢复前删掉。
     */
    public void launchResume(String groupId, String userId, String sessionId, String threadId,
                             Flux<AgentEvent> events) {
        String key = key(userId, groupId, sessionId);
        running.add(key);
        artifacts.beginRun(userId, groupId, sessionId, threadId);
        launch(groupId, userId, sessionId, threadId, key, System.currentTimeMillis(), events);
    }

    /**
     * 后台订阅 AgentScope 事件流：一份维护交付物旁路状态，一份追加到 threadId 文件（主通道）。
     * run 接口不等待这里，前端自己按 pos 订阅文件流。
     */
    private void launch(String groupId, String userId, String sessionId, String threadId,
                        String key, long start, Flux<AgentEvent> events) {
        try {
            events.subscribeOn(Schedulers.boundedElastic())
                    .doOnNext(ev -> {
                        track(userId, key, sessionId, ev, start);
                        streams.append(userId, groupId, sessionId, threadId, ev);
                    })
                    .doOnError(e -> {
                        AppLog.error(e, "AgentScope 事件流异常: workspace=%s session=%s thread=%s",
                                groupId, sessionId, threadId);
                        fail(userId, key, sessionId, e);
                        streams.error(userId, groupId, sessionId, threadId, e);
                    })
                    .doFinally(signal -> streams.finish(userId, groupId, sessionId, threadId))
                    .subscribe();
        } catch (Exception e) {
            AppLog.error(e, "启动 AgentScope 事件流失败: session=%s thread=%s", sessionId, threadId);
            fail(userId, key, sessionId, e);
            streams.error(userId, groupId, sessionId, threadId, e);
        }
    }

    /**
     * 旁路消费 AgentScope 原生事件：只维护交付物引用和日志，不改事件本身。
     * 异常必须吞掉 —— 否则前端界面的一个小问题会把整轮回答废掉。
     * 子 agent 转发来的事件（source 非空）不参与这些旁路状态。
     */
    private void track(String userId, String key, String sessionId, AgentEvent ev, long start) {
        if (ev.getSource() != null && !ev.getSource().isBlank()) {
            return;
        }
        try {
            switch (ev.getType()) {
                case TOOL_CALL_START -> {
                    ToolCallStartEvent tc = (ToolCallStartEvent) ev;
                    AppLog.info("工具调用: session=%s tool=%s", sessionId, tc.getToolCallName());
                    // 文件类工具的参数随后到，攒起来解析出 path —— 卡片上「读取/写入/编辑」那类靠它
                    artifacts.toolCallStarted(userId, sessionId, tc.getToolCallId(), tc.getToolCallName());
                }
                case TOOL_CALL_DELTA -> {
                    ToolCallDeltaEvent args = (ToolCallDeltaEvent) ev;
                    artifacts.toolCallArgs(userId, sessionId, args.getToolCallId(), args.getDelta());
                }
                case TOOL_RESULT_END -> {
                    // 记文件事件要在结果事件上：TOOL_CALL_END 时工具还没执行，
                    // write_file 的目标文件还不存在，那时解析路径一个都命中不了
                    ToolResultEndEvent result = (ToolResultEndEvent) ev;
                    artifacts.toolCallCompleted(userId, sessionId, result.getToolCallId());
                }
                case AGENT_END -> {
                    running.remove(key);
                    // remove 返回 boolean：true 表示这个 session 确实被标记过「用户停止」
                    boolean stopped = stopping.remove(key);
                    long elapsed = System.currentTimeMillis() - start;
                    artifacts.endRun(userId, sessionId);
                    AppLog.info("%s: workspace=%s session=%s 耗时=%dms",
                            stopped ? "生成已被用户停止" : "生成成功",
                            groupIdOf(key), sessionId, elapsed);
                }
                default -> {
                    // 其余事件只给前端渲染，不参与旁路状态
                }
            }
        } catch (Exception e) {
            AppLog.warn("事件旁路处理异常（已忽略）: %s", e);
        }
    }

    /** 流故障：清掉运行标记、结束交付物登记；错误文案由 stream_error 事件带给前端。 */
    private void fail(String userId, String key, String sessionId, Throwable e) {
        stopping.remove(key);
        running.remove(key);
        artifacts.endRun(userId, sessionId);
    }

    // ---------- 发起一轮之前的前置步骤 ----------

    private static final java.time.format.DateTimeFormatter THREAD_ID_FMT =
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    /** 上一次发出的 threadId（毫秒值），保证同一毫秒内也不会重号且严格递增 */
    private static long lastThreadMs;

    /**
     * 生成 threadId：<b>本地时间戳</b>（{@code yyyyMMddHHmmssSSS}）。
     *
     * <p>用时间戳而不是 UUID，是因为它天然有序 —— 会话目录下的文件按文件名排序
     * 就是提问顺序，历史回看时「第 N 轮 ↔ 第 N 个文件」不需要额外的序号。
     */
    private static synchronized String newThreadId() {
        long now = System.currentTimeMillis();
        long v = Math.max(now, lastThreadMs + 1);
        lastThreadMs = v;
        return THREAD_ID_FMT.format(java.time.Instant.ofEpochMilli(v)
                .atZone(java.time.ZoneId.systemDefault()));
    }

    /** 会话准备的结果：真实 sessionId 与本轮生效的模型 */
    private record Prepared(String sessionId, String modelId) {
    }

    /**
     * 校验入参、准备会话、解析本轮模型，发起一轮（{@link #startRun}）以它为准。
     *
     * <p>校验不通过时同步抛 {@link ApiException}，由 GlobalExceptionHandler
     * 返回 400 + JSON —— 前端能 catch 到可读原因，而不是拿到一个看似成功的空流。
     */
    private Prepared prepare(String groupId, String userId, String sessionId,
                             String text, String modelId) {
        if (text == null || text.isBlank()) {
            throw new ApiException(400, "消息内容为空");
        }
        if (!modelsService.hasUsableModel(userId)) {
            throw new ApiException(400, "尚未配置可用的模型，请先在「模型配置」里添加模型并填写 API Key");
        }
        if (groupId == null || groupId.isBlank()) {
            throw new ApiException(400, "缺少 groupId");
        }
        groups.require(userId, groupId);

        SessionInfo info = sessions.ensure(userId, groupId, sessionId, text);
        String realId = info.getSessionId();

        // 生效模型：本轮指定 > 该会话上次用的 > 全局默认。记回会话索引，
        // 这样重新进入这个会话时能恢复上次选的模型（新会话则取默认）。
        String effective = resolveModel(userId, info, modelId);
        if (effective != null && !effective.equals(info.getModelId())) {
            sessions.setModel(userId, groupId, realId, effective);
        }
        return new Prepared(realId, effective);
    }

    /**
     * 决定这轮对话用哪个模型。
     *
     * <p>指定或记录的那条被删掉、或没配 Key 时<b>静默回落</b>到默认模型 ——
     * 否则「删了一个模型，用到它的会话就全废了」。
     */
    /** 仅用于判断图片能力：按 requested → 会话记录 → 默认，不写回会话（prepare 会正式解析并记回） */
    private ModelEntry resolveModelEntry(String userId, String groupId, String sessionId, String requested) {
        ModelEntry m = modelsService.byId(userId, requested);
        if (m != null && m.usable()) return m;
        if (sessionId != null && !sessionId.isBlank()) {
            for (SessionInfo info : sessions.list(userId, groupId)) {
                if (sessionId.equals(info.getSessionId())) {
                    ModelEntry saved = modelsService.byId(userId, info.getModelId());
                    if (saved != null && saved.usable()) return saved;
                    break;
                }
            }
        }
        return modelsService.active(userId);
    }

    private String resolveModel(String userId, SessionInfo info, String requested) {
        ModelEntry m = modelsService.byId(userId, requested);
        if (m != null && m.usable()) {
            return m.getId();
        }
        if (info != null) {
            ModelEntry saved = modelsService.byId(userId, info.getModelId());
            if (saved != null && saved.usable()) {
                return saved.getId();
            }
        }
        ModelEntry def = modelsService.active(userId);
        return def == null ? null : def.getId();
    }

    /** 停止某会话的生成（对应 AgentScope 的 per-session interrupt） */
    public void stop(String groupId, String userId, String sessionId) {
        if (groupId == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        AppLog.info("请求停止生成: workspace=%s session=%s", groupId, sessionId);

        // 只有实例确实存在时才打「用户停止」标记 —— 否则标记会残留下来，
        // 让该会话下一次真正的失败被误判成「用户主动停止」。
        SessionInfo info = sessions.require(userId, groupId, sessionId);
        HarnessAgent agent = agents.find(userId, groupId, info == null ? null : info.getModelId());
        if (agent == null) {
            AppLog.info("停止生成: 该会话没有活跃的 agent 实例，跳过中断");
            return;
        }

        String key = key(userId, groupId, sessionId);
        stopping.add(key);
        try {
            agent.interrupt(userId, sessionId);
        } catch (Exception e) {
            stopping.remove(key);
            AppLog.warn("中断失败: %s", e.getMessage());
        }
    }

    private void stopIfRunning(String groupId, String userId, String sessionId) {
        if (running.contains(key(userId, groupId, sessionId))) {
            stop(groupId, userId, sessionId);
        }
    }

    // ---------- 内部工具 ----------

    private static String key(String userId, String groupId, String sessionId) {
        return userId + "/" + groupId + "/" + sessionId;
    }

    /** 从 {@link #key} 里取中段的 groupId（key 的格式是本类定的，这里只做一次解析） */
    private static String groupIdOf(String key) {
        int from = key.indexOf('/');
        int to = key.lastIndexOf('/');
        return from < 0 || to <= from ? "" : key.substring(from + 1, to);
    }

}
