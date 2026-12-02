package com.fastagent.service.external.jfx;

import com.fastagent.util.AppLog;
import javafx.scene.input.Clipboard;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 读取系统剪贴板里的<b>文件</b>（Ctrl+V 粘贴文件用）。
 *
 * <p>为什么要在 JavaFX 侧读：WebView 里的 JS 拿不到 {@code clipboardData.files}
 * —— WebKit 的 {@code PasteboardJava.cpp} 里 {@code fileTypeFollowingSymlinks} 等一批方法
 * 至今标记为 NOT IMPLEMENTED（JDK-8096775），网页侧永远读到空列表。桌面外壳有完整的
 * {@link Clipboard} API，从这里取文件是唯一可行的路。
 *
 * <p>只做「读 + 落盘」，<b>不动剪贴板</b>：不清空、不还原，用户可以反复粘贴，也能粘到别处。
 * （早期版本为了绕开 WebView 的 HTTP2Loader 崩溃而清空剪贴板，那个崩溃的真实原因是
 * {@code com.sun.webkit.useHTTP2Loader} 相关的 NPE，已在 {@code Launcher} 里关掉，不需要再碰剪贴板。）
 */
public final class ClipboardFiles {

    /** 落盘后的文件信息，序列化成 JSON 交给前端 */
    public record ClipFile(String path, String name, long size) {
    }

    private ClipboardFiles() {
    }

    /** 系统剪贴板里是否有文件（不复制、不落盘） */
    public static boolean hasFilesOnFx() {
        try {
            List<File> files = Clipboard.getSystemClipboard().getFiles();
            return files != null && !files.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 把剪贴板里的文件复制到临时目录并返回描述信息。
     * 必须在 JavaFX 应用线程调用（{@link Clipboard} 是 FX 线程限定的）。
     */
    public static List<ClipFile> saveOnFx() {
        List<ClipFile> out = new ArrayList<>();
        try {
            List<File> files = Clipboard.getSystemClipboard().getFiles();
            if (files == null || files.isEmpty()) return out;

            // 临时目录：MainWindow 拿不到登录用户，先放这里中转；
            // 前端提交 run 时 AttachmentService 会按用户重新落盘。
            Path dir = Path.of(System.getProperty("java.io.tmpdir"), "jagent-clipboard",
                    UUID.randomUUID().toString());
            Files.createDirectories(dir);
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                Path dest = dir.resolve(f.getName());
                Files.copy(f.toPath(), dest, StandardCopyOption.REPLACE_EXISTING);
                out.add(new ClipFile(dest.toString(), dest.getFileName().toString(), Files.size(dest)));
                AppLog.info("剪贴板文件落盘: %s → %s", f.getName(), dest);
            }
        } catch (Exception e) {
            AppLog.warn("读取剪贴板文件失败: %s", e.getMessage());
        }
        return out;
    }
}
