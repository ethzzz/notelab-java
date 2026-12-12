package com.notelab.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.notelab.common.JsonUtil;
import com.notelab.infra.LlmException;
import com.notelab.infra.LlmTransport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 尖塔工坊「数值设计 + 自动仿真对局」Multi-Agent 编排器。
 *
 * <p>三角色协作闭环：
 * <ol>
 *   <li><b>Designer Agent</b>：根据玩家主题需求生成符合跨端契约的新角色 + 特色卡组 JSON；</li>
 *   <li><b>Simulator Tool</b>（确定性 Java 战斗引擎 {@link SpireCombatSimulator}）：跑多幕基准对局，
 *       产出各幕胜率、残血率、峰值爆发、单卡使用率与冷板凳卡告警；</li>
 *   <li><b>Critic Agent</b>：读取仿真报告，达标则签发 {@code approve_design} 收敛，失衡则给出诊断并通过
 *       {@code revise_design} 调整费用/数值，自动进入下一轮仿真验证。</li>
 * </ol>
 */
public final class SpireDesignAgentService {

    public static final int DEFAULT_MAX_ROUNDS = 2;
    public static final int MAX_ALLOWED_ROUNDS = 3;
    public static final int MAX_THEME_CHARS = 1000;

    @FunctionalInterface
    public interface ModelCaller {
        LlmTransport.ToolTurn call(List<Map<String, Object>> messages, List<Map<String, Object>> tools, Object toolChoice);
    }

    public record DesignPackage(
            SpireCombatSimulator.CharacterDef character,
            List<SpireCombatSimulator.CardDef> cards,
            String rationale
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("character", character.toMap());
            m.put("cards", cards.stream().map(SpireCombatSimulator.CardDef::toMap).toList());
            m.put("rationale", rationale == null ? "" : rationale);
            return m;
        }
    }

    public record MultiAgentResult(
            int roundsUsed,
            boolean converged,
            DesignPackage finalDesign,
            Map<String, Object> finalSimulation,
            String finalVerdict,
            long durationMs
    ) {}

    private SpireDesignAgentService() {}

    /** 生产入口：使用 LlmGateway 默认路由驱动 Designer 与 Critic */
    public static MultiAgentResult runMultiAgent(
            String theme,
            int cardCount,
            int maxRounds,
            int runsPerTier,
            int targetMinPct,
            int targetMaxPct,
            Consumer<Map<String, Object>> emit
    ) {
        ModelCaller liveCaller = (msgs, tools, choice) ->
                LlmGateway.chatWithTools(LlmGateway.DEFAULT_ALIAS, msgs, tools, choice, 120, true);
        return runMultiAgentWithCaller(theme, cardCount, maxRounds, runsPerTier, targetMinPct, targetMaxPct, liveCaller, emit);
    }

    /** 可测试主循环 */
    public static MultiAgentResult runMultiAgentWithCaller(
            String rawTheme,
            int requestedCardCount,
            int requestedRounds,
            int runsPerTier,
            int targetMinPct,
            int targetMaxPct,
            ModelCaller caller,
            Consumer<Map<String, Object>> emit
    ) {
        long t0 = System.nanoTime();
        String theme = rawTheme == null ? "" : rawTheme.trim();
        int cardCount = Math.max(3, Math.min(8, requestedCardCount <= 0 ? 5 : requestedCardCount));
        int maxRounds = Math.max(1, Math.min(MAX_ALLOWED_ROUNDS, requestedRounds <= 0 ? DEFAULT_MAX_ROUNDS : requestedRounds));
        int runs = Math.max(15, Math.min(120, runsPerTier <= 0 ? SpireCombatSimulator.DEFAULT_RUNS_PER_TIER : runsPerTier));
        int minPct = Math.max(20, Math.min(85, targetMinPct <= 0 ? 55 : targetMinPct));
        int maxPct = Math.max(minPct + 10, Math.min(95, targetMaxPct <= 0 ? 80 : targetMaxPct));

        emitSafe(emit, Map.of(
                "type", "start",
                "theme", theme,
                "card_count", cardCount,
                "max_rounds", maxRounds,
                "runs_per_tier", runs,
                "target_band", List.of(minPct, maxPct)
        ));

        // ================= 第 1 步：Designer Agent 生成初版方案 =================
        emitSafe(emit, Map.of("type", "phase", "round", 1, "agent", "designer", "message", "Designer Agent 正在构思角色定位、初始卡组与特色机制…"));
        DesignPackage current = invokeDesigner(theme, cardCount, minPct, maxPct, caller);
        emitSafe(emit, Map.of(
                "type", "designer_done",
                "round", 1,
                "design", current.toMap()
        ));

        Map<String, Object> lastSim = null;
        boolean converged = false;
        String finalVerdict = "";
        int roundsUsed = 0;

        for (int round = 1; round <= maxRounds; round++) {
            roundsUsed = round;

            // ================= 第 2 步：Simulator Tool 确定性跑局 =================
            emitSafe(emit, Map.of(
                    "type", "phase",
                    "round", round,
                    "agent", "simulator",
                    "message", "Simulator Tool 正在以确定性引擎跑 " + (runs * 5) + " 局全幕基准对局…"
            ));
            lastSim = SpireCombatSimulator.simulate(current.character(), current.cards(), runs, minPct, maxPct);
            emitSafe(emit, Map.of(
                    "type", "simulation_done",
                    "round", round,
                    "simulation", lastSim
            ));

            // ================= 第 3 步：Critic Agent 数值评审与调参 =================
            boolean isLastRound = (round == maxRounds);
            emitSafe(emit, Map.of(
                    "type", "phase",
                    "round", round,
                    "agent", "critic",
                    "message", isLastRound
                            ? "Critic Agent 正在做终轮评审并输出数值总结…"
                            : "Critic Agent 正在分析各幕胜率与单卡使用率，决定签发或回调数值…"
            ));

            CriticDecision decision = invokeCritic(theme, current, lastSim, round, maxRounds, minPct, maxPct, caller);
            Map<String, Object> criticEv = new LinkedHashMap<>();
            criticEv.put("type", "critic_done");
            criticEv.put("round", round);
            criticEv.put("approved", decision.approved);
            criticEv.put("diagnosis", decision.diagnosis);
            criticEv.put("adjustments", decision.adjustments);
            if (decision.revisedDesign != null) {
                criticEv.put("revised_design", decision.revisedDesign.toMap());
            }
            emitSafe(emit, criticEv);

            finalVerdict = decision.diagnosis;
            if (decision.approved) {
                converged = true;
                break;
            }

            if (decision.revisedDesign != null) {
                current = decision.revisedDesign;
                // 若最后一轮刚给出修订，顺手再跑一次确定性仿真把修订后的最终胜率反馈出来
                if (isLastRound) {
                    lastSim = SpireCombatSimulator.simulate(current.character(), current.cards(), runs, minPct, maxPct);
                    emitSafe(emit, Map.of(
                            "type", "simulation_done",
                            "round", round + 1,
                            "simulation", lastSim
                    ));
                    converged = "balanced".equals(lastSim.get("verdict"));
                }
            } else {
                break;
            }
        }

        long elapsedMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        Map<String, Object> doneEv = new LinkedHashMap<>();
        doneEv.put("type", "done");
        doneEv.put("rounds", roundsUsed);
        doneEv.put("converged", converged);
        doneEv.put("verdict", finalVerdict);
        doneEv.put("final_design", current.toMap());
        doneEv.put("final_simulation", lastSim);
        doneEv.put("duration_ms", elapsedMs);
        emitSafe(emit, doneEv);

        return new MultiAgentResult(roundsUsed, converged, current, lastSim, finalVerdict, elapsedMs);
    }

    private record CriticDecision(boolean approved, String diagnosis, List<String> adjustments, DesignPackage revisedDesign) {}

    private static DesignPackage invokeDesigner(
            String theme, int cardCount, int minPct, int maxPct, ModelCaller caller
    ) {
        List<Map<String, Object>> tools = List.of(buildSubmitDesignTool());
        String sys = """
                你是 NoteLab 爬塔游戏的【Designer Agent（数值与机制设计师）】。
                请严格通过调用 `submit_spire_design` 工具提交 1 个新角色 + 指定数量的特色自定义卡牌，绝不要只输出纯文本。

                【严格字段契约】
                1. 卡牌 effect.type 仅允许：
                   damage / block / draw / energy / heal / self-damage / apply-vuln / apply-weak / gain-str / gain-temp-str / copy-to-discard
                2. 卡牌 category 仅允许：attack / defense / buff / special；rarity 为 0(普通)/1(稀有)/2(史诗)；cost 为 0~3。
                3. 角色 passive.kind 仅允许：atk-bonus / block-on-turn-start / energy-on-play-count / start-hand-7 / echo-on-play。
                4. 角色 skill.kind 仅允许：generate-card / gain-block / draw-cards / echo-copy（cooldown 2~5）。
                5. 角色 startDeck 长度 8~12 张，可混用内置基础卡（strike / defend / bash）与你新设计的卡牌 id，确保至少包含 2~3 张你新设计的特色卡，方便开局体现流派！
                6. 卡牌 id 与角色 id 必须使用纯英文短标识（如 blood_pact、crimson_knight），避免与内置卡 id 冲突。
                7. 平衡目标：第 1 幕 BOSS（史莱姆之王，130 HP）胜率落在 %d%%~%d%% 之间，既有流派爽感又不过度超模。
                """.formatted(minPct, maxPct);

        List<Map<String, Object>> msgs = new ArrayList<>();
        msgs.add(Map.of("role", "system", "content", sys));
        msgs.add(Map.of("role", "user", "content",
                "请围绕以下主题设计 1 个新角色 + " + cardCount + " 张特色卡牌：\n" + theme));

        LlmTransport.ToolTurn turn;
        try {
            turn = caller.call(msgs, tools, Map.of("type", "function", "function", Map.of("name", "submit_spire_design")));
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Designer Agent 调用失败：" + e.getMessage(), e);
        }

        DesignPackage pkg = extractDesignFromTurn(turn);
        if (pkg == null) {
            throw new IllegalStateException("Designer Agent 未返回合法的卡牌与角色方案，请调整主题描述后重试");
        }
        return pkg;
    }

    private static CriticDecision invokeCritic(
            String theme,
            DesignPackage current,
            Map<String, Object> simReport,
            int round,
            int maxRounds,
            int minPct,
            int maxPct,
            ModelCaller caller
    ) {
        List<Map<String, Object>> tools = List.of(buildApproveTool(), buildReviseTool());
        String sys = """
                你是 NoteLab 爬塔游戏的【Critic Agent（数值平衡评审官）】。
                你会看到当前角色/卡组方案以及确定性战斗仿真器的真实统计数据（各幕胜率、残血率、单回合峰值爆发、单卡使用频次）。
                请务必调用以下两个工具之一：
                - 如果第 1 幕 BOSS 胜率落在 %d%%~%d%%、普通怪胜率 >= 85%%、终幕直面胜率 <= 75%% 且没有明显冷板凳卡 → 调用 `approve_design` 签发通过；
                - 否则（偏强、偏弱、爆发过高或存在冷板凳卡）→ 调用 `revise_design`，明确指出数值失衡根因并给出**完整修订后的 character 与 cards JSON**（必须保留角色/卡牌核心流派风格，不要把特色改没，重点调整费用、伤害/格挡数值、被动/技能强度或初始卡组配比）。
                """.formatted(minPct, maxPct);

        String userMsg = "【原始主题】" + theme
                + "\n【当前轮次】第 " + round + " / " + maxRounds + " 轮"
                + "\n【当前方案 JSON】\n" + JsonUtil.write(current.toMap())
                + "\n【确定性仿真报告】\n" + JsonUtil.write(simReport);

        List<Map<String, Object>> msgs = List.of(
                Map.of("role", "system", "content", sys),
                Map.of("role", "user", "content", userMsg)
        );

        LlmTransport.ToolTurn turn;
        try {
            turn = caller.call(msgs, tools, "auto");
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Critic Agent 调用失败：" + e.getMessage(), e);
        }

        if (turn.hasToolCalls()) {
            for (LlmTransport.ToolCall tc : turn.toolCalls()) {
                Map<String, Object> args = parseJsonMap(tc.arguments());
                if (args == null) continue;
                if ("approve_design".equals(tc.name())) {
                    String summary = str(args.get("verdict_summary")).trim();
                    List<String> highlights = toStringList(args.get("highlights"));
                    return new CriticDecision(true,
                            summary.isEmpty() ? "数值已收敛，各幕胜率与单卡使用率健康，准予导入工坊草稿。" : summary,
                            highlights,
                            null);
                }
                if ("revise_design".equals(tc.name())) {
                    String diagnosis = str(args.get("diagnosis")).trim();
                    List<String> adjustments = toStringList(args.get("adjustments"));
                    DesignPackage revised = parseDesignArgs(args, diagnosis);
                    if (revised != null) {
                        return new CriticDecision(false,
                                diagnosis.isEmpty() ? "检测到数值偏差，已完成一轮回调。" : diagnosis,
                                adjustments,
                                revised);
                    }
                }
            }
        }

        // 兜底：若模型仅输出了纯文本点评
        String fallback = turn.content() == null || turn.content().isBlank()
                ? "评审完成（仿真判定：" + simReport.get("verdict") + "）。"
                : turn.content().trim();
        return new CriticDecision("balanced".equals(simReport.get("verdict")), fallback, List.of(), null);
    }

    private static DesignPackage extractDesignFromTurn(LlmTransport.ToolTurn turn) {
        if (turn == null || !turn.hasToolCalls()) return null;
        for (LlmTransport.ToolCall tc : turn.toolCalls()) {
            Map<String, Object> args = parseJsonMap(tc.arguments());
            if (args == null) continue;
            DesignPackage pkg = parseDesignArgs(args, str(args.get("design_rationale")));
            if (pkg != null) return pkg;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static DesignPackage parseDesignArgs(Map<String, Object> args, String rationale) {
        List<SpireCombatSimulator.CardDef> cards = new ArrayList<>();
        Object rawCards = args.get("cards");
        if (rawCards instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> cm) {
                    SpireCombatSimulator.CardDef c = SpireCombatSimulator.sanitizeCard((Map<String, Object>) cm);
                    if (c != null) cards.add(c);
                }
            }
        }
        if (cards.isEmpty()) return null;
        Object rawChar = args.get("character");
        if (!(rawChar instanceof Map<?, ?> chm)) return null;
        SpireCombatSimulator.CharacterDef ch = SpireCombatSimulator.sanitizeCharacter((Map<String, Object>) chm, cards);
        if (ch == null) return null;
        return new DesignPackage(ch, List.copyOf(cards), rationale == null ? "" : rationale.trim());
    }

    private static Map<String, Object> cardSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "id", Map.of("type", "string"),
                        "name", Map.of("type", "string"),
                        "icon", Map.of("type", "string"),
                        "cost", Map.of("type", "integer"),
                        "category", Map.of("type", "string", "enum", List.of("attack", "defense", "buff", "special")),
                        "rarity", Map.of("type", "integer", "enum", List.of(0, 1, 2)),
                        "effects", Map.of(
                                "type", "array",
                                "items", Map.of(
                                        "type", "object",
                                        "properties", Map.of(
                                                "type", Map.of("type", "string"),
                                                "amount", Map.of("type", "integer"),
                                                "hits", Map.of("type", "integer")
                                        ),
                                        "required", List.of("type", "amount")
                                )
                        )
                ),
                "required", List.of("id", "name", "cost", "category", "rarity", "effects")
        );
    }

    private static Map<String, Object> characterSchema() {
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "id", Map.of("type", "string"),
                        "name", Map.of("type", "string"),
                        "icon", Map.of("type", "string"),
                        "desc", Map.of("type", "string"),
                        "maxHp", Map.of("type", "integer"),
                        "startDeck", Map.of("type", "array", "items", Map.of("type", "string")),
                        "passives", Map.of(
                                "type", "array",
                                "items", Map.of(
                                        "type", "object",
                                        "properties", Map.of(
                                                "kind", Map.of("type", "string"),
                                                "name", Map.of("type", "string"),
                                                "icon", Map.of("type", "string"),
                                                "desc", Map.of("type", "string"),
                                                "value", Map.of("type", "integer")
                                        ),
                                        "required", List.of("kind", "name", "value")
                                )
                        ),
                        "skill", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "kind", Map.of("type", "string"),
                                        "name", Map.of("type", "string"),
                                        "icon", Map.of("type", "string"),
                                        "desc", Map.of("type", "string"),
                                        "cooldown", Map.of("type", "integer"),
                                        "value", Map.of("type", "integer"),
                                        "cardId", Map.of("type", "string")
                                ),
                                "required", List.of("kind", "name", "cooldown", "value")
                        )
                ),
                "required", List.of("id", "name", "maxHp", "startDeck", "passives", "skill")
        );
    }

    private static Map<String, Object> buildSubmitDesignTool() {
        return LlmGateway.functionTool(
                "submit_spire_design",
                "提交完整的新角色与特色卡牌 JSON 方案进入仿真器测算。",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "design_rationale", Map.of("type", "string", "description", "流派构思与核心联动说明"),
                                "character", characterSchema(),
                                "cards", Map.of("type", "array", "items", cardSchema())
                        ),
                        "required", List.of("design_rationale", "character", "cards")
                )
        );
    }

    private static Map<String, Object> buildApproveTool() {
        return LlmGateway.functionTool(
                "approve_design",
                "确认当前方案数值已收敛平衡，签发通过并结束调优循环。",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "verdict_summary", Map.of("type", "string", "description", "平衡评审结论"),
                                "highlights", Map.of("type", "array", "items", Map.of("type", "string"), "description", "亮点总结")
                        ),
                        "required", List.of("verdict_summary")
                )
        );
    }

    private static Map<String, Object> buildReviseTool() {
        return LlmGateway.functionTool(
                "revise_design",
                "发现数值失衡或冷板凳卡时调用，输出诊断并提交修订后的完整 character 与 cards JSON。",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "diagnosis", Map.of("type", "string", "description", "失衡根因诊断"),
                                "adjustments", Map.of("type", "array", "items", Map.of("type", "string"), "description", "逐条列出本次调参改动"),
                                "character", characterSchema(),
                                "cards", Map.of("type", "array", "items", cardSchema())
                        ),
                        "required", List.of("diagnosis", "adjustments", "character", "cards")
                )
        );
    }

    private static Map<String, Object> parseJsonMap(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return JsonUtil.MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> toStringList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            String s = str(o).trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static void emitSafe(Consumer<Map<String, Object>> emit, Map<String, Object> ev) {
        if (emit != null) emit.accept(ev);
    }
}
