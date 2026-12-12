package com.notelab.service;

import com.notelab.dao.LlmUsageDao;
import com.notelab.infra.ModelGatewayClient.Usage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 记录 NoteLab 业务用量并实施站内日额度。 */
public final class LlmUsageService {

    private static final Logger log = LoggerFactory.getLogger(LlmUsageService.class);

    /** ui_config 里的键名 */
    private static final String QUOTA_KEY = "llm_quota";

    /** 超限异常：消息会直接展示给用户，所以要写清楚「今天用了多少 / 上限多少」 */
    public static final class QuotaExceededException extends RuntimeException {
        public QuotaExceededException(String msg) {
            super(msg);
        }

        /**
         * 只留 message —— 各控制器拼错误文案都是 {@code "请求模型出错：" + e}，
         * 而默认 {@code toString()} 是「全限定类名: message」，会把
         * {@code com.notelab.service.LlmUsageService$QuotaExceededException} 一起甩给用户看。
         */
        @Override
        public String toString() {
            return getMessage() == null ? "" : getMessage();
        }
    }

    private LlmUsageService() {}

    // ==================================================================================
    // 记账
    // ==================================================================================

    /** 记一次调用（成功/失败都记）。异常一律吞掉：记账失败不该让业务调用失败。 */
    public static void record(String model, boolean ok, Integer httpCode, Usage usage, boolean stream) {
        try {
            LlmUsageDao.record(model, ok, httpCode, usage.prompt(), usage.completion(), usage.total(), stream);
        } catch (Exception e) {
            log.warn("大模型用量记账失败（不影响本次调用）：{}", e.toString());
        }
    }

    /** 取数字：DB 聚合结果（Long/BigDecimal）与 ui_config 里的 JSON 值（Integer/String）都会遇到 */
    private static long num(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return 0;
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /** ui_config 里的布尔值可能是 true / "true" / 1 / "1"（历史数据几种都出现过） */
    private static boolean truthy(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        if (o == null) return false;
        String s = String.valueOf(o).trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s);
    }

    // ==================================================================================
    // 限额
    // ==================================================================================

    /** 限额配置的当前值（缺省 = 不限制） */
    public static Map<String, Object> limits() {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean enabled = false;
        long dailyTokens = 0, dailyRequests = 0;
        try {
            Object raw = UiConfigService.getConfig().get(QUOTA_KEY);
            if (raw instanceof Map<?, ?> m) {
                enabled = truthy(m.get("enabled"));
                dailyTokens = num(m.get("dailyTokens"));
                dailyRequests = num(m.get("dailyRequests"));
            }
        } catch (Exception e) {
            log.warn("读 llm_quota 失败，按「不限制」处理：{}", e.toString());
        }
        out.put("enabled", enabled);
        out.put("dailyTokens", dailyTokens);
        out.put("dailyRequests", dailyRequests);
        return out;
    }

    /** 写限额（三个字段一起写，语义是"整份替换"） */
    public static Map<String, Object> saveLimits(Boolean enabled, Long dailyTokens, Long dailyRequests) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("enabled", enabled != null && enabled);
        v.put("dailyTokens", dailyTokens == null ? 0 : Math.max(0, dailyTokens));
        v.put("dailyRequests", dailyRequests == null ? 0 : Math.max(0, dailyRequests));
        UiConfigService.update(QUOTA_KEY, v);
        return limits();
    }

    /**
     * 调用前检查今日额度；超了抛 {@link QuotaExceededException}。
     *
     * <p>⚠️ 只在「启用 + 上限 &gt; 0」时生效：0 表示该维度不限制（避免"误设 0 = 全禁"这种惊吓）。
     */
    public static void assertWithinDaily() {
        Map<String, Object> lim = limits();
        if (!Boolean.TRUE.equals(lim.get("enabled"))) return;
        long maxTokens = num(lim.get("dailyTokens"));
        long maxRequests = num(lim.get("dailyRequests"));
        if (maxTokens <= 0 && maxRequests <= 0) return;

        Map<String, Object> t = LlmUsageDao.today();
        long tokens = num(t.get("tokens"));
        long requests = num(t.get("requests"));
        if (maxTokens > 0 && tokens >= maxTokens) {
            throw new QuotaExceededException(String.format(
                    "今日大模型额度已用完（tokens %d / 上限 %d），明天 0 点自动恢复；如需临时放开请到「系统管理 → 模型用量」调整。",
                    tokens, maxTokens));
        }
        if (maxRequests > 0 && requests >= maxRequests) {
            throw new QuotaExceededException(String.format(
                    "今日大模型请求次数已用完（%d / 上限 %d），明天 0 点自动恢复；如需临时放开请到「系统管理 → 模型用量」调整。",
                    requests, maxRequests));
        }
    }

    // ==================================================================================
    // 汇总（给后台页面）
    // ==================================================================================

    /** 页面要的一块数据：今天 + 限额 + 剩余 + 最近 N 天 + 按模型别名 */
    public static Map<String, Object> summary(int days) {
        int d = Math.max(1, Math.min(90, days));
        Map<String, Object> t = LlmUsageDao.today();
        long tokens = num(t.get("tokens"));
        long requests = num(t.get("requests"));
        Map<String, Object> lim = limits();
        long maxTokens = num(lim.get("dailyTokens"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("today", Map.of("tokens", tokens, "requests", requests));
        out.put("limits", lim);
        // 剩余只对 tokens 维度给（请求维度前端可自己算）；上限为 0 = 不限制 → 剩余为 null
        out.put("remainingTokens", maxTokens > 0 ? Math.max(0, maxTokens - tokens) : null);
        out.put("model", LlmGateway.DEFAULT_ALIAS);
        out.put("days", daily(d));
        out.put("byModel", LlmUsageDao.byModel(d));
        return out;
    }

    private static List<Map<String, Object>> daily(int days) {
        return LlmUsageDao.daily(days);
    }
}
