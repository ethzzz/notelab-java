package com.notelab.infra;

import com.notelab.common.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 模型注册表：**别名 → (平台, 厂商模型名)**，以及每个平台允许的模型清单（allowlist）。
 *
 * <p>数据来源：{@code ui_config.llm_models}（由上层注入 {@code configSupplier} 读取，保持 infra 零 service 依赖）；
 * 未配置时用环境变量引导（单平台 + {@code LLM_MODEL}），缓存 60 秒。
 */
public final class ModelRegistry {

    private static final Logger log = LoggerFactory.getLogger(ModelRegistry.class);
    private static final String CFG_KEY = "llm_models";
    private static final long TTL_MS = 60_000L;

    /** 解析结果：用哪个平台、哪个厂商模型 */
    public record Target(String provider, String modelId) {}

    private record Snapshot(Map<String, Target> aliases, String defaultAlias,
                            Map<String, List<String>> catalog, long at) {}

    private static volatile Snapshot cache;
    private static volatile Supplier<Map<String, Object>> configSupplier = Map::of;

    private ModelRegistry() {}

    public static void setConfigSupplier(Supplier<Map<String, Object>> supplier) {
        configSupplier = supplier == null ? Map::of : supplier;
        cache = null;
    }

    /** 别名 → 目标；未知别名回退默认别名 */
    public static Target resolveAlias(String alias) {
        Snapshot s = snapshot();
        Target t = s.aliases().get(alias);
        if (t == null) t = s.aliases().get(s.defaultAlias());
        return t;
    }

    /** 厂商模型名 → 目标（allowlist 校验点） */
    public static Target resolveModelId(String modelId) {
        if (modelId == null || modelId.isBlank()) return null;
        String id = modelId.trim();
        Snapshot s = snapshot();
        for (Map.Entry<String, List<String>> e : s.catalog().entrySet()) {
            if (e.getValue().contains(id)) return new Target(e.getKey(), id);
        }
        return null;
    }

    /** 该模型名是否在 allowlist 里 */
    public static boolean allows(String modelId) {
        return resolveModelId(modelId) != null;
    }

    /** 用户可选清单（厂商模型名，按平台分组后扁平化，去重保序） */
    public static List<String> catalogIds() {
        return new ArrayList<>(catalogOrdered().keySet());
    }

    /** 给 /api/models 的 details：[{id, provider, label}] */
    public static List<Map<String, Object>> catalogDetails() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, String> e : catalogOrdered().entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.getKey());
            m.put("provider", e.getValue());
            m.put("label", e.getKey());
            out.add(m);
        }
        return out;
    }

    /** 每个平台的可选模型清单（后台展示/编辑用；返回副本，调用方改不到缓存） */
    public static Map<String, List<String>> catalog() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        snapshot().catalog().forEach((k, v) -> out.put(k, new ArrayList<>(v)));
        return out;
    }

    /** 全部别名（后台展示用） */
    public static Map<String, Target> aliases() {
        return snapshot().aliases();
    }

    public static String defaultAlias() {
        return snapshot().defaultAlias();
    }

    /** 清缓存（后台保存配置后调用，让改动立刻生效） */
    public static void invalidate() {
        cache = null;
    }

    private static Map<String, String> catalogOrdered() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : snapshot().catalog().entrySet()) {
            for (String id : e.getValue()) out.putIfAbsent(id, e.getKey());
        }
        return out;
    }

    private static Snapshot snapshot() {
        Snapshot s = cache;
        if (s != null && System.currentTimeMillis() - s.at() < TTL_MS) return s;
        synchronized (ModelRegistry.class) {
            if (cache == null || System.currentTimeMillis() - cache.at() >= TTL_MS) cache = load();
            return cache;
        }
    }

    @SuppressWarnings("unchecked")
    private static Snapshot load() {
        long now = System.currentTimeMillis();
        try {
            Object raw = configSupplier.get().get(CFG_KEY);
            if (raw instanceof Map<?, ?> m) {
                Map<String, Target> aliases = new LinkedHashMap<>();
                Object a = m.get("aliases");
                if (a instanceof Map<?, ?> am) {
                    for (Map.Entry<?, ?> e : am.entrySet()) {
                        if (e.getValue() instanceof Map<?, ?> t) {
                            String p = String.valueOf(t.get("provider") == null ? "" : t.get("provider")).trim();
                            String id = String.valueOf(t.get("id") == null ? "" : t.get("id")).trim();
                            if (!p.isEmpty() && !id.isEmpty()) aliases.put(String.valueOf(e.getKey()), new Target(p, id));
                        }
                    }
                }
                Map<String, List<String>> catalog = new LinkedHashMap<>();
                Object c = m.get("catalog");
                if (c instanceof Map<?, ?> cm) {
                    for (Map.Entry<?, ?> e : cm.entrySet()) {
                        List<String> ids = new ArrayList<>();
                        if (e.getValue() instanceof List<?> list) {
                            for (Object o : list) {
                                String id = String.valueOf(o).trim();
                                if (!id.isEmpty()) ids.add(id);
                            }
                        }
                        if (!ids.isEmpty()) catalog.put(String.valueOf(e.getKey()), ids);
                    }
                }
                String def = m.get("defaultAlias") == null ? "" : String.valueOf(m.get("defaultAlias")).trim();
                if (!aliases.isEmpty()) {
                    if (def.isEmpty() || !aliases.containsKey(def)) def = aliases.keySet().iterator().next();
                    if (catalog.isEmpty()) catalog = catalogFromAliases(aliases);
                    return new Snapshot(aliases, def, catalog, now);
                }
            }
        } catch (Exception e) {
            log.warn("读 ui_config.{} 失败，改用环境变量引导：{}", CFG_KEY, e.toString());
        }
        return bootstrap(now);
    }

    private static Snapshot bootstrap(long now) {
        String provider = LlmProviders.defaultProviderName();
        String model = AppConfig.get("LLM_MODEL", "deepseek-flash").trim();
        if (provider == null) provider = "default";
        Map<String, Target> aliases = new LinkedHashMap<>();
        aliases.put("chat", new Target(provider, model));
        Map<String, List<String>> catalog = new LinkedHashMap<>();
        catalog.put(provider, List.of(model));
        log.info("模型注册表（引导模式）：默认别名 chat → {}:{}", provider, model);
        return new Snapshot(aliases, "chat", catalog, now);
    }

    private static Map<String, List<String>> catalogFromAliases(Map<String, Target> aliases) {
        Map<String, LinkedHashSet<String>> tmp = new LinkedHashMap<>();
        for (Target t : aliases.values()) {
            tmp.computeIfAbsent(t.provider(), k -> new LinkedHashSet<>()).add(t.modelId());
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, LinkedHashSet<String>> e : tmp.entrySet()) {
            out.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        return out;
    }
}
