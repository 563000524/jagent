package com.fastagent.web.python;

import com.fastagent.service.biz.python.PythonEnvService;
import com.fastagent.util.AuthSupport;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 「设置 → Python 环境」：查状态、初始化、启用/停用。 */
@RestController
@RequestMapping("/api/python")
public class PythonController {

    @Autowired
    private PythonEnvService pythonEnv;

    @PostMapping("/status")
    public PythonEnvService.Status status(HttpServletRequest req) {
        AuthSupport.requireUserId(req);
        return pythonEnv.status();
    }

    /** 从内置 resources 解压安装（同步执行，前端轮询 status 看 progress） */
    @PostMapping("/init")
    public Map<String, Object> init(HttpServletRequest req) {
        AuthSupport.requireUserId(req);
        pythonEnv.init();
        return Map.of("ok", true);
    }

    @PostMapping("/enable")
    public Map<String, Object> enable(@RequestBody Body body, HttpServletRequest req) {
        AuthSupport.requireUserId(req);
        pythonEnv.setEnabled(body.enabled());
        return Map.of("ok", true, "enabled", body.enabled());
    }

    public record Body(boolean enabled) {
    }
}
