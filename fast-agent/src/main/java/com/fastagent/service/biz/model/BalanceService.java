package com.fastagent.service.biz.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fastagent.entity.model.ModelEntry;
import com.fastagent.util.AppLog;
import com.fastagent.web.model.resp.BalanceView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 查询模型服务商的账户余额。
 *
 * <p>目前用的是 DeepSeek 的 {@code GET /user/balance}（返回 is_available + balance_infos[]）。
 * 该接口不是 OpenAI 规范的一部分，各家自己定，所以这里的策略是：
 * 一律往 {@code <baseUrl>/user/balance} 打一枪，通了就解析，404/401 就把原因原样带回前端。
 * 换言之，将来换成同样提供该路径的服务商（或官方兼容实现）不用改代码。
 *
 * <p>注意：这里用阻塞式 {@code send}。调用方是 Tomcat 请求线程，不是虚拟线程，
 * 阻塞 6 秒可以接受；千万别在 agent 推理的虚拟线程里调它。
 */
@Service
public class BalanceService {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(8);

    @Autowired
    private ObjectMapper mapper;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /**
     * @param model 目标模型；null 或缺少 Key 时直接给失败结果，不发请求
     */
    public BalanceView query(ModelEntry model) {
        if (model == null) {
            return BalanceView.fail("没有可用的模型");
        }
        if (!model.hasApiKey()) {
            return BalanceView.fail("该模型未配置 API Key");
        }

        String url = model.baseUrl() + "/user/balance";
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(READ_TIMEOUT)
                    .header("Authorization", "Bearer " + model.getApiKey())
                    .header("Accept", "application/json")
                    .GET()
                    .build();
        } catch (IllegalArgumentException e) {
            return BalanceView.fail("模型地址不合法: " + model.getUrl());
        }

        try {
            HttpResponse<String> resp = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 404) {
                return BalanceView.fail("该服务商未提供余额查询接口");
            }
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                return BalanceView.fail("API Key 无效或无权查询余额");
            }
            if (resp.statusCode() / 100 != 2) {
                return BalanceView.fail("余额查询失败（HTTP " + resp.statusCode() + "）");
            }
            return parse(resp.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return BalanceView.fail("余额查询被中断");
        } catch (Exception e) {
            AppLog.warn("余额查询失败: %s | %s", url, e.getMessage());
            return BalanceView.fail("余额查询失败：" + e.getClass().getSimpleName());
        }
    }

    private BalanceView parse(String body) {
        try {
            JsonNode root = mapper.readTree(body);
            boolean available = root.path("is_available").asBoolean(false);
            JsonNode infos = root.path("balance_infos");
            if (!infos.isArray() || infos.isEmpty()) {
                return BalanceView.fail("服务商未返回余额明细");
            }
            // 多币种账户按接口顺序取第一条：DeepSeek 一个账号只有一种币种
            JsonNode first = infos.get(0);
            return BalanceView.of(
                    available,
                    first.path("currency").asText("CNY"),
                    first.path("total_balance").asText("0"),
                    first.path("granted_balance").asText("0"),
                    first.path("topped_up_balance").asText("0"));
        } catch (Exception e) {
            AppLog.warn("余额响应解析失败: %s | %s", e.getMessage(), body);
            return BalanceView.fail("余额响应无法解析");
        }
    }
}
