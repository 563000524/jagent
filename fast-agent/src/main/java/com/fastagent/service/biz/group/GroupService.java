package com.fastagent.service.biz.group;

import com.fastagent.constant.AppConstants;
import com.fastagent.entity.group.Group;
import com.fastagent.util.ApiException;
import com.fastagent.util.JsonFiles;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/**
 * 分组管理：登记文件的 CRUD + 项目目录解析。
 *
 * <p><b>一个分组 = 一个项目目录</b>（{@code group.json} 里的 {@code projectPath}）。
 * 新建分组时用户选目录；首次会话在该目录下建 {@code .jagent/}，<b>只放分组记忆</b>
 * （见 {@link #agentDir}）。AgentScope 自己的工作空间在 {@code ~/.jagent/.agentscope/<userId>/}，
 * 应用自己的数据（会话列表 / 每轮事件流）在 {@code ~/.jagent/<userId>/group/<groupId>/}，
 * 都不往用户项目里塞。
 *
 * <p><b>一致性策略</b>：删除默认只摘登记；{@code purgeData=true} 时删该分组的
 * {@code group/<groupId>/}。内置项目目录（默认分组的 {@code projects/<id>/}）一并删；
 * <b>用户自己选的项目目录绝不删</b> —— 那里面是用户的代码，.jagent 只是其中一个子目录。
 */
@Service
public class GroupService {

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    /** 登记表文件：~/.jagent/<userId>/group.json */
    public Path registryFile(String userId) {
        return UserPaths.of(userId).groupFile();
    }

    /** 分组自己的数据目录（对话列表 / 事件流）：{@code ~/.jagent/<userId>/group/<groupId>/} */
    public Path groupDir(String userId, String groupId) {
        return UserPaths.of(userId).groupDir(groupId);
    }

    /**
     * 分组的<b>项目目录</b>：agent 的落脚点，也是用户在界面里看到的那个目录。
     *
     * <p>绑定了就用绑定的；没绑定（默认分组）回落到
     * {@code ~/.jagent/<userId>/projects/<groupId>/}，保证每个分组都有一个可用的现场。
     */
    public Path projectDir(String userId, Group g) {
        String p = g == null ? null : g.getProjectPath();
        if (p != null && !p.isBlank()) {
            return Path.of(p).toAbsolutePath().normalize();
        }
        return UserPaths.of(userId).defaultProjectDir(g == null ? AppConstants.DEFAULT_GROUP_ID : g.getId());
    }

    /**
     * 分组记忆目录：{@code <项目目录>/.jagent/}。AgentScope 的框架数据不在这里
     * （在 {@code ~/.jagent/.agentscope/<userId>/}），这个目录只放 {@code MEMORY.md}。
     *
     * <p>首次调用时建目录并播种 {@code MEMORY.md}（分组记忆）—— 这就是「第一次会话时在
     * 分组目录下建 .jagent」那一步。幂等：已存在就只补缺失的文件。
     */
    public Path agentDir(String userId, Group g) {
        Path dir = projectDir(userId, g).resolve(AppConstants.PROJECT_AGENT_DIR);
        try {
            Files.createDirectories(dir);
            Path memory = dir.resolve(AppConstants.MEMORY_MD);
            if (!Files.exists(memory)) {
                Files.writeString(memory, GROUP_MEMORY_TEMPLATE, java.nio.charset.StandardCharsets.UTF_8);
                AppLog.info("已播种分组记忆: %s", memory);
            }
        } catch (IOException e) {
            throw new ApiException(500, "创建分组数据目录失败: " + e.getMessage());
        }
        return dir;
    }

    /** 分组记忆文件：{@code <项目目录>/.jagent/MEMORY.md} */
    public Path groupMemoryFile(String userId, Group g) {
        return agentDir(userId, g).resolve(AppConstants.MEMORY_MD);
    }

    /** 分组记忆的初始内容；注入时会滤掉标题与引用说明，只留用户写下的条目 */
    private static final String GROUP_MEMORY_TEMPLATE = """
            # 分组记忆

            > 记这个项目的约定（做什么、技术栈、目录结构、踩过的坑），只对本分组生效。
            > 一行一条，写完就删掉这些说明。
            """;

    // ---------- 查询 ----------

    /** 列出某用户的分组（默认分组置顶，其余按更新时间倒序） */
    public List<Group> list(String userId) {
        if (userId != null) {
            ensureDefault(userId);
        }
        List<Group> out = new ArrayList<>();
        for (Group g : readAll(userId)) {
            if (userId == null || userId.equals(g.getOwnerId())) {
                out.add(g);
            }
        }
        // 默认分组永远排第一：它承载「未指定分组」的会话，是界面入口
        out.sort(Comparator
                .comparing((Group g) -> !AppConstants.DEFAULT_GROUP_ID.equals(g.getId()))
                .thenComparing(Group::getUpdatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    /**
     * 确保该用户有默认分组：没有就补一条登记 + 建目录。幂等。
     *
     * <p>不能直接复用 {@link #create}（它会生成随机 id），这里用固定 id 直接构造。
     * 登录时不必调 —— 前端进主界面必走 list，那里已经 ensure；但 chat/run 可能
     * 在 list 之前到达，所以 {@link #require} 对空 id 也会走这里。
     */
    public synchronized Group ensureDefault(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        Group existing = requireByIdOrNull(userId, AppConstants.DEFAULT_GROUP_ID);
        if (existing != null) {
            return existing;
        }
        // 默认分组没有项目目录：落到该用户数据目录下的 projects/default/，保证 agent 有地方干活
        Path project = UserPaths.of(userId).defaultProjectDir(AppConstants.DEFAULT_GROUP_ID);
        Group g = new Group(AppConstants.DEFAULT_GROUP_ID, AppConstants.DEFAULT_GROUP_NAME, userId,
                project.toString());
        g.setDescription("未指定分组的会话记录在这里");
        Path data = groupDir(userId, AppConstants.DEFAULT_GROUP_ID);
        try {
            Files.createDirectories(data);
        } catch (IOException e) {
            throw new ApiException(500, "创建默认分组目录失败: " + e.getMessage());
        }
        List<Group> all = readAll(userId);
        if (all.stream().noneMatch(x -> AppConstants.DEFAULT_GROUP_ID.equals(x.getId()))) {
            all.add(g);
            writeAll(userId, all);
        }
        AppLog.info("创建默认分组: owner=%s 目录=%s", userId, data);
        return g;
    }

    /** 取分组并校验归属；id 为空时回落到默认分组 */
    public Group require(String userId, String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return ensureDefault(userId);
        }
        Group g = requireByIdOrNull(userId, groupId);
        if (g == null) {
            throw new ApiException(404, "分组不存在");
        }
        if (userId != null && !userId.equals(g.getOwnerId())) {
            throw new ApiException(403, "无权访问该分组");
        }
        return g;
    }

    /** 解析出真实分组 id：空 → 默认分组（建好登记与目录） */
    public String resolve(String userId, String groupId) {
        return require(userId, groupId).getId();
    }

    private Group requireByIdOrNull(String userId, String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return null;
        }
        return readAll(userId).stream()
                .filter(g -> groupId.equals(g.getId()))
                .findFirst()
                .orElse(null);
    }

    // ---------- 写 ----------

    /**
     * 新建分组：绑定一个项目目录。
     *
     * <p>目录必须是已存在的目录（界面通过原生「选择文件夹」拿到绝对路径）；
     * 同一个目录不能被两个分组同时占用 —— 否则两个分组的 {@code .jagent/} 是同一份，
     * 记忆与状态会互相踩。
     *
     * <p>这里<b>不</b>创建 {@code .jagent/}：第一次真正会话时才建（见 {@link #agentDir}），
     * 免得「只是加个分组看看」就往用户项目里塞目录。
     *
     * @param projectPath 项目目录绝对路径
     * @param name        显示名；为空时取目录名
     */
    public Group create(String userId, String projectPath, String name) {
        if (projectPath == null || projectPath.isBlank()) {
            throw new ApiException(400, "请先选择一个项目目录");
        }
        Path dir;
        try {
            dir = Path.of(projectPath.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new ApiException(400, "目录路径不合法: " + projectPath);
        }
        if (!Files.isDirectory(dir)) {
            throw new ApiException(400, "目录不存在: " + dir);
        }
        String real = dir.toString();
        for (Group x : readAll(userId)) {
            if (real.equalsIgnoreCase(x.getProjectPath())) {
                throw new ApiException(400, "这个目录已经被分组「" + x.getName() + "」占用");
            }
        }

        String n = (name == null || name.isBlank()) ? dir.getFileName().toString() : name.trim();
        Group g = new Group(newId(), n, userId, real);

        Path data = groupDir(userId, g.getId());
        try {
            Files.createDirectories(data);
        } catch (IOException e) {
            throw new ApiException(500, "创建分组数据目录失败: " + e.getMessage());
        }

        List<Group> all = readAll(userId);
        all.add(g);
        writeAll(userId, all);
        AppLog.info("创建分组: id=%s name=%s owner=%s 项目=%s", g.getId(), n, userId, real);
        return g;
    }

    /**
     * 摘掉登记。
     *
     * <p>默认只删登记、不动磁盘；{@code purgeData=true} 时整目录删掉 —— 该目录完全由
     * 应用托管（不含用户自有文件），可以安全清空。
     */
    public void delete(String userId, String groupId, boolean purgeData) {
        // 默认分组承载所有「未指定分组」的会话，删了会让那些会话无家可归
        if (AppConstants.DEFAULT_GROUP_ID.equals(groupId)) {
            throw new ApiException(400, "默认分组不能删除");
        }
        Group g = require(userId, groupId);
        List<Group> all = readAll(userId);
        all.removeIf(x -> groupId.equals(x.getId()));
        writeAll(userId, all);
        AppLog.info("移除分组登记: id=%s name=%s", groupId, g.getName());

        if (purgeData) {
            // 只删应用自己托管的 group/<id>/（会话列表 + 事件流）。
            // 用户项目目录及其 .jagent/ 一律不动：那里面是用户的代码，删了是事故。
            Path data = groupDir(userId, groupId);
            deleteRecursively(data);
            AppLog.info("已删除分组数据目录: %s", data);
            // 内置项目目录（默认分组的 projects/<id>/）本来就归应用管，可以一并清掉
            if (g.getProjectPath() == null || g.getProjectPath().isBlank()) {
                Path project = UserPaths.of(userId).defaultProjectDir(groupId);
                deleteRecursively(project);
                AppLog.info("已删除内置项目目录: %s", project);
            } else {
                AppLog.info("保留用户项目目录: %s", g.getProjectPath());
            }
        }
    }

    /** 更新最后活跃时间（会话变动时调用） */
    public void touch(String userId, String groupId) {
        List<Group> all = readAll(userId);
        boolean changed = false;
        for (Group g : all) {
            if (groupId.equals(g.getId())) {
                g.setUpdatedAt(OffsetDateTime.now());
                changed = true;
            }
        }
        if (changed) {
            writeAll(userId, all);
        }
    }

    // ---------- 登记表读写 ----------

    private List<Group> readAll(String userId) {
        Path f = registryFile(userId);
        if (!Files.isRegularFile(f)) {
            return new ArrayList<>();
        }
        lock.readLock().lock();
        try {
            List<Group> list = JsonFiles.reader().readValue(f.toFile(), new TypeReference<>() {
            });
            List<Group> out = new ArrayList<>();
            if (list != null) {
                for (Group g : list) {
                    if (g != null && g.getId() != null) {
                        out.add(g);
                    }
                }
            }
            return out;
        } catch (IOException e) {
            AppLog.error(e, "分组登记表解析失败（按空处理）: %s", f);
            return new ArrayList<>();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 整表落盘：先写临时文件再原子替换，避免半截写入丢掉全部登记。
     */
    private void writeAll(String userId, List<Group> all) {
        Path f = registryFile(userId);
        lock.writeLock().lock();
        try {
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            JsonFiles.writer().writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), all);
            try {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException atomicFailed) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            AppLog.error(e, "分组登记表写入失败: %s", f);
            throw new ApiException(500, "保存分组登记失败: " + e.getMessage());
        } finally {
            lock.writeLock().unlock();
        }
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    AppLog.warn("删除失败: %s", p);
                }
            });
        } catch (IOException e) {
            AppLog.error(e, "删除目录失败: %s", dir);
        }
    }
}
