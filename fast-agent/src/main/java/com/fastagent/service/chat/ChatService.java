package com.fastagent.service.chat;

import com.fastagent.config.GlobalExceptionHandler;
import com.fastagent.entity.chat.StreamState;
import com.fastagent.service.agent.AgentRunner;
import com.fastagent.service.common.ApiException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fastagent.AppLog;
import com.fastagent.service.agent.AgentService;
import com.fastagent.service.artifact.ArtifactService;
import com.fastagent.entity.model.ModelEntry;
import com.fastagent.service.model.ModelsService;
import com.fastagent.util.JsonFiles;
import com.fastagent.entity.workspace.SessionInfo;
import com.fastagent.service.workspace.SessionService;
import com.fastagent.service.workspace.WorkspaceService;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 对话编排：会话准备 → HarnessAgent 推理 → AgentScope 事件 → 状态快照。
 *
 * <p>推理完全交给 AgentScope 的 HarnessAgent：
 * <ul>
 *   <li>会话隔离与持久化由 {@code RuntimeContext(userId, sessionId)} 驱动；</li>
 *   <li>工作空间级记忆（AGENTS.md / MEMORY.md / memory）由 harness 自己维护；</li>
 *   <li>停止生成走 {@code agent.interrupt(userId, sessionId)}。</li>
 * </ul>
 *
 * <p>本类只做三件事：校验入参、直接下发 {@link AgentRunner} 的原生事件流、
 * 旁路维护给前端兜底用的状态快照（{@link #track}）。没有 AG-UI 或任何中间协议。
 */
@Service
public class ChatService {

    private static final ObjectMapper JSON = JsonFiles.reader();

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
     * 会话 key → （toolCallId → 待确认事件）：本轮停下来等用户处理的中断。
     *
     * <p>用户答复后要带着这些事件里的 ToolUseBlock 构造 ConfirmResult 去恢复运行，
     * 而恢复请求是前端发起的新一次 HTTP 调用，所以必须在这里缓存。
     * 普通新一轮（用户重新发消息）会清掉它。
     */
    private final Map<String, Map<String, RequireUserConfirmEvent>> pendingInterrupts =
            new ConcurrentHashMap<>();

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

    // ---------- 对话事件通道 ----------

    /**
     * 普通一轮，对应 {@code POST /api/agent/run}。
     *
     * <p>返回的 {@link Flux} <b>冷启动</b>：订阅时才真正开始推理，所以校验异常
     * （消息为空、没配模型、工作空间不属于该用户）会在本方法内同步抛出，
     * 由 {@link com.fastagent.config.GlobalExceptionHandler} 返回 400 + JSON。
     *
     * @param sessionId 前端会话 id，直接作为 AgentScope 的 sessionId
     */
    public Flux<AgentEvent> startRun(String workspaceId, String userId, String sessionId,
                                     String text, String modelId) {
        Prepared p = prepare(workspaceId, userId, sessionId, text, modelId);
        String realId = p.sessionId();
        AppLog.info("受理 run: workspace=%s user=%s session=%s model=%s text长度=%d",
                workspaceId, userId, realId, p.modelId(), text.length());

        // 同一会话若在生成中，先中断
        stopIfRunning(workspaceId, userId, realId);

        String key = key(userId, workspaceId, realId);
        // 上一轮还在等用户处理中断时，不能直接发新消息：核心层会拿「待确认的工具调用」
        // 去匹配本轮输入里的 ConfirmResult，匹配不到就抛 IllegalStateException，
        // 一整轮直接失败。这里提前拦成 400，让前端提示用户先把表单处理掉。
        Map<String, RequireUserConfirmEvent> waiting = pendingInterrupts.get(key);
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

        return AgentRunner.start(agent, realId, text, userId, extra)
                // 旁路维护状态快照：事件流是发给前端的主通道，快照是轮询兜底通道
                .doOnNext(ev -> track(userId, key, realId, ev, start))
                .doOnError(e -> {
                    AppLog.error(e, "AgentScope run 异常: workspace=%s session=%s", workspaceId, realId);
                    fail(userId, key, realId, e, start);
                });
    }

    /**
     * 恢复被 {@code REQUIRE_USER_CONFIRM} 打断的那一轮，对应 {@code POST /api/agent/run} 带 resume。
     *
     * <p>与 {@link #startRun} 的差别：
     * <ul>
     *   <li>没有新的用户消息（{@code text} 可以为空），所以不走 {@code prepare} 的「消息非空」校验；</li>
     *   <li><b>不重置状态快照</b> —— 正文要接着上一轮的半截回答往下写，不能清空；</li>
     *   <li>把用户对每条中断的答复转成 ConfirmResult 回灌，核心层从挂起处继续。</li>
     * </ul>
     *
     * @param resume 前端提交的答复：{@code {interruptId, status, payload}} 列表
     */
    public Flux<AgentEvent> startResume(String workspaceId, String userId, String sessionId,
                                        String modelId, List<Map<String, Object>> resume) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new ApiException(400, "缺少 threadId");
        }
        if (resume == null || resume.isEmpty()) {
            throw new ApiException(400, "缺少 resume 答复");
        }
        if (!modelsService.hasUsableModel(userId)) {
            throw new ApiException(400, "尚未配置可用的模型，请先在「模型配置」里添加模型并填写 API Key");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new ApiException(400, "缺少 workspaceId");
        }
        workspaces.require(userId, workspaceId);

        SessionInfo info = sessions.ensure(userId, workspaceId, sessionId, null);
        String realId = info.getSessionId();
        String effective = resolveModel(userId, info, modelId);
        String key = key(userId, workspaceId, realId);

        Map<String, RequireUserConfirmEvent> interrupted = pendingInterrupts.get(key);
        if (interrupted == null || interrupted.isEmpty()) {
            throw new ApiException(400, "该会话没有待处理的中断，可能已经回答过了");
        }
        List<ConfirmResult> results = confirmResults(interrupted, resume);
        AppLog.info("受理 resume: workspace=%s user=%s session=%s 中断数=%d",
                workspaceId, userId, realId, results.size());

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

        return AgentRunner.resume(agent, realId, userId, extra, results)
                .doOnSubscribe(sub -> {
                    // 这一轮真的要跑了，中断才作废：两侧同时清，保证前端与后端判断一致
                    pendingInterrupts.remove(key);
                    updateState(key, realId, s -> s.setInterrupts(List.of()));
                })
                .doOnNext(ev -> track(userId, key, realId, ev, start))
                .doOnError(e -> {
                    AppLog.error(e, "AgentScope resume 异常: workspace=%s session=%s", workspaceId, realId);
                    fail(userId, key, realId, e, start);
                });
    }

    /**
     * 旁路消费 AgentScope 原生事件，维护 {@link StreamState}。
     *
     * <p>让 {@code /api/chat/snapshot} 兜底链路（事件通道失效时前端轮询补齐）同样有效。
     * 这里<b>只读事件、不改事件</b>，异常也必须吞掉 —— 否则前端界面的一个小问题
     * 会把整轮回答废掉。子 agent 转发来的事件（source 非空）不参与本会话快照。
     */
    private void track(String userId, String key, String sessionId, AgentEvent ev, long start) {
        if (ev.getSource() != null && !ev.getSource().isBlank()) {
            return;
        }
        try {
            switch (ev.getType()) {
                case AGENT_START -> updateState(key, sessionId, s -> {
                    s.setRunning(true);
                    s.setError("");
                });
                case TEXT_BLOCK_DELTA -> {
                    String d = ((TextBlockDeltaEvent) ev).getDelta();
                    if (d != null && !d.isEmpty()) {
                        updateState(key, sessionId, s -> s.setContent(s.getContent() + d));
                    }
                }
                case THINKING_BLOCK_DELTA -> {
                    String d = ((ThinkingBlockDeltaEvent) ev).getDelta();
                    if (d != null && !d.isEmpty()) {
                        updateState(key, sessionId, s -> s.setReasoning(s.getReasoning() + d));
                    }
                }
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
                    // 记文件引用要在结果事件上：TOOL_CALL_END 时工具还没执行，
                    // write_file 的目标文件还不存在，那时解析路径一个都命中不了
                    ToolResultEndEvent result = (ToolResultEndEvent) ev;
                    artifacts.toolCallCompleted(userId, workspaceIdOf(key), sessionId, result.getToolCallId());
                }
                case MODEL_CALL_END -> trackUsage(key, sessionId, (ModelCallEndEvent) ev);
                case REQUIRE_USER_CONFIRM -> trackInterrupts(key, sessionId, (RequireUserConfirmEvent) ev);
                case AGENT_END -> {
                    // remove 返回 boolean：true 表示这个 session 确实被标记过「用户停止」
                    boolean stopped = stopping.remove(key);
                    long elapsed = System.currentTimeMillis() - start;
                    // 停在等用户答复时不能清空 interrupts：前端刷新后还要靠快照恢复表单
                    updateState(key, sessionId, s -> {
                        s.setRunning(false);
                        s.setSeq(s.getSeq() + 1);
                        s.setDurationMs(elapsed);
                    });
                    artifacts.endRun(userId, sessionId);
                    AppLog.info("%s: workspace=%s session=%s 耗时=%dms",
                            stopped ? "生成已被用户停止" : "生成成功",
                            workspaceIdOf(key), sessionId, elapsed);
                }
                default -> {
                    // 其余事件（块起止、工具结果增量、终止原因等）只给前端渲染，不影响快照
                }
            }
        } catch (Exception e) {
            AppLog.warn("事件旁路处理异常（已忽略）: %s", e);
        }
    }

    /** 模型用量：原生事件自带 ChatUsage，不再需要 CUSTOM(token_usage) 那种约定。 */
    private void trackUsage(String key, String sessionId, ModelCallEndEvent ev) {
        ChatUsage usage = ev.getUsage();
        if (usage == null) {
            return;
        }
        updateState(key, sessionId, s -> {
            s.setInputTokens(usage.getInputTokens());
            s.setOutputTokens(usage.getOutputTokens());
            s.setTotalTokens(usage.getTotalTokens());
        });
    }

    /**
     * 一条 REQUIRE_USER_CONFIRM 可能包含多个待确认工具调用。前端按工具调用逐条展示表单，
     * 所以这里也拆成「一条调用一个事件」：id 直接用 toolCallId，恢复时正好按它回灌 ConfirmResult。
     */
    private void trackInterrupts(String key, String sessionId, RequireUserConfirmEvent ev) {
        Map<String, RequireUserConfirmEvent> cache =
                pendingInterrupts.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
        List<AgentEvent> snapshot = new ArrayList<>();
        for (ToolUseBlock tc : ev.getToolCalls()) {
            if (tc == null || tc.getId() == null || tc.getId().isBlank()) {
                continue;
            }
            RequireUserConfirmEvent one = new RequireUserConfirmEvent(
                    tc.getId(), ev.getCreatedAt(), ev.getReplyId(), List.of(tc));
            cache.put(tc.getId(), one);
            snapshot.add(one);
        }
        if (!snapshot.isEmpty()) {
            updateState(key, sessionId, s -> s.setInterrupts(snapshot));
            AppLog.info("本轮等待用户处理: workspace=%s session=%s 中断=%s",
                    workspaceIdOf(key), sessionId, describe(snapshot));
        }
    }

    /** 把前端答复转成核心层认识 ConfirmResult；editedArgs 整份替换工具参数。 */
    private List<ConfirmResult> confirmResults(Map<String, RequireUserConfirmEvent> pending,
                                               List<Map<String, Object>> resume) {
        List<ConfirmResult> out = new ArrayList<>();
        Set<String> answered = new java.util.HashSet<>();
        for (Map<String, Object> item : resume) {
            String id = str(item.get("interruptId"));
            RequireUserConfirmEvent ev = id == null ? null : pending.get(id);
            if (ev == null || ev.getToolCalls().isEmpty()) {
                throw new ApiException(400, "这条中断已过期，请刷新后重试");
            }
            if (!answered.add(id)) {
                throw new ApiException(400, "同一条中断被重复提交：" + id);
            }
            ToolUseBlock original = ev.getToolCalls().get(0);
            Map<String, Object> payload = asMap(item.get("payload"));
            String status = str(item.get("status"));
            boolean approved = !"cancelled".equalsIgnoreCase(status)
                    && Boolean.TRUE.equals(payload.get("approved"));
            Map<String, Object> edited = asMap(payload.get("editedArgs"));
            String reason = approved ? null : str(payload.get("reason"));
            out.add(new ConfirmResult(approved, withEditedArgs(original, edited), null, reason));
        }
        if (out.size() != pending.size()) {
            throw new ApiException(400, "还有未处理的中断，请全部答完再提交");
        }
        return out;
    }

    /** 用户改过参数时重建 ToolUseBlock；content 必须非 null，否则核心层恢复会报参数为空。 */
    private static ToolUseBlock withEditedArgs(ToolUseBlock original, Map<String, Object> edited) {
        if (edited.isEmpty() && original.getContent() != null) {
            return original;
        }
        Map<String, Object> input = new LinkedHashMap<>();
        if (original.getInput() != null) {
            input.putAll(original.getInput());
        }
        input.putAll(edited);
        String content;
        try {
            content = JSON.writeValueAsString(input);
        } catch (Exception e) {
            content = original.getContent();
        }
        return ToolUseBlock.builder()
                .id(original.getId())
                .name(original.getName())
                .input(input)
                .content(content)
                .metadata(original.getMetadata())
                .state(original.getState())
                .build();
    }

    /** 流故障：与「正常收尾」走同一套状态字段，但记下可读错误。 */
    private void fail(String userId, String key, String sessionId, Throwable e, long start) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        stopping.remove(key);
        updateState(key, sessionId, s -> {
            s.setRunning(false);
            s.setError(msg);
            s.setSeq(s.getSeq() + 1);
            s.setDurationMs(System.currentTimeMillis() - start);
        });
        artifacts.endRun(userId, sessionId);
    }

    private static String describe(List<AgentEvent> interrupts) {
        StringBuilder sb = new StringBuilder();
        for (AgentEvent ev : interrupts) {
            if (!(ev instanceof RequireUserConfirmEvent confirm)) {
                continue;
            }
            for (ToolUseBlock tc : confirm.getToolCalls()) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(tc.getName()).append('#').append(tc.getId());
            }
        }
        return sb.toString();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Map<String, Object> asMap(Object o) {
        if (!(o instanceof Map<?, ?> m)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    // ---------- 发起一轮之前的前置步骤 ----------

    /** 会话准备的结果：真实 sessionId 与本轮生效的模型 */
    private record Prepared(String sessionId, String modelId, boolean fullAccess) {
    }

    /**
     * 校验入参、准备会话、解析本轮模型。发起一轮（{@link #startRun}）与
     * 恢复一轮（{@link #startResume} 的轻量校验）都以它为准。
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
