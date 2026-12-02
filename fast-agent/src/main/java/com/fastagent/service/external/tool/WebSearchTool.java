package com.fastagent.service.external.tool;

import com.fastagent.util.AppLog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * {@code search_web}：联网搜索（AnySearch 匿名接口，无需 API key）。
 *
 * <p><b>为什么自己写而不用 harness 的 {@code web_search}</b>：那个硬编码 Tavily，key 只认
 * 进程环境变量 {@code TAVILY_API_KEY}（不可配置），且国内直连不通 —— 留着只会让模型以为
 * 能搜、调了必失败。所以那个仍留在 {@code ToolCatalog.DEFAULT_DENY} 里禁用，改用本实现。
 *
 * <p><b>为什么叫 search_web 而不是 web_search</b>：harness 会注册同名的内置工具，
 * 与我们这个冲突（后注册的覆盖先注册的，可能又变回 Tavily 版）。换个名字彻底避开。
 *
 * <p>接口：{@code POST https://api.anysearch.com/v1/search}
 * <pre>{"query":"...","count":8}</pre>
 * 返回 {@code data.results[]}，每项有 title / url / snippet（有时只有 content）。
 */
@Component
public class WebSearchTool {

    private static final String ENDPOINT = "https://api.anysearch.com/v1/search";
    private static final int DEFAULT_COUNT = 8;
    private static final int MAX_COUNT = 20;
    private static final int SNIPPET_MAX = 300;

    private final ObjectMapper json = new ObjectMapper();

    /** 直连可用（实测 200），不配代理：Java HttpClient 也不吃系统代理设置 */
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Tool(name = "search_web", description = """
            联网搜索：给关键词，返回若干条网页结果（标题、链接、摘要）。
            需要外部或最新信息、自己不确定答案时用它；已知链接只想读正文时用 web_fetch。
            无需 API key，单次最多 20 条。搜索词尽量具体（含主体名、时间范围），
            摘要可能被截断，需要细节再对结果里的 URL 调 web_fetch。""")
    public ToolResultBlock search(
            RuntimeContext ctx,
            @ToolParam(name = "query", required = true, description = "搜索关键词，尽量具体；中英文都可以")
            String query,
            @ToolParam(name = "count", required = false, description = "返回条数，默认 8，最多 20")
            Integer count) {
        if (query == null || query.isBlank()) {
            return ToolResultBlock.text("搜索关键词为空");
        }
        int n = count == null ? DEFAULT_COUNT : Math.max(1, Math.min(MAX_COUNT, count));
        try {
            String body = json.writeValueAsString(Map.of("query", query.trim(), "count", n));
            HttpRequest req = HttpRequest.newBuilder(URI.create(ENDPOINT))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            AppLog.info("search_web: query=%s count=%d status=%d", query, n, resp.statusCode());

            if (resp.statusCode() != 200) {
                return ToolResultBlock.text("搜索失败：HTTP " + resp.statusCode()
                        + "（" + clip(resp.body(), 200) + "）");
            }
            JsonNode root = json.readTree(resp.body());
            JsonNode results = root.path("data").path("results");
            if (!results.isArray() || results.isEmpty()) {
                return ToolResultBlock.text("没有搜到结果（关键词：" + query + "）");
            }

            StringBuilder sb = new StringBuilder();
            // 接口不认 count/size/limit 这些参数（实测都返回 7–8 条），只能自己截断
            int total = results.size();
            int limit = Math.min(n, total);
            sb.append("搜索「").append(query).append("」，共 ").append(total)
                    .append(" 条，展示前 ").append(limit).append(" 条：\n");
            int i = 1;
            for (JsonNode r : results) {
                if (i > limit) break;
                String title = r.path("title").asText("").trim();
                String url = r.path("url").asText("").trim();
                String snippet = firstNonBlank(
                        r.path("snippet").asText(""), r.path("content").asText(""));
                sb.append('\n').append(i++).append(". ")
                        .append(title.isEmpty() ? "(无标题)" : title).append('\n');
                if (!url.isEmpty()) {
                    sb.append("   ").append(url).append('\n');
                }
                if (!snippet.isEmpty()) {
                    sb.append("   ").append(clip(snippet.replaceAll("\\s+", " ").trim(), SNIPPET_MAX))
                            .append('\n');
                }
            }
            return ToolResultBlock.text(sb.toString());
        } catch (Exception e) {
            AppLog.warn("search_web 失败: %s", e.getMessage());
            return ToolResultBlock.text("搜索失败：" + e.getClass().getSimpleName()
                    + "：" + e.getMessage());
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        return b == null ? "" : b;
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
