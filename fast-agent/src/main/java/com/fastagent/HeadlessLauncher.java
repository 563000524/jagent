package com.fastagent;

import com.fastagent.util.AppLog;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * 无窗口启动入口：只起 Spring Boot 后端，不开 JavaFX / WebView。
 *
 * <p>前端自己用 VSCode 跑 {@code npm run dev} 时用这个入口。默认端口 18080，
 * 与 {@code fast-agent-ui/vite.config.js} 的 {@code /api} 代理一致；要换端口：
 * {@code --server.port=xxxx} 并同步改 vite 代理。
 *
 * <p>与 {@link Launcher} 的区别只有一个：不调用 {@code Application.launch(...)}。
 * 后端逻辑、监听器、静态资源全部共用 {@link AppBootstrap} 和 {@link FastAgentApplication}。
 */
public class HeadlessLauncher {

    public static void main(String[] args) {
        AppBootstrap.init("无窗口后端（前端由 VSCode 启动）");

        ConfigurableApplicationContext ctx = AppBootstrap.start(args, 18080, false);
        if (ctx == null) {
            AppLog.close();
            System.exit(1);
            return;
        }
        int port = AppBootstrap.port(ctx);
        if (port <= 0) {
            AppLog.error("未能获取内嵌服务端口（实际值 %d）", port);
            ctx.close();
            AppLog.close();
            System.exit(1);
            return;
        }
        AppLog.info("后端已就绪: http://127.0.0.1:%d（Ctrl+C 停止）", port);
        System.out.println("Backend ready at http://127.0.0.1:" + port + "  (Ctrl+C to stop)");
        // 容器不关：Tomcat 的非守护线程让 JVM 保持存活；Spring Boot 已注册 shutdown hook。
    }
}
