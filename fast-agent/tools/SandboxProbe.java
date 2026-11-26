import com.fastagent.entity.agent.FileAccess;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.workspace.LocalFsMode;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 验证「文件访问范围」三档在真实 LocalFilesystem 上的语义：
 *
 * <p>1. {@code addRoot} 是追加语义（额外根不会把 ws 顶掉）；
 * <p>2. 项目现场与 agent 数据目录三档都可读写；
 * <p>3. 越界路径被拒，且错误文案确实来自沙箱（"not within an allowed root"）；
 * <p>4. WORKSPACE 挡得住的主目录 / 盘符，HOME、MACHINE 放得开。
 *
 * <p>为了不碰真实用户目录，测试期间把 {@code user.home} 指到临时目录；
 * MACHINE 档仍会带上真实盘符（{@code File.listRoots()}），临时目录正好在其中一个盘上。
 */
public class SandboxProbe {

    static int ok = 0;
    static int bad = 0;
    static final RuntimeContext RC = RuntimeContext.empty();

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("sbx-probe");
        Path proj = Files.createDirectories(tmp.resolve("project"));
        Path ws = Files.createDirectories(proj.resolve(".jagentspace"));
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path other = Files.createDirectories(tmp.resolve("other"));

        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            // ---------- 1. addRoot 追加语义 + 各档额外根 ----------
            for (FileAccess fa : FileAccess.values()) {
                LocalFilesystemSpec spec = spec(proj, ws, fa);
                int n = spec.getAdditionalRoots().size();
                boolean hasWs = spec.getAdditionalRoots().stream()
                        .anyMatch(p -> p.toAbsolutePath().normalize().equals(ws.toAbsolutePath().normalize()));
                expect(fa + ": addRoot 追加而非替换（ws 仍在，" + n + " 个根）",
                        n == 1 + fa.extraRoots().size() && hasWs, spec.getAdditionalRoots().toString());
            }
            expect("MACHINE 的额外根含主目录与盘符", countRoots(FileAccess.MACHINE, home) >= 2,
                    FileAccess.MACHINE.extraRoots().toString());
            expect("HOME 的额外根只有主目录", countRoots(FileAccess.HOME, home) == 1,
                    FileAccess.HOME.extraRoots().toString());
            expect("WORKSPACE 没有额外根", FileAccess.WORKSPACE.extraRoots().isEmpty(),
                    FileAccess.WORKSPACE.extraRoots().toString());

            // ---------- 2/3/4. 真实文件系统行为 ----------
            check("WORKSPACE", FileAccess.WORKSPACE, proj, ws, home, other);
            check("HOME", FileAccess.HOME, proj, ws, home, other);
            check("MACHINE", FileAccess.MACHINE, proj, ws, home, other);
        } finally {
            System.setProperty("user.home", realHome);
        }

        System.out.println();
        System.out.println("通过 " + ok + "，失败 " + bad);
        if (bad > 0) {
            System.exit(1);
        }
    }

    private static int countRoots(FileAccess fa, Path home) {
        return fa.extraRoots().size();
    }

    private static LocalFilesystemSpec spec(Path proj, Path ws, FileAccess fa) {
        LocalFilesystemSpec spec = new LocalFilesystemSpec()
                .mode(LocalFsMode.ROOTED)
                .project(proj)
                .projectWritable(true)
                .addRoot(ws);
        for (Path extra : fa.extraRoots()) {
            spec.addRoot(extra);
        }
        return spec;
    }

    private static void check(String label, FileAccess fa, Path proj, Path ws, Path home, Path other) {
        AbstractFilesystem fs = spec(proj, ws, fa).toFilesystem(ws, null);
        // 文件名带上档位：harness 的 write 拒绝覆盖已存在的文件（第二次写会失败，与沙箱无关）
        String tag = "-" + label.toLowerCase();

        expect(label + ": 项目现场可写", writeOk(fs, proj.resolve("in-project" + tag + ".txt")), proj.toString());
        expect(label + ": agent 数据目录可写",
                writeOk(fs, ws.resolve("memory/probe" + tag + ".md")), ws.toString());
        expect(label + ": 项目现场可读（读回刚写的）",
                readOk(fs, proj.resolve("in-project" + tag + ".txt")), proj.toString());

        boolean homeWritable = fa != FileAccess.WORKSPACE;
        checkPath(label + ": 用户主目录", fs, home.resolve("desk" + tag + ".txt"), homeWritable);

        // other 是 project/ws/home 的兄弟目录：只有 MACHINE（额外带上盘符）该放行
        boolean otherWritable = fa == FileAccess.MACHINE;
        checkPath(label + ": 范围外目录", fs, other.resolve("x" + tag + ".txt"), otherWritable);
    }

    private static void checkPath(String label, AbstractFilesystem fs, Path p, boolean shouldWork) {
        String r = tryWrite(fs, p);
        if (shouldWork) {
            expect(label + " 可写", r == null, String.valueOf(r));
        } else {
            expect(label + " 被拒且文案来自沙箱（" + shorten(r) + "）",
                    r != null && r.contains("not within an allowed root"), String.valueOf(r));
        }
    }

    /** 返回 null = 写入成功，否则返回错误文案 */
    private static String tryWrite(AbstractFilesystem fs, Path p) {
        try {
            WriteResult w = fs.write(RC, p.toString(), "probe-" + System.nanoTime());
            return w.isSuccess() ? null : String.valueOf(w.error());
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private static boolean writeOk(AbstractFilesystem fs, Path p) {
        return tryWrite(fs, p) == null;
    }

    private static boolean readOk(AbstractFilesystem fs, Path p) {
        try {
            ReadResult r = fs.read(RC, p.toString(), 0, 200);
            if (!r.isSuccess()) {
                System.out.println("       read 失败: " + r.error());
            }
            return r.isSuccess();
        } catch (Throwable t) {
            System.out.println("       read 异常: " + t);
            return false;
        }
    }

    private static String shorten(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 70 ? s.substring(0, 70) + "…" : s;
    }

    private static void expect(String name, boolean cond, String detail) {
        if (cond) {
            ok++;
            System.out.println("[ OK ] " + name);
        } else {
            bad++;
            System.out.println("[FAIL] " + name + "  <- " + detail);
        }
    }
}
