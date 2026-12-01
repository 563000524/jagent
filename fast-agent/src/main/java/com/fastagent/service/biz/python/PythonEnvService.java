package com.fastagent.service.biz.python;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fastagent.util.AppLog;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 内置 Python 环境：从 resources 里的 embeddable 包解压到 {@code ~/.jagent/binaries/python/}，
 * 加装 pip 与文档解析库，全路径调用（不注入 PATH）。
 *
 * <p>环境是<b>全局共享</b>的（所有用户一份，避免重复安装 50MB）；启用开关按用户在 config.yaml。
 *
 * <p>为什么不用 venv：Python embeddable 不带 venv 模块，实测装不上。改用
 * {@code pip install --target site-packages} + 在 {@code python313._pth} 里加一行 site-packages，
 * 效果等价且更可控（库路径写死在安装目录里，不依赖环境变量）。
 */
@Service
public class PythonEnvService {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 全局安装根：~/.jagent/binaries/python/ */
    private static Path base() {
        return Path.of(System.getProperty("user.home"), ".jagent", "binaries", "python");
    }

    private static Path pythonExe() {
        return base().resolve("python.exe");
    }

    private static Path sitePackages() {
        return base().resolve("site-packages");
    }

    private static Path stateFile() {
        return base().resolve("state.json");
    }

    /** 预装库：文档解析三件套 + 依赖 */
    private static final List<String> LIBRARIES = List.of(
            "pypdf", "openpyxl", "python-docx");

    private final AtomicBoolean initializing = new AtomicBoolean(false);
    private volatile String progress = "";

    public record Status(boolean installed, boolean enabled, String version, String pythonPath,
                         String progress, List<String> libraries) {
    }

    /** 查询安装状态。enabled 从状态文件读（全局，所有用户共用开关）。 */
    public Status status() {
        boolean installed = Files.isExecutable(pythonExe());
        ObjectNode st = readState();
        boolean enabled = installed && st.path("enabled").asBoolean(false);
        String version = installed ? readField("--version") : "";
        List<String> libs = new ArrayList<>();
        if (installed) {
            for (String lib : LIBRARIES) {
                Path marker = findDistInfo(lib);
                libs.add(marker != null ? lib + " " + marker.getFileName() : lib + "（未装）");
            }
        }
        return new Status(installed, enabled, version,
                installed ? pythonExe().toString() : "", progress, libs);
    }

    /** 是否已启用（工具调用时查） */
    public boolean enabled() {
        return Files.isExecutable(pythonExe()) && readState().path("enabled").asBoolean(false);
    }

    /** Python 解释器绝对路径（未安装时返回空） */
    public String pythonPath() {
        return Files.isExecutable(pythonExe()) ? pythonExe().toString() : "";
    }

    /**
     * 启用/停用。联动 jagent-{pdf,docx,xlsx} 三个内置 skill 的归档状态，
     * 与 Skill 管理页、AgentScope curator 用同一套机制：关掉 Python → 移到 skills/.archive/，
     * 开启 → 移回。不删内容，用户改过的 skill 不会丢。
     */
    public void setEnabled(boolean enabled) {
        if (!Files.isExecutable(pythonExe())) {
            throw new IllegalStateException("Python 环境尚未初始化");
        }
        toggleBuiltinSkills(enabled);
        ObjectNode st = readState();
        st.put("enabled", enabled);
        writeState(st);
    }

    /** 初始化（同步执行，前端轮询 status 的 progress 看进度） */
    public void init() {
        if (!initializing.compareAndSet(false, true)) {
            throw new IllegalStateException("正在初始化中，请稍候");
        }
        try {
            step("解压 Python runtime…");
            Path dir = base();
            Files.createDirectories(dir);
            // 已解压过就别覆盖：pip 下载偶发失败时重试要保留已装的库
            if (!Files.isExecutable(pythonExe())) {
                unzipResource("/runtime/python-embed.zip", dir);
            }

            step("启用 site 与 site-packages…");
            patchPth(dir);

            step("解压内置依赖库（pypdf / openpyxl / python-docx）…");
            // 全部内置，不联网：pip 与依赖库在构建时已装好打进 site-packages.tar.gz。
            // 之前用 get-pip.py + pip --target 在线装，镜像偶发 IncompleteRead，且违背"内置"的承诺。
            Path sp = sitePackages();
            if (!Files.isDirectory(sp)) {
                untarGzResource("/runtime/site-packages.tar.gz", dir);
            }

            step("安装内置 Skill…");
            installSkills();
            toggleBuiltinSkills(true); // 初始化默认启用：把可能残留的 .disabled 改回

            ObjectNode st = readState();
            st.put("enabled", true);
            st.put("installedAt", System.currentTimeMillis());
            writeState(st);
            step("完成");
            AppLog.info("Python 环境初始化完成: %s", pythonExe());
        } catch (Exception e) {
            step("失败：" + e.getMessage());
            AppLog.error(e, "Python 环境初始化失败");
            throw new IllegalStateException("初始化失败: " + e.getMessage(), e);
        } finally {
            initializing.set(false);
        }
    }

    private void step(String text) {
        progress = text;
    }

    // ---------- 解压 / patch ----------

    private void unzipResource(String resource, Path target) throws IOException {
        try (InputStream in = PythonEnvService.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("缺少内置资源: " + resource);
            }
            try (ZipInputStream zip = new ZipInputStream(in)) {
                ZipEntry e;
                byte[] buf = new byte[8192];
                while ((e = zip.getNextEntry()) != null) {
                    Path out = target.resolve(e.getName()).normalize();
                    // 防 zip slip
                    if (!out.startsWith(target)) {
                        throw new IOException("非法压缩包路径: " + e.getName());
                    }
                    if (e.isDirectory()) {
                        Files.createDirectories(out);
                    } else {
                        Files.createDirectories(out.getParent());
                        try (var os = Files.newOutputStream(out)) {
                            int n;
                            while ((n = zip.read(buf)) > 0) os.write(buf, 0, n);
                        }
                    }
                }
            }
        }
    }

    /** 解压内置 tar.gz（site-packages），用 commons-compress（harness 传递依赖，已在 classpath） */
    private void untarGzResource(String resource, Path target) throws IOException {
        try (InputStream in = PythonEnvService.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("缺少内置资源: " + resource);
            try (var gz = new java.util.zip.GZIPInputStream(in);
                 var tis = new org.apache.commons.compress.archivers.tar.TarArchiveInputStream(gz)) {
                org.apache.commons.compress.archivers.tar.TarArchiveEntry e;
                byte[] buf = new byte[8192];
                while ((e = tis.getNextTarEntry()) != null) {
                    Path out = target.resolve(e.getName()).normalize();
                    if (!out.startsWith(target)) throw new IOException("非法压缩包路径: " + e.getName());
                    if (e.isDirectory()) {
                        Files.createDirectories(out);
                    } else {
                        Files.createDirectories(out.getParent());
                        try (var os = Files.newOutputStream(out)) {
                            int n;
                            while ((n = tis.read(buf)) > 0) os.write(buf, 0, n);
                        }
                    }
                }
            }
        }
    }

    private void extractResource(String resource, Path target) throws IOException {
        try (InputStream in = PythonEnvService.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("缺少内置资源: " + resource);
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** embeddable 的 ._pth 默认注释了 import site；加上 site-packages 让 --target 装的库可见 */
    private void patchPth(Path dir) throws IOException {
        Path pth = dir.resolve("python313._pth");
        if (!Files.exists(pth)) return;
        String text = Files.readString(pth, StandardCharsets.UTF_8)
                .replace("#import site", "import site");
        if (!text.contains("site-packages")) {
            text = text.trim() + "\nsite-packages\n";
        }
        Files.writeString(pth, text, StandardCharsets.UTF_8);
    }

    // ---------- 执行 ----------

    /** 全路径执行 Python，返回 stdout+stderr。timeoutMs<=0 用默认 60s */
    public String run(String timeoutMs, String... args) {
        if (!enabled()) {
            return "Python 环境未启用。请在 设置 → Python 环境 里初始化并启用。";
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(pythonExe().toString());
        for (String a : args) cmd.add(a);
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(base().toFile());
            // 不注入 PATH：只把 site-packages 交给 python 自己的 ._pth 机制。
            Process p = pb.start();
            String out;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                out = r.lines().reduce("", (a, b) -> a + "\n" + b);
            }
            String err;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                err = r.lines().reduce("", (a, b) -> a + "\n" + b);
            }
            long ms = timeoutMs == null || timeoutMs.isBlank() ? 60000 : Long.parseLong(timeoutMs);
            if (!p.waitFor(ms, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return "执行超时（" + ms + "ms）";
            }
            String result = (out + err).trim();
            return p.exitValue() == 0 ? result : "退出码 " + p.exitValue() + "\n" + result;
        } catch (Exception e) {
            return "执行失败：" + e.getMessage();
        }
    }

    private String readField(String arg) {
        try {
            Process p = new ProcessBuilder(pythonExe().toString(), arg)
                    .redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String first = r.readLine();
                return first == null ? "" : first.trim();
            }
        } catch (Exception e) {
            return "";
        }
    }

    // ---------- Skill 安装 / 开关联动 ----------

    private static final String SKILL_ARCHIVE_DIR = ".archive";
    private static final String SKILL_DISABLED_SUFFIX = ".disabled"; // 兼容老版
    private static final List<String> BUILTIN_SKILLS = List.of("jagent-pdf", "jagent-docx", "jagent-xlsx");

    private static Path globalSkillsDir() {
        return Path.of(System.getProperty("user.home"), ".jagent", ".agentscope", "skills");
    }

    /** 首次安装：把 resources/skills-python/ 复制到全局 skill 目录；已存在则保留用户修改 */
    private void installSkills() throws IOException {
        Path skillsDir = globalSkillsDir();
        Files.createDirectories(skillsDir);
        for (String name : List.of("pdf", "docx", "xlsx")) {
            Path dest = skillsDir.resolve("jagent-" + name);
            if (Files.exists(dest) || Files.exists(Path.of(dest + SKILL_DISABLED_SUFFIX))
                    || Files.exists(globalSkillsDir().resolve(SKILL_ARCHIVE_DIR).resolve("jagent-" + name))) {
                continue; // 已装过（含被禁用/归档的），不覆盖
            }
            Files.createDirectories(dest);
            for (String file : List.of("SKILL.md", "script.py")) {
                extractResource("/skills-python/" + name + "/" + file, dest.resolve(file));
            }
        }
    }

    /** 与 Skill 管理页 / AgentScope curator 同机制：<name> ↔ .archive/<name>，不删内容 */
    private void toggleBuiltinSkills(boolean enable) {
        Path skillsDir = globalSkillsDir();
        if (!Files.isDirectory(skillsDir)) return;
        Path archiveDir = skillsDir.resolve(SKILL_ARCHIVE_DIR);
        for (String id : BUILTIN_SKILLS) {
            Path active = skillsDir.resolve(id);
            Path archived = archiveDir.resolve(id);
            Path legacyDisabled = Path.of(active + SKILL_DISABLED_SUFFIX);
            try {
                if (enable) {
                    Path src = Files.isDirectory(archived) ? archived
                            : (Files.isDirectory(legacyDisabled) ? legacyDisabled : null);
                    if (src != null && !Files.exists(active)) {
                        Files.createDirectories(active.getParent());
                        Files.move(src, active, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } else if (Files.isDirectory(active) && !Files.exists(archived)) {
                    Files.createDirectories(archiveDir);
                    Files.move(active, archived);
                }
            } catch (IOException e) {
                AppLog.warn("切换内置 skill 状态失败 %s: %s", id, e.getMessage());
            }
        }
    }

    // ---------- 状态文件 ----------

    private ObjectNode readState() {
        if (!Files.exists(stateFile())) return JSON.createObjectNode();
        try {
            JsonNode n = JSON.readTree(stateFile().toFile());
            return n != null && n.isObject() ? (ObjectNode) n : JSON.createObjectNode();
        } catch (Exception e) {
            return JSON.createObjectNode();
        }
    }

    private void writeState(ObjectNode st) {
        try {
            Files.createDirectories(base());
            Files.writeString(stateFile(), st.toPrettyString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            AppLog.error(e, "写 Python 环境状态失败");
        }
    }

    private Path findDistInfo(String lib) {
        if (!Files.isDirectory(sitePackages())) return null;
        String prefix = lib.replace('-', '_').toLowerCase();
        try (var stream = Files.list(sitePackages())) {
            return stream.filter(p -> p.getFileName().toString().toLowerCase().startsWith(prefix)
                            && p.getFileName().toString().endsWith(".dist-info"))
                    .findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }
}
