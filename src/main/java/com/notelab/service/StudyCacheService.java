package com.notelab.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.notelab.common.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 学习路线目录与 C 端用户进度的 Redis 缓存层（Cache-Aside + Fail-Open）。
 *
 * <p>Key 约定：
 * <ul>
 *   <li>{@code notelab:study:catalog} — 已启用学习模块与章节树 JSON（TTL 30m，B 端修改立即删除）；</li>
 *   <li>{@code notelab:study:progress:u:<uid>} — 单个 C 端用户的进度映射 JSON（TTL 2h，写 MySQL 后更新/删除）。</li>
 * </ul>
 *
 * <p>任何 Redis 网络/连接异常均降级回落 MySQL，绝不导致业务报错。
 */
@Service
public class StudyCacheService {

    private static final Logger log = LoggerFactory.getLogger(StudyCacheService.class);

    private static final String KEY_CATALOG = "notelab:study:catalog";
    private static final String KEY_ITEM_PREFIX = "notelab:study:item:";
    private static final String KEY_PROGRESS_PREFIX = "notelab:study:progress:u:";
    private static final String KEY_LANG_PROGRESS_PREFIX = "notelab:study:lang:u:";
    private static final Duration TTL_CATALOG = Duration.ofMinutes(30);
    private static final Duration TTL_PROGRESS = Duration.ofHours(2);

    private final StringRedisTemplate redis;

    public StudyCacheService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public List<Map<String, Object>> getCatalog() {
        try {
            String raw = redis.opsForValue().get(KEY_CATALOG);
            if (raw == null || raw.isEmpty()) return null;
            return JsonUtil.MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("study cache getCatalog fallback to mysql: {}", e.getMessage());
            return null;
        }
    }

    public void putCatalog(List<Map<String, Object>> modules) {
        try {
            String raw = JsonUtil.MAPPER.writeValueAsString(modules);
            redis.opsForValue().set(KEY_CATALOG, raw, TTL_CATALOG);
        } catch (Exception e) {
            log.warn("study cache putCatalog skipped: {}", e.getMessage());
        }
    }

    public void evictCatalog() {
        try {
            redis.delete(KEY_CATALOG);
        } catch (Exception e) {
            log.warn("study cache evictCatalog skipped: {}", e.getMessage());
        }
    }

    public Map<String, Object> getItemDetail(long itemId) {
        try {
            String raw = redis.opsForValue().get(KEY_ITEM_PREFIX + itemId);
            if (raw == null || raw.isEmpty()) return null;
            return JsonUtil.MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("study cache getItemDetail(id={}) fallback to mysql: {}", itemId, e.getMessage());
            return null;
        }
    }

    public void putItemDetail(long itemId, Map<String, Object> item) {
        try {
            String raw = JsonUtil.MAPPER.writeValueAsString(item);
            redis.opsForValue().set(KEY_ITEM_PREFIX + itemId, raw, TTL_CATALOG);
        } catch (Exception e) {
            log.warn("study cache putItemDetail(id={}) skipped: {}", itemId, e.getMessage());
        }
    }

    public void evictItemDetail(long itemId) {
        try {
            redis.delete(KEY_ITEM_PREFIX + itemId);
        } catch (Exception e) {
            log.warn("study cache evictItemDetail(id={}) skipped: {}", itemId, e.getMessage());
        }
    }

    public Map<String, Object> getUserProgress(long cUserId) {
        try {
            String raw = redis.opsForValue().get(KEY_PROGRESS_PREFIX + cUserId);
            if (raw == null || raw.isEmpty()) return null;
            return JsonUtil.MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("study cache getUserProgress(uid={}) fallback to mysql: {}", cUserId, e.getMessage());
            return null;
        }
    }

    public void putUserProgress(long cUserId, Map<String, Object> progressPayload) {
        try {
            String raw = JsonUtil.MAPPER.writeValueAsString(progressPayload);
            redis.opsForValue().set(KEY_PROGRESS_PREFIX + cUserId, raw, TTL_PROGRESS);
        } catch (Exception e) {
            log.warn("study cache putUserProgress(uid={}) skipped: {}", cUserId, e.getMessage());
        }
    }

    public void evictUserProgress(long cUserId) {
        try {
            redis.delete(KEY_PROGRESS_PREFIX + cUserId);
        } catch (Exception e) {
            log.warn("study cache evictUserProgress(uid={}) skipped: {}", cUserId, e.getMessage());
        }
    }

    public Map<String, Object> getLangProgress(long cUserId) {
        try {
            String raw = redis.opsForValue().get(KEY_LANG_PROGRESS_PREFIX + cUserId);
            if (raw == null || raw.isEmpty()) return null;
            return JsonUtil.MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("study cache getLangProgress(uid={}) fallback to mysql: {}", cUserId, e.getMessage());
            return null;
        }
    }

    public void putLangProgress(long cUserId, Map<String, Object> doc) {
        try {
            String raw = JsonUtil.MAPPER.writeValueAsString(doc);
            redis.opsForValue().set(KEY_LANG_PROGRESS_PREFIX + cUserId, raw, TTL_PROGRESS);
        } catch (Exception e) {
            log.warn("study cache putLangProgress(uid={}) skipped: {}", cUserId, e.getMessage());
        }
    }

    public void evictLangProgress(long cUserId) {
        try {
            redis.delete(KEY_LANG_PROGRESS_PREFIX + cUserId);
        } catch (Exception e) {
            log.warn("study cache evictLangProgress(uid={}) skipped: {}", cUserId, e.getMessage());
        }
    }

    public boolean ping() {
        try {
            if (redis.getConnectionFactory() == null) return false;
            try (var conn = redis.getConnectionFactory().getConnection()) {
                return "PONG".equalsIgnoreCase(conn.ping());
            }
        } catch (Exception e) {
            return false;
        }
    }
}
