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
    /** AgentScope 数据空间（按用户隔离）：{@code ~/.jagent/<userId>/workspace/} */
    public static final String WORKSPACE_DIR = "workspace";
    /** 分组数据根：{@code ~/.jagent/<userId>/group/} */
    public static final String GROUP_DIR = "group";
    /** 分组内的交付文件目录 */
    public static final String DOWNLOADS_DIR = "downloads";
    /** 按天归档的日志目录 */
    public static final String LOGS_DIR = "logs";

    // ---------- 文件名 / 后缀 ----------

    public static final String MODELS_FILE = "models.json";
    public static final String CONFIG_FILE = "config.yaml";
    public static final String GROUP_FILE = "group.json";
    /** 历史登记表（迁移用，不是当前格式） */
    public static final String LEGACY_WORKSPACES_FILE = "workspaces.json";
    /** 历史登记表（迁移用，不是当前格式） */
    public static final String LEGACY_WORKSPACE_FILE = "workspace.json";
    public static final String SESSIONS_FILE = "sessions.json";
    public static final String AGENTS_MD = "AGENTS.md";
    public static final String MEMORY_MD = "MEMORY.md";
    public static final String META_FILE = "meta.json";
    public static final String LOG_FILE = "fast-agent.log";
    public static final String SATOKEN_FILE = "satoken-sessions.json";
    /** 一次提问的消息流结束标记 */
    public static final String DONE_SUFFIX = ".done";

    // ---------- 业务标识 ----------

    /** 默认分组 id：未指定分组的会话落这里 */
    public static final String DEFAULT_GROUP_ID = "default";
    public static final String DEFAULT_GROUP_NAME = "默认分组";
    /** transcript 的 tenant，同时是 workspace 内的目录名 */
    public static final String TRANSCRIPT_TENANT = "agents";
    /** 压缩摘要伪装成用户消息时用的 name，界面据此改成提示条 */
    public static final String COMPACTION_SUMMARY = "__compaction_summary__";
    /** HttpServletRequest 上挂登录用户 id 的 attribute key */
    public static final String ATTR_USER = "fastagent.userId";

    // ---------- 模型供应商 ----------

    public static final String PROVIDER_SILICONFLOW = "siliconflow";
    public static final String PROVIDER_DEEPSEEK = "deepseek";
    public static final String PROVIDER_GLM = "glm";
    public static final String PROVIDER_OPENAI = "openai";
    public static final String PROVIDER_OLLAMA = "ollama";
}
