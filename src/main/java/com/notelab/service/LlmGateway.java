package com.notelab.service;

import com.notelab.common.AppConfig;
import com.notelab.infra.LlmHealth;
import com.notelab.infra.LlmTransport;
import com.notelab.infra.ModelGatewayClient;
import com.notelab.infra.ModelGatewayClient.Completion;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** NoteLab 的模型入口，统一执行业务额度检查，再按模型别名调用网关。 */
public final class LlmGateway {
    public static final String DEFAULT_ALIAS = "notelab-chat";
    /** 每日英语翻译练习（判分 + 批量生成）专用路由别名，可在网关独立绑定免费模型。 */
    public static final String DEFAULT_TRANSLATE_ALIAS = "notelab-translate";
    static final long MODELS_CACHE_TTL_MS = 60_000L;
    private static final ModelGatewayClient CLIENT = new ModelGatewayClient(
            AppConfig.modelGatewayBaseUrl(), AppConfig.modelGatewayProjectKey(), LlmUsageService::record);
    private static final Object MODELS_LOCK = new Object();
    private static volatile CachedModels cachedModels;

    private record CachedModels(List<String> models, long fetchedAt) {}

    private LlmGateway() {}

    public static void wireInfraHooks() {
        LlmHealth.configure(CLIENT::configured, DEFAULT_ALIAS, LlmGateway::ping);
    }

    /** 轻量探活调用：限制 max_tokens=1 降低免费/思考模型的探测耗时与 token 消耗。 */
    public static String ping(String alias, int timeoutSec) {
        LlmUsageService.assertWithinDaily();
        return CLIENT.complete(alias, List.of(Map.of("role", "user", "content", "ping")),
                new Completion(null, null, timeoutSec, false, 1)).content();
    }

    public static String chat(String alias, List<Map<String, String>> messages, int timeoutSec) {
        LlmUsageService.assertWithinDaily();
        return CLIENT.complete(alias, messages, new Completion(null, null, timeoutSec, false)).content();
    }

    public static String chatModel(String modelId, List<Map<String, String>> messages, int timeoutSec) {
        return chat(modelId, messages, timeoutSec);
    }

    public static LlmTransport.ToolTurn chatWithTools(String alias, List<Map<String, Object>> messages,
                                                       List<Map<String, Object>> tools, Object toolChoice,
                                                       int timeoutSec, boolean disableThinking) {
        LlmUsageService.assertWithinDaily();
        return CLIENT.complete(alias, messages, new Completion(tools, toolChoice, timeoutSec, disableThinking));
    }

    public static String stream(String alias, List<Map<String, String>> messages, int timeoutSec,
                                LlmTransport.Handler handler) {
        return stream(alias, messages, timeoutSec, false, handler);
    }

    public static String stream(String alias, List<Map<String, String>> messages, int timeoutSec,
                                boolean disableThinking, LlmTransport.Handler handler) {
        LlmUsageService.assertWithinDaily();
        return CLIENT.stream(alias, messages, timeoutSec, disableThinking, handler);
    }

    public static String streamConversation(String storedModel, List<Map<String, String>> messages,
                                             int timeoutSec, LlmTransport.Handler handler) {
        String alias = storedModel;
        // 旧会话保存的是供应商模型 ID。已授权的同名别名继续使用，其余回落到项目默认路由。
        if (alias == null || alias.isBlank() || (!DEFAULT_ALIAS.equals(alias) && !models().contains(alias))) {
            alias = DEFAULT_ALIAS;
        }
        return stream(alias, messages, timeoutSec, false, handler);
    }

    /** 获取当前项目已授权的模型别名列表（60 秒内存缓存，避免每次对话与请求重复往返网关）。 */
    public static List<String> models() {
        return models(false);
    }

    /** 绕过本地缓存立即从网关拉取最新授权模型列表，并刷新缓存（供管理端手动刷新使用）。 */
    public static List<String> refreshModels() {
        return models(true);
    }

    public static List<String> models(boolean forceRefresh) {
        if (!available()) return List.of();
        return loadModels(forceRefresh, CLIENT::models, System::currentTimeMillis);
    }

    static List<String> loadModels(boolean forceRefresh, Supplier<List<String>> fetcher, LongSupplier clock) {
        long now = clock.getAsLong();
        CachedModels snap = cachedModels;
        if (!forceRefresh && snap != null && now - snap.fetchedAt() < MODELS_CACHE_TTL_MS) {
            return snap.models();
        }
        synchronized (MODELS_LOCK) {
            now = clock.getAsLong();
            snap = cachedModels;
            if (!forceRefresh && snap != null && now - snap.fetchedAt() < MODELS_CACHE_TTL_MS) {
                return snap.models();
            }
            List<String> fresh = List.copyOf(fetcher.get());
            cachedModels = new CachedModels(fresh, now);
            return fresh;
        }
    }

    static void clearModelsCache() {
        cachedModels = null;
    }

    public static String defaultModelId() {
        return DEFAULT_ALIAS;
    }

    /**
     * 每日英语翻译练习使用的网关路由别名：
     * 优先读取环境变量 {@code MODEL_GATEWAY_TRANSLATE_ALIAS}，未配置时固定走 {@link #DEFAULT_TRANSLATE_ALIAS}
     * （不回落到 {@link #DEFAULT_ALIAS}，避免误消耗主力/付费模型路由）。
     */
    public static String translateAlias() {
        return resolveTranslateAlias(AppConfig.modelGatewayTranslateAlias());
    }

    static String resolveTranslateAlias(String configured) {
        if (configured == null) return DEFAULT_TRANSLATE_ALIAS;
        String trimmed = configured.trim();
        return trimmed.isEmpty() ? DEFAULT_TRANSLATE_ALIAS : trimmed;
    }

    /** 部署配置是否齐备，由 LlmHealth 进行实际推理探测。 */
    public static boolean available() {
        return CLIENT.configured();
    }

    public static Map<String, Object> functionTool(String name, String description, Map<String, Object> parametersSchema) {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("description", description == null ? "" : description);
        fn.put("parameters", parametersSchema == null
                ? Map.of("type", "object", "properties", Map.of())
                : parametersSchema);
        return Map.of("type", "function", "function", fn);
    }

    public static Map<String, Object> toolResultMessage(String toolCallId, String content) {
        return Map.of("role", "tool",
                "tool_call_id", toolCallId == null ? "" : toolCallId,
                "content", content == null ? "" : content);
    }
}
