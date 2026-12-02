package com.fastagent.service.external.jfx;

import com.fastagent.util.AppLog;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.image.Image;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.StackPane;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

/**
 * JavaFX 外壳：一个 {@link WebView} 承载整个 Vue 应用。
 *
 * <p>窗口本身是 JavaFX 原生的 {@code Stage}，可拖动、最小化、缩放；
 * 内容区是 WebView 控件（内嵌 WebKit 引擎），Vue 页面只是该控件的渲染内容。
 * 之所以用 WebView 而不是原生控件，是为了拿到完整 CSS / Markdown / 富文本排版能力。
 *
 * <p>页面通过 {@code http://127.0.0.1:<port>/} 加载，前端因此是一份标准 Web 应用：
 * 浏览器里能调试，壳里能跑，不必依赖任何专有桥接。
 */
public class MainWindow extends Application {

    private static volatile int port = 0;
    /** 上次处理 Ctrl+V 的时间戳：同一个按键 filter 会被触发两次（实测间隔 ~20ms），用它去重 */
    private static volatile long lastPasteAt = 0;
    /** 版本号，由 {@code Launcher} 从 application.yml 读出来塞进来（JavaFX 侧拿不到 Spring 容器） */
    private static volatile String version = "";

    public static void setPort(int p) {
        port = p;
    }

    public static void setVersion(String v) {
        version = v == null ? "" : v;
    }

    @Override
    public void start(Stage stage) {
        WebView webView = new WebView();
        WebEngine engine = webView.getEngine();

        engine.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
            if (state == Worker.State.SUCCEEDED) {
                AppLog.info("页面加载完成: %s", engine.getLocation());
            } else if (state == Worker.State.FAILED) {
                AppLog.error("页面加载失败: %s | %s", engine.getLocation(), engine.getLoadWorker().getException());
            }
        });
        // 页面内的 JS 异常也记进日志，排查「界面没反应」时是关键线索
        engine.setOnError(e -> AppLog.error("WebView JS 错误: %s", e.getMessage()));

        // 把 window.confirm / alert 接到 JavaFX 原生对话框上。
        //
        // 这一步不是可有可无的：WebEngine 默认**没有** confirm handler，此时 JS 的
        // confirm() 一律返回 false，于是 `if (!confirm(...)) return` 会静默失效 ——
        // 表现就是「点删除按钮毫无反应」。界面自己换了确认框组件，这里是第二道保险，
        // 保证以后新写的代码即使直接用 window.confirm 也不会再无声失败。
        engine.setConfirmHandler(message -> {
            try {
                Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
                alert.initOwner(stage);
                alert.setTitle("请确认");
                alert.setHeaderText(null);
                alert.setContentText(message);
                alert.getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
                return alert.showAndWait().filter(b -> b == ButtonType.OK).isPresent();
            } catch (Exception e) {
                // 极端情况下（例如弹窗期间的状态限制）不让确认框把操作卡死：
                // 记日志并放行，用户点的本来就是「确认」
                AppLog.error(e, "confirm 对话框失败，按「确认」处理");
                return true;
            }
        });
        // 注意 JavaFX 的命名不一致：confirm/prompt 是 setXxxHandler，
        // 而 alert 是属性风格的 setOnAlert（没有 setAlertHandler）
        engine.setOnAlert(event -> {
            try {
                Alert alert = new Alert(Alert.AlertType.WARNING);
                alert.initOwner(stage);
                alert.setTitle("提示");
                alert.setHeaderText(null);
                alert.setContentText(event.getData());
                alert.showAndWait();
            } catch (Exception e) {
                AppLog.error(e, "alert 对话框失败: %s", event.getData());
            }
        });

        // 窗口 / 任务栏图标。用代码里画的品牌标（陶土渐变，和标题条、页面一致），
        // 渲染失败才退回 resources 里那张旧的蓝色 PNG。
        //
        // 要一次给多个尺寸：Windows 任务栏按 DPI 挑最接近的一个，只塞 256 会被缩糊。
        try {
            for (double s : new double[]{16, 24, 32, 48, 64, 128, 256}) {
                stage.getIcons().add(BrandMark.image(s));
            }
        } catch (Exception e) {
            AppLog.warn("生成品牌标失败，退回 icon.png: %s", e.getMessage());
            try (var icon = MainWindow.class.getResourceAsStream("/icon.png")) {
                if (icon != null) {
                    stage.getIcons().add(new Image(icon));
                } else {
                    AppLog.warn("窗口图标 icon.png 不在 classpath 里，跳过");
                }
            } catch (Exception e2) {
                AppLog.warn("加载窗口图标失败（忽略）: %s", e2.getMessage());
            }
        }

        // 系统标题栏在 Win10 上无法单独染色（DWM 的 CAPTION_COLOR 要 Win11），
        // 所以整个去掉，换成一条跟随界面配色的自绘标题条：TitleBar 负责拖动/双击最大化/三按钮，
        // WindowResizer 负责把被 UNDECORATED 一并干掉的边缘缩放能力补回来。
        TitleBar titleBar = new TitleBar(stage, version);
        // 内容层用 StackPane：WebView 撑满，WindowResizer 往里叠看不见的缩放条。
        // 手柄必须在 WebView 之后 add，才能盖在页面之上接住边缘的鼠标。
        StackPane content = new StackPane(webView);
        BorderPane root = new BorderPane(content);
        root.setTop(titleBar);
        // 高度在原 780 上加了 36，内容区尺寸保持不变
        Scene scene = new Scene(root, 1180, 816);
        WindowResizer.install(stage, content, titleBar::isCustomMaximized);

        // Ctrl+R 重新加载，方便改完前端直接看效果
        scene.getAccelerators().put(
                new KeyCodeCombination(KeyCode.R, KeyCombination.CONTROL_DOWN),
                engine::reload);

        // Ctrl+V 粘贴文件：网页里的 JS 拿不到 clipboardData.files（WebKit 的 PasteboardJava.cpp
        // 里 fileTypeFollowingSymlinks 等仍未实现，JDK-8096775），只能由 JavaFX 侧读系统剪贴板。
        // 这里【不 consume 事件、不动剪贴板】：读到文件就落盘 + 把路径回调给前端加 chip，
        // 剪贴板保持原样（可反复粘贴，也能粘到别处）。纯文本粘贴完全不受影响。
        webView.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (!e.isControlDown() || e.isAltDown() || e.isShiftDown()) return;
            long now = System.currentTimeMillis();
            if (now - lastPasteAt < 300) return; // 同一按键被触发两次时只处理第一次
            if (!ClipboardFiles.hasFilesOnFx()) return; // 纯文本：什么都不做
            lastPasteAt = now;
            java.util.List<ClipboardFiles.ClipFile> files = ClipboardFiles.saveOnFx();
            if (files.isEmpty()) return;
            try {
                String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(files);
                engine.executeScript(
                        "window.__jagentPasteFiles && window.__jagentPasteFiles(" + json + ")");
            } catch (Exception ex) {
                AppLog.warn("通知前端剪贴板文件失败: %s", ex.getMessage());
            }
        });

        String url = "http://127.0.0.1:" + port + "/";
        AppLog.info("加载页面: %s", url);
        engine.load(url);

        // 登记 owner 窗口，供原生对话框端点使用（同包类，无需 import）：
        // DirectoryPicker = 选择文件夹；FileSaveDialog = 下载卡片上的「另存为」
        DirectoryPicker.setOwner(stage);
        FileSaveDialog.setOwner(stage);
        FilePicker.setOwner(stage);

        stage.setTitle("JAgent");
        stage.initStyle(StageStyle.UNDECORATED);
        stage.setScene(scene);
        stage.setMinWidth(920);
        stage.setMinHeight(620);
        stage.setOnCloseRequest(e -> AppLog.info("收到窗口关闭请求"));
        stage.show();

        Platform.setImplicitExit(true);
    }

    @Override
    public void stop() {
        // 窗口没了就不能再弹对话框，否则端点会在已关闭的窗口上挂住
        DirectoryPicker.setOwner(null);
        FileSaveDialog.setOwner(null);
        AppLog.info("JavaFX 已退出");
    }
}
