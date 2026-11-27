package com.fastagent.util;

import com.fastagent.constant.AppConstants;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 按登录用户解析数据路径。
 *
 * <p>用户目录下按「分组」收拢分组级数据；AgentScope 的数据空间（{@code .agentscope/}）
 * 在<b>用户目录之外、与 userId 同级</b>，其下再按 userId 分一层（框架自己拼）——
 * 同一用户的所有分组共用一份，各用户之间互不可见：
 * <pre>
 * ~/.jagent/
 * ├── &lt;userId&gt;/
 * │   ├── group.json                        分组登记表
 * │   ├── models.json                       模型配置（含 API Key）
 * │   ├── config.yaml                       系统提示词 / 温度 / 上下文条数
 * │   ├── group/&lt;groupId&gt;/
 * │   │   ├── sessions.json                 该分组的对话列表
 * │   │   └── &lt;sessionId&gt;/…                 会话流水 flow.txt + 每轮事件
 * │   ├── downloads/&lt;threadId&gt;/             agent 产出的文件（一次提问一个目录）
 * │   ├── projects/&lt;groupId&gt;/               没绑定项目目录的分组的回落项目目录
 * │   └── logs/yyyyMMdd/                    按用户、按天归档的日志
 * └── .agentscope/                          AgentScope 自己的工作空间（框架管，别手改）
 *     ├── .state/&lt;userId&gt;/&lt;sessionId&gt;/      AgentState
 *     └── &lt;userId&gt;/                         MEMORY.md / AGENTS.md / agents / memory / skills / tools.json
 * </pre>
 *
 * <p><b>为什么按用户分</b>：模型配置里含 API Key，记忆里含个人偏好，多账号共用一台
 * 机器时不该互相看见。代价是这条路径必须<b>显式传参</b>而不能用 ThreadLocal ——
 * 推理跑在虚拟线程上（见 {@code ChatService.generate}），ThreadLocal 传不过去。
 */
public final class UserPaths {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final String userId;
    private final Path root;

    private UserPaths(String userId) {
        this.userId = sanitize(userId);
        this.root = AppPaths.baseDir().resolve(this.userId);
    }

    /** 取某用户的路径视图；userId 为空时归到 {@code _anonymous} */
    public static UserPaths of(String userId) {
        return new UserPaths(userId);
    }

    /**
     * 净化成可作目录名的 userId。
     *
     * <p>只放行白名单字符：userId 来自登录名，若含 {@code /} 或 {@code ..} 就能把数据
     * 建到 {@code ~/.jagent/} 之外去。非白名单字符统一换成 {@code _}；
     * 全点（{@code .} / {@code ..}）会指向自身或上级，也一并兜底。
     */
    private static String sanitize(String userId) {
        if (userId == null || userId.isBlank()) {
            return "_anonymous";
        }
        String s = userId.trim().replaceAll("[^A-Za-z0-9_.-]", "_");
        return s.replace(".", "").isEmpty() ? "_anonymous" : s;
    }

    /** 净化后的用户 id，即目录名 */
    public String userId() {
        return userId;
    }

    /** 该用户的数据根，已创建 */
    public Path root() {
        return root;
    }

    public Path modelsFile() {
        return root.resolve(AppConstants.MODELS_FILE);
    }

    public Path configFile() {
        return root.resolve(AppConstants.CONFIG_FILE);
    }

    /** 按用户、按天的日志目录；不在这里预建，写日志时按需创建 */
    public Path logsDir() {
        return root.resolve(AppConstants.LOGS_DIR);
    }

    public Path dailyLogDir() {
        return logsDir().resolve(LocalDate.now().format(DAY));
    }

    /** 分组登记表：{@code ~/.jagent/<userId>/group.json} */
    public Path groupFile() {
        return root.resolve(AppConstants.GROUP_FILE);
    }

    /** 所有分组数据的父目录：{@code ~/.jagent/<userId>/group/} */
    public Path groupRoot() {
        return root.resolve(AppConstants.GROUP_DIR);
    }

    /** 某分组的数据目录：{@code ~/.jagent/<userId>/group/<groupId>/} */
    public Path groupDir(String groupId) {
        return groupRoot().resolve(sanitize(groupId));
    }

    /**
     * agent 产出的文件：{@code ~/.jagent/<userId>/downloads/}，<b>按用户、不按分组</b>。
     *
     * <p>里面按 threadId 一层（一次提问一个目录）：{@code downloads/<threadId>/<文件名>}。
     * 路径本身就带着「哪一轮产出的」，所以不需要额外的元数据文件或索引。
     */
    public Path downloadsDir() {
        return root.resolve(AppConstants.DOWNLOADS_DIR);
    }

    /**
     * AgentScope 维护的<b>长期记忆</b>：{@code ~/.jagent/.agentscope/<userId>/MEMORY.md}。
     *
     * <p>这份文件归框架管：{@code WorkspaceContextMiddleware} 每次拼系统提示词时读它注入，
     * 模型可以用 {@code memory_save} 写它、{@code MemoryFlushManager} 也会自动追加。
     * 所以我们<b>不再自己造一份</b>全局记忆 —— 只有「分组记忆」
     * {@code <项目>/.jagent/MEMORY.md} 在框架视野之外，才由我们手工拼进提示词。
     */
    public Path agentMemoryFile() {
        return workspaceDir().resolve(AppConstants.MEMORY_MD);
    }

    /** 未绑定项目目录的分组的回落项目目录：{@code ~/.jagent/<userId>/projects/<groupId>/} */
    public Path defaultProjectDir(String groupId) {
        return root.resolve(AppConstants.PROJECTS_DIR).resolve(sanitize(groupId));
    }

    /**
     * AgentScope 工作空间的<b>根</b>：{@code ~/.jagent/.agentscope/}，与 {@code <userId>/} 同级。
     *
     * <p>框架会在这个根下自己再拼一层 userId，实际数据在 {@link #workspaceDir()}。
     * 传给框架的就是这个根：多用户共用同一个根，各占一个 userId 子目录。
     */
    public static Path workspaceRoot() {
        return AppPaths.baseDir().resolve(AppConstants.AGENTSCOPE_DIR);
    }

    /**
     * 我的 AgentScope 工作空间：{@code ~/.jagent/.agentscope/<userId>/}。
     *
     * <p>技能、工具白名单（{@code tools.json}）、MEMORY.md、AgentState（{@code .state/}）、
     * transcript（{@code agents/}）、每日记忆（{@code memory/}）都由框架在这里维护。
     * 它跟用户的项目目录无关，所以不放 {@code <项目>/.jagent/}——
     * 那里只留分组记忆（{@code MEMORY.md}），用户打开工程不会看到一堆框架文件。
     */
    public Path workspaceDir() {
        return workspaceRoot().resolve(userId);
    }

    /**
     * 建齐该用户的数据结构并播种默认文件。幂等。
     *
     * <p>启动时<b>不</b>调用（那时还不知道谁来登录），延后到该用户第一次访问配置时执行。
     * 播种出来的文件都是「用户可直接手改」的。
     */
    public synchronized void ensureLayout() {
        try {
            Files.createDirectories(root);
            Files.createDirectories(groupRoot());
            Files.createDirectories(workspaceDir());
            AppPaths.seedFile(groupFile(), "[]\n");
            // 模型列表播成空数组：内容归 ModelsService 管，这里只保证「登录后文件就在」——
            // 用户随时可能直接去文件管理器里找它。格式与 ModelsService 的 pretty printer
            // 略有差别（那边是 "[ ]"），但能正常解析，下次保存时会改写成统一格式。
            AppPaths.seedFile(modelsFile(), "[]\n");
        } catch (IOException e) {
            AppLog.error(e, "初始化用户数据目录失败: %s", root);
        }
    }

}
