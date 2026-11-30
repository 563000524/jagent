package com.fastagent.service.external.tool;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

/**
 * {@code view_image}：把本地图片作为多模态内容注入上下文，让模型真的"看见"图。
 *
 * <p>实现要点：@Tool 方法返回 {@link ToolResultBlock} 时，框架的默认 converter 会
 * 原样透传（不是序列化成字符串），所以能带上 {@link ImageBlock}。模型侧必须开
 * {@code supportsImages}，否则 OpenAI formatter 不会把 image 部分发出去。
 */
@Component
public class ViewImageTool {

    private static final int MAX_BYTES = 8 * 1024 * 1024;

    private static final Map<String, String> MIME = Map.of(
            ".png", "image/png", ".jpg", "image/jpeg", ".jpeg", "image/jpeg",
            ".gif", "image/gif", ".webp", "image/webp", ".bmp", "image/bmp");

    @Tool(name = "view_image", description = """
            读取本地图片并让它进入你的上下文，用于看图、识图、读图表/截图/验证码等。
            传绝对路径；返回的是图片本身（不是路径文本），你可以直接描述其内容。
            模型必须支持图像输入；不支持时返回一句提示。
            单张上限 8MB。""")
    public ToolResultBlock view(
            RuntimeContext ctx,
            @ToolParam(name = "path", required = true, description = "图片的绝对路径")
            String path) {
        if (path == null || path.isBlank()) {
            return ToolResultBlock.text("路径为空");
        }
        Path p;
        try {
            p = Paths.get(path.trim());
        } catch (Exception e) {
            return ToolResultBlock.text("路径不合法：" + path);
        }
        if (!Files.isRegularFile(p)) {
            return ToolResultBlock.text("图片不存在：" + path);
        }
        String ext = p.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = ext.lastIndexOf('.');
        String mime = dot < 0 ? "application/octet-stream"
                : MIME.getOrDefault(ext.substring(dot), "application/octet-stream");
        try {
            byte[] bytes = Files.readAllBytes(p);
            if (bytes.length > MAX_BYTES) {
                return ToolResultBlock.text("图片超过 8MB 上限：" + path + "（" + bytes.length + " 字节）");
            }
            String data = Base64.getEncoder().encodeToString(bytes);
            ImageBlock img = ImageBlock.builder()
                    .source(new Base64Source(mime, data))
                    .build();
            return ToolResultBlock.of(img);
        } catch (Exception e) {
            return ToolResultBlock.text("读取图片失败：" + e.getMessage());
        }
    }
}
