package com.fastagent.service.external.tool;

import com.fastagent.service.bus.artifact.ArtifactService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 卡片化输出：后端发 {@code CUSTOM(widget)} 事件，前端在回答里渲染 SVG/HTML。
 *
 * <p>工具本身不生成内容 —— 内容是模型给的（SVG 或 HTML 片段），工具只负责投递事件，
 * 所以不会出现"硬编码卡片"。widget_guidelines 返回前端渲染约束，模型先取规范再画图。
 */
@Component
public class WidgetTool {

    @Autowired
    private ArtifactService artifacts;

    @Tool(name = "widget_guidelines", description = """
            取前端卡片的渲染规范：想用 show_widget 画图表/示意图/交互组件时，
            先调这个工具拿到约束（尺寸、主题、配色、字体、可用标签），
            再按规范写 SVG 或 HTML 片段。""")
    public String guidelines() {
        return """
                # 渲染规范（必须遵守）
                1. 传原始 SVG 或 HTML 片段，不要 <html>/<head>/<body>/<!DOCTYPE> 标签。
                2. SVG 用 viewBox 开头，如 viewBox="0 0 680 240"；宽高自适应，不要写死 px 宽。
                3. 主题：浅色背景、深色文字。所有颜色显式写在 style/fill 上，不要依赖 CSS 变量或 class。
                4. 涨=红、跌=绿（中国习惯）；货币用 ¥。
                5. 字号：标题 16-18px，正文 13-14px；字体 system-ui, sans-serif。
                6. 只用内联 SVG/CSS + 原生 JS，不要外部依赖（无 CDN、无图表库）。
                7. 文字必须转义 & < >；颜色用 hex；不要用 emoji。
                """;
    }

    @Tool(name = "show_widget", description = """
            在回答里渲染一张可视化卡片（图表、示意图、交互控件）。
            内容由你生成：原始 SVG 或 HTML 片段。先调 widget_guidelines 取规范。
            同一轮里可以画多张，title 用来区分。""")
    public String show(
            RuntimeContext ctx,
            @ToolParam(name = "title", required = true, description = "卡片标题")
            String title,
            @ToolParam(name = "widget_code", required = true,
                    description = "原始 SVG 或 HTML 片段（无 html/head/body 标签）")
            String widgetCode,
            @ToolParam(name = "loading_messages", required = false,
                    description = "可选：渲染时的提示文案，JSON 数组字符串") String loadingMessages) {
        String userId = ctx == null ? null : ctx.getUserId();
        String sessionId = ctx == null ? null : ctx.getSessionId();
        return artifacts.showWidget(userId, sessionId, title, widgetCode, loadingMessages);
    }
}
