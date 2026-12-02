package com.fastagent.service.biz.chat;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * 处理一轮对话的附件：先把源文件复制到用户数据根，再按模型能力分流：
 * <ul>
 *   <li>图片 + 模型 supportsImages → {@link ImageBlock}（Base64Source）直接发给模型；</li>
 *   <li>其他文件（或模型不支持图片）→ 把绝对路径拼进上下文文本，由 agent 用文件工具读取。</li>
 * </ul>
 *
 * <p>源文件来自<b>磁盘路径</b>而不 multipart 上传：界面在 JavaFX WebView 里，
 * 它的 FormData 含 File 时整个 body 会丢失（实测 0 字节），所以文件由原生侧落盘 /
 * 原生文件框给出路径，前端只回传路径。
 *
 * <p>落盘位置：{@code ~/.jagent/<u>/uploads/<sessionId>/}（用户数据根，不污染项目目录）。
 * 这是"临时目录"——随会话保留给 agent 读，用户可自行清理；同名加序号防覆盖。
 */
@Service
public class AttachmentService {

    private static final Set<String> IMAGE_EXTS = Set.of(
            "png", "jpg", "jpeg", "gif", "bmp", "webp");

    public record Prepared(String contextText, List<ContentBlock> blocks, List<FileRef> files) {
    }

    public record FileRef(String path, String name, long size) {
    }

    /** 附件来源：{@code path} 是磁盘上已存在的文件；name/type 可为空，会按文件名推断 */
    public record Source(String path, String name, String type) {
    }

    /**
     * @param text           用户原文
     * @param sources        附件来源（磁盘路径）
     * @param supportsImages 当前模型是否支持图片输入
     */
    public Prepared prepare(String userId, String sessionId, String text,
                            List<Source> sources, boolean supportsImages) {
        List<ContentBlock> blocks = new ArrayList<>();
        List<FileRef> refs = new ArrayList<>();
        StringBuilder otherPaths = new StringBuilder();

        if (sources != null) {
            for (Source s : sources) {
                if (s == null || s.path() == null || s.path().isBlank()) continue;
                try {
                    Path src = Path.of(s.path());
                    if (!Files.isRegularFile(src)) {
                        AppLog.warn("附件不存在，跳过: %s", s.path());
                        continue;
                    }
                    Path saved = copy(userId, sessionId, src, s.name());
                    String name = saved.getFileName().toString();
                    long size = Files.size(saved);
                    refs.add(new FileRef(saved.toString(), name, size));
                    if (isImage(name, s.type()) && supportsImages) {
                        String mediaType = s.type() != null && s.type().startsWith("image/")
                                ? s.type() : "image/" + extOf(name);
                        String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(saved));
                        blocks.add(new ImageBlock(new Base64Source(mediaType, base64)));
                        AppLog.info("附件走 ImageBlock: %s (%d bytes)", name, size);
                    } else {
                        otherPaths.append("\n- ").append(name).append(" → ").append(saved);
                        AppLog.info("附件走路径注入: %s → %s", name, saved);
                    }
                } catch (Exception e) {
                    AppLog.warn("附件处理失败: %s", e.getMessage());
                }
            }
        }

        String finalText = text == null ? "" : text;
        if (otherPaths.length() > 0) {
            finalText = finalText + "\n\n[用户附加的文件，请用文件工具读取后分析]" + otherPaths;
        }
        // TextBlock 永远在最前，图片块随后
        blocks.add(0, TextBlock.builder().text(finalText).build());
        return new Prepared(finalText, blocks, refs);
    }

    private Path copy(String userId, String sessionId, Path src, String displayName) throws IOException {
        String raw = (displayName == null || displayName.isBlank())
                ? src.getFileName().toString() : displayName;
        String name = Path.of(raw.replace('\\', '/')).getFileName().toString()
                .replaceAll("[<>:\"|?*\\x00-\\x1f]", "_");
        if (name.isBlank()) name = "attachment";
        String sid = sessionId == null || sessionId.isBlank()
                ? "default" : sessionId.replaceAll("[^A-Za-z0-9_-]", "_");
        Path dir = UserPaths.of(userId).root().resolve("uploads").resolve(sid);
        Files.createDirectories(dir);
        Path dest = dir.resolve(name);
        int n = 1;
        while (Files.exists(dest)) {
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String ext = dot > 0 ? name.substring(dot) : "";
            dest = dir.resolve(stem + "_" + (n++) + ext);
        }
        Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING);
        return dest;
    }

    private static String extOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(dot + 1).toLowerCase() : "png";
    }

    private static boolean isImage(String name, String contentType) {
        if (contentType != null && contentType.startsWith("image/")) return true;
        int dot = name.lastIndexOf('.');
        return dot > 0 && IMAGE_EXTS.contains(name.substring(dot + 1).toLowerCase());
    }
}
