package com.notelab.service;

import com.notelab.common.JsonUtil;
import com.notelab.infra.LlmTransport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SpireDesignAgentServiceTest {

    @Test
    void simulatorDetectsOverpoweredAndUnderpoweredDecks() {
        SpireCombatSimulator.CardDef opCard = new SpireCombatSimulator.CardDef(
                "nuke", "毁灭斩", "💥", 0, "attack", 2,
                List.of(new SpireCombatSimulator.CardEffect("damage", 45, 2)), false
        );
        SpireCombatSimulator.CharacterDef opChar = new SpireCombatSimulator.CharacterDef(
                "god", "测试超模", "⚡", "desc", 100,
                List.of("nuke", "nuke", "nuke", "nuke", "nuke", "defend", "defend", "defend"),
                List.of(new SpireCombatSimulator.PassiveDef("atk-bonus", "神力", "🔥", "", 10)),
                new SpireCombatSimulator.SkillDef("draw-cards", "过牌", "🌟", "", 1, 3, null)
        );
        Map<String, Object> opReport = SpireCombatSimulator.simulate(opChar, List.of(opCard), 20, 55, 80);
        assertEquals("overpowered", opReport.get("verdict"));
        assertTrue(((Number) opReport.get("act1_boss_win_rate")).doubleValue() >= 90.0);
        assertTrue(((Number) opReport.get("max_turn_burst")).intValue() > 80);

        SpireCombatSimulator.CardDef weakCard = new SpireCombatSimulator.CardDef(
                "poke", "轻戳", "🪶", 2, "attack", 0,
                List.of(new SpireCombatSimulator.CardEffect("damage", 2, 1)), false
        );
        SpireCombatSimulator.CharacterDef weakChar = new SpireCombatSimulator.CharacterDef(
                "weakling", "测试弱鸡", "🐣", "desc", 35,
                List.of("poke", "poke", "poke", "poke", "poke", "poke"),
                List.of(),
                new SpireCombatSimulator.SkillDef("gain-block", "微盾", "🛡️", "", 5, 2, null)
        );
        Map<String, Object> weakReport = SpireCombatSimulator.simulate(weakChar, List.of(weakCard), 20, 55, 80);
        assertEquals("underpowered", weakReport.get("verdict"));
        assertTrue(((Number) weakReport.get("act1_boss_win_rate")).doubleValue() < 20.0);
    }

    @Test
    void sanitizeFiltersInvalidEffectsAndUnknownDeckIds() {
        var card = SpireCombatSimulator.sanitizeCard(Map.of(
                "id", "blood slash!",
                "name", "血刃",
                "cost", 1,
                "category", "attack",
                "rarity", 1,
                "effects", List.of(
                        Map.of("type", "nonexistent", "amount", 99),
                        Map.of("type", "damage", "amount", 10, "hits", 2)
                )
        ));
        assertNotNull(card);
        assertEquals("bloodslash", card.id());
        assertEquals(1, card.effects().size());
        assertEquals(2, card.effects().get(0).hits());

        var ch = SpireCombatSimulator.sanitizeCharacter(Map.of(
                "id", "berserker",
                "name", "狂战",
                "maxHp", 85,
                "startDeck", List.of("strike", "strike", "defend", "defend", "bloodslash", "ghost_card"),
                "passives", List.of(Map.of("kind", "atk-bonus", "name", "狂怒", "value", 2)),
                "skill", Map.of("kind", "gain-block", "name", "铁壁", "cooldown", 3, "value", 10)
        ), List.of(card));
        assertNotNull(ch);
        assertEquals(5, ch.startDeck().size());
        assertFalse(ch.startDeck().contains("ghost_card"));
    }

    @Test
    void multiAgentLoopRevisesOverpoweredDesignAndConverges() {
        Map<String, Object> round1Design = Map.of(
                "design_rationale", "高爆发狂战初稿",
                "character", Map.of(
                        "id", "crimson", "name", "绯红狂战", "icon", "🩸", "desc", "自伤换爆发",
                        "maxHp", 95,
                        "startDeck", List.of("crimson_slash", "crimson_slash", "crimson_slash", "strike", "strike", "defend", "defend", "defend"),
                        "passives", List.of(Map.of("kind", "atk-bonus", "name", "血怒", "icon", "🔥", "desc", "", "value", 6)),
                        "skill", Map.of("kind", "draw-cards", "name", "嗜血过牌", "icon", "⚡", "desc", "", "cooldown", 2, "value", 3)
                ),
                "cards", List.of(
                        Map.of("id", "crimson_slash", "name", "绯红斩", "icon", "🗡️", "cost", 0, "category", "attack", "rarity", 1,
                                "effects", List.of(Map.of("type", "damage", "amount", 28, "hits", 2))),
                        Map.of("id", "crimson_guard", "name", "血盾", "icon", "🛡️", "cost", 1, "category", "defense", "rarity", 0,
                                "effects", List.of(Map.of("type", "block", "amount", 12)))
                )
        );

        Map<String, Object> round2Revision = Map.of(
                "diagnosis", "绯红斩 0 费双段 28 伤过于超模，回调为 1 费 9 伤并降低被动攻击加成。",
                "adjustments", List.of("绯红斩 0费28x2 → 1费9x1", "血怒被动 +6 → +1"),
                "character", Map.of(
                        "id", "crimson", "name", "绯红狂战", "icon", "🩸", "desc", "自伤换爆发",
                        "maxHp", 80,
                        "startDeck", List.of("crimson_slash", "crimson_slash", "crimson_guard", "strike", "strike", "strike", "defend", "defend", "defend"),
                        "passives", List.of(Map.of("kind", "atk-bonus", "name", "血怒", "icon", "🔥", "desc", "", "value", 1)),
                        "skill", Map.of("kind", "draw-cards", "name", "嗜血过牌", "icon", "⚡", "desc", "", "cooldown", 3, "value", 2)
                ),
                "cards", List.of(
                        Map.of("id", "crimson_slash", "name", "绯红斩", "icon", "🗡️", "cost", 1, "category", "attack", "rarity", 1,
                                "effects", List.of(Map.of("type", "damage", "amount", 9, "hits", 1))),
                        Map.of("id", "crimson_guard", "name", "血盾", "icon", "🛡️", "cost", 1, "category", "defense", "rarity", 0,
                                "effects", List.of(Map.of("type", "block", "amount", 7)))
                )
        );

        AtomicInteger callSeq = new AtomicInteger(0);
        SpireDesignAgentService.ModelCaller mockCaller = (msgs, tools, choice) -> {
            int n = callSeq.incrementAndGet();
            if (n == 1) {
                return new LlmTransport.ToolTurn("", List.of(
                        new LlmTransport.ToolCall("d1", "submit_spire_design", JsonUtil.write(round1Design))
                ), "tool_calls");
            }
            if (n == 2) {
                return new LlmTransport.ToolTurn("", List.of(
                        new LlmTransport.ToolCall("c1", "revise_design", JsonUtil.write(round2Revision))
                ), "tool_calls");
            }
            return new LlmTransport.ToolTurn("", List.of(
                    new LlmTransport.ToolCall("c2", "approve_design", JsonUtil.write(Map.of(
                            "verdict_summary", "二轮回调后数值回归合理区间，准予入库。",
                            "highlights", List.of("爆发受控", "卡组节奏顺畅")
                    )))
            ), "tool_calls");
        };

        List<Map<String, Object>> events = new ArrayList<>();
        var result = SpireDesignAgentService.runMultiAgentWithCaller(
                "设计一个自伤狂战流派", 4, 2, 20, 55, 80, mockCaller, events::add
        );

        assertEquals(2, result.roundsUsed());
        assertTrue(result.converged());
        assertEquals(1, result.finalDesign().cards().get(0).cost());
        assertTrue(events.stream().anyMatch(e -> "designer_done".equals(e.get("type"))));
        assertEquals(2, events.stream().filter(e -> "simulation_done".equals(e.get("type"))).count());
        assertEquals(2, events.stream().filter(e -> "critic_done".equals(e.get("type"))).count());
        assertTrue(events.stream().anyMatch(e -> "done".equals(e.get("type"))));
    }
}
