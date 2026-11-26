package com.fastagent.controller.config.req;

/** 保存系统提示词与生成参数（模型配置走 /api/models）。 */
public record SaveConfigReq(String systemPrompt, double temperature,
                            boolean enableThinking, int maxHistory) {
}
