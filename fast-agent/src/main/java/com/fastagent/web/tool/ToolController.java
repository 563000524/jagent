package com.fastagent.web.tool;

import com.fastagent.service.biz.tool.ToolCatalog;
import com.fastagent.service.biz.tool.ToolService;
import com.fastagent.util.AuthSupport;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「设置 → 工具」：列出可开关的工具、保存开关。
 *
 * <p>开关真正生效靠 harness 读 {@code <数据空间>/<userId>/tools.json} 的 deny 列表，
 * 所以保存后需要重建 agent 才会看到变化（会话切换/重启即生效）。
 */
@RestController
@RequestMapping("/api/tools")
public class ToolController {

    @Autowired
    private ToolService toolService;

    public record ToolView(String name, String wbName, String label, String desc,
                           boolean implemented, boolean enabled) {
    }

    public record GroupView(String key, String label, List<ToolView> tools) {
    }

    public record ToolsResp(List<GroupView> groups) {
    }

    public record SaveToolsReq(List<String> enabled) {
    }

    @PostMapping
    public ToolsResp list(HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        Set<String> disabled = toolService.disabled(userId);
        List<GroupView> groups = ToolCatalog.groups().stream()
                .map(g -> new GroupView(g.key(), g.label(), g.tools().stream()
                        .map(t -> new ToolView(t.name(), t.wbName(), t.label(), t.desc(),
                                t.implemented(), t.implemented() && !disabled.contains(t.name())))
                        .toList()))
                .toList();
        return new ToolsResp(groups);
    }

    @PostMapping("/save")
    public Map<String, Object> save(@RequestBody SaveToolsReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        Set<String> deny = toolService.save(userId, body.enabled());
        return Map.of("ok", true, "disabledCount", deny.size());
    }
}
