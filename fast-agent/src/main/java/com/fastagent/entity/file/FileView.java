package com.fastagent.entity.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 一个「文件」在界面上的样子：卡片与右侧预览都用它。
 *
 * <p>没有 id —— 文件就是磁盘上那个文件，{@code path} 本身就是身份。
 * 这个路径来自事件流里的 {@code CUSTOM(file)} 事件（后端解析后的<b>绝对路径</b>，可能位于任何目录），
 * 前端原样带回来即可；后端的 {@code /api/files/*} 只校验它是否真实存在。
 *
 * @param path        绝对路径
 * @param name        文件名（含扩展名）
 * @param size        字节数
 * @param action      {@code delivered}（交付成品）/ {@code read} / {@code write} / {@code edit}
 * @param preview     预览方式：{@code image} / {@code text} / {@code none}
 * @param description agent 写的说明（只有交付物有），可为空
 */
public record FileView(String path, String name, long size,
                       String action, String preview, String description) {

    /** 按磁盘上的真实文件生成；拿不到属性时返回 null（调用方跳过即可） */
    public static FileView of(Path file, String action, String description) {
        try {
            return new FileView(file.toAbsolutePath().normalize().toString(),
                    file.getFileName().toString(),
                    Files.size(file),
                    action,
                    previewOf(file.getFileName().toString()),
                    description);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 按扩展名决定怎么预览。
     *
     * <p>只分两种可预览的：图片直接显示，文本取回内容渲染。其余（docx/xlsx/pdf/压缩包…）
     * 在 WebView 里没法渲染，前端会提示「该类型不支持预览」并把「打开」作为主操作。
     */
    public static String previewOf(String name) {
        return switch (extOf(name)) {
            case "png", "jpg", "jpeg", "gif", "bmp", "webp", "svg", "ico" -> "image";
            case "txt", "md", "markdown", "json", "xml", "yml", "yaml", "csv", "tsv", "log",
                 "ini", "conf", "cfg", "properties", "env", "toml",
                 "java", "js", "mjs", "cjs", "ts", "jsx", "tsx", "vue", "css", "scss", "less",
                 "html", "htm", "py", "rb", "go", "rs", "c", "cpp", "h", "hpp", "cs",
                 "php", "sql", "sh", "bat", "ps1", "gradle", "kt", "swift", "lua", "r" -> "text";
            default -> "none";
        };
    }

    private static String extOf(String name) {
        if (name == null) {
            return "";
        }
        int i = name.lastIndexOf('.');
        return i > 0 && i < name.length() - 1 ? name.substring(i + 1).toLowerCase(Locale.ROOT) : "";
    }
}
