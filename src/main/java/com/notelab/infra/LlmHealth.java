package com.notelab.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/** 缓存按模型别名发起的真实模型探测，供英语练习降级和健康接口使用（不同路由别名独立隔离）。 */
public final class LlmHealth {

    private static final Logger log = LoggerFactory.getLogger(LlmHealth.class);

    private static final long TTL_MS = 5 * 60 * 1000L;
    private static final int PROBE_TIMEOUT_SEC = 20;

    private static final ConcurrentHashMap<String, ProbeState> STATES = new ConcurrentHashMap<>();

    private static final class ProbeState {
        volatile Boolean available = null;
        volatile long checkedAt = 0L;
        volatile String reason = "";
    }

    /** 实际探活回调（由应用门面注入） */
    @FunctionalInterface
    public interface ProbeRunner {
        String ping(String modelId, int timeoutSec) throws Exception;
    }

    private static volatile ProbeSettings settings = new ProbeSettings(() -> false, "", null);

    private record ProbeSettings(BooleanSupplier configured, String alias, ProbeRunner runner) {}

    private LlmHealth() {}

    public static void configure(BooleanSupplier configured, String alias, ProbeRunner runner) {
        settings = new ProbeSettings(configured, alias == null ? "" : alias.trim(), runner);
        STATES.clear();
    }

    public static boolean configured() {
        return settings.configured().getAsBoolean();
    }

    private static String normalizeAlias(String alias) {
        String a = alias == null ? "" : alias.trim();
        return a.isEmpty() ? settings.alias() : a;
    }

    private static ProbeState stateOf(String alias) {
        return STATES.computeIfAbsent(alias, k -> new ProbeState());
    }

    /** 缓存优先的可用性判定（默认别名）；缓存过期才真探测一次 */
    public static boolean available() {
        return available(settings.alias());
    }

    /** 缓存优先的可用性判定（指定路由别名）；不同别名独立缓存、互不污染 */
    public static boolean available(String alias) {
        String key = normalizeAlias(alias);
        ProbeState st = stateOf(key);
        Boolean v = st.available;
        if (v != null && System.currentTimeMillis() - st.checkedAt < TTL_MS) return v;
        return probe(key).available;
    }

    /** 强制探测默认别名并刷新缓存 */
    public static Result probe() {
        return probe(settings.alias());
    }

    /** 强制探测指定路由别名并刷新缓存（按别名加锁：避免同别名并发重复打上游，不同别名互不阻塞） */
    public static Result probe(String alias) {
        String key = normalizeAlias(alias);
        ProbeState st = stateOf(key);
        synchronized (st) {
            Result r = configured() ? doProbe(key) : new Result(false, "未配置 model-gateway 项目连接");
            apply(key, st, r.available, r.reason);
            return r;
        }
    }

    /**
     * 只读熔断状态：仅当缓存期内明确失败（{@code available == false}）时返回 true；
     * 未探测过或缓存已过期时返回 false，允许业务直接发真实请求（避免前置 ping 探活误杀慢模型或阻断网关 Fallback）。
     */
    public static boolean isCircuitOpen(String alias) {
        String key = normalizeAlias(alias);
        ProbeState st = STATES.get(key);
        if (st == null) return false;
        Boolean v = st.available;
        return Boolean.FALSE.equals(v) && System.currentTimeMillis() - st.checkedAt < TTL_MS;
    }

    /** 外部（真实业务调用成功）显式刷新该别名为可用，避免后续状态查询重复发 ping。 */
    public static void markUp(String alias) {
        String key = normalizeAlias(alias);
        ProbeState st = stateOf(key);
        synchronized (st) {
            apply(key, st, true, "");
        }
    }

    /**
     * 外部（判分/生成失败）显式标记默认别名不可用 —— 缓存期内继续走本地实现，不再打上游。
     */
    public static void markDown(String why) {
        markDown(settings.alias(), why);
    }

    /**
     * 外部显式标记指定路由别名不可用 —— 只影响该别名，不污染其他路由的健康状态。
     */
    public static void markDown(String alias, String why) {
        String key = normalizeAlias(alias);
        ProbeState st = stateOf(key);
        synchronized (st) {
            apply(key, st, false, why == null ? "" : why);
        }
    }

    private static void apply(String model, ProbeState st, boolean ok, String why) {
        boolean changed = (st.available == null) || (st.available.booleanValue() != ok);
        st.available = ok;
        st.checkedAt = System.currentTimeMillis();
        st.reason = why == null ? "" : why;
        if (!changed) return;
        if (ok) {
            log.info("大模型可用性：已恢复可用（model={}）", model);
        } else {
            log.warn("大模型可用性：不可用（model={}，{}）—— 依赖大模型的判分/生成将降级为本地实现，{} 分钟内不再探测",
                    model, st.reason, TTL_MS / 60000);
        }
    }

    private static Result doProbe(String model) {
        try {
            ProbeRunner runner = settings.runner();
            if (runner == null) throw new IllegalStateException("模型探测器未初始化");
            runner.ping(model, PROBE_TIMEOUT_SEC);
            log.info("LlmHealth 探测：model={} 可用=true", model);
            return new Result(true, "");
        } catch (LlmException e) {
            String why = e.messageFull();
            log.info("LlmHealth 探测：model={} 可用=false 原因={}（HTTP {}）", model, why, e.status);
            return new Result(false, why, e.status);
        } catch (Exception e) {
            String why = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : "：" + e.getMessage());
            log.info("LlmHealth 探测：model={} 可用=false 原因={}", model, why);
            return new Result(false, why, 0);
        }
    }

    /** 供接口/前端展示的快照（默认别名）：一定会触发一次缓存判定 */
    public static Map<String, Object> snapshot() {
        return snapshot(settings.alias());
    }

    /** 供接口/前端展示的快照（指定路由别名）：一定会触发一次缓存判定 */
    public static Map<String, Object> snapshot(String alias) {
        String key = normalizeAlias(alias);
        boolean ok = available(key);
        ProbeState st = stateOf(key);
        long checked = st.checkedAt;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", ok);
        m.put("mode", ok ? "llm" : "local");
        m.put("reason", st.reason);
        m.put("model", key);
        m.put("checked_at", checked == 0 ? null
                : LocalDateTime.ofInstant(Instant.ofEpochMilli(checked), ZoneId.systemDefault()).toString());
        return m;
    }

    public static final class Result {
        public final boolean available;
        public final String reason;
        /** 上游 HTTP 状态码（0 表示没走到 HTTP，如超时/未配置） */
        public final int status;

        Result(boolean available, String reason) {
            this(available, reason, 0);
        }

        Result(boolean available, String reason, int status) {
            this.available = available;
            this.reason = reason == null ? "" : reason;
            this.status = status;
        }
    }
}
