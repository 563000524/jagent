package com.fastagent.service.bus.agent;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import com.fastagent.constant.AppConstants;
import com.fastagent.entity.config.AppConfig;
import com.fastagent.entity.group.Group;
import com.fastagent.entity.model.ModelEntry;
import com.fastagent.service.biz.config.ConfigService;
import com.fastagent.service.biz.group.GroupService;
import com.fastagent.service.biz.model.ModelsService;
import com.fastagent.service.bus.artifact.ArtifactService;
import com.fastagent.service.external.tool.ArtifactTool;
import com.fastagent.service.external.tool.PowerShellTool;
import com.fastagent.service.external.tool.TaskBoardTool;
import com.fastagent.service.external.tool.ViewImageTool;
import com.fastagent.service.external.tool.WidgetTool;
import com.fastagent.service.external.tool.DeferredTool;
import com.fastagent.service.external.tool.AskUserTool;
import com.fastagent.service.external.tool.PythonTool;
import io.agentscope.harness.agent.skill.curator.SkillCuratorConfig;
import io.agentscope.harness.agent.tool.SkillManageConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.File;
import java.time.Duration;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HarnessAgent 实例管理。
 *
 * <p>每个（用户 × 分组 × 模型）一个 agent 实例。分组在这里是<b>一个项目目录</b>：
 * 项目根是 agent 的 cwd（见 {@link com.fastagent.entity.group.Group#getProjectPath()}）。
 * 记忆全部交给 AgentScope：{@code .agentscope/<userId>/MEMORY.md} 由中间件每轮现读现注入
 * （模型可用 {@code memory_save} 写），改了即时生效，不需要重建实例。
 *
 * <p><b>每轮送给模型的上下文</b>由三部分组成：
 * <ol>
 *   <li><b>记忆</b> {@code ~/.jagent/.agentscope/<userId>/MEMORY.md} —— 框架管：中间件每次拼
 *       系统提示词时现读现注入；</li>
 *   <li><b>上 N 轮对话</b> —— AgentScope 的会话状态（N = {@code config.yaml} 的 maxHistory，
 *       超出后由 compaction 折叠）；</li>
 *   <li><b>当前问题</b> —— 本轮的用户输入。</li>
 * </ol>
 *
 * <p>缓存键含 userId：系统提示词与模型配置按用户存，每人一份，不能混用。
 */
@Service
public class AgentService {

    @Autowired
    private ConfigService configService;
    @Autowired
    private ModelsService modelsService;
    @Autowired
    private GroupService groupService;
    @Autowired
    private ArtifactService artifacts;
    @Autowired
    private ArtifactTool artifactTool;
    @Autowired
    private PowerShellTool powerShellTool;
    @Autowired
    private TaskBoardTool taskBoardTool;
    @Autowired
    private ViewImageTool viewImageTool;
    @Autowired
    private WidgetTool widgetTool;
    @Autowired
    private DeferredTool deferredTool;
    @Autowired
    private AskUserTool askUserTool;
    @Autowired
    private PythonTool pythonTool;
    @Autowired
    private com.fastagent.service.external.tool.WebSearchTool webSearchTool;
    private final Map<String, HarnessAgent> cache = new ConcurrentHashMap<>();

    /**
     * 交付约定，追加在用户的系统提示词之后。
     *
     * <p><b>为什么不写进默认提示词</b>：默认提示词只决定「新建配置文件的初始内容」，
     * 老用户的 {@code config.yaml} 里已经是旧文本，改默认值对存量用户无效；
     * 挂在这里则每次构建 agent 都生效。
     *
     * <p>harness 自带的类似提示（「File Isolation Notice」）只在沙箱 / 远程文件系统模式下
     * 注入；本工程用的是本地可写根，那条不会出现，所以这句必须自己写。
     *
     * <p><b>为什么首选 {@code deliver_file}（我们自己的工具）</b>：harness 的
     * {@code deliver_artifact} 只能交付「工作空间里已存在的文件」，于是模型只能先把成品写进
     * 用户的项目目录再交付 —— 用户的工作空间往往就是代码仓库，结果仓库里凭空多出产物目录，
     * 同一个成品还可能出现两份（写一份 + 交付副本）。走 {@code deliver_file} 时内容由模型直接给，
     * 成品只落在 {@code ~/.jagent/<userId>/downloads/}，项目目录干净。
     * 详见 {@link ArtifactTool}。
     */
    private static final String ARTIFACT_INSTRUCTIONS = """
            ## 交付成品文件
            产出成品（代码、文档、报告、表格、图片等）时：
            1. **默认用 deliver_file(fileName, content, description) 交付** —— 把成品内容直接放进
               content，应用会把它存到用户自己的下载目录，界面上出现该文件的卡片（可预览、另存为、打开）。
               这样**不要**往用户的项目目录里写文件：用户的工作空间是他的代码仓库或文档目录，
               不该被产物污染。
            2. 同一个成品只交一次，不要重复交付、也不要在别处再留一份。fileName 只写文件名
               （含扩展名，如 `HelloWorld.java`），不要带目录。
            3. 只有「内容超过 2MB」或「成品本来就是工作空间里已有的文件」时，才把文件写在工作空间里，
               再用 deliver_artifact 交付，此时 filePath 用项目现场的绝对路径。

            交付要静默：不要说「已交付」，也不要提这些工具，界面会自动出现文件卡片。
            中间产物、临时脚本，以及含密钥或隐私的文件不要交付。""";

    /**
     * 授权策略：BYPASS + 一条 ASK 规则（只拦 ask_user）。
     *
     * <p>为什么用 BYPASS：默认模式下「没有规则命中的工具」一律判成 ASK，所有内置工具都会
     * 弹确认框。BYPASS 让未命中的工具直接放行，ask 规则判定优先于模式 —— 于是只有
     * ask_user 会挂起本轮等人回答，其余工具照常执行。
     *
     * <p>危险路径（.ssh/config、.env 等）由框架 built-in checks 强制 ASK，即使 BYPASS
     * 也拦得住，与这里的规则叠加。
     */
    public static final String ASK_TOOL = "ask_user";

    public static final PermissionContextState PERMISSION_CONTEXT =
            PermissionContextState.builder()
                    .mode(PermissionMode.BYPASS)
                    .addAskRule(ASK_TOOL,
                            new PermissionRule(ASK_TOOL, null, PermissionBehavior.ASK, "fast-agent"))
                    .build();


    /**
     * 取（必要时创建）某用户某分组 + 某模型的 agent。
     *
     * <p>模型与用户级资产都是<b>构建期</b>注入的，所以换了模型或换了用户都必须用另一个实例 ——
     * 缓存键因此是 {@code userId|groupId|modelId}。
     *
     * <p>但 {@code workspace()} 与 {@code stateStore} 与模型无关，会话状态按
     * {@code (userId, sessionId)} 存在同一个目录里，所以同一个会话换模型后
     * <b>上下文仍然接得上</b>，这正是切换模型时想要的行为。
     *
     * @param modelId 为空、或指定的模型不存在/不可用，则回落到该用户的默认模型
     */
    public HarnessAgent agentFor(String userId, String groupId, String modelId) {
        String key = key(userId, groupId, modelId);
        return cache.computeIfAbsent(key, k -> build(userId, groupId, modelId));
    }

    /**
     * 只取已存在的实例，不创建。
     *
     * <p>用于「停止生成」这类操作：实例不在缓存里就说明没有正在跑的生成，
     * 不该为了中断而花 1~3 秒构建一个 agent。
     */
    public HarnessAgent find(String userId, String groupId, String modelId) {
        return cache.get(key(userId, groupId, modelId));
    }

    /** 配置变更后重建某用户的全部实例 */
    public void invalidateUser(String userId) {
        String prefix = userId + "|";
        cache.keySet().stream()
                .filter(k -> k.startsWith(prefix))
                .toList()
                .forEach(this::closeAndRemove);
    }

    // ---------- 内部 ----------

    private static String key(String userId, String groupId, String modelId) {
        return userId + "|" + groupId + "|" + (modelId == null ? "" : modelId);
    }

    private void closeAndRemove(String key) {
        HarnessAgent old = cache.remove(key);
        if (old == null) {
            return;
        }
        try {
            old.close();
        } catch (Exception e) {
            AppLog.warn("关闭 HarnessAgent 失败: %s", e.getMessage());
        }
    }

    /**
     * 枚举该用户实际注册的全部工具（忽略 tools.json 的 deny，用于配置页列出可开关项）。
     * 临时构建一个 agent、读完即关，不进缓存。
     */
    public java.util.Set<String> allToolNames(String userId) {
        HarnessAgent a = build(userId, "default", null, true);
        try {
            return a.getToolkit().getToolNames();
        } finally {
            a.close();
        }
    }

    private HarnessAgent build(String userId, String groupId, String modelId) {
        return build(userId, groupId, modelId, false);
    }

    private HarnessAgent build(String userId, String groupId, String modelId, boolean ignoreToolsConfig) {
        AppConfig cfg = configService.get(userId);
        ModelEntry model = modelsService.byId(userId, modelId);
        if (model == null || !model.usable()) {
            if (modelId != null && !modelId.isBlank()) {
                AppLog.warn("会话指定的模型不可用，回落默认：%s", modelId);
            }
            model = modelsService.active(userId);
        }
        // 分组 = 一个项目目录：项目根是 agent 的 cwd
        Group group = groupService.require(userId, groupId);
        // AgentScope 自己的工作空间：~/.jagent/.agentscope/（与用户的 <userId>/ 目录同级），
        // 框架会在其下再拼一层 userId。技能 / tools.json / AgentState / transcript /
        // 每日记忆 / MEMORY.md 都是框架私有数据，混进用户项目里会让工程目录出现一堆无关文件。
        Path ws = UserPaths.workspaceRoot();
        Path state = ws.resolve(".state");
        // 不预建 .state：JsonFileAgentStateStore 构造时会自建 state 根。
        // 技能、工具、记忆目录都由 AgentScope 工作空间自己管。

        AppLog.info("构建 HarnessAgent: user=%s workspace=%s 目录=%s 模型=%s", userId,
                groupId, ws, model == null ? "（未配置）" : model.getId());

        // 文件工具的沙箱范围：默认<b>全机放行</b>。
        //
        // 这里要分清两个目录：
        //   project = 用户选的项目目录（agent 的 cwd），它才是 agent 干活的地方；
        //   ws      = ~/.jagent/.agentscope/<userId>（AgentScope 的数据空间：状态/transcript/技能）。
        // 所以 project 指项目根、ws 单独放行 —— 指错了的话模型写 `src/Main.java`
        // 会落进数据空间，项目根反而看不到。
        //
        // 再放开 user.home 与所有盘符：模型常要读 ~/.m2、临时目录、另一个盘上的源码。
        // 不担心越界 —— shell 默认开着，命令是真实进程、本来就能跳出沙箱，锁文件工具只是自缚手脚。
        Path projectRoot = groupService.projectDir(userId, group);
        LocalFilesystemSpec filesystem = new LocalFilesystemSpec()
                .mode(LocalFsMode.ROOTED)
                .project(projectRoot)
                .projectWritable(true)
                .addRoot(projectRoot)
                .addRoot(ws);
        // addRoot 是追加语义（不是替换）
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            filesystem.addRoot(Paths.get(home));
        }
        File[] diskRoots = File.listRoots();
        if (diskRoots != null) {
            for (File root : diskRoots) {
                filesystem.addRoot(root.toPath());
            }
        }

        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("ws-" + groupId)
                .sysPrompt(cfg.getSystemPrompt() + "\n\n" + ARTIFACT_INSTRUCTIONS)
                .model(buildModel(model, cfg))
                .generateOptions(buildGenerateOptions(cfg))
                // 单轮推理的轮次上限。HarnessAgent.Builder 默认只有 10，对「查资料 → 探测环境
                // → 写文件」这类多步任务极易触顶。触顶后 ReActAgent.summarizing() 会追加一条
                // 「请直接总结」并用 tools=List.of() 再请求一次模型；模型不知道工具已被撤掉，
                // 仍按模板生成工具调用，于是 `<｜...｜ calls>` 这类特殊标记落进 TextBlock，
                // 前端 html:false 一转义就成了一坨没有格式的原文。30 轮给足余量，也仍兜得住死循环。
                .maxIters(30)
                // 长工具自动转后台：工具执行超过该时长仍没结果，AsyncToolMiddleware 就发一个
                // 占位结果让本轮先收尾，工具继续在后台跑；跑完由 InboxMiddleware 从 MessageBus
                // 读回后台完成事件、唤醒下一轮，模型再用 WaitAsyncResultsTool 取结果。
                // 这样 PowerShell 扫盘这类慢命令不会再让整轮「卡住 / 停不掉」。
                // 注意：MessageBus / AsyncToolRegistry / WaitAsyncResultsTool / InboxMiddleware
                // 都是 2.1 框架在 build() 里按 workspace 自动装配的，这里只需给出转后台阈值。
                // executionHostHandlesAsyncWork() 是 Durable 外部宿主专用（开了框架反而不自建
                // bus），当前纯 HarnessAgent 模式不能开。
                .asyncToolTimeout(Duration.ofSeconds(20))
                // 不做人机交互中断：无 ask 规则，所有工具直接执行。
                // 状态里已有的 permission_context 优先于这里（实测），旧会话要调
                // ensurePermissionContext() 把落盘的旧规则迁移过来。
                .permissionContext(PERMISSION_CONTEXT)
                .workspace(ws)
                // Skill 自学习闭环（AgentScope 2.0.4 支持）：
                // ① agent 可自己起草 skill（propose_skill → skills/_drafts/）并编辑已有 skill；
                //    autoPromote=false：草稿要人工晋升，避免模型把临时做法沉淀成"规范"。
                // ② 后台周期整理：30 天不用标 stale、90 天归档到 skills/.archive/（默认一周跑一次）。
                // archive 由框架做；用户手动禁用也走同一目录（见 SkillService）。
                .enableSkillManageTool(SkillManageConfig.defaults())
                .enableSkillCurator(SkillCuratorConfig.builder()
                        .intervalHours(24 * 7)
                        .staleAfterDays(30)
                        .archiveAfterDays(90)
                        .build())
                // 交付能力：挂上之后 harness 会注册 deliver_artifact 工具，
                // 模型产出成品时调用它，文件被交到 ArtifactService 落盘并出现在下载卡片上。
                // 桌面壳的 WebView 没有下载能力，这是用户唯一能拿到文件的通道。
                .artifactDeliveryTarget(artifacts)
                // 再挂一个我们自己的交付工具 deliver_file：模型直接把内容给过来，
                // 成品只落到 ~/.jagent/<userId>/downloads/，不必先写进用户的项目目录。
                // 传入的 Toolkit 会被 harness 继续注册它的内置工具（见 Builder.build 字节码），
                // 所以这里 new 一个空的即可。
                .toolkit(ownToolkit())
                // 状态存储显式指到工作空间内，避免默认写到 ~/.agentscope 造成数据分散
                .stateStore(new JsonFileAgentStateStore(state))
                .compaction(CompactionConfig.builder()
                        // 「上 N 轮对话」的 N 就是配置里的 maxHistory：超过就折叠最老的，
                        // 保留最近 12 条（约 6 轮），免得上下文无限长
                        .triggerMessages(Math.max(8, cfg.getMaxHistory()))
                        .keepMessages(12)
                        .build())
                // 文件工具沙箱（原因见上）：放行「项目根 + 工作空间根 + 全机」
                .filesystem(filesystem);
        // 配置页枚举工具时跳过 tools.json 的 deny，拿到全量工具名
        if (ignoreToolsConfig) {
            builder.disableToolsConfig();
        }
        AppLog.info("文件工具范围: mode=ROOTED project=%s（可写） 数据空间=%s（并放行 home 与各盘符）",
                projectRoot, ws);
        // 技能（.agentscope/skills/ + <userId>/skills/）、工具白名单/MCP（.agentscope/tools.json）、
        // 记忆（MEMORY.md + memory/）都由 HarnessAgent 按工作空间自动加载，这里不再手工装配。

        return builder.build();
    }

    /**
     * 自有工具的<b>唯一注册清单</b>。构建 agent 时只从这里取，
     * 免得新增工具时漏掉某一处。harness 的内置工具由框架自己注册，这里不要重复加。
     */
    private Toolkit ownToolkit() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(artifactTool);
        // WorkBuddy 同能力的补充工具：PowerShell、本地任务板
        // 交付只有 deliver_file 一个入口（content 或 path 二选一），不另设 present_files
        toolkit.registerTool(powerShellTool);
        toolkit.registerTool(taskBoardTool);
        toolkit.registerTool(viewImageTool);
        toolkit.registerTool(widgetTool);
        toolkit.registerTool(deferredTool);
        toolkit.registerTool(askUserTool);
        toolkit.registerTool(pythonTool);
        // 联网搜索：harness 自带的 web_search 硬编码 Tavily、需环境变量且国内不通，
        // 已默认 deny；这里换成 AnySearch（匿名免 key）的自有实现，工具名 search_web
        toolkit.registerTool(webSearchTool);
        return toolkit;
    }

    /**
     * 让<b>已存在</b>的会话也用上「全放行」策略。
     *
     * <p>为什么必须做：AgentScope 只有在「状态不存在」时才用 builder 里的
     * {@code permissionContext} 创建状态；状态一旦落盘（{@code agent_state.json} 里的
     * {@code permission_context}），后续一切以落盘值为准。老会话里落盘的 ask 规则若不迁移，
     * 仍会中断本轮等一个永远没人接的表单。
     *
     * <p>由 {@code ChatService} 在<b>每轮开始前</b>调用：幂等、只读一次状态文件，
     * 规则一致时直接返回。必须在停掉上一轮生成之后调用，否则会把正在跑的会话状态缓存清掉。
     */
    public void ensurePermissionContext(HarnessAgent agent, String userId, String sessionId) {
        if (agent == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            AgentStateStore store = agent.getStateStore();
            if (store == null) {
                return;
            }
            AgentState state = store.get(userId, sessionId, "agent_state", AgentState.class).orElse(null);
            if (state == null) {
                // 新会话：没有落盘状态，框架会用 builder 的配置新建
                return;
            }
            PermissionContextState current = state.getPermissionContext();
            if (PERMISSION_CONTEXT.equals(current)) {
                return;
            }
            state.setPermissionContext(PERMISSION_CONTEXT);
            store.save(userId, sessionId, "agent_state", state);
            agent.clearStateCache(userId, sessionId);
            AppLog.info("已同步会话的授权策略: user=%s session=%s（仅 ask_user 需确认）", userId, sessionId);
        } catch (Exception e) {
            AppLog.warn("同步会话授权策略失败（忽略，按旧策略继续）: %s", e.getMessage());
        }
    }

    private Model buildModel(ModelEntry entry, AppConfig cfg) {
        String baseUrl = entry == null ? "" : entry.baseUrl();
        String key = entry == null ? "" : entry.getApiKey();
        String name = entry == null ? "" : entry.getId();
        return OpenAIChatModel.builder()
                .apiKey(key)
                .baseUrl(baseUrl)
                // URL 里带了自定义路径时按 URL 走，否则用 OpenAI 默认的 /chat/completions
                .endpointPath(entry == null ? "/chat/completions" : entry.endpointPath())
                .modelName(name)
                .stream(true)
                .build();
    }

    private GenerateOptions buildGenerateOptions(AppConfig cfg) {
        GenerateOptions.Builder b = GenerateOptions.builder()
                .temperature(cfg.getTemperature());
        // 硅基流动等 OpenAI 兼容服务用 enable_thinking 开关推理过程
        b.additionalBodyParam("enable_thinking", cfg.isEnableThinking());
        return b.build();
    }
}
