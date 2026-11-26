package com.fastagent;

import com.fastagent.util.AppLog;
import com.fastagent.service.external.jfx.MainWindow;
import javafx.application.Application;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * 桌面入口（jpackage 打包用的 main class）：先起后端，再开 JavaFX WebView 窗口。
 *
 * <p>两点必须注意：
 * <ol>
 *   <li>本类<b>不是</b> {@link Application} 的子类——jpackage 生成的启动器要求 main class
 *       与 JavaFX Application 分离，否则打包后启动直接报错；</li>
 *   <li>先启动 Spring Boot 并拿到真实端口，再打开窗口。顺序若反过来，WebView 会加载到空白页。</li>
 * </ol>
 *
 * <p>只想跑后端、前端用 VSCode 启动时，请改用 {@link HeadlessLauncher}。
 */
public class Launcher {

    public static void main(String[] args) {
        AppBootstrap.init("JavaFX + WebView + Vue3 + Spring Boot");

        // 桌面版端口交给系统分配；冲突时由 AppBootstrap 换高位随机端口重试
        ConfigurableApplicationContext ctx = AppBootstrap.start(args, 0, true);
        if (ctx == null) {
            AppLog.close();
            return;
        }

        int port = AppBootstrap.port(ctx);
        if (port <= 0) {
            AppLog.error("未能获取内嵌服务端口（实际值 %d），窗口不会打开", port);
            ctx.close();
            AppLog.close();
            return;
        }
        AppLog.info("内嵌服务已就绪: http://127.0.0.1:%d", port);

        try {
            MainWindow.setPort(port);
            Application.launch(MainWindow.class, args);
            AppLog.info("窗口已关闭，正常退出");
        } catch (Throwable t) {
            AppLog.error(t, "JavaFX 启动失败");
        } finally {
            ctx.close();
            AppLog.info("Spring 容器已关闭");
            AppLog.close();
        }
    }
}
