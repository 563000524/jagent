package com.fastagent.controller.group;

import com.fastagent.constant.AppConstants;
import com.fastagent.controller.group.req.CreateGroupReq;
import com.fastagent.controller.group.resp.GroupView;

import com.fastagent.AppLog;
import com.fastagent.service.biz.auth.AuthSupport;
import com.fastagent.util.ApiException;
import com.fastagent.util.Opener;
import com.fastagent.entity.group.Group;
import com.fastagent.service.biz.group.GroupService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** 分组接口：列表 / 创建 / 详情 / 移除 / 分组级记录。 */
@RestController
@RequestMapping("/api/groups")
public class GroupController {

    @Autowired
    private GroupService groups;


    @PostMapping("/list")
    public List<GroupView> list(HttpServletRequest req) {
        return groups.list(AuthSupport.requireUserId(req)).stream()
                .map(GroupView::of)
                .toList();
    }

    /**
     * 创建分组：数据目录按固定规则生成 {@code ~/.jagent/<userId>/group/<id>/}，
     * 不存在则自动创建。
     */
    @PostMapping
    public GroupView create(@RequestBody CreateGroupReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        Group g = groups.create(userId, body.name(), body.description());
        return GroupView.of(g);
    }

    @PostMapping("/{id}")
    public GroupView get(@PathVariable String id, HttpServletRequest req) {
        return GroupView.of(groups.require(AuthSupport.requireUserId(req), id));
    }

    /**
     * 移除分组。
     *
     * <p>默认只摘登记、不动磁盘；{@code purge=true} 时把该分组的数据目录整个删掉。
     */
    @PostMapping("/{id}/delete")
    public Map<String, Object> delete(@PathVariable String id,
                                      @RequestParam(name = "purge", defaultValue = "false") boolean purge,
                                      HttpServletRequest req) {
        groups.delete(AuthSupport.requireUserId(req), id, purge);
        return Map.of("ok", true, "purged", purge);
    }

    /**
     * 打开某分组的数据目录（{@code ~/.jagent/<userId>/group/<id>/}）供用户查看。
     *
     * <p>路径由后端按 userId + id 算出，界面不传路径。
     */
    @PostMapping("/{id}/open-dir")
    public Map<String, Object> openDir(@PathVariable String id, HttpServletRequest req) {
        groups.require(AuthSupport.requireUserId(req), id);
        Path dir = groups.pathOf(AuthSupport.requireUserId(req), id);
        if (!Files.isDirectory(dir)) {
            throw new ApiException(404, "目录不存在: " + dir);
        }
        Opener.openDirectory(dir.toString());
        return Map.of("dir", dir.toString());
    }

    /**
     * 分组级记录：长期记忆、项目约定、每日事实。
     *
     * <p>这些都是 AgentScope 在会话过程中自动写进工作空间目录的文件，
     * 直接读原文展示是最透明的做法（用户可自行编辑）。
     *
     * <p>注意作用域不同：{@code AGENTS.md} 是<b>空间级</b>的（该用户 workspace 根一份），
     * 而长期记忆与每日记录 AgentScope 会再按 userId 分一层（workspace 下的 {@code <userId>/}）。
     */
    @PostMapping("/{id}/records")
    public Map<String, Object> records(@PathVariable String id, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        groups.require(userId, id); // 校验分组归属（纯读取，不建目录）
        // workspace 已按用户隔离；但记忆仍由 AgentScope 在其内部按 userId 再分一层，跟分组无关
        Path dir = com.fastagent.UserPaths.of(userId).workspaceDir();
        // 目录名取净化后的 userId，与 AgentScope 的落盘规则保持一致
        Path userDir = dir.resolve(com.fastagent.UserPaths.of(userId).userId());

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("root", dir.toAbsolutePath().toString());
        m.put("memory", readIfExists(userDir.resolve(AppConstants.MEMORY_MD)));
        m.put("agents", readIfExists(dir.resolve(AppConstants.AGENTS_MD)));
        m.put("daily", listDaily(userDir.resolve("memory")));
        return m;
    }

    private static String readIfExists(Path f) {
        if (!Files.isRegularFile(f)) {
            return "";
        }
        try {
            return Files.readString(f, StandardCharsets.UTF_8);
        } catch (IOException e) {
            AppLog.warn("读取失败: %s", f);
            return "";
        }
    }

    /** 每日事实文件列表（memory/YYYY-MM-DD.md），按文件名倒序 */
    private static List<Map<String, Object>> listDaily(Path memoryDir) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(memoryDir)) {
            return out;
        }
        try (Stream<Path> files = Files.list(memoryDir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".md"))
                    .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
                    .forEach(p -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("date", p.getFileName().toString().replace(".md", ""));
                        item.put("content", readIfExists(p));
                        out.add(item);
                    });
        } catch (IOException e) {
            AppLog.warn("列出每日记录失败: %s", memoryDir);
        }
        return out;
    }
}
