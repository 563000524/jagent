package com.fastagent.web.tool;

import com.fastagent.service.biz.tool.ToolCatalog;
import com.fastagent.service.biz.tool.ToolIntrospector;
import com.fastagent.service.biz.tool.ToolService;
import com.fastagent.service.bus.agent.AgentService;
import com.fastagent.util.AuthSupport;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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

    @Autowired
    private ToolIntrospector introspector;

    @Autowired
    private AgentService agents;

    public record ToolView(String name, String wbName, String label, String desc,
                           boolean implemented, boolean enabled) {
    }

    public record GroupView(String key, String label, List<ToolView> tools) {
    }

    public record ToolsResp(List<GroupView> groups) {
    }

    public record SaveToolsReq(List<String> enabled, List<String> allNames) {
    }

    @PostMapping
    public ToolsResp list(HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        // 全部工具来自实际构建出的 agent（忽略 deny 拿全量），分组只用于归类展示
        Map<String, List<ToolView>> byGroup = new LinkedHashMap<>();
        for (ToolIntrospector.ToolInfo t : introspector.list(userId)) {
            ToolView v = new ToolView(t.name(), "", t.label(), t.desc(), true, t.enabled());
            byGroup.computeIfAbsent(t.group(), k -> new ArrayList<>()).add(v);
        }
        List<GroupView> groups = byGroup.entrySet().stream()
                .map(e -> new GroupView(e.getKey(), e.getKey(), e.getValue()))
                .toList();
        return new ToolsResp(groups);
    }

    @PostMapping("/save")
    public Map<String, Object> save(@RequestBody SaveToolsReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        Set<String> deny = toolService.save(userId, body.enabled(), body.allNames());
        // 立即重建该用户的 agent，让工具开关当场生效（不必切会话/重启）
        agents.invalidateUser(userId);
        return Map.of("ok", true, "disabledCount", deny.size());
    }
}
