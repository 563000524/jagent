package com.fastagent.entity.agent;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 文件工具的访问范围，落在 {@code tool/tools.json} 的 {@code fileAccess} 字段。
 *
 * <p>沙箱本身仍用 {@code LocalFsMode.ROOTED}（越界会报「not within an allowed root」），
 * 差别只在「放行哪些根」：
 *
 * <ul>
 *   <li>{@link #WORKSPACE}：只放行项目现场 + agent 数据目录（最严，旧行为）</li>
 *   <li>{@link #HOME}：再加用户主目录（桌面 / 文档 / 下载都在里面）</li>
 *   <li>{@link #MACHINE}：再加本机所有盘符（等价于关掉文件沙箱；<b>默认</b>）</li>
 * </ul>
 *
 * <p><b>为什么默认放到最大</b>：shell 默认就是开的（{@link ToolsFile#isShellEnabled()}），
 * 而 shell 命令是真实进程、本来就能越出沙箱 —— 再锁文件工具只是自缚手脚，
 * 只会让 agent 干不了活又说不清原因。要收紧就切到 {@link #WORKSPACE} / {@link #HOME}。
 */
public enum FileAccess {

    /** 只放行项目现场与 agent 数据目录 */
    WORKSPACE,

    /** 项目现场 + 用户主目录 */
    HOME,

    /** 项目现场 + 用户主目录 + 本机所有盘符 */
    MACHINE;

    /**
     * 除「项目现场 + agent 数据目录」外还要放行的根。
     *
     * <p>{@link #MACHINE} 用 {@link File#listRoots()} 枚举盘符（Windows 上是 {@code C:\}、
     * {@code D:\}，类 Unix 上是 {@code /}）—— 不直接换成 {@code LocalFsMode.UNRESTRICTED}，
     * 是因为后者会连 UNC / 网络路径也一并放行，且换了模式等于换掉整条路径解析分支，
     * 多一处不可控的差异。
     */
    public List<Path> extraRoots() {
        switch (this) {
            case HOME:
                return List.of(home());
            case MACHINE:
                List<Path> roots = new ArrayList<>();
                roots.add(home());
                File[] listed = File.listRoots();
                if (listed != null) {
                    for (File r : listed) {
                        roots.add(r.toPath());
                    }
                }
                return roots;
            default:
                return List.of();
        }
    }

    private static Path home() {
        String h = System.getProperty("user.home");
        return Paths.get(h == null || h.isBlank() ? "." : h);
    }

    /**
     * 容错解析：文件里写错、写空、大小写不一致都回落到默认值，不让整个 {@code tools.json} 解析失败
     * （解析失败会连着 {@code allow}/{@code deny}/{@code shellEnabled} 一起丢掉）。
     */
    @JsonCreator
    public static FileAccess from(String raw) {
        if (raw == null || raw.isBlank()) {
            return MACHINE;
        }
        try {
            return valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return MACHINE;
        }
    }
}
