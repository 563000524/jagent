package com.fastagent.service.external.tool;

import com.fastagent.service.biz.tool.ToolCatalog;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 延迟工具加载（简化版）。
 *
 * <p>WorkBuddy 会把大量工具的 schema 从初始列表里摘出去，按需用 ToolSearch 取回；
 * 这里不改 harness 的注册机制（代价大），而是：
 * <ul>
 *   <li>{@code tool_search} 按关键词搜 {@link ToolCatalog} 的静态清单，返回工具名 + 说明；</li>
 *   <li>{@code defer_execute_tool} 用模型给的 toolName + arguments 真调 toolkit 里的工具。</li>
 * </ul>
 * 效果：模型想用某个不常用的工具时，先搜一下拿到准确名字和参数提示，再执行。
 */
@Component
public class DeferredTool {

    @Tool(name = "tool_search", description = """
            按关键词搜索可用工具，返回工具名、说明与是否需要额外参数。
            想调用某个不常用的工具但记不清准确名字时先搜这里。
            """)
    public String search(
            @ToolParam(name = "query", required = true, description = "工具名或功能关键词，如「任务」「图片」「定时任务」")
            String query) {
        if (query == null || query.isBlank()) {
            return "关键词为空";
        }
        String q = query.trim().toLowerCase(Locale.ROOT);
        List<String> hits = new ArrayList<>();
        for (ToolCatalog.Group g : ToolCatalog.groups()) {
            for (ToolCatalog.Item t : g.tools()) {
                String hay = (t.name() + " " + safe(t.wbName()) + " " + t.label() + " " + t.desc()
                        + " " + g.label()).toLowerCase(Locale.ROOT);
                if (hay.contains(q)) {
                    hits.add(String.format("%s（WorkBuddy: %s）— %s；%s %s",
                            t.name(), safe(t.wbName()), t.label(), t.desc(),
                            t.implemented() ? "" : "[未实现]"));
                }
            }
        }
        if (hits.isEmpty()) {
            return "没有匹配的工具：" + query;
        }
        return "匹配 " + hits.size() + " 个：\n" + String.join("\n", hits);
    }

    @Tool(name = "defer_execute_tool", description = """
            按工具名执行一个已注册的工具。配合 tool_search 使用：
            先 tool_search 找到准确名字和参数，再用本工具传入 toolName + arguments 调用。
            arguments 是与目标工具参数同形的 JSON 对象。
            """)
    public String execute(
            ToolCallParam param,
            @ToolParam(name = "toolName", required = true, description = "要执行的工具名，如 read_file")
            String toolName,
            @ToolParam(name = "arguments", required = true,
                    description = "目标工具的参数对象，如 {\"path\":\"C:/a.txt\"}")
            java.util.Map<String, Object> arguments) {
        if (param == null || param.getAgent() == null) {
            return "无法取得工具执行环境";
        }
        if (toolName == null || toolName.isBlank()) {
            return "工具名为空";
        }
        try {
            var toolkit = param.getAgent().getToolkit();
            if (toolkit == null || toolkit.getTool(toolName) == null) {
                return "没有已注册的工具：" + toolName;
            }
            var use = io.agentscope.core.message.ToolUseBlock.builder()
                    .id("deferred-" + System.currentTimeMillis())
                    .name(toolName)
                    .input(arguments == null ? java.util.Map.of() : arguments)
                    .build();
            var call = ToolCallParam.builder(param)
                    .toolUseBlock(use)
                    .input(arguments == null ? java.util.Map.of() : arguments)
                    .build();
            var result = toolkit.callTool(call).block();
            if (result == null) {
                return "工具无返回：" + toolName;
            }
            StringBuilder sb = new StringBuilder();
            if (result.getOutput() != null) {
                result.getOutput().forEach(b -> {
                    if (b instanceof io.agentscope.core.message.TextBlock tb) {
                        sb.append(tb.getText());
                    } else {
                        sb.append(b.toString());
                    }
                });
            }
            return sb.length() == 0 ? "（工具执行完毕，无文本输出）" : sb.toString();
        } catch (Exception e) {
            return "执行工具失败：" + e.getMessage();
        }
    }

    private static String safe(String s) {
        return s == null || s.isBlank() || "—".equals(s) ? "-" : s;
    }
}
