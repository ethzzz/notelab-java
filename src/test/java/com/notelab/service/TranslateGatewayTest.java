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
    void gradeEngineFallsBackLocallyWhenTranslateRouteUnavailableWithoutAffectingDefaultRoute() {
        String translateAlias = LlmGateway.translateAlias();
        LlmHealth.configure(() -> true, LlmGateway.DEFAULT_ALIAS, (alias, timeoutSec) -> {
            if (translateAlias.equals(alias)) {
                throw new LlmException(404, "route not found");
            }
            return "pong";
        });

        assertTrue(LlmHealth.available());

        GradeEngine.Grade local = GradeEngine.grade(
                "今天天气很好。",
                "The weather is nice today.",
                "The weather is very nice today."
        );
        assertEquals("local", local.mode);
        assertEquals("local-diff", local.model);
        assertNotNull(local.score);
        // 翻译路由降级不污染全站默认路由可用性
        assertTrue(LlmHealth.available());
        assertFalse(LlmHealth.available(translateAlias));

        GradeEngine.Grade manual = GradeEngine.grade("今天天气很好。", "The weather is nice today.", "");
        assertEquals("manual", manual.mode);
        assertEquals("manual", manual.model);
        assertNull(manual.score);
    }
}
