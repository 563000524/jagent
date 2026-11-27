package com.fastagent.util;

/**
 * 把底层异常翻译成给人看的错误文案。
 *
 * <p><b>为什么需要它</b>：模型调用失败时，底层抛出来的东西（例如 WebClient 的
 * {@code HTTP transport error during streaming: ... 402 | {"error":{"message":"Insufficient Balance"...}}}
 * ）会被原样写进 {@code stream_error} 事件，界面就直接把它铺在对话框里 ——
 * 一坨英文 JSON，用户既看不懂也不知道该做什么。
 * 原始异常一律只进日志（{@code AppLog.error} 里已有完整堆栈），
 * 送到界面上的必须是「一句话 + 该怎么做」。
 *
 * <p>判定靠 message 与整条 cause 链的小写文本，够用且不依赖各家 SDK 类型
 * （OpenAI 兼容协议的报错体差别很大，但关键字基本一致）。
 */
public final class ErrorTexts {

    private ErrorTexts() {
    }

    /** 兜底文案：没命中任何已知原因时用，不暴露原始异常 */
    public static final String UNKNOWN = "调用模型失败，请稍后重试；如果一直失败，请查看日志";

    public static String of(Throwable err) {
        if (err == null) {
            return UNKNOWN;
        }
        String all = collect(err);
        if (all.isBlank()) {
            return UNKNOWN;
        }

        // 余额 / 额度：DeepSeek 是 Insufficient Balance，OpenAI 是 insufficient_quota / billing
        if (all.contains("insufficient balance") || all.contains("insufficient_quota")
                || all.contains("exceeded your current quota") || all.contains("billing")
                || all.contains("arrears")) {
            return "模型账户余额不足，请到模型服务商充值，或在「配置中心 → 模型配置」里换一个可用模型";
        }
        // Key 无效 / 无权限
        if (all.contains("invalid api key") || all.contains("invalid_api_key")
                || all.contains("incorrect api key") || all.contains("unauthorized")
                || all.contains("status 401") || all.contains("status 403")
                || all.contains("authentication")) {
            return "模型服务拒绝了这次请求：API Key 无效或已失效，请到「配置中心 → 模型配置」检查";
        }
        // 限流
        if (all.contains("rate limit") || all.contains("too many requests") || all.contains("status 429")) {
            return "请求过于频繁，模型服务限流了，请稍后再试";
        }
        // 模型名/接口地址不对
        if (all.contains("model not found") || all.contains("does not exist")
                || all.contains("no such model") || all.contains("status 404")) {
            return "模型不存在或接口地址不对，请到「配置中心 → 模型配置」核对模型名与 URL";
        }
        // 请求体太大 / 超出上下文
        if (all.contains("context length") || all.contains("maximum context")
                || all.contains("too many tokens") || all.contains("request entity too large")
                || all.contains("status 413")) {
            return "这一轮的上下文太长了，请精简输入，或新建一个会话再试";
        }
        // 超时
        if (all.contains("timeout") || all.contains("timed out")) {
            return "请求模型服务超时了，请稍后重试";
        }
        // 网络不通
        if (all.contains("unknownhost") || all.contains("connection refused")
                || all.contains("connection reset") || all.contains("connect timed out")
                || all.contains("network is unreachable") || all.contains("no route to host")
                || all.contains("sslhandshake") || all.contains("ssl handshake")
                || all.contains("pkix path")) {
            return "连不上模型服务，请检查网络与接口地址（本机代理可能没生效）";
        }
        // 服务端 5xx
        if (all.contains("status 500") || all.contains("status 502")
                || all.contains("status 503") || all.contains("status 504")) {
            return "模型服务暂时不可用（服务端错误），请稍后重试";
        }
        return UNKNOWN;
    }

    /** 本条异常 + 所有 cause 的 message，拼成一段小写文本 */
    private static String collect(Throwable err) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = err;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur.getMessage() != null) {
                sb.append(cur.getMessage()).append('\n');
            }
            if (cur.getCause() == cur) {
                break;
            }
            cur = cur.getCause();
        }
        return sb.toString().toLowerCase();
    }
}
