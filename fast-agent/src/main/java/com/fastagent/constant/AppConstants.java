package com.fastagent.constant;

/**
 * 全局字典值：目录名、文件名、固定标识。
 *
 * <p>这里只放<b>跨类共用的字面量</b>（路径片段、文件名、协议标记）。数值型策略参数
 * （TTL、大小上限、超时、版本号）仍归各自的类 —— 它们不是字典，改的是行为不是命名。
 *
 * <p>新增字典值前先在此找一遍：同一字面量出现在两个类里就该收拢到这里，
 * 避免像 {@code "agents"} 那样一处改了另一处忘记改。
 */
public final class AppConstants {

    private AppConstants() {
    }

    // ---------- 目录名 ----------

    /** 用户数据根：{@code ~/.jagent/} */
    public static final String DATA_DIR = ".jagent";
    /** 分组数据根：{@code ~/.jagent/<userId>/group/} */
    public static final String GROUP_DIR = "group";
    /** 分组内的交付文件目录 */
    public static final String DOWNLOADS_DIR = "downloads";
    /** 没有绑定项目目录的默认分组，回落到 {@code ~/.jagent/<userId>/projects/default/} */
    public static final String PROJECTS_DIR = "projects";
    /** 分组绑定的项目目录里的数据目录名：{@code <项目>/.jagent/}（只放分组记忆） */
    public static final String PROJECT_AGENT_DIR = ".jagent";
    /**
     * AgentScope 自己的工作空间根：{@code ~/.jagent/.agentscope/}，与各 {@code <userId>/} 目录同级。
     *
     * <p>框架会在其下按 userId 再分一层（{@code .agentscope/<userId>/}），所以多用户共用同一个根、
     * 互不可见。技能、工具白名单、AgentState、transcript、每日记忆都由框架在这里维护，
     * 跟用户的项目目录无关，不该混进分组的数据空间 {@code <项目>/.jagent/}。
     *
     * <p>名字带点、且与框架默认根同名（{@code ~/.agentscope}），一眼能看出「这块归框架管，
     * 别手改」；我们只是把它收进数据根下，避免散到用户家目录。
     */
    public static final String AGENTSCOPE_DIR = ".agentscope";
    /** 按天归档的日志目录 */
    public static final String LOGS_DIR = "logs";

    // ---------- 文件名 / 后缀 ----------

    public static final String MODELS_FILE = "models.json";
    public static final String CONFIG_FILE = "config.yaml";
    public static final String GROUP_FILE = "group.json";
    public static final String SESSIONS_FILE = "sessions.json";
    /**
     * 会话目录里的流水索引（{@code group/<gid>/<sid>/flow.txt}）：一行一条
     * {@code {"threadId","kind","createdAt"}}，提问与回答各占一行，按 append 顺序即对话顺序。
     */
    public static final String FLOW_FILE = "flow.txt";
    public static final String AGENTS_MD = "AGENTS.md";
    public static final String MEMORY_MD = "MEMORY.md";
    public static final String LOG_FILE = "fast-agent.log";
    public static final String SATOKEN_FILE = "satoken-sessions.json";
    /**
     * 一次提问的结束事件名：作为该轮事件流的<b>最后一行</b>写入，
     * 读者看到它就收尾（不另建 {@code .done} 旁挂文件）。
     */
    public static final String STREAM_END = "stream_end";

    // ---------- 业务标识 ----------

    /** 默认分组 id：未指定分组的会话落这里 */
    public static final String DEFAULT_GROUP_ID = "default";
    public static final String DEFAULT_GROUP_NAME = "默认分组";
    /** transcript 的 tenant，同时是 workspace 内的目录名 */
    public static final String TRANSCRIPT_TENANT = "agents";
    /** HttpServletRequest 上挂登录用户 id 的 attribute key */
    public static final String ATTR_USER = "fastagent.userId";

    // ---------- 模型供应商 ----------

    public static final String PROVIDER_SILICONFLOW = "siliconflow";
    public static final String PROVIDER_DEEPSEEK = "deepseek";
    public static final String PROVIDER_GLM = "glm";
    public static final String PROVIDER_OPENAI = "openai";
    public static final String PROVIDER_OLLAMA = "ollama";
}
