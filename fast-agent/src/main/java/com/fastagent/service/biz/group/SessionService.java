package com.fastagent.service.biz.group;

import com.fastagent.constant.AppConstants;
import com.fastagent.entity.group.SessionInfo;

import com.fastagent.util.AppLog;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * 会话索引管理（分组级）。
 *
 * <p>只维护「某个分组下有哪些会话、标题、最后活跃时间」，
 * 对话正文由 AgentScope 按 {@code (userId, sessionId)} 自己存取。
 * 这样会话列表 UI 不必去解析 agent 的内部状态格式。
 *
 * <p>索引文件落在分组数据目录里（{@code ~/.jagent/<userId>/group/<groupId>/sessions.json}）。
 * 由于分组归属要先查<b>按用户存</b>的登记表，本类每个方法都要带 userId。
 */
@Service
public class SessionService {

    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    @Autowired
    private GroupService groups;


    /** 分组的会话索引：{@code ~/.jagent/<userId>/group/<groupId>/sessions.json} */
    public Path indexFile(String userId, String groupId) {
        return groups.groupDir(userId, groupId).resolve(AppConstants.SESSIONS_FILE);
    }

    /** 会话列表，按最后活跃时间倒序 */
    public List<SessionInfo> list(String userId, String groupId) {
        List<SessionInfo> out = load(userId, groupId);
        out.sort(Comparator.comparing(SessionInfo::getUpdatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    public SessionInfo create(String userId, String groupId) {
        SessionInfo s = new SessionInfo(newSessionId(), userId, "新会话");
        List<SessionInfo> all = load(userId, groupId);
        all.add(s);
        save(userId, groupId, all);
        groups.touch(userId, groupId);
        return s;
    }

    /**
     * 确保会话存在；不存在则新建并按首条消息生成标题。
     *
     * @return 实际使用的会话
     */
    public SessionInfo ensure(String userId, String groupId, String sessionId, String firstText) {
        List<SessionInfo> all = load(userId, groupId);
        SessionInfo found = null;
        for (SessionInfo s : all) {
            if (s.getSessionId().equals(sessionId)) {
                found = s;
                break;
            }
        }
        if (found == null) {
            found = new SessionInfo(
                    (sessionId == null || sessionId.isBlank()) ? newSessionId() : sessionId,
                    userId,
                    titleOf(firstText));
            all.add(found);
        } else if (isDefaultTitle(found.getTitle()) && firstText != null && !firstText.isBlank()) {
            found.setTitle(titleOf(firstText));
        }
        found.setUpdatedAt(OffsetDateTime.now());
        save(userId, groupId, all);
        groups.touch(userId, groupId);
        return found;
    }

    /**
     * 记录该会话使用的模型，下次进入该会话时恢复。
     *
     * @param modelId 传空表示清除记录、回到该用户的默认模型
     * @return 更新后的会话；会话不存在时返回 {@code null}
     */
    public SessionInfo setModel(String userId, String groupId, String sessionId, String modelId) {
        List<SessionInfo> all = load(userId, groupId);
        SessionInfo found = null;
        for (SessionInfo s : all) {
            if (s.getSessionId().equals(sessionId)) {
                found = s;
                break;
            }
        }
        if (found == null) {
            return null;
        }
        found.setModelId(modelId == null || modelId.isBlank() ? null : modelId.trim());
        save(userId, groupId, all);
        AppLog.info("会话模型已记录: workspace=%s session=%s model=%s",
                groupId, sessionId, found.getModelId());
        return found;
    }

    public void delete(String userId, String groupId, String sessionId) {        List<SessionInfo> all = load(userId, groupId);
        all.removeIf(s -> s.getSessionId().equals(sessionId));
        save(userId, groupId, all);
        AppLog.info("删除会话索引: workspace=%s session=%s", groupId, sessionId);
    }

    public SessionInfo require(String userId, String groupId, String sessionId) {
        return load(userId, groupId).stream()
                .filter(s -> s.getSessionId().equals(sessionId))
                .findFirst()
                .orElse(null);
    }

    // ---------- 内部 ----------

    private List<SessionInfo> load(String userId, String groupId) {
        Path f = indexFile(userId, groupId);
        if (!Files.isRegularFile(f)) {
            return new ArrayList<>();
        }
        try {
            SessionInfo[] arr = JSON.readValue(f.toFile(), SessionInfo[].class);
            List<SessionInfo> out = new ArrayList<>();
            for (SessionInfo s : arr) {
                if (s != null && s.getSessionId() != null) {
                    out.add(s);
                }
            }
            return out;
        } catch (IOException e) {
            AppLog.error(e, "会话索引解析失败（按空处理）: %s", f);
            return new ArrayList<>();
        }
    }

    private void save(String userId, String groupId, List<SessionInfo> all) {
        Path f = indexFile(userId, groupId);
        try {
            Files.createDirectories(f.getParent());
            JSON.writerWithDefaultPrettyPrinter().writeValue(f.toFile(), all);
        } catch (IOException e) {
            AppLog.error(e, "会话索引落盘失败: %s", f);
        }
    }

    private static String newSessionId() {
        return "s" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static boolean isDefaultTitle(String t) {
        return t == null || t.isBlank() || "新会话".equals(t);
    }

    /** 用首条消息生成标题，压平换行并截断 */
    private static String titleOf(String text) {
        if (text == null || text.isBlank()) {
            return "新会话";
        }
        String flat = text.trim().replaceAll("\\s+", " ");
        int[] cp = flat.codePoints().toArray();
        if (cp.length <= 20) {
            return flat;
        }
        return new String(cp, 0, 20) + "…";
    }
}
