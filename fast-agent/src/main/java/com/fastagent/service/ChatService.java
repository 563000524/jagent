package com.fastagent.service;

import com.fastagent.AppLog;
import com.fastagent.agent.AgentService;
import com.fastagent.artifact.ArtifactService;
import com.fastagent.model.ModelEntry;
import com.fastagent.model.ModelsService;
import com.fastagent.workspace.SessionInfo;
import com.fastagent.workspace.SessionService;
import com.fastagent.workspace.WorkspaceService;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.model.AguiResume;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 对话编排：会话准备 → HarnessAgent 推理 → AG-UI 事件 → 状态快照。
 *
 * <p>推理完全交给 AgentScope 的 HarnessAgent：
 * <ul>
 *   <li>会话隔离与持久化由 {@code RuntimeContext(userId, sessionId)} 驱动；</li>
 *   <li>工作空间级记忆（AGENTS.md / MEMORY.md / memory）由 harness 自己维护；</li>
 *   <li>停止生成走 {@code agent.interrupt(userId, sessionId)}。</li>
 * </ul>
 *
 * <p>本类只做三件事：校验入参、把 {@code streamEvents} 的事件交给 {@code AguiRunner}
 * 产出成 AG-UI 事件、维护给前端兜底用的状态快照（{@link #track}）。
 */
@Service
public class ChatService {

    private final ModelsService modelsService;
    private final AgentService agents;
    private final SessionService sessions;
    private final WorkspaceService workspaces;
    private final ArtifactService artifacts;

    /** key = workspaceId/sessionId -> 状态快照 */
    private final Map<String, StreamState> states = new ConcurrentHashMap<>();
    /** 被用户主动停止的会话 key，用于把「中断」与「失败」区分开 */
    private final Set<String> stopping = ConcurrentHashMap.newKeySet();

    /**
     * 会话 key → （interruptId → 中断事件）：本轮停下来等用户处理的中断。
     *
     * <p>用户回答后要带着这些中断事件去恢复运行（适配器靠它认出「答复对应哪个中断」），
     * 而恢复请求是前端发起的新一次 HTTP 调用，所以必须在这里缓存。
     * 普通新一轮（用户重新发消息）会清掉它。
     */
    private final Map<String, Map<String, AguiEvent.Interrupt>> pendingInterrupts = new ConcurrentHashMap<>();

    public ChatService(ModelsService modelsService,
                       AgentService agents,
                       SessionService sessions,
                       WorkspaceService workspaces,
                       ArtifactService artifacts) {
        this.modelsService = modelsService;
        this.agents = agents;
        this.sessions = sessions;
        this.workspaces = workspaces;
        this.artifacts = artifacts;
        // 模型配置是按用户存的，启动时还不知道谁来登录，因此这里不打具体模型
        AppLog.info("ChatService 就绪");
    }

    /** 模型 / 技能 / 工具 / 记忆变更后调用：丢弃该用户的 agent，下次对话按新配置重建 */
    public void invalidateAgents(String userId) {
        agents.invalidateUser(userId);
    }

    // ---------- AG-UI 通道 ----------

    /**
     * AG-UI 协议的对话入口，对应 {@code POST /api/agui/run}。
     *
     * <p>会话准备、模型解析、状态快照、停止生成都在本类；事件由 {@link AguiRunner}
     * 按 AG-UI 规范产出，由 {@code AguiController} 编码成 SSE。
     *
     * <p>返回的 {@link Flux} <b>冷启动</b>：订阅时才真正开始推理，所以校验异常
     * （消息为空、没配模型、工作空间不属于该用户）会在本方法内同步抛出，
     * 由 {@link com.fastagent.web.GlobalExceptionHandler} 返回 400 + JSON。
     *
     * @param threadId AG-UI 的会话 id，直接作为 AgentScope 的 sessionId
     * @param runId    本轮 id，由前端生成
     */
    public Flux<AguiEvent> startAguiRun(String workspaceId, String userId, String threadId,
                                        String text, String modelId, String runId) {
        Prepared p = prepare(workspaceId, userId, threadId, text, modelId);
        String realId = p.sessionId();
        AppLog.info("受理 AG-UI run: workspace=%s user=%s session=%s run=%s model=%s text长度=%d",
                workspaceId, userId, realId, runId, p.modelId(), text.length());

        // 同一会话若在生成中，先中断
        stopIfRunning(workspaceId, userId, realId);

        String key = key(userId, workspaceId, realId);
        // 上一轮还在等用户处理中断时，不能直接发新消息：核心层会拿「待确认的工具调用」
        // 去匹配本轮输入里的 ConfirmResult，匹配不到就抛 IllegalStateException，
        // 一整轮直接失败。这里提前拦成 400，让前端提示用户先把表单处理掉。
        Map<String, AguiEvent.Interrupt> waiting = pendingInterrupts.get(key);
        if (waiting != null && !waiting.isEmpty()) {
            throw new ApiException(400,
                    "上一轮还在等待你的确认（工具授权或提问），请先处理上方的表单再发送新消息");
        }
        resetState(key, realId);
        // 登记「本会话属于哪个工作空间」：交付文件时只有 (userId, sessionId)，靠这条查回来
        artifacts.beginRun(userId, workspaceId, realId);

        HarnessAgent agent = agents.agentFor(userId, workspaceId, p.modelId(), p.fullAccess());
        // 存量会话的授权确认规则要现场迁移（落盘状态优先于构建配置），见 AgentService 注释
        agents.ensurePermissionContext(agent, userId, realId, p.fullAccess());
        long start = System.currentTimeMillis();
        Map<String, Object> extra = Map.of(
                "workspaceId", workspaceId,
                "modelId", p.modelId() == null ? "" : p.modelId());

        return AguiRunner.run(agent, realId, runId, text, userId, realId, extra)
                // 旁路维护状态快照：AG-UI 是发给前端的主通道，快照是轮询兜底通道
                .doOnNext(ev -> track(userId, key, realId, ev, start))
                .doOnError(e -> AppLog.error(e, "AG-UI run 异常: workspace=%s session=%s",
                        workspaceId, realId));
    }

    /**
     * 恢复被 {@code INTERRUPT} 打断的那一轮，对应 {@code POST /api/agui/run} 带 {@code resume}。
     *
     * <p>与 {@link #startAguiRun} 的差别：
     * <ul>
     *   <li>没有新的用户消息（{@code text} 可以为空），所以不走 {@code prepare} 的「消息非空」校验；</li>
     *   <li><b>不重置状态快照</b> —— 正文要接着上一轮的半截回答往下写，不能清空；</li>
     *   <li>带上本轮缓存的中断事件，适配器才能把答复对上号。</li>
     * </ul>
     * 恢复同样是一次完整 run，所以照常维护快照、照常可以被「停止」打断。
     *
     * @param resume 前端提交的答复：{@code {interruptId, status, payload}} 列表
     */
    public Flux<AguiEvent> startAguiResume(String workspaceId, String userId, String threadId,
                                           String modelId, String runId, List<AguiResume> resume) {
        if (threadId == null || threadId.isBlank()) {
            throw new ApiException(400, "缺少 threadId");
        }
        if (!modelsService.hasUsableModel(userId)) {
            throw new ApiException(400, "尚未配置可用的模型，请先在「模型配置」里添加模型并填写 API Key");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new ApiException(400, "缺少 workspaceId");
        }
        workspaces.require(userId, workspaceId);

        SessionInfo info = sessions.ensure(userId, workspaceId, threadId, null);
        String realId = info.getSessionId();
        String effective = resolveModel(userId, info, modelId);
        String key = key(userId, workspaceId, realId);

        Map<String, AguiEvent.Interrupt> interrupted = pendingInterrupts.get(key);
        if (interrupted == null || interrupted.isEmpty()) {
            throw new ApiException(400, "该会话没有待处理的中断，可能已经回答过了");
        }
        AppLog.info("受理 AG-UI resume: workspace=%s user=%s session=%s run=%s 中断数=%d",
                workspaceId, userId, realId, runId, interrupted.size());

        stopIfRunning(workspaceId, userId, realId);
        artifacts.beginRun(userId, workspaceId, realId);

        HarnessAgent agent = agents.agentFor(userId, workspaceId, effective, info.isFullAccess());
        agents.ensurePermissionContext(agent, userId, realId, info.isFullAccess());
        long start = System.currentTimeMillis();
        Map<String, Object> extra = Map.of(
                "workspaceId", workspaceId,
                "modelId", effective == null ? "" : effective);

        // 只在「同一轮」里继续等人：答复交出去之后这次的中断就作废，
        // 新的中断（比如又调了一次 ask_user）会在 track() 里重新登记。
        // 注意「作废」放在 doOnSubscribe 里（见下）：这里是请求受理阶段，
        // 万一后面构建失败（例如参数不合法），中断必须原样留着 —— 否则快照里没中断
        // （前端弹框会消失），而 pendingInterrupts 还在（新消息又被拦），两侧打架。
        updateState(key, realId, s -> {
            s.setRunning(true);
            s.setError("");
            s.setSeq(s.getSeq() + 1);
        });

        return AguiRunner.run(agent, realId, runId, null, userId, realId, extra,
                        resume, Map.copyOf(interrupted))
                .doOnSubscribe(sub -> {
                    // 这一轮真的要跑了，中断才作废：两侧同时清，保证前端与后端判断一致
                    pendingInterrupts.remove(key);
                    updateState(key, realId, s -> s.setInterrupts(List.of()));
                })
                .doOnNext(ev -> track(userId, key, realId, ev, start))
                .doOnError(e -> AppLog.error(e, "AG-UI resume 异常: workspace=%s session=%s",
                        workspaceId, realId));
    }

    /**
     * 旁路消费 AG-UI 事件，维护 {@link StreamState}。
     *
     * <p>让原有的 {@code /api/chat/snapshot} 兜底链路（事件通道失效时前端轮询补齐）
     * 对 AG-UI 通道同样有效。这里<b>只读事件、不改事件</b>，异常也必须吞掉 ——
     * 否则前端界面的一个小问题会把整轮回答废掉。
     */
    private void track(String userId, String key, String sessionId, AguiEvent ev, long start) {
        try {
            switch (ev.getType()) {
                case RUN_STARTED -> updateState(key, sessionId, s -> {
                    s.setRunning(true);
                    s.setError("");
                });
                case TEXT_MESSAGE_CONTENT -> {
                    String d = ((AguiEvent.TextMessageContent) ev).delta();
                    if (d != null && !d.isEmpty()) {
                        updateState(key, sessionId, s -> s.setContent(s.getContent() + d));
                    }
                }
                case REASONING_MESSAGE_CONTENT -> {
                    String d = ((AguiEvent.ReasoningMessageContent) ev).delta();
                    if (d != null && !d.isEmpty()) {
                        updateState(key, sessionId, s -> s.setReasoning(s.getReasoning() + d));
                    }
                }
                case TOOL_CALL_START -> {
                    AguiEvent.ToolCallStart tcStart = (AguiEvent.ToolCallStart) ev;
                    AppLog.info("工具调用: session=%s tool=%s", sessionId, tcStart.toolCallName());
                    // 文件类工具的参数随后到，攒起来解析出 path —— 卡片上「读取/写入/编辑」那类靠它
                    artifacts.toolCallStarted(userId, sessionId, tcStart.toolCallId(), tcStart.toolCallName());
                }
                case TOOL_CALL_ARGS -> {
                    AguiEvent.ToolCallArgs args = (AguiEvent.ToolCallArgs) ev;
                    artifacts.toolCallArgs(userId, sessionId, args.toolCallId(), args.delta());
                }
                case TOOL_CALL_RESULT -> {
                    // 记文件引用要在结果事件上：TOOL_CALL_END 时工具还没执行，
                    // write_file 的目标文件还不存在，那时解析路径一个都命中不了
                    AguiEvent.ToolCallResult result = (AguiEvent.ToolCallResult) ev;
                    artifacts.toolCallCompleted(userId, workspaceIdOf(key), sessionId, result.toolCallId());
                }
                case CUSTOM -> trackUsage(key, sessionId, (AguiEvent.Custom) ev);
                case RUN_ERROR -> {
                    AguiEvent.RunError err = (AguiEvent.RunError) ev;
                    String msg = err.message() == null ? "调用失败" : err.message();
                    long elapsed = System.currentTimeMillis() - start;
                    stopping.remove(key);
                    updateState(key, sessionId, s -> {
                        s.setRunning(false);
                        s.setError(msg);
                        s.setSeq(s.getSeq() + 1);
                        s.setDurationMs(elapsed);
                    });
                    AppLog.error("AG-UI run 失败: session=%s code=%s message=%s",
                            sessionId, err.code(), msg);
                    artifacts.endRun(userId, sessionId);
                }
                case RUN_FINISHED -> {
                    // Set.remove 返回 boolean：true 表示这个 session 确实被标记过「用户停止」
                    boolean stopped = stopping.remove(key);
                    long elapsed = System.currentTimeMillis() - start;
                    // 本轮是不是「停下来等用户」：AG-UI 没有独立的中断事件，
                    // 中断挂在 RUN_FINISHED 的 outcome 上（outcome.type=interrupt）。
                    // 见 tools/AguiInterruptEncodeProbe.java 编出来的实际 JSON。
                    List<AguiEvent.Interrupt> interrupts = interruptsOf(ev);
                    if (!interrupts.isEmpty()) {
                        Map<String, AguiEvent.Interrupt> map =
                                pendingInterrupts.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
                        interrupts.forEach(it -> {
                            if (it.id() != null && !it.id().isBlank()) {
                                map.put(it.id(), it);
                            }
                        });
                    }
                    updateState(key, sessionId, s -> {
                        s.setRunning(false);
                        s.setSeq(s.getSeq() + 1);
                        s.setDurationMs(elapsed);
                        s.setInterrupts(interrupts);
                    });
                    artifacts.endRun(userId, sessionId);
                    if (!interrupts.isEmpty()) {
                        AppLog.info("本轮等待用户处理: workspace=%s session=%s 中断=%s",
                                workspaceIdOf(key), sessionId, describe(interrupts));
                        return;
                    }
                    // key = userId/workspaceId/sessionId，中段是 workspaceId
                    AppLog.info("%s: workspace=%s session=%s 耗时=%dms",
                            stopped ? "AG-UI 生成已被用户停止" : "AG-UI 生成成功",
                            workspaceIdOf(key), sessionId, elapsed);
                }
                default -> {
                    // 其余事件（文本分片起止、工具参数/结果、步骤、推理起止等）只给前端渲染，
                    // 不影响状态快照
                }
            }
        } catch (Exception e) {
            AppLog.warn("AG-UI 事件旁路处理异常（已忽略）: %s", e);
        }
    }

    /**
     * 解析 {@code CUSTOM(name=token_usage)} 事件，取「本次 run 累计」的用量。
     *
     * <p>官方适配器给的 value 是 {@code Map{delta: Map, cumulative: Map, replyId, modelCall}}，
     * 里面的键形如 {@code inputTokens / outputTokens / totalTokens}。
     * 结构随版本可能变，故全部走容错解析，取不到就保持原值。
     */
    private void trackUsage(String key, String sessionId, AguiEvent.Custom custom) {
        if (!"token_usage".equals(custom.name()) || !(custom.value() instanceof Map<?, ?> value)) {
            return;
        }
        if (!(value.get("cumulative") instanceof Map<?, ?> cumulative)) {
            return;
        }
        int in = intOf(cumulative.get("inputTokens"));
        int out = intOf(cumulative.get("outputTokens"));
        int total = intOf(cumulative.get("totalTokens"));
        updateState(key, sessionId, s -> {
            s.setInputTokens(in);
            s.setOutputTokens(out);
            s.setTotalTokens(total);
        });
    }

    private static int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    /** 中断的种类（授权确认 / 提问 …），取自适配器写进 metadata 的约定键 */
    public static String kindOf(AguiEvent.Interrupt it) {
        return strMeta(it, "agentscope.interruptKind");
    }

    /** 中断涉及的工具名 */
    public static String toolNameOf(AguiEvent.Interrupt it) {
        return strMeta(it, "toolName");
    }

    private static String strMeta(AguiEvent.Interrupt it, String key) {
        Map<String, Object> meta = it.metadata();
        Object v = meta == null ? null : meta.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    /**
     * 从中断事件里取「本轮停下来等用户」的那批中断。
     *
     * <p>{@code AguiEvent.Interrupt} 在这个版本里<b>不是</b> {@code AguiEvent}，
     * {@code AguiEventType} 也没有 INTERRUPT —— 它只出现在
     * {@code RUN_FINISHED.outcome.interrupts}（{@code RunFinishedInterruptOutcome}）里，
     * 所以只能这样取。普通成功的那轮没有 outcome 字段。
     */
    private static List<AguiEvent.Interrupt> interruptsOf(AguiEvent ev) {
        if (ev instanceof AguiEvent.RunFinished finished
                && finished.outcome() instanceof AguiEvent.RunFinishedInterruptOutcome outcome
                && outcome.interrupts() != null) {
            return outcome.interrupts();
        }
        return List.of();
    }

    private static String describe(List<AguiEvent.Interrupt> interrupts) {
        StringBuilder sb = new StringBuilder();
        for (AguiEvent.Interrupt it : interrupts) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(toolNameOf(it)).append('/').append(kindOf(it))
                    .append('#').append(it.id());
        }
        return sb.toString();
    }

    // ---------- 发起一轮之前的前置步骤 ----------

    /** 会话准备的结果：真实 sessionId 与本轮生效的模型 */
    private record Prepared(String sessionId, String modelId, boolean fullAccess) {
    }

    /**
     * 校验入参、准备会话、解析本轮模型。发起一轮（{@link #startAguiRun}）与
     * 恢复一轮（{@link #startAguiResume} 的轻量校验）都以它为准。
     *
     * <p>校验不通过时同步抛 {@link ApiException}，由 GlobalExceptionHandler
     * 返回 400 + JSON —— 前端能 catch 到可读原因，而不是拿到一个看似成功的空流。
     */
    private Prepared prepare(String workspaceId, String userId, String sessionId,
                             String text, String modelId) {
        if (text == null || text.isBlank()) {
            throw new ApiException(400, "消息内容为空");
        }
        if (!modelsService.hasUsableModel(userId)) {
            throw new ApiException(400, "尚未配置可用的模型，请先在「模型配置」里添加模型并填写 API Key");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new ApiException(400, "缺少 workspaceId");
        }
        workspaces.require(userId, workspaceId);

        SessionInfo info = sessions.ensure(userId, workspaceId, sessionId, text);
        String realId = info.getSessionId();

        // 生效模型：本轮指定 > 该会话上次用的 > 全局默认。记回会话索引，
        // 这样重新进入这个会话时能恢复上次选的模型（新会话则取默认）。
        String effective = resolveModel(userId, info, modelId);
        if (effective != null && !effective.equals(info.getModelId())) {
            sessions.setModel(userId, workspaceId, realId, effective);
        }
        return new Prepared(realId, effective, info.isFullAccess());
    }

    /** 开始新一轮前重置状态快照 */
    private void resetState(String key, String sessionId) {
        updateState(key, sessionId, s -> {
            s.setContent("");
            s.setReasoning("");
            s.setError("");
            s.setRunning(true);
            s.setSeq(s.getSeq() + 1);
            s.setInterrupts(List.of());
            // 清掉上一轮的统计，否则新一轮生成期间会显示上一轮的耗时与 token
            s.setDurationMs(0L);
            s.setInputTokens(0);
            s.setOutputTokens(0);
            s.setTotalTokens(0);
        });
    }

    /**
     * 决定这轮对话用哪个模型。
     *
     * <p>指定或记录的那条被删掉、或没配 Key 时<b>静默回落</b>到默认模型 ——
     * 否则「删了一个模型，用到它的会话就全废了」。
     */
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
    public void stop(String workspaceId, String userId, String sessionId) {
        if (workspaceId == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        AppLog.info("请求停止生成: workspace=%s session=%s", workspaceId, sessionId);

        // 实例的缓存键里带模型和「完全访问」开关，所以要先从会话索引问出这套配置。
        // 也只在实例确实存在时才打「用户停止」标记 —— 否则标记会残留下来，
        // 让该会话下一次真正的失败被误判成「用户主动停止」。
        SessionInfo info = sessions.require(userId, workspaceId, sessionId);
        HarnessAgent agent = agents.find(userId, workspaceId, info == null ? null : info.getModelId(),
                info != null && info.isFullAccess());
        if (agent == null) {
            AppLog.info("停止生成: 该会话没有活跃的 agent 实例，跳过中断");
            return;
        }

        String key = key(userId, workspaceId, sessionId);
        stopping.add(key);
        try {
            agent.interrupt(userId, sessionId);
        } catch (Exception e) {
            stopping.remove(key);
            AppLog.warn("中断失败: %s", e.getMessage());
        }
    }

    private void stopIfRunning(String workspaceId, String userId, String sessionId) {
        StreamState s = states.get(key(userId, workspaceId, sessionId));
        if (s != null && s.isRunning()) {
            stop(workspaceId, userId, sessionId);
        }
    }

    public StreamState snapshot(String userId, String workspaceId, String sessionId) {
        StreamState s = states.get(key(userId, workspaceId, sessionId));
        return s == null ? new StreamState(sessionId) : copyOf(s);
    }

    // ---------- 内部工具 ----------

    private static String key(String userId, String workspaceId, String sessionId) {
        return userId + "/" + workspaceId + "/" + sessionId;
    }

    /** 从 {@link #key} 里取中段的 workspaceId（key 的格式是本类定的，这里只做一次解析） */
    private static String workspaceIdOf(String key) {
        int from = key.indexOf('/');
        int to = key.lastIndexOf('/');
        return from < 0 || to <= from ? "" : key.substring(from + 1, to);
    }

    private void updateState(String key, String sessionId, java.util.function.Consumer<StreamState> fn) {
        StreamState s = states.computeIfAbsent(key, k -> new StreamState(sessionId));
        synchronized (s) {
            fn.accept(s);
            s.setUpdatedAt(System.currentTimeMillis());
        }
    }

    private static StreamState copyOf(StreamState src) {
        StreamState c = new StreamState();
        synchronized (src) {
            c.setSessionId(src.getSessionId());
            c.setContent(src.getContent());
            c.setReasoning(src.getReasoning());
            c.setRunning(src.isRunning());
            c.setError(src.getError());
            c.setSeq(src.getSeq());
            c.setUpdatedAt(src.getUpdatedAt());
            c.setDurationMs(src.getDurationMs());
            c.setInputTokens(src.getInputTokens());
            c.setOutputTokens(src.getOutputTokens());
            c.setTotalTokens(src.getTotalTokens());
            c.setInterrupts(new ArrayList<>(src.getInterrupts()));
        }
        return c;
    }
}
