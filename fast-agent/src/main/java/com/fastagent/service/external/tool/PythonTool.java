package com.fastagent.service.external.tool;

import com.fastagent.service.biz.python.PythonEnvService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * {@code python_run}：用 jagent 内置的隔离 Python 全路径执行代码/脚本。
 *
 * <p>不依赖系统 Python、不注入 PATH —— 解释器绝对路径来自 {@link PythonEnvService}，
 * 库装在它自己的 site-packages 里（由 python313._pth 加载）。
 *
 * <p>未初始化或未启用时返回明确提示，引导用户去「设置 → Python 环境」。
 */
@Component
public class PythonTool {

    private static final int MAX_OUTPUT = 60 * 1024;
    private static final int DEFAULT_TIMEOUT_SEC = 120;

    @Autowired
    private PythonEnvService pythonEnv;

    @Tool(name = "python_run", description = """
            用内置隔离 Python 执行代码或脚本，用于文档解析（PDF/Word/Excel）、数据处理、计算等。
            解释器与依赖库都是 jagent 自带的，不依赖用户机器上装没装 Python。
            code 与 script 二选一：code 是内联 Python 源码；script 是本机脚本文件的绝对路径。
            已预装：pypdf（PDF）、openpyxl（Excel）、python-docx（Word）。
            解析文档前先加载对应 skill（pdf/docx/xlsx）拿到脚本模板与用法。
            输出超过 60KB 截断；默认超时 120 秒。""")
    public String run(
            RuntimeContext ctx,
            @ToolParam(name = "code", required = false,
                    description = "要执行的 Python 源码（与 script 二选一）")
            String code,
            @ToolParam(name = "script", required = false,
                    description = "脚本文件绝对路径（与 code 二选一）")
            String script,
            @ToolParam(name = "args", required = false,
                    description = "传给脚本的参数，空格分隔的字符串（可选）")
            String args,
            @ToolParam(name = "timeout_seconds", required = false,
                    description = "超时秒数，默认 120")
            Integer timeoutSeconds) {

        if (!pythonEnv.enabled()) {
            return "Python 环境未启用。请在「设置 → Python 环境」里初始化并启用。";
        }
        if ((code == null || code.isBlank()) && (script == null || script.isBlank())) {
            return "code 与 script 至少要给一个。";
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(pythonEnv.pythonPath());
        if (code != null && !code.isBlank()) {
            cmd.add("-c");
            cmd.add(code);
        } else {
            Path p = Paths.get(script);
            if (!Files.isRegularFile(p)) {
                return "脚本文件不存在：" + script;
            }
            cmd.add(p.toString());
            if (args != null && !args.isBlank()) {
                for (String a : args.trim().split("\\s+")) {
                    cmd.add(a);
                }
            }
        }

        int timeout = timeoutSeconds == null || timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SEC : timeoutSeconds;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(Path.of(System.getProperty("user.home")).toFile());
            Process proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (sb.length() < MAX_OUTPUT) sb.append(line).append('\n');
                }
            }
            // stderr 单独读，避免大错误输出卡住进程
            StringBuilder err = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (err.length() < MAX_OUTPUT) err.append(line).append('\n');
                }
            }
            boolean done = proc.waitFor(timeout, TimeUnit.SECONDS);
            if (!done) {
                proc.destroyForcibly();
                return "执行超时（" + timeout + " 秒），已强制结束。\n已输出：\n" + sb + err;
            }
            String out = sb.length() == 0 ? "" : sb.toString();
            if (err.length() > 0) out += "\n[stderr]\n" + err;
            if (out.isBlank()) out = "（无输出）";
            if (sb.length() >= MAX_OUTPUT || err.length() >= MAX_OUTPUT) {
                out += "\n…（输出超过 60KB，已截断）";
            }
            return "退出码 " + proc.exitValue() + "\n" + out;
        } catch (Exception e) {
            return "执行失败：" + e.getMessage();
        }
    }
}
