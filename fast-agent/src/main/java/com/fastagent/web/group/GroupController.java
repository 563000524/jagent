package com.fastagent.web.group;

import com.fastagent.constant.AppConstants;
import com.fastagent.web.group.req.CreateGroupReq;
import com.fastagent.web.group.resp.GroupView;

import com.fastagent.util.AppLog;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 分组接口：列表 / 创建 / 详情 / 移除 / 打开项目目录。 */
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
}
