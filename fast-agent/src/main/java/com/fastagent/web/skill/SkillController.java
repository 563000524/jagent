package com.fastagent.web.skill;

import com.fastagent.service.biz.skill.SkillService;
import com.fastagent.util.AuthSupport;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 「设置 → Skill 管理」：列出、开关、查看详情。 */
@RestController
@RequestMapping("/api/skills")
public class SkillController {

    @Autowired
    private SkillService skillService;

    @PostMapping("/list")
    public List<SkillService.SkillView> list(HttpServletRequest req) {
        return skillService.list(AuthSupport.requireUserId(req));
    }

    @PostMapping("/toggle")
    public Map<String, Object> toggle(@RequestBody Body body, HttpServletRequest req) {
        skillService.toggle(AuthSupport.requireUserId(req), body.id(), body.enabled());
        return Map.of("ok", true, "id", body.id(), "enabled", body.enabled());
    }

    public record Body(String id, boolean enabled) {
    }
}
