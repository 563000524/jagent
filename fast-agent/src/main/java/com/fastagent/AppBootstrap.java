package com.fastagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Path;

/**
 * 两个启动入口共用的后端装配：日志、端口、Spring 容器。
 *
 * <p>刻意不依赖任何 JavaFX 类 —— 无窗口入口（VSCode 调前端）加载本类时
 * 不会碰 WebView / Toolkit，省得在无桌面环境下启动失败。
 */
public final class AppBootstrap {

    private static final int MAX_PORT_ATTEMPTS = 8;

    private AppBootstrap() {
    }

    /** 初始化文件日志并打一组启动环境信息；两个入口都要先调它。 */
    public static void init(String mode) {
        Path logPath = AppLog.init();

        // 让 Spring / Tomcat 的内部日志也落到软件所在目录，出问题时一份目录看全
        System.setProperty("logging.file.name", AppPaths.logDir().resolve("spring-boot.log").toString());

        // 用户级目录（~/.jagent/<userId>/）不在启动时创建 —— 这时还不知道谁会登录，
        // 延后到该用户第一次访问配置 / 模型 / 技能时按需建（见 UserPaths.ensureLayout）。

        AppLog.info("================ 启动 fast-agent（%s） ================", mode);
        AppLog.info("日志文件: %s", logPath);
        AppLog.info("程序目录: %s", AppPaths.exeDir());
        AppLog.info("工作目录: %s", System.getProperty("user.dir"));
        AppLog.info("用户数据根: %s（各用户的数据在 <根>/<userId>/ 下，首次访问时创建）", AppPaths.baseDir());
        AppLog.info("Java: %s %s", System.getProperty("java.version"), System.getProperty("java.vendor"));
    }

    /**
     * 启动 Spring Boot。
     *
     * <p>桌面入口：默认端口 0（系统分配），Windows 上偶发「分配到的端口随后被占用」
     * 导致 BindException，此时换高位随机端口重试。无窗口入口：默认 18080（与 vite 代理对齐），
     * 端口占用直接失败 —— 随机端口会让前端代理指错地方。
     *
     * <p>命令行显式给 {@code --server.port=...} 时以它为准，不覆盖、也不改端口重试。
     */
    public static ConfigurableApplicationContext start(String[] args, int defaultPort,
                                                        boolean retryOnConflict) {
        int attempts = retryOnConflict ? MAX_PORT_ATTEMPTS : 1;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            int port = attempt == 1
                    ? defaultPort
                    : 30000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(25000);
            if (!hasPortArgument(args) && System.getProperty("server.port") == null) {
                System.setProperty("server.port", String.valueOf(port));
            }
            try {
                return SpringApplication.run(FastAgentApplication.class, args);
            } catch (Throwable t) {
                boolean conflict = isPortConflict(t);
                AppLog.error(t, "Spring Boot 启动失败（第 %d 次，port=%s，端口冲突=%s）", attempt, port, conflict);
                if (!retryOnConflict || !conflict || attempt == attempts) {
                    AppLog.error("放弃启动：%s", t.getMessage());
                    return null;
                }
                AppLog.warn("端口被占用，换端口重试");
            }
        }
        return null;
    }

    /** 取内嵌 Tomcat 实际监听的端口 */
    public static int port(ConfigurableApplicationContext ctx) {
        if (ctx instanceof ServletWebServerApplicationContext web) {
            if (web.getWebServer() != null) {
                return web.getWebServer().getPort();
            }
        }
        String raw = ctx.getEnvironment().getProperty("local.server.port");
        try {
            return raw == null ? -1 : Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean hasPortArgument(String[] args) {
        if (args == null) {
            return false;
        }
        for (String arg : args) {
            if (arg != null && arg.startsWith("--server.port=")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPortConflict(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof java.net.BindException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("Port ") && msg.contains("was already in use")
                    || msg.contains("Address already in use"))) {
                return true;
            }
            if (cur.getCause() == cur) {
                break;
            }
            cur = cur.getCause();
        }
        return false;
    }
}
