package com.fastagent.web.file;

import com.fastagent.web.file.req.FileReq;

import com.fastagent.util.AppLog;
import com.fastagent.util.AuthSupport;
import com.fastagent.util.ApiException;
import com.fastagent.service.external.jfx.FileSaveDialog;
import com.fastagent.util.Opener;
import com.fastagent.util.UserPaths;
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
import org.springframework.web.bind.annotation.RestController;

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
 * <p>因此这几个接口都<b>接收路径</b>，但会校验它落在该用户的
 * {@code downloads/} 或 {@code workspace/} 之内 —— 路径由前端传不等于可以读任意文件。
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

    /** 内联输出（右侧预览用）：图片直接显示，文本取回内容渲染 */
    @PostMapping("/raw")
    public ResponseEntity<Resource> raw(@RequestBody FileReq body, HttpServletRequest req) {
        Path file = resolve(AuthSupport.requireUserId(req), body == null ? null : body.path());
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
        Path file = resolve(userId, body == null ? null : body.path());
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
        Path file = resolve(AuthSupport.requireUserId(req), body == null ? null : body.path());
        if (!Opener.openFile(file.toString())) {
            throw new ApiException(500, "无法打开文件: " + file.getFileName());
        }
        return Map.of("ok", true);
    }

    /** 打开所在文件夹并选中该文件 */
    @PostMapping("/reveal")
    public Map<String, Object> reveal(@RequestBody FileReq body, HttpServletRequest req) {
        Path file = resolve(AuthSupport.requireUserId(req), body == null ? null : body.path());
        if (!Opener.revealFile(file.toString())) {
            throw new ApiException(500, "无法定位文件: " + file.getFileName());
        }
        return Map.of("ok", true);
    }

    // ---------- 内部 ----------

    /**
     * 校验并解析路径。
     *
     * <p>允许的根只有两处，都在该用户自己的数据目录下：
     * {@code downloads/}（agent 产出的文件）与 {@code workspace/}（agent 干活的地方）。
     * 拿 {@code models.json} 之类的路径来会直接 403。
     */
    private Path resolve(String userId, String raw) {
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
        UserPaths paths = UserPaths.of(userId);
        if (!under(real, paths.downloadsDir()) && !under(real, paths.workspaceDir())) {
            throw new ApiException(403, "不允许访问这个路径");
        }
        return real;
    }

    private static boolean under(Path file, Path root) {
        try {
            return file.startsWith(root.toRealPath());
        } catch (Exception e) {
            // 目录还不存在（例如这一轮还没产出文件）：自然不可能包含该文件
            return false;
        }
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
