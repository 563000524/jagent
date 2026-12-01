package com.fastagent.service.biz.skill;

import com.fastagent.util.AppLog;
import com.fastagent.util.UserPaths;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Skill 管理：列出 / 开关 / 查看详情。
 *
 * <p>覆盖两处（harness 自动加载的）：
 * <ul>
 *   <li>全局 {@code ~/.jagent/.agentscope/skills/}</li>
 *   <li>用户级 {@code ~/.jagent/.agentscope/<userId>/skills/}</li>
 * </ul>
 *
 * <p><b>禁用 = 移到 {@code skills/.archive/}</b>，与 AgentScope 的 SkillCurator 归档同机制：
 * 目录移出 skills 根即不再被 agent 发现，恢复时移回。不删内容，用户修改不丢。
 * 兼容老版 {@code <name>.disabled} 目录（按禁用态展示）。
 */
@Service
public class SkillService {

    private static final String ARCHIVE_DIR = ".archive";
    private static final String DISABLED_SUFFIX = ".disabled"; // 兼容老版
    private static final String DRAFTS_DIR = "_drafts"; // agent 起草的草稿，不算正式 skill

    public record SkillView(String id, String name, String description, boolean enabled,
                            String source, String path, String documentation,
                            List<String> resources) {
    }

    /** 列出所有 skill（含 .archive 里已禁用的） */
    public List<SkillView> list(String userId) {
        List<SkillView> out = new ArrayList<>();
        for (Map.Entry<String, Path> root : roots(userId).entrySet()) {
            Path dir = root.getValue();
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> stream = Files.list(dir)) {
                for (Path p : stream.sorted(Comparator.comparing(Path::getFileName)).toList()) {
                    String name = p.getFileName().toString();
                    if (!Files.isDirectory(p)) continue;
                    if (name.equals(ARCHIVE_DIR) || name.equals(DRAFTS_DIR) || name.startsWith(".")) continue;
                    out.add(toView(p, !name.endsWith(DISABLED_SUFFIX), root.getKey()));
                }
            } catch (IOException e) {
                AppLog.warn("扫描 skill 目录失败: %s", e.getMessage());
            }
            // 归档目录里的也算 skill（禁用态），与 AgentScope curator 一致
            Path archive = dir.resolve(ARCHIVE_DIR);
            if (Files.isDirectory(archive)) {
                try (Stream<Path> stream = Files.list(archive)) {
                    for (Path p : stream.sorted(Comparator.comparing(Path::getFileName)).toList()) {
                        if (Files.isDirectory(p)) {
                            out.add(toView(p, false, root.getKey()));
                        }
                    }
                } catch (IOException e) {
                    AppLog.warn("扫描归档 skill 失败: %s", e.getMessage());
                }
            }
        }
        return out;
    }

    private SkillView toView(Path p, boolean enabled, String source) {
        String dirName = p.getFileName().toString();
        String id = enabled ? dirName : (dirName.endsWith(DISABLED_SUFFIX)
                ? dirName.substring(0, dirName.length() - DISABLED_SUFFIX.length())
                : dirName);
        Path skillMd = p.resolve("SKILL.md");
        String doc = read(skillMd);
        Map<String, String> fm = frontmatter(doc);
        List<String> resources = new ArrayList<>();
        try (Stream<Path> files = Files.walk(p, 2)) {
            files.filter(Files::isRegularFile)
                    .filter(f -> !f.getFileName().toString().equals("SKILL.md"))
                    .forEach(f -> resources.add(p.relativize(f).toString().replace('\\', '/')));
        } catch (IOException ignore) {
        }
        return new SkillView(id, fm.getOrDefault("name", id), fm.getOrDefault("description", ""),
                enabled, source, p.toString(), stripFrontmatter(doc), resources);
    }

    /**
     * 开关：禁用把目录移到 {@code skills/.archive/}，启用移回。
     * 兼容老版 {@code <name>.disabled}：启用时也能从那里恢复。
     */
    public void toggle(String userId, String id, boolean enable) {
        for (Map.Entry<String, Path> root : roots(userId).entrySet()) {
            Path dir = root.getValue();
            if (!Files.isDirectory(dir)) continue;
            Path active = dir.resolve(id);
            Path archived = dir.resolve(ARCHIVE_DIR).resolve(id);
            Path legacyDisabled = dir.resolve(id + DISABLED_SUFFIX);
            try {
                if (enable) {
                    Path src = Files.isDirectory(archived) ? archived
                            : (Files.isDirectory(legacyDisabled) ? legacyDisabled : null);
                    if (src != null) {
                        Files.createDirectories(active.getParent());
                        Files.move(src, active, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        AppLog.info("已启用 skill: %s", id);
                        return;
                    }
                } else {
                    if (Files.isDirectory(active)) {
                        Files.createDirectories(archived.getParent());
                        Files.move(active, archived, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        AppLog.info("已禁用 skill（归档）: %s", id);
                        return;
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("切换 skill 状态失败: " + e.getMessage(), e);
            }
        }
        throw new IllegalArgumentException("找不到 skill: " + id);
    }

    private Map<String, Path> roots(String userId) {
        Map<String, Path> map = new LinkedHashMap<>();
        map.put("全局", UserPaths.workspaceRoot().resolve("skills"));
        map.put("用户", UserPaths.of(userId).workspaceDir().resolve("skills"));
        return map;
    }

    private static String read(Path p) {
        if (!Files.isRegularFile(p)) return "";
        try {
            return Files.readString(p, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    /** 解析 YAML frontmatter 里的 name / description（简单键值，不引 YAML 依赖） */
    private static Map<String, String> frontmatter(String doc) {
        Map<String, String> fm = new LinkedHashMap<>();
        if (!doc.startsWith("---")) return fm;
        int end = doc.indexOf("\n---", 3);
        if (end < 0) return fm;
        String block = doc.substring(3, end);
        String key = null;
        StringBuilder val = new StringBuilder();
        for (String line : block.split("\n")) {
            if (line.matches("^[a-zA-Z_][\\w_]*\\s*:.*")) {
                if (key != null) fm.put(key, val.toString().trim());
                int i = line.indexOf(':');
                key = line.substring(0, i).trim();
                val = new StringBuilder(line.substring(i + 1));
            } else if (key != null && line.startsWith(" ")) {
                val.append(' ').append(line.trim());
            }
        }
        if (key != null) fm.put(key, val.toString().trim());
        return fm;
    }

    private static String stripFrontmatter(String doc) {
        if (!doc.startsWith("---")) return doc;
        int end = doc.indexOf("\n---", 3);
        return end < 0 ? doc : doc.substring(end + 4).trim();
    }
}
