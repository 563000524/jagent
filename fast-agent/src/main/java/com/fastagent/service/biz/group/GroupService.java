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
 * 分组管理：登记文件的 CRUD。
 *
 * <p>分组自己的数据（对话列表 / 交付文件 / 消息流）固定落在
 * {@code ~/.jagent/<userId>/group/<groupId>/}，用户只提供名称与描述，不再指定目录；
 * {@code group.json} 是唯一登记表。AgentScope 的数据空间则按用户隔离，落在
 * {@code ~/.jagent/<userId>/workspace/}，同一用户的所有分组共用一份，由 harness 自己管。
 *
 * <p><b>一致性策略</b>：删除默认只摘登记；{@code purgeData=true} 时才删该分组的
 * {@code group/<groupId>/} 目录（它完全由应用托管，可以整目录删）。
 * <b>绝不删 workspace</b> —— 那份由该用户的所有分组共享，删了会影响其它分组。
 */
@Service
public class GroupService {

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    /** 登记表文件：~/.jagent/<userId>/group.json */
    public Path registryFile(String userId) {
        return UserPaths.of(userId).groupFile();
    }

    /** 分组自己的数据目录（对话列表 / 交付文件 / 消息流）：~/.jagent/<userId>/group/<groupId>/ */
    public Path groupDir(String userId, String groupId) {
        return UserPaths.of(userId).groupDir(groupId);
    }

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
        Group g = new Group(AppConstants.DEFAULT_GROUP_ID, AppConstants.DEFAULT_GROUP_NAME, userId);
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

    /** 取分组数据目录（{@code group/<groupId>/}）；不存在则创建。顺带校验分组归属 */
    public Path pathOf(String userId, String groupId) {
        require(userId, groupId);
        Path dir = groupDir(userId, groupId);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new ApiException(500, "创建分组数据目录失败: " + e.getMessage());
        }
        return dir;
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

    /** 新建分组：目录按固定规则生成，不存在则创建 */
    public Group create(String userId, String name, String description) {
        String n = (name == null || name.isBlank()) ? "未命名分组" : name.trim();
        Group g = new Group(newId(), n, userId);
        g.setDescription(description == null ? "" : description.trim());

        Path data = groupDir(userId, g.getId());
        try {
            Files.createDirectories(data);
        } catch (IOException e) {
            throw new ApiException(500, "创建分组数据目录失败: " + e.getMessage());
        }

        List<Group> all = readAll(userId);
        all.add(g);
        writeAll(userId, all);
        AppLog.info("创建分组: id=%s name=%s owner=%s 目录=%s", g.getId(), n, userId, data);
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
            // 只删这个分组自己的 group/<id>/。workspace 由该用户所有分组共享，绝不能碰。
            Path data = groupDir(userId, groupId);
            deleteRecursively(data);
            AppLog.info("已删除分组数据目录: %s", data);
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
