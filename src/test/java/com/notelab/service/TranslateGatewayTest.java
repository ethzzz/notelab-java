package com.notelab.service;

import com.notelab.infra.LlmException;
import com.notelab.infra.LlmHealth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TranslateGatewayTest {

    @AfterEach
    void resetHealthHooks() {
        LlmGateway.wireInfraHooks();
        LlmGateway.clearModelsCache();
    }

    @Test
    void modelsCacheServesWithinTtlAndSupportsForceRefresh() {
        LlmGateway.clearModelsCache();
        AtomicInteger calls = new AtomicInteger();
        long[] clock = {1_000L};

        var first = LlmGateway.loadModels(false, () -> {
            int n = calls.incrementAndGet();
            return n == 1 ? java.util.List.of("notelab-chat") : java.util.List.of("notelab-chat", "notelab-translate");
        }, () -> clock[0]);
        assertEquals(java.util.List.of("notelab-chat"), first);
        assertEquals(1, calls.get());

        // TTL 内命中缓存，不重复打网关
        clock[0] += 30_000L;
        var cached = LlmGateway.loadModels(false, () -> {
            calls.incrementAndGet();
            return java.util.List.of("unexpected");
        }, () -> clock[0]);
        assertEquals(java.util.List.of("notelab-chat"), cached);
        assertEquals(1, calls.get());

        // forceRefresh 强制绕过缓存并刷新
        var refreshed = LlmGateway.loadModels(true, () -> {
            calls.incrementAndGet();
            return java.util.List.of("notelab-chat", "notelab-translate");
        }, () -> clock[0]);
        assertEquals(java.util.List.of("notelab-chat", "notelab-translate"), refreshed);
        assertEquals(2, calls.get());

        // TTL 过期后自动重新拉取
        clock[0] += LlmGateway.MODELS_CACHE_TTL_MS + 1;
        var expired = LlmGateway.loadModels(false, () -> {
            calls.incrementAndGet();
            return java.util.List.of("notelab-chat", "notelab-translate", "free-extra");
        }, () -> clock[0]);
        assertEquals(3, expired.size());
        assertEquals(3, calls.get());
    }

    @Test
    void translateAliasUsesDedicatedDefaultAndSupportsEnvOverride() {
        assertEquals("notelab-translate", LlmGateway.DEFAULT_TRANSLATE_ALIAS);
        assertNotEquals(LlmGateway.DEFAULT_ALIAS, LlmGateway.DEFAULT_TRANSLATE_ALIAS);

        assertEquals("notelab-translate", LlmGateway.resolveTranslateAlias(null));
        assertEquals("notelab-translate", LlmGateway.resolveTranslateAlias(""));
        assertEquals("notelab-translate", LlmGateway.resolveTranslateAlias("   "));
        assertEquals("free-translate", LlmGateway.resolveTranslateAlias("  free-translate  "));
    }

    @Test
    void llmHealthIsolatesDefaultAndTranslateAliases() {
        AtomicInteger chatProbes = new AtomicInteger();
        AtomicInteger translateProbes = new AtomicInteger();

        LlmHealth.configure(() -> true, LlmGateway.DEFAULT_ALIAS, (alias, timeoutSec) -> {
            if (LlmGateway.DEFAULT_ALIAS.equals(alias)) {
                chatProbes.incrementAndGet();
                return "pong";
            }
            if ("notelab-translate".equals(alias)) {
                translateProbes.incrementAndGet();
                throw new LlmException(403, "route not allowed");
            }
            throw new IllegalArgumentException("unexpected alias: " + alias);
        });

        assertTrue(LlmHealth.available());
        assertFalse(LlmHealth.available("notelab-translate"));
        // 再次查询命中各自缓存，不重复探测
        assertTrue(LlmHealth.available());
        assertFalse(LlmHealth.available("notelab-translate"));
        assertEquals(1, chatProbes.get());
        assertEquals(1, translateProbes.get());

        Map<String, Object> chatSnap = LlmHealth.snapshot();
        Map<String, Object> trSnap = LlmHealth.snapshot("notelab-translate");
        assertEquals(true, chatSnap.get("available"));
        assertEquals(LlmGateway.DEFAULT_ALIAS, chatSnap.get("model"));
        assertEquals(false, trSnap.get("available"));
        assertEquals("local", trSnap.get("mode"));
        assertEquals("notelab-translate", trSnap.get("model"));

        // 标记默认路由不可用，不影响独立可用的翻译路由
        LlmHealth.configure(() -> true, LlmGateway.DEFAULT_ALIAS, (alias, timeoutSec) -> "pong");
        assertTrue(LlmHealth.available());
        assertTrue(LlmHealth.available("notelab-translate"));

        LlmHealth.markDown(LlmGateway.DEFAULT_ALIAS, "主力路由维护中");
        assertFalse(LlmHealth.available());
        assertTrue(LlmHealth.available("notelab-translate"));

        // 反之，标记翻译路由不可用，不影响默认路由
        LlmHealth.probe(LlmGateway.DEFAULT_ALIAS);
        assertTrue(LlmHealth.available());
        LlmHealth.markDown("notelab-translate", "免费模型限流");
        assertFalse(LlmHealth.available("notelab-translate"));
        assertTrue(LlmHealth.available());
    }

    @Test
    void gradeEngineUsesCircuitBreakerWithoutPreProbeAndIsolatesDefaultRoute() {
        String translateAlias = LlmGateway.translateAlias();
        AtomicInteger probeCalls = new AtomicInteger();
        LlmHealth.configure(() -> true, LlmGateway.DEFAULT_ALIAS, (alias, timeoutSec) -> {
            probeCalls.incrementAndGet();
            return "pong";
        });

        assertTrue(LlmHealth.available());
        assertEquals(1, probeCalls.get());
        // 未熔断时直接发起真实批改（无需前置 ping 探活）；测试环境未配置客户端时降级本地并熔断该路由
        assertFalse(LlmHealth.isCircuitOpen(translateAlias));

        GradeEngine.Grade local = GradeEngine.grade(
                "今天天气很好。",
                "The weather is nice today.",
                "The weather is very nice today."
        );
        assertEquals("local", local.mode);
        assertEquals("local-diff", local.model);
        assertNotNull(local.score);
        // 没有触发额外的同步 ping 探活，且翻译路由已进入熔断、不污染全站默认路由
        assertEquals(1, probeCalls.get());
        assertTrue(LlmHealth.isCircuitOpen(translateAlias));
        assertTrue(LlmHealth.available());
        assertFalse(LlmHealth.available(translateAlias));

        // 真实调用成功回填 markUp 后立刻解除熔断
        LlmHealth.markUp(translateAlias);
        assertFalse(LlmHealth.isCircuitOpen(translateAlias));
        assertTrue(LlmHealth.available(translateAlias));

        LlmHealth.markDown(translateAlias, "模拟熔断");
        GradeEngine.Grade manual = GradeEngine.grade("今天天气很好。", "The weather is nice today.", "");
        assertEquals("manual", manual.mode);
        assertEquals("manual", manual.model);
        assertNull(manual.score);
    }
}
