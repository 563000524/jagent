package com.fastagent.service.biz.tool;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 工具开关的读写，落盘于 harness 自己认的那个文件：
 * {@code ~/.jagent/.agentscope/<userId>/tools.json}。
 *
 * <p><b>只动 deny，不碰 allow。</b>allow 非空会把自有工具（deliver_file）和 ask_user
 * 一起过滤掉（它们的名字不在 harness 的平台工具名单里）；deny 是逐个物理移除，最可控。
 * 所以「开」= 不出现在 deny 里，「关」= 出现在 deny 里。
 *
 * <p>文件里的其他字段（{@code mcpServers}、{@code defaultToolsEnabled}、
 * {@code strictAllow}）原样保留 —— 用户可能手工配过 MCP。
 */
@Service
public class ToolService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    /** 用户当前关掉的工具名 */
    private final ConcurrentHashMap<String, Set<String>> disabledCache = new ConcurrentHashMap<>();

    public Path toolsFile(String userId) {
        return UserPaths.workspaceRoot().resolve(userId).resolve("tools.json");
    }

    /** 当前被关掉的工具名 */
    public Set<String> disabled(String userId) {
        Set<String> cached = disabledCache.get(userId);
        if (cached != null) {
            return cached;
        }
        Set<String> deny = readDeny(toolsFile(userId));
        disabledCache.put(userId, deny);
        return deny;
    }

    public boolean isEnabled(String userId, String toolName) {
        return !disabled(userId).contains(toolName);
    }

    /**
     * 保存开关：allNames 里不在 enabled 的一律进 deny。
     * allNames 由配置页从实际 agent 枚举后回传 —— 保证新工具/未分组工具也能被正确关闭。
     */
    public Set<String> save(String userId, List<String> enabled, List<String> allNames) {
        Set<String> on = new LinkedHashSet<>(enabled == null ? List.of() : enabled);
        Set<String> deny = new LinkedHashSet<>(ToolCatalog.DEFAULT_DENY);
        for (String name : allNames == null ? ToolCatalog.implementedNames() : allNames) {
            if (!on.contains(name)) {
                deny.add(name);
            }
        }
        lock.writeLock().lock();
        try {
            writeDeny(toolsFile(userId), deny);
            disabledCache.put(userId, deny);
        } finally {
            lock.writeLock().unlock();
        }
        AppLog.info("工具开关已保存: user=%s 关闭 %d 个", userId, deny.size());
        return deny;
    }

    private Set<String> readDeny(Path file) {
        // 默认禁用项永远合并进去（如 web_search：harness 无条件注册但无 key 不可用）
        Set<String> deny = new LinkedHashSet<>(ToolCatalog.DEFAULT_DENY);
        if (!Files.exists(file)) {
            return deny;
        }
        try {
            JsonNode root = JSON.readTree(Files.readString(file));
            JsonNode arr = root.path("deny");
            if (arr.isArray()) {
                arr.forEach(n -> {
                    if (n.isTextual() && !n.asText().isBlank()) {
                        deny.add(n.asText());
                    }
                });
            }
        } catch (Exception e) {
            AppLog.warn("读取 tools.json 失败（按全开处理）: %s", e.getMessage());
        }
        return deny;
    }

    private void writeDeny(Path file, Set<String> deny) {
        ObjectNode root;
        try {
            if (Files.exists(file)) {
                JsonNode old = JSON.readTree(Files.readString(file));
                root = old.isObject() ? (ObjectNode) old : JSON.createObjectNode();
            } else {
                root = JSON.createObjectNode();
                root.put("defaultToolsEnabled", true);
            }
            ArrayNode arr = JSON.createArrayNode();
            new ArrayList<>(deny).forEach(arr::add);
            root.set("deny", arr);
            Files.createDirectories(file.getParent());
            Files.writeString(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        } catch (Exception e) {
            AppLog.error(e, "写入 tools.json 失败: %s", e.getMessage());
            throw new IllegalStateException("保存工具开关失败: " + e.getMessage(), e);
        }
    }
}
