package com.fastagent.web.group;

import com.fastagent.constant.AppConstants;
import com.fastagent.web.group.req.CreateGroupReq;
import com.fastagent.web.group.resp.GroupView;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import com.fastagent.util.AuthSupport;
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
     * 创建分组：绑定用户选中的项目目录。
     *
     * <p>{@code .jagent/} 不在这里建 —— 第一次真正会话时才建（见 {@code GroupService.agentDir}）。
     */
    @PostMapping
    public GroupView create(@RequestBody CreateGroupReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        Group g = groups.create(userId, body.projectPath(), body.name());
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
     * 打开分组的<b>项目目录</b>（agent 干活的那个目录）供用户查看。
     *
     * <p>路径由后端按 id 解析，界面不传路径。目录不存在时建出来而不是报错：
     * 用户点「打开目录」的期望就是看到那个位置。分组 id 已经失效（例如还挂着刚删掉的分组）
     * 时回落到默认分组，别把一个查看动作变成错误弹窗。
     */
    @PostMapping("/{id}/open-dir")
    public Map<String, Object> openDir(@PathVariable String id, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        Path dir;
        try {
            Group g = groups.require(userId, id);
            dir = groups.projectDir(userId, g);
            Files.createDirectories(dir);
        } catch (Exception e) {
            AppLog.info("分组目录打开时回落到默认分组: id=%s 原因=%s", id, e.getMessage());
            Group def = groups.require(userId, AppConstants.DEFAULT_GROUP_ID);
            dir = groups.projectDir(userId, def);
        }
        Opener.openDirectory(dir.toString());
        return Map.of("dir", dir.toString());
    }

    /**
     * 分组级记录：分组记忆、全局记忆、每日事实。
     *
     * <p>三者作用域不同，界面要分开显示：
     * <ul>
     *   <li>{@code memory} —— <b>分组记忆</b> {@code <项目>/.jagent/MEMORY.md}，只对这个项目生效；</li>
     *   <li>{@code globalMemory} —— <b>全局记忆</b> {@code ~/.jagent/.agentscope/<userId>/MEMORY.md}，
     *       由 AgentScope 维护（中间件注入、模型可写），所有分组共用；</li>
     *   <li>{@code daily} —— AgentScope 自己按天写的记录（框架维护，只读展示）。</li>
     * </ul>
     */
    @PostMapping("/{id}/records")
    public Map<String, Object> records(@PathVariable String id, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        Group g = groups.require(userId, id); // 校验分组归属
        Path agent = groups.agentDir(userId, g);
        Path project = groups.projectDir(userId, g);
        // AgentScope 的工作空间与 <userId>/ 同级（~/.jagent/.agentscope/<userId>/）：
        // AGENTS.md 与每日记忆都在那儿
        Path ws = UserPaths.of(userId).workspaceDir();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("project", project.toString());
        m.put("root", agent.toString());
        m.put("memory", readIfExists(agent.resolve(AppConstants.MEMORY_MD)));
        m.put("globalMemory", readIfExists(UserPaths.of(userId).agentMemoryFile()));
        String agents = readIfExists(ws.resolve(AppConstants.AGENTS_MD));
        m.put("agents", agents.isEmpty()
                ? readIfExists(UserPaths.workspaceRoot().resolve(AppConstants.AGENTS_MD))
                : agents);
        m.put("daily", listDaily(ws.resolve("memory")));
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
