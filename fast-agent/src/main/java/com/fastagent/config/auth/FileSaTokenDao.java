package com.fastagent.config.auth;

import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.dao.auto.SaTokenDaoByStringFollowObject;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fastagent.util.AppLog;
import com.fastagent.util.AppPaths;
import com.fastagent.constant.AppConstants;
import com.fastagent.util.JsonFiles;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Sa-Token 的本地文件持久化 DAO。
 *
 * <p>默认的内存 DAO 会在进程重启后丢掉全部令牌；桌面应用每次启动都是新进程，
 * 「30天免登录」因此会形同虚设。这里把令牌/会话快照写到
 * {@code ~/.jagent/satoken-sessions.json}，启动再读回来。
 *
 * <p>活跃会话每次请求都会刷新 lastActive（auto-renew），走异步合并写，避免每次
 * 请求都落盘；登录、登出、改 TTL 这类低频操作立即落盘。
 */
@Component
public class FileSaTokenDao implements SaTokenDaoByStringFollowObject {

    /** 永不过期在快照里的表示 */
    private static final long NEVER_EXPIRE_AT = Long.MAX_VALUE;

    private final Path file = AppPaths.baseDir().resolve(AppConstants.SATOKEN_FILE);
    private final ObjectMapper mapper = JsonFiles.reader();
    private final ConcurrentHashMap<String, Entry> data = new ConcurrentHashMap<>();
    private final ScheduledExecutorService flusher;

    public FileSaTokenDao() {
        load();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "satoken-session-flusher");
            t.setDaemon(true);
            return t;
        };
        flusher = Executors.newSingleThreadScheduledExecutor(factory);
        flusher.scheduleWithFixedDelay(this::flushIfDirty, 3, 3, TimeUnit.SECONDS);
    }

    // ---------- SaTokenDao：对象访问 ----------

    @Override
    public Object getObject(String key) {
        Entry e = data.get(key);
        if (e == null) {
            return null;
        }
        if (expired(e)) {
            data.remove(key);
            return null;
        }
        return e.value;
    }

    @Override
    public <T> T getObject(String key, Class<T> clazz) {
        Object value = getObject(key);
        if (value == null) {
            return null;
        }
        if (clazz.isInstance(value)) {
            return clazz.cast(value);
        }
        // 重启后值来自 JSON，SaSession 等对象需要按目标类型还原
        try {
            return mapper.convertValue(value, clazz);
        } catch (Exception e) {
            AppLog.warn("Sa-Token 会话值转换失败: key=%s type=%s", key, clazz.getName());
            return null;
        }
    }

    @Override
    public void setObject(String key, Object value, long timeout) {
        data.put(key, new Entry(value, expireAt(timeout)));
        flushNow();
    }

    @Override
    public void updateObject(String key, Object value) {
        Entry e = data.get(key);
        if (e == null) {
            return; // Sa-Token 的 update 语义：key 不存在就什么都不做
        }
        data.put(key, new Entry(value, e.expireAt));
        dirty = true; // 自动续期每次请求都会调到这里，合并写
    }

    @Override
    public void deleteObject(String key) {
        if (data.remove(key) != null) {
            flushNow();
        }
    }

    @Override
    public long getObjectTimeout(String key) {
        Entry e = data.get(key);
        if (e == null) {
            return SaTokenDao.NOT_VALUE_EXPIRE;
        }
        if (e.expireAt == NEVER_EXPIRE_AT) {
            return SaTokenDao.NEVER_EXPIRE;
        }
        long left = (e.expireAt - System.currentTimeMillis()) / 1000;
        if (left <= 0) {
            data.remove(key);
            return SaTokenDao.NOT_VALUE_EXPIRE;
        }
        return left;
    }

    @Override
    public void updateObjectTimeout(String key, long timeout) {
        Entry e = data.get(key);
        if (e == null) {
            return;
        }
        data.put(key, new Entry(e.value, expireAt(timeout)));
        flushNow();
    }

    @Override
    public List<String> searchData(String keyPrefix, String keyword, int start, int count, boolean sortType) {
        String kw = keyword == null ? "" : keyword.replace("*", "");
        List<String> keys = new ArrayList<>();
        for (String key : data.keySet()) {
            if (!key.startsWith(keyPrefix)) {
                continue;
            }
            if (!kw.isEmpty() && !key.contains(kw)) {
                continue;
            }
            if (!expired(data.get(key))) {
                keys.add(key);
            }
        }
        keys.sort(sortType ? Comparator.naturalOrder() : Comparator.reverseOrder());
        if (start >= keys.size()) {
            return List.of();
        }
        return new ArrayList<>(keys.subList(start, Math.min(keys.size(), start + count)));
    }

    // ---------- 快照读写 ----------

    private volatile boolean dirty;

    private void flushIfDirty() {
        if (dirty) {
            flushNow();
        }
    }

    private synchronized void flushNow() {
        try {
            pruneExpired();
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            mapper.writer().writeValue(tmp.toFile(), data);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFail) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } catch (IOException e) {
            AppLog.warn("Sa-Token 会话快照写入失败: %s (%s)", file, e.getMessage());
        }
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Map<String, Entry> saved = mapper.readValue(file.toFile(), new TypeReference<>() {
            });
            saved.forEach((key, value) -> {
                if (value != null && value.value != null && !expired(value)) {
                    data.put(key, value);
                }
            });
            AppLog.info("已恢复 Sa-Token 会话快照: %d 条", data.size());
        } catch (Exception e) {
            AppLog.warn("Sa-Token 会话快照读取失败，按空会话启动: %s", file);
        }
    }

    private void pruneExpired() {
        data.keySet().removeIf(key -> expired(data.get(key)));
    }

    private static boolean expired(Entry e) {
        return e != null && e.expireAt != NEVER_EXPIRE_AT && e.expireAt <= System.currentTimeMillis();
    }

    private static long expireAt(long timeout) {
        if (timeout == SaTokenDao.NEVER_EXPIRE) {
            return NEVER_EXPIRE_AT;
        }
        if (timeout == SaTokenDao.NOT_VALUE_EXPIRE) {
            return 0;
        }
        return System.currentTimeMillis() + timeout * 1000;
    }

    @PreDestroy
    @Override
    public void destroy() {
        flushNow();
        flusher.shutdownNow();
    }

    /** 快照中的一条：值与到期时间（epoch ms） */
    public static final class Entry {
        public Object value;
        public long expireAt;

        public Entry() {
        }

        Entry(Object value, long expireAt) {
            this.value = value;
            this.expireAt = expireAt;
        }
    }
}
