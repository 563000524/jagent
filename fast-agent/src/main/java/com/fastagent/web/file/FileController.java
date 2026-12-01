package com.fastagent.web.file;

import com.fastagent.web.file.req.FileReq;

import com.fastagent.util.AppLog;
import com.fastagent.util.AuthSupport;
import com.fastagent.util.ApiException;
import com.fastagent.service.external.jfx.FileSaveDialog;
import com.fastagent.util.Opener;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文件动作：预览、另存为、打开、打开所在文件夹。
 *
 * <p>文件从哪来？只有一条路 —— 每一轮的对话记录（{@code group/<g>/<sid>/<threadId>}）
 * 里由后端追加的 {@code CUSTOM(file)} 事件。前端收到事件就把卡片显示在那一轮回答下面，
 * 右键动作带事件里的 {@code path} 回到这里。<b>没有 id、没有索引文件</b>。
 *
 * <p>因此这几个接口都<b>接收路径</b>。路径是后端写进事件流的绝对路径（agent 读/写/改过的
 * 文件，可能位于任何目录），这里只做存在性校验，不再限制根。
 *
 * <p><b>为什么除了 HTTP 下载还要「另存为」</b>：界面跑在 JavaFX {@code WebView} 里，
 * 它没有任何下载能力（见 {@code FileSaveDialog} 的注释），点链接不会存文件。
 * 所以桌面态只有「弹原生保存框 + 后端复制」这一条路。
 */
@RestController
@RequestMapping("/api/files")
public class FileController {

    /** 内联预览用：WebView 里渲染不了的类型一律按文本给，前端据扩展名决定怎么显示 */
    private static final Map<String, MediaType> IMAGE_TYPES = Map.of(
            "png", MediaType.IMAGE_PNG,
            "jpg", MediaType.IMAGE_JPEG,
            "jpeg", MediaType.IMAGE_JPEG,
            "gif", MediaType.IMAGE_GIF,
            "bmp", MediaType.parseMediaType("image/bmp"),
            "webp", MediaType.parseMediaType("image/webp"),
            "svg", MediaType.parseMediaType("image/svg+xml"),
            "ico", MediaType.parseMediaType("image/x-icon"));

    /**
     * 上传附件（输入框 Ctrl+V / 拖拽的文件）：落到该用户数据根下，按会话分目录。
     *
     * <p>放在 {@code ~/.jagent/<u>/uploads/<sessionId>/}，让 agent 的 read_file/python_run
     * 能直接读绝对路径；不写进用户项目目录，避免污染工程。同名文件加序号防覆盖。
     */
    @PostMapping("/upload")
    public Map<String, Object> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "sessionId", required = false, defaultValue = "") String sessionId,
            HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        if (file == null || file.isEmpty()) {
            throw new ApiException(400, "文件为空");
        }
        String raw = file.getOriginalFilename() == null ? "attachment" : file.getOriginalFilename();
        String name = Path.of(raw.replace('\\', '/')).getFileName().toString()
                .replaceAll("[<>:\"|?*\\x00-\\x1f]", "_");
        if (name.isBlank()) name = "attachment";
        String sid = sessionId == null || sessionId.isBlank()
                ? "default" : sessionId.replaceAll("[^A-Za-z0-9_-]", "_");
        Path dir = com.fastagent.util.UserPaths.of(userId).root().resolve("uploads").resolve(sid);
        try {
            Files.createDirectories(dir);
            Path dest = dir.resolve(name);
            int n = 1;
            while (Files.exists(dest)) {
                int dot = name.lastIndexOf('.');
                String stem = dot > 0 ? name.substring(0, dot) : name;
                String ext = dot > 0 ? name.substring(dot) : "";
                dest = dir.resolve(stem + "_" + (n++) + ext);
            }
            file.transferTo(dest);
            AppLog.info("上传附件: user=%s session=%s file=%s size=%d", userId, sid, dest, file.getSize());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("path", dest.toString());
            out.put("name", dest.getFileName().toString());
            out.put("size", file.getSize());
            out.put("contentType", file.getContentType() == null ? "" : file.getContentType());
            return out;
        } catch (IOException e) {
            throw new ApiException(500, "保存附件失败：" + e.getMessage());
        }
    }

    /** 内联输出（右侧预览用）：图片直接显示，文本取回内容渲染 */
    @PostMapping("/raw")
    public ResponseEntity<Resource> raw(@RequestBody FileReq body, HttpServletRequest req) {
        Path file = resolve(body == null ? null : body.path());
        String name = file.getFileName().toString();
        // 图片按真实类型给（<img> 要靠它），其余一律 text/plain 由前端自己渲染
        MediaType type = IMAGE_TYPES.get(ext(name));
        if (type == null) {
            type = new MediaType("text", "plain", StandardCharsets.UTF_8);
        }
        long size = sizeOf(file);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline()
                                .filename(name, StandardCharsets.UTF_8).build().toString())
                .contentType(type)
                .contentLength(size)
                .body(new FileSystemResource(file));
    }

    /**
     * 另存为：弹系统保存框，用户选好路径后把文件复制过去。
     *
     * @return {@code {"path": "D:\\x\\报告.docx", "cancelled": false}}；取消时 path 为空串
     */
    @PostMapping("/save-as")
    public Map<String, Object> saveAs(@RequestBody FileReq body, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        Path file = resolve(body == null ? null : body.path());
        String name = file.getFileName().toString();

        String dest;
        try {
            dest = FileSaveDialog.save("另存为 " + name, name, body == null ? null : body.initialDir());
        } catch (IllegalStateException e) {
            // 非桌面模式（浏览器调试）或已有对话框打开：给可读提示
            throw new ApiException(400, e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (dest == null) {
            out.put("path", "");
            out.put("cancelled", true);
            return out;
        }
        try {
            Files.copy(file, Path.of(dest), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            AppLog.error(e, "另存为失败: %s -> %s", name, dest);
            throw new ApiException(500, "保存失败: " + e.getMessage());
        }
        AppLog.info("另存为: user=%s %s -> %s", userId, name, dest);
        out.put("path", dest);
        out.put("cancelled", false);
        return out;
    }

    /** 用系统默认程序打开（看文档最省事的一条路） */
    @PostMapping("/open")
    public Map<String, Object> open(@RequestBody FileReq body, HttpServletRequest req) {
        Path file = resolve(body == null ? null : body.path());
        if (!Opener.openFile(file.toString())) {
            throw new ApiException(500, "无法打开文件: " + file.getFileName());
        }
        return Map.of("ok", true);
    }

    /** 打开所在文件夹并选中该文件 */
    @PostMapping("/reveal")
    public Map<String, Object> reveal(@RequestBody FileReq body, HttpServletRequest req) {
        Path file = resolve(body == null ? null : body.path());
        if (!Opener.revealFile(file.toString())) {
            throw new ApiException(500, "无法定位文件: " + file.getFileName());
        }
        return Map.of("ok", true);
    }

    // ---------- 内部 ----------

    /**
     * 校验并规范化路径：必须是磁盘上真实存在的文件。
     *
     * <p>不限制根 —— agent 处理的是用户自己的文件，可能在任何目录（不只 {@code ~/.jagent}），
     * 比如改了用户项目里的一份源码。工具本身已经能在整机读写（{@code tools.json} 的
     * {@code fileAccess}），这里再划一条「只准 downloads/workspace」的线是假的安全。
     */
    private Path resolve(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "缺少文件路径");
        }
        Path real;
        try {
            real = Path.of(raw.trim()).toAbsolutePath().normalize().toRealPath();
        } catch (Exception e) {
            throw new ApiException(404, "文件不存在或已被清理");
        }
        if (!Files.isRegularFile(real)) {
            throw new ApiException(404, "文件不存在或已被清理");
        }
        return real;
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    private static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 && i < name.length() - 1 ? name.substring(i + 1).toLowerCase() : "";
    }
}
