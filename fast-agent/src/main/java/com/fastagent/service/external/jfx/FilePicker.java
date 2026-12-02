package com.fastagent.service.external.jfx;

import com.fastagent.util.AppLog;
import javafx.application.Platform;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 系统「选择文件」对话框（输入框左下角的 📎 按钮用）。
 *
 * <p>为什么不用 HTML 的 {@code <input type="file">}：界面跑在 JavaFX WebView 里，
 * WebKit 的文件选择框行为不可靠（且拿不到完整绝对路径）；更重要的是
 * <b>WebView 只要接触到剪贴板里的文件就可能崩</b>（PasteboardJava.cpp 的
 * {@code fileTypeFollowingSymlinks} 未实现 → HTTP2Loader NPE），所以文件入口一律走原生侧。
 *
 * <p>调用方是 HTTP 请求线程，对话框只能在 JavaFX 应用线程上开 —— 与 {@link DirectoryPicker} 同款机制。
 */
public final class FilePicker {

    /** JavaFX 主窗口；未启动时为 null（纯浏览器里跑前端调试） */
    private static volatile Window owner;
    /** 防连点弹出多个对话框 */
    private static final AtomicBoolean OPEN = new AtomicBoolean(false);

    private FilePicker() {
    }

    /** 由 {@code MainWindow} 在窗口创建后登记 */
    public static void setOwner(Window window) {
        owner = window;
    }

    /**
     * 弹出多选文件框，返回选中的绝对路径列表；取消返回空列表。
     *
     * @throws IllegalStateException 非桌面模式，或已有选择框打开
     */
    public static List<String> pick(String title) {
        Window w = owner;
        if (w == null) {
            throw new IllegalStateException("当前不是桌面模式（未检测到应用窗口），无法选择文件");
        }
        if (!OPEN.compareAndSet(false, true)) {
            throw new IllegalStateException("已经有一个文件选择框打开了");
        }
        try {
            CompletableFuture<List<String>> box = new CompletableFuture<>();
            Platform.runLater(() -> {
                try {
                    FileChooser chooser = new FileChooser();
                    chooser.setTitle(title == null || title.isBlank() ? "选择文件" : title);
                    List<File> picked = chooser.showOpenMultipleDialog(w);
                    List<String> out = new ArrayList<>();
                    if (picked != null) {
                        for (File f : picked) {
                            if (f != null && f.isFile()) out.add(f.getAbsolutePath());
                        }
                    }
                    box.complete(out);
                } catch (Throwable t) {
                    box.completeExceptionally(t);
                }
            });
            // 用户可能开着框很久；30 分钟只是兜底
            return box.get(30, TimeUnit.MINUTES);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            AppLog.warn("选择文件失败: %s", e.getMessage());
            throw new IllegalStateException("选择文件失败: " + e.getMessage(), e);
        } finally {
            OPEN.set(false);
        }
    }
}
