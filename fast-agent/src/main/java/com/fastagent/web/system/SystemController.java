package com.fastagent.web.system;

import com.fastagent.util.AppLog;
import com.fastagent.util.AppPaths;
import com.fastagent.util.UserPaths;
import com.fastagent.web.system.req.LogReq;
import com.fastagent.web.system.req.OpenDirReq;
import com.fastagent.web.system.req.PickDirReq;
import com.fastagent.web.system.resp.DirectoryResp;
import com.fastagent.web.system.resp.HealthResp;
import com.fastagent.util.AuthSupport;
import com.fastagent.util.ApiException;
import com.fastagent.service.external.jfx.DirectoryPicker;
import com.fastagent.service.external.jfx.FilePicker;
import com.fastagent.util.Opener;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 系统级接口：健康检查、前端日志上报、打开日志/配置目录。 */
@RestController
@RequestMapping("/api/system")
public class SystemController {

    private static final String VERSION = "0.1.0";

    /** 前端启动后探活，同时把运行环境写进日志，便于定位「界面没反应」 */
    @PostMapping("/health")
    public HealthResp health() {
        // health 是免鉴权的探活接口，拿不到登录用户，所以只报进程级路径；
        // 按用户的数据与日志路径走鉴权接口（/api/config 的 agentDir、/api/system/open-log-dir）
        return new HealthResp("ok", VERSION, AppPaths.baseDir().toString(),
                String.valueOf(AppPaths.exeDir()));
    }

    /**
     * 弹原生「选择文件」框（输入框左下角的 📎 按钮）。
     * 返回选中的绝对路径列表；取消返回空列表。
     */
    @PostMapping("/pick-files")
    public Map<String, Object> pickFiles() {
        try {
            java.util.List<String> paths = FilePicker.pick("选择要发送的文件");
            java.util.List<Map<String, Object>> files = new java.util.ArrayList<>();
            for (String p : paths) {
                java.nio.file.Path f = java.nio.file.Path.of(p);
                long size = 0;
                try {
                    size = java.nio.file.Files.size(f);
                } catch (Exception ignored) {
                    // 取不到大小不影响添加
                }
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("path", p);
                m.put("name", f.getFileName().toString());
                m.put("size", size);
                files.add(m);
            }
            return Map.of("files", files, "cancelled", files.isEmpty());
        } catch (IllegalStateException e) {
            // 非桌面模式（浏览器调试）：给可读提示
            throw new ApiException(400, e.getMessage());
        }
    }

    @PostMapping("/log")
    public Map<String, Object> report(@RequestBody LogReq body) {
        String level = body.level() == null ? "info" : body.level();
        String message = body.message() == null ? "" : body.message();
        switch (level.toLowerCase()) {
            case "error" -> AppLog.error("[前端] %s", message);
            case "warn" -> AppLog.warn("[前端] %s", message);
            default -> AppLog.info("[前端] %s", message);
        }
        return Map.of("ok", true);
    }

    @PostMapping("/open-log-dir")
    public Map<String, Object> openLogDir(HttpServletRequest req) {
        String dir = UserPaths.of(AuthSupport.requireUserId(req)).dailyLogDir().toString();
        return open(dir, "log");
    }

    /**
     * 弹出系统「选择文件夹」对话框，返回用户选中的绝对路径。
     *
     * <p>界面跑在 WebView 里，浏览器端拿不到可靠的本地绝对路径，所以「选择目录」的用途
     * 由 JavaFX 侧弹原生 {@code DirectoryChooser}。请求会阻塞到用户选完或取消
     * （用户主动操作，且同时只允许开一个框）。
     *
     * @param body 可选 {@code {"initialDir": "..."}} —— 有值时作为对话框的起始目录
     * @return {@code {"dir": "D:\\projects\\x", "cancelled": false}}；用户取消时 dir 是空串
     */
    @PostMapping("/pick-directory")
    public DirectoryResp pickDirectory(@RequestBody(required = false) PickDirReq body) {
        String initial = body == null ? null : body.initialDir();
        try {
            String dir = DirectoryPicker.pick("选择目录", initial);
            return new DirectoryResp(dir == null ? "" : dir, dir == null);
        } catch (IllegalStateException e) {
            // 非桌面模式（浏览器调试）或已有选择框打开：给可读提示，前端据此让用户手填
            throw new ApiException(400, e.getMessage());
        }
    }

    /**
     * 打开一个配置目录。
     *
     * <p>只接受白名单里的名字，不让界面传任意路径 —— 虽然同进程内信任级别相同，
     * 但少一个「参数就是路径」的口子总是好的。
     * 分组的数据目录由后端按 id 解析，走 {@code /api/groups/{id}/open-dir}
     * （由后端从登记表解析路径，同样不接受界面传路径）。
     *
     * <p>配置目录是<b>用户级</b>的（{@code ~/.jagent/<userId>/}），所以要按当前登录用户解析。
     */
    @PostMapping("/open-dir")
    public Map<String, Object> openDir(@RequestBody OpenDirReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        UserPaths p = UserPaths.of(userId);
        String name = body == null ? null : body.name();
        String dir = switch (name == null ? "" : name) {
            case "agent" -> String.valueOf(p.root());
            case "models" -> String.valueOf(p.modelsFile().getParent());
            case "log" -> String.valueOf(p.dailyLogDir());
            default -> null;
        };
        if (dir == null) {
            throw new IllegalArgumentException("不支持的目录标识: " + name);
        }
        return open(dir, name);
    }

    private Map<String, Object> open(String dir, String label) {
        AppLog.info("打开目录(%s): %s", label, dir);
        Opener.openDirectory(dir);
        return Map.of("dir", dir);
    }
}
