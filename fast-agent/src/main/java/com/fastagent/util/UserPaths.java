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
 * <p>用户目录下按「分组」收拢分组级数据；AgentScope 数据空间（{@code workspace/}）
 * 也放在用户目录下，按用户隔离、但不按分组切（同一用户的所有分组共用一份）：
 * <pre>
 * ~/.jagent/&lt;userId&gt;/
 * ├── group.json                        分组登记表
 * ├── models.json                       模型配置（含 API Key）
 * ├── config.yaml                       系统提示词 / 温度 / 上下文条数
 * ├── group/&lt;groupId&gt;/
 * │   ├── sessions.json                 该分组的对话列表
 * │   └── &lt;sessionId&gt;/&lt;threadId&gt;       一次提问的消息流（JSONL + .done）
 * ├── downloads/&lt;threadId&gt;/             agent 产出的文件（一次提问一个目录）
 * ├── workspace/                        AgentScope 数据空间（按用户隔离）
 * │   ├── AGENTS.md                     空间级约定
 * │   └── &lt;userId&gt;/                     AgentScope 自己按 RuntimeContext 的 userId 再分一层
 * │       ├── MEMORY.md
 * │       ├── memory/
 * │       └── agents/ws-&lt;id&gt;/&lt;sid&gt;/events/   transcript
 * └── logs/yyyyMMdd/                    按用户、按天归档的日志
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
     * AgentScope 数据空间：{@code ~/.jagent/<userId>/workspace/}，<b>按用户隔离</b>。
     *
     * <p>不按分组切，同一用户的所有分组共用这一份。AgentScope 自己还会在空间内按
     * RuntimeContext 的 userId 再分出一层 {@code <userId>/} 放记忆与 transcript ——
     * 与外层的用户目录重复，但那是框架自己的命名空间规则，不改。
     */
    public Path workspaceDir() {
        return root.resolve(AppConstants.WORKSPACE_DIR);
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
            // 历史登记表：workspaces.json（复数）→ workspace.json（单数）→ group.json（现在）
            // 只在新文件还不存在时迁移，避免覆盖用户手改过的分组登记。
            Path target = groupFile();
            for (String oldName : new String[]{
                    AppConstants.LEGACY_WORKSPACES_FILE, AppConstants.LEGACY_WORKSPACE_FILE}) {
                Path old = root.resolve(oldName);
                if (Files.isRegularFile(old) && !Files.exists(target)) {
                    Files.move(old, target);
                    AppLog.info("分组登记表已迁移: %s → %s", old, target);
                }
            }
            AppPaths.seedFile(target, "[]\n");
            // 模型列表播成空数组：内容归 ModelsService 管，这里只保证「登录后文件就在」——
            // 用户随时可能直接去文件管理器里找它。格式与 ModelsService 的 pretty printer
            // 略有差别（那边是 "[ ]"），但能正常解析，下次保存时会改写成统一格式。
            AppPaths.seedFile(modelsFile(), "[]\n");
        } catch (IOException e) {
            AppLog.error(e, "初始化用户数据目录失败: %s", root);
        }
    }

}
