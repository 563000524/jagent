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
        // 必须在这里设置：com.sun.webkit.network.NetworkContext 用 static final 记住这个开关，
        // 一旦类被加载就改不动了，所以要在任何 WebView/WebEngine 代码之前执行。
        //
        // 关掉 HTTP/2 加载器的原因：开着时 WebView 的每个 http(s) 请求都走 JDK HttpClient，
        // WebKit 某些内部请求（鼠标/键盘事件处理中触发的资源加载）传下来的 method 是 null，
        // HTTP2Loader 构造里 requireNonNull 直接抛 NPE —— 而这个异常是从
        // Thread.run() 冒出来的，会把整个 JavaFX Application Thread 打死，界面随之假死
        // （表现为「正在生成」不消失、点停止没反应）。
        // 关掉后走老的 URLLoader（HttpURLConnection），不存在这个 null method 问题。
        System.setProperty("com.sun.webkit.useHTTP2Loader", "false");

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
            MainWindow.setVersion(resolveVersion(ctx));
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

    /**
     * 版本号只在 pom 里写一份：application.yml 用 {@code @project.version@} 占位，
     * 由 Maven 资源过滤（spring-boot-starter-parent 默认 {@code @} 分隔符）替换进来。
     *
     * <p>兜底：IDE 若直接把源目录的 yml 拷过去、没跑过滤，读出来还是 {@code @project.version@}
     * 这串字面量 —— 那种情况下显示 {@code dev}，别把占位符摆到用户眼前。
     */
    private static String resolveVersion(ConfigurableApplicationContext ctx) {
        String v = ctx.getEnvironment().getProperty("fastagent.version", "");
        if (v.isBlank() || v.startsWith("@")) {
            AppLog.warn("版本号未注入（读到 %s），按 dev 处理", v);
            return "dev";
        }
        return v;
    }
}
