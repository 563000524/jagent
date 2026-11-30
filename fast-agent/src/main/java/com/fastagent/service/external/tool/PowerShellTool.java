package com.fastagent.service.external.tool;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

/**
 * {@code powershell}：用 Windows PowerShell 执行一条命令。
 *
 * <p>与 harness 的 {@code shell}（Git Bash 语法）互补：注册表、服务、COM、.NET 这类
 * 只能在 PowerShell 里做，混用 bash 语法会直接报错。
 *
 * <p>直接起真实进程，和 {@code shell} 一样<b>不受文件沙箱约束</b> —— 沙箱只约束文件工具。
 * 输出超过 30KB 截断，避免把整屏日志灌进上下文。
 */
@Component
public class PowerShellTool {

    private static final int MAX_OUTPUT = 30 * 1024;
    private static final int DEFAULT_TIMEOUT_SEC = 120;

    @Tool(name = "powershell", description = """
            用 Windows PowerShell 执行命令（如 Get-CimInstance / Get-ChildItem / Stop-Process /
            New-ItemProperty / .NET 调用）。执行 bash 风格命令请改用 shell 工具。
            命令在独立进程中真实执行，会改变本机状态，破坏性操作前先确认。
            返回标准输出与错误输出（已合并）；超时或超过 30KB 会被截断。""")
    public String run(
            RuntimeContext ctx,
            @ToolParam(name = "command", required = true, description = "要执行的 PowerShell 命令")
            String command,
            @ToolParam(name = "working_directory", required = false,
                    description = "工作目录（绝对路径，可选；不填用后端进程当前目录）")
            String workingDirectory,
            @ToolParam(name = "timeout_seconds", required = false,
                    description = "超时秒数，默认 120")
            Integer timeoutSeconds) {

        if (command == null || command.isBlank()) {
            return "命令为空";
        }
        int timeout = timeoutSeconds == null || timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SEC : timeoutSeconds;
        Path cwd = null;
        if (workingDirectory != null && !workingDirectory.isBlank()) {
            cwd = Paths.get(workingDirectory);
            if (!Files.isDirectory(cwd)) {
                return "工作目录不存在：" + workingDirectory;
            }
        }
        ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command);
        pb.redirectErrorStream(true);
        if (cwd != null) {
            pb.directory(cwd.toFile());
        }
        Process p = null;
        try {
            p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), Charset.forName("GBK")))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (sb.length() < MAX_OUTPUT) {
                        sb.append(line).append('\n');
                    }
                }
            }
            if (!p.waitFor(timeout, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "命令超时（" + timeout + " 秒），已强制结束。已输出：\n" + sb;
            }
            int code = p.exitValue();
            String out = sb.length() == 0 ? "（无输出）" : sb.toString();
            if (sb.length() >= MAX_OUTPUT) {
                out = out + "\n…（输出超过 30KB，已截断）";
            }
            return "退出码 " + code + "\n" + out;
        } catch (Exception e) {
            return "执行失败：" + e.getMessage();
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
    }
}
