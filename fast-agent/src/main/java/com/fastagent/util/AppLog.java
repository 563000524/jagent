package com.fastagent.util;

import com.fastagent.constant.AppConstants;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 按用户、按天落盘的文件日志：{@code ~/.jagent/<userId>/logs/yyyyMMdd/fast-agent.log}。
 *
 * <p>打包成 exe 后没有控制台可看，排查问题只能靠这份日志，因此：
 * 每条记录都带 {@code 文件:行号}，写入后立即 flush，超过 4MB 自动轮转。
 *
 * <p>启动早于登录，那几行先暂存在内存（上限 {@link #MAX_PENDING} 行），
 * 登录成功后 {@link #useUser(String)} 再把它们写进该用户的当天日志。
 * userId 是进程级的静态状态，不用 ThreadLocal —— 推理跑在虚拟线程上。
 */
public final class AppLog {

    private static final long MAX_SIZE = 4L << 20;
    private static final int MAX_PENDING = 500;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private static RandomAccessFile file;
    private static Path path;
    private static String logUser;
    private static String logDay;
    private static final Deque<String> pending = new ArrayDeque<>();

    private AppLog() {
    }

    /** 启动阶段没有登录用户，不建文件；日志先缓存在内存里。 */
    public static void init() {
        // no-op：保留这个入口给两个 Launcher 调用，语义是「日志系统已就绪」
    }

    /** 登录成功后把日志切到该用户的当天目录，并把启动阶段的缓存补写进去。 */
    public static synchronized void useUser(String userId) {
        UserPaths p = UserPaths.of(userId);
        String user = p.userId();
        String day = LocalDate.now().format(DAY);
        if (user.equals(logUser) && day.equals(logDay) && file != null) {
            return;
        }
        closeQuietly();
        logUser = user;
        logDay = day;
        Path dir = p.logsDir().resolve(day);
        try {
            Files.createDirectories(dir);
            Path f = dir.resolve(AppConstants.LOG_FILE);
            file = new RandomAccessFile(f.toFile(), "rw");
            file.seek(file.length());
            path = f;
            for (String line : pending) {
                file.write(line.getBytes(StandardCharsets.UTF_8));
            }
            pending.clear();
            rotateIfNeeded();
        } catch (IOException e) {
            System.err.println("[AppLog] 日志文件初始化失败: " + e);
        }
    }

    /** 当前登录用户的日志文件路径（未登录返回 null） */
    public static synchronized Path currentFile() {
        return path;
    }

    public static void info(String format, Object... args) {
        write("INFO", format, args);
    }

    public static void warn(String format, Object... args) {
        write("WARN", format, args);
    }

    public static void error(String format, Object... args) {
        write("ERROR", format, args);
    }

    public static void error(Throwable t, String format, Object... args) {
        write("ERROR", format + " | " + t.getClass().getSimpleName() + ": " + t.getMessage(), args);
        for (StackTraceElement el : t.getStackTrace()) {
            if (el.getClassName().startsWith("com.fastagent")) {
                write("ERROR", "    at %s", el);
            }
        }
    }

    private static synchronized void write(String level, String format, Object... args) {
        String msg = args == null || args.length == 0 ? format : String.format(format, args);
        String caller = "?";
        StackTraceElement[] stack = Thread.currentThread().getStackTrace();
        // 0=Thread,1=write,2=info/warn/error,3=调用点
        if (stack.length > 3) {
            StackTraceElement el = stack[3];
            caller = el.getFileName() + ":" + el.getLineNumber();
        }
        String line = String.format("%s [%-5s] %-24s %s%n", LocalDateTime.now().format(TS), level, caller, msg);

        if (logUser != null) {
            String day = LocalDate.now().format(DAY);
            if (!day.equals(logDay)) {
                // 跨零点：换到新的一天目录，旧文件不再写
                String user = logUser;
                closeQuietly();
                logUser = user;
                logDay = day;
                Path dir = UserPaths.of(user).logsDir().resolve(day);
                try {
                    Files.createDirectories(dir);
                    Path f = dir.resolve(AppConstants.LOG_FILE);
                    file = new RandomAccessFile(f.toFile(), "rw");
                    file.seek(file.length());
                    path = f;
                } catch (IOException e) {
                    System.err.println("[AppLog] 切换日志文件失败: " + e);
                }
            }
            if (file != null) {
                try {
                    file.write(line.getBytes(StandardCharsets.UTF_8));
                    rotateIfNeeded();
                } catch (IOException ignored) {
                    // 日志写失败不应影响主流程
                }
            }
        } else if (pending.size() < MAX_PENDING) {
            pending.addLast(line);
        }
        System.err.print(line);
    }

    private static void rotateIfNeeded() {
        if (file == null || path == null) {
            return;
        }
        try {
            if (file.length() < MAX_SIZE) {
                return;
            }
            file.close();
            Files.move(path, path.resolveSibling(AppConstants.LOG_FILE + ".1"), StandardCopyOption.REPLACE_EXISTING);
            file = new RandomAccessFile(path.toFile(), "rw");
        } catch (IOException ignored) {
            // 忽略轮转失败
        }
    }

    private static void closeQuietly() {
        if (file != null) {
            try {
                file.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
        file = null;
        path = null;
    }

    public static synchronized void close() {
        logUser = null;
        logDay = null;
        closeQuietly();
    }
}
