package com.fastagent.controller.global.resp;

import com.fastagent.entity.agent.ToolsFile;
import com.fastagent.service.agent.AssetService;

import java.util.List;

/** 工具配置视图。收的是文件结构而不是 AgentScope 的 ToolsConfig：后者没有 shellEnabled。 */
public record ToolsView(String path, ToolsFile config, List<AssetService.ToolInfo> tools) {
}
