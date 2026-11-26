package com.fastagent.controller.global.resp;

import com.fastagent.service.agent.AssetService;

import java.util.List;

/** 技能目录与技能清单。 */
public record SkillsView(String dir, List<AssetService.SkillInfo> skills) {
}
