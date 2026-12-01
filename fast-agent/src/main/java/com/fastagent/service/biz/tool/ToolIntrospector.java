package com.fastagent.service.biz.tool;

import com.fastagent.service.bus.agent.AgentService;
import com.fastagent.util.AppLog;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 从实际构建出的 agent 里读工具清单，保证配置页 100% 反映真实注册的工具。
 *
 * <p>为什么现在可以动态：agent 有缓存（{@link AgentService#agentFor}），
 * 配置页首次打开构建一次（1~3 秒），之后直接复用；harness 构建时已应用 tools.json 的 deny，
 * 所以 {@code getToolNames()} 返回的就是该用户<b>实际可用</b>的工具。
 *
 * <p>分组仍用 {@link ToolCatalog} 的静态映射（仅用于归类展示）；未在清单里的工具归「其他」，
 * 不隐藏 —— 这样新增工具即使忘了维护清单也会出现在配置页。
 */
@Service
public class ToolIntrospector {

    @Autowired
    private AgentService agents;

    @Autowired
    private ToolService toolService;

    public record ToolInfo(String name, String label, String desc, String group, boolean enabled) {
    }

    /** 读该用户实际注册的全部工具（含被 deny 关掉的，含未分组的） */
    public List<ToolInfo> list(String userId) {
        Set<String> names = new TreeSet<>(agents.allToolNames(userId));
        names.removeAll(ToolCatalog.DEFAULT_DENY); // 默认禁用的不展示（用户也开不了）

        // 从缓存里的正常 agent 拿描述（它应用了 deny，但工具对象还在的话读得到；
        // 被移除的就用 ToolCatalog 的静态 desc 兜底）
        HarnessAgent agent = agents.find(userId, "default", null);
        Toolkit toolkit = agent == null ? null : agent.getToolkit();

        Map<String, ToolCatalog.Item> catalog = ToolCatalog.byName();
        List<ToolInfo> out = new ArrayList<>();
        for (String name : names) {
            ToolCatalog.Item item = catalog.get(name);
            String label = item != null ? item.label() : name;
            String desc = item != null ? item.desc() : describe(toolkit, name);
            if (item == null && (desc == null || desc.isBlank())) desc = "（框架工具）";
            String group = item != null ? groupOf(name) : "其他";
            boolean enabled = toolService.isEnabled(userId, name);
            out.add(new ToolInfo(name, label, desc, group, enabled));
        }
        out.sort(Comparator.comparing(ToolInfo::group).thenComparing(ToolInfo::name));
        return out;
    }

    private String describe(Toolkit toolkit, String name) {
        if (toolkit == null) return "";
        try {
            AgentTool tool = toolkit.getTool(name);
            String d = tool == null ? "" : tool.getDescription();
            if (d == null) return "";
            // 描述通常很长（含参数说明），截到第一句
            int cut = d.indexOf('\n');
            return (cut > 0 ? d.substring(0, cut) : d).trim();
        } catch (Exception e) {
            AppLog.warn("读工具描述失败 %s: %s", name, e.getMessage());
            return "";
        }
    }

    private static String groupOf(String name) {
        for (ToolCatalog.Group g : ToolCatalog.groups()) {
            for (ToolCatalog.Item t : g.tools()) {
                if (t.name().equals(name)) return g.label();
            }
        }
        return "其他";
    }
}
