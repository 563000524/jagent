package com.fastagent.controller.workspace.req;

/** 记录会话使用的模型；modelId 为空表示清除记录、回到默认模型。 */
public record SetModelReq(String modelId) {
}
