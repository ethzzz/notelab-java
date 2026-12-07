package com.notelab.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 爬塔工坊确定性战斗仿真器（零大模型依赖，单次百局仿真耗时 < 20ms）。
 *
 * <p>严格对齐 C 端 {@code apps/play/lib/spire-engine.ts} 的核心规则：
 * <ul>
 *   <li>每回合 3 点能量、抽 5 张牌，回合开始格挡清零，回合结束临时力量清零、易伤/虚弱各 -1；</li>
 *   <li>伤害公式：{@code floor((base + str + tempStr + atkBonus) * (weak ? 0.75 : 1) * (vuln ? 1.5 : 1))} × hits；</li>
 *   <li>三幕缩放：{@code actScale(act) = 1 + (act - 1) * 0.3}，同时作用于敌方生命与攻击伤害；</li>
 *   <li>基准对手来自 C 端 {@code BASE_ENEMIES}（普通/精英/一幕 BOSS 史莱姆之王/二幕 BOSS 青玉魔像/终幕 BOSS 尖塔之主）。</li>
 * </ul>
 */
public final class SpireCombatSimulator {

    public static final int DEFAULT_RUNS_PER_TIER = 40;
    public static final int MAX_RUNS_PER_TIER = 200;
    public static final double DEFAULT_ACT_SCALE_STEP = 0.3;

    private static final Set<String> VALID_CATEGORIES = Set.of("attack", "defense", "buff", "special");
    private static final Set<String> VALID_EFFECTS = Set.of(
            "damage", "block", "draw", "energy", "heal", "self-damage",
            "apply-vuln", "apply-weak", "gain-str", "gain-temp-str", "copy-to-discard"
    );
    private static final Set<String> VALID_PASSIVES = Set.of(
            "atk-bonus", "block-on-turn-start", "energy-on-play-count", "start-hand-7", "echo-on-play"
    );
    private static final Set<String> VALID_SKILLS = Set.of(
            "generate-card", "gain-block", "draw-cards", "echo-copy"
    );

    public record CardEffect(String type, int amount, int hits) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", type);
            m.put("amount", amount);
            if ("damage".equals(type)) m.put("hits", Math.max(1, hits));
            m.put("target", isEnemyEffect(type) ? "enemy" : "self");
            m.put("scope", Map.of("kind", "single"));
            return m;
        }
    }

    public record CardDef(
            String id, String name, String icon, int cost, String category,
            int rarity, List<CardEffect> effects, boolean spawnOnly
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("icon", icon);
            m.put("cost", cost);
            m.put("category", category);
            m.put("rarity", rarity);
            m.put("effects", effects.stream().map(CardEffect::toMap).toList());
            if (spawnOnly) m.put("spawnOnly", true);
            return m;
        }
    }

    public record PassiveDef(String kind, String name, String icon, String desc, int value) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", kind);
            m.put("name", name);
            m.put("icon", icon);
            m.put("desc", desc);
            m.put("value", value);
            return m;
        }
    }

    public record SkillDef(String kind, String name, String icon, String desc, int cooldown, int value, String cardId) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", kind);
            m.put("name", name);
            m.put("icon", icon);
            m.put("desc", desc);
            m.put("cooldown", cooldown);
            m.put("value", value);
            if ("generate-card".equals(kind) && cardId != null && !cardId.isEmpty()) {
                m.put("cardId", cardId);
            }
            return m;
        }
    }

    public record CharacterDef(
            String id, String name, String icon, String desc, int maxHp,
            List<String> startDeck, List<PassiveDef> passives, SkillDef skill
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("icon", icon);
            m.put("desc", desc);
            m.put("maxHp", maxHp);
            m.put("startDeck", startDeck);
            m.put("passives", passives.stream().map(PassiveDef::toMap).toList());
            m.put("skill", skill.toMap());
            return m;
        }
    }

    private record EnemyMove(String name, String kind, int amt, int hits, String debuffKind) {}
    private record EnemyDef(String id, String name, int hp, List<EnemyMove> moves) {}
    private record BenchmarkTier(String key, String label, int act, EnemyDef enemy) {}

    private static final List<CardDef> BASE_CARDS = List.of(
            new CardDef("strike", "打击", "⚔️", 1, "attack", 0, List.of(new CardEffect("damage", 6, 1)), false),
            new CardDef("defend", "防御", "🛡️", 1, "defense", 0, List.of(new CardEffect("block", 5, 1)), false),
            new CardDef("bash", "痛击", "🔨", 2, "attack", 0, List.of(new CardEffect("damage", 8, 1), new CardEffect("apply-vuln", 2, 1)), false),
            new CardDef("flex", "爆发", "💪", 0, "buff", 0, List.of(new CardEffect("gain-temp-str", 2, 1)), false),
            new CardDef("anger", "怒火", "😡", 0, "attack", 0, List.of(new CardEffect("damage", 6, 1), new CardEffect("copy-to-discard", 1, 1)), false),
            new CardDef("heavy", "重锤", "🪨", 2, "attack", 1, List.of(new CardEffect("damage", 14, 1)), false),
            new CardDef("twin", "双重打击", "⚡", 1, "attack", 1, List.of(new CardEffect("damage", 4, 2)), false),
            new CardDef("wave", "铁壁波动", "🌊", 1, "attack", 1, List.of(new CardEffect("damage", 5, 1), new CardEffect("block", 5, 1)), false),
            new CardDef("shrug", "耸肩防御", "🤷", 1, "defense", 1, List.of(new CardEffect("block", 8, 1), new CardEffect("draw", 1, 1)), false),
            new CardDef("blood", "放血", "🩸", 0, "special", 1, List.of(new CardEffect("self-damage", 3, 1), new CardEffect("energy", 2, 1)), false),
            new CardDef("pommel", "剑柄打击", "🗡️", 1, "attack", 1, List.of(new CardEffect("damage", 9, 1), new CardEffect("draw", 1, 1)), false),
            new CardDef("armament", "武装", "⚙️", 1, "defense", 1, List.of(new CardEffect("block", 5, 1), new CardEffect("energy", 1, 1)), false),
            new CardDef("uppercut", "上勾拳", "🥊", 2, "attack", 2, List.of(new CardEffect("damage", 13, 1), new CardEffect("apply-weak", 1, 1), new CardEffect("apply-vuln", 1, 1)), false),
            new CardDef("carnage", "大屠杀", "☠️", 2, "attack", 2, List.of(new CardEffect("damage", 20, 1)), false),
            new CardDef("shadowstrike", "影袭", "🌑", 0, "attack", 1, List.of(new CardEffect("damage", 10, 1)), true)
    );

    private static final List<BenchmarkTier> BENCHMARKS = List.of(
            new BenchmarkTier("act1_normal", "第1幕 · 普通怪（颚虫）", 1, new EnemyDef("worm", "颚虫", 34, List.of(
                    new EnemyMove("撕咬", "atk", 11, 1, null),
                    new EnemyMove("鞭打", "atk", 7, 1, null),
                    new EnemyMove("盘蜷", "block", 6, 1, null)
            ))),
            new BenchmarkTier("act1_elite", "第1幕 · 精英（哥布林头目）", 1, new EnemyDef("nob", "哥布林头目", 62, List.of(
                    new EnemyMove("怒吼", "buff", 2, 1, null),
                    new EnemyMove("冲撞", "atk", 13, 1, null),
                    new EnemyMove("碎颅击", "atk", 9, 1, null)
            ))),
            new BenchmarkTier("act1_boss", "第1幕 BOSS（史莱姆之王）", 1, new EnemyDef("king", "史莱姆之王", 130, List.of(
                    new EnemyMove("王者重击", "atk", 16, 1, null),
                    new EnemyMove("泰山压顶", "atk", 11, 1, null),
                    new EnemyMove("沸腾", "buff", 3, 1, null),
                    new EnemyMove("腐蚀喷吐", "debuff", 2, 1, "weak")
            ))),
            new BenchmarkTier("act2_boss", "第2幕 BOSS（青玉魔像 ×1.3）", 2, new EnemyDef("jadeGolem", "青玉魔像", 165, List.of(
                    new EnemyMove("碎岩重拳", "atk", 18, 1, null),
                    new EnemyMove("晶簇崩落", "atk", 9, 2, null),
                    new EnemyMove("青玉壁障", "block", 14, 1, null),
                    new EnemyMove("共鸣", "buff", 3, 1, null)
            ))),
            new BenchmarkTier("act3_boss", "终幕 BOSS（尖塔之主 ×1.6）", 3, new EnemyDef("spireLord", "尖塔之主", 200, List.of(
                    new EnemyMove("终焉裁决", "atk", 22, 1, null),
                    new EnemyMove("万钧坠击", "atk", 10, 3, null),
                    new EnemyMove("邪能灌注", "buff", 4, 1, null),
                    new EnemyMove("王座威压", "debuff", 2, 1, "weak"),
                    new EnemyMove("绝望凝视", "debuff", 2, 1, "vuln")
            )))
    );

    private SpireCombatSimulator() {}

    public static List<CardDef> baseCards() {
        return BASE_CARDS;
    }

    /** 净化并校验自定义卡牌，严格对齐 notelab-b/src/lib/spire-engine.ts */
    @SuppressWarnings("unchecked")
    public static CardDef sanitizeCard(Map<String, Object> raw) {
        if (raw == null) return null;
        String id = sanitizeId(str(raw.get("id")));
        String name = str(raw.get("name")).trim();
        if (id.isEmpty() || name.isEmpty()) return null;

        List<CardEffect> effects = new ArrayList<>();
        Object rawEffects = raw.get("effects");
        if (rawEffects instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> em)) continue;
                String type = str(em.get("type")).trim();
                if (!VALID_EFFECTS.contains(type)) continue;
                int amount = clampInt(em.get("amount"), 0, 99, 1);
                int hits = "damage".equals(type) ? clampInt(em.get("hits"), 1, 9, 1) : 1;
                effects.add(new CardEffect(type, amount, hits));
            }
        }
        if (effects.isEmpty()) return null;

        String icon = str(raw.get("icon")).trim();
        if (icon.isEmpty()) icon = "🎴";
        int cost = clampInt(raw.get("cost"), 0, 9, 1);
        String cat = str(raw.get("category")).trim().toLowerCase(Locale.ROOT);
        if (!VALID_CATEGORIES.contains(cat)) cat = "attack";
        int rarity = clampInt(raw.get("rarity"), 0, 2, 0);
        boolean spawnOnly = Boolean.TRUE.equals(raw.get("spawnOnly"));
        return new CardDef(id, name, icon, cost, cat, rarity, List.copyOf(effects), spawnOnly);
    }

    /** 净化并校验自定义角色 */
    @SuppressWarnings("unchecked")
    public static CharacterDef sanitizeCharacter(Map<String, Object> raw, List<CardDef> customCards) {
        if (raw == null) return null;
        String id = sanitizeId(str(raw.get("id")));
        String name = str(raw.get("name")).trim();
        if (id.isEmpty() || name.isEmpty()) return null;

        Map<String, CardDef> pool = mergedPool(customCards);
        List<String> deck = new ArrayList<>();
        Object rawDeck = raw.get("startDeck");
        if (rawDeck instanceof List<?> list) {
            for (Object o : list) {
                String cid = str(o).trim();
                if (pool.containsKey(cid)) deck.add(cid);
            }
        }
        if (deck.size() < 5) {
            deck = new ArrayList<>(List.of("strike", "strike", "strike", "strike", "defend", "defend", "defend", "defend", "bash"));
            if (!customCards.isEmpty()) deck.add(customCards.get(0).id());
        }

        List<PassiveDef> passives = new ArrayList<>();
        Object rawPassives = raw.get("passives");
        if (rawPassives instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> pm)) continue;
                String kind = str(pm.get("kind")).trim();
                if (!VALID_PASSIVES.contains(kind)) continue;
                String pname = str(pm.get("name")).trim();
                if (pname.isEmpty()) pname = kind;
                String picon = str(pm.get("icon")).trim();
                if (picon.isEmpty()) picon = "✨";
                String pdesc = str(pm.get("desc")).trim();
                int pval = clampInt(pm.get("value"), 0, 99, 1);
                passives.add(new PassiveDef(kind, pname, picon, pdesc, pval));
                if (passives.size() >= 3) break;
            }
        }

        Map<String, Object> sk = raw.get("skill") instanceof Map<?, ?> sm ? (Map<String, Object>) sm : Map.of();
        String skKind = str(sk.get("kind")).trim();
        if (!VALID_SKILLS.contains(skKind)) skKind = "draw-cards";
        String skName = str(sk.get("name")).trim();
        if (skName.isEmpty()) skName = "战术爆发";
        String skIcon = str(sk.get("icon")).trim();
        if (skIcon.isEmpty()) skIcon = "🌟";
        String skDesc = str(sk.get("desc")).trim();
        int skCd = clampInt(sk.get("cooldown"), 1, 9, 3);
        int skVal = clampInt(sk.get("value"), 1, 99, 2);
        String skCardId = null;
        if ("generate-card".equals(skKind)) {
            String cand = str(sk.get("cardId")).trim();
            skCardId = pool.containsKey(cand) ? cand : "shadowstrike";
        }
        SkillDef skill = new SkillDef(skKind, skName, skIcon, skDesc, skCd, skVal, skCardId);

        String icon = str(raw.get("icon")).trim();
        if (icon.isEmpty()) icon = "🧙";
        String desc = str(raw.get("desc")).trim();
        int maxHp = clampInt(raw.get("maxHp"), 30, 200, 80);

        return new CharacterDef(id, name, icon, desc, maxHp, List.copyOf(deck), List.copyOf(passives), skill);
    }

    /** 执行全幕基准仿真并返回结构化数值平衡报告 */
    public static Map<String, Object> simulate(
            CharacterDef character,
            List<CardDef> customCards,
            int requestedRuns,
            int targetAct1BossMinPct,
            int targetAct1BossMaxPct
    ) {
        long t0 = System.nanoTime();
        int runs = Math.max(10, Math.min(MAX_RUNS_PER_TIER, requestedRuns <= 0 ? DEFAULT_RUNS_PER_TIER : requestedRuns));
        int minTarget = Math.max(10, Math.min(90, targetAct1BossMinPct <= 0 ? 55 : targetAct1BossMinPct));
        int maxTarget = Math.max(minTarget + 5, Math.min(98, targetAct1BossMaxPct <= 0 ? 82 : targetAct1BossMaxPct));

        Map<String, CardDef> pool = mergedPool(customCards);
        Map<String, Integer> totalPlays = new LinkedHashMap<>();
        for (CardDef c : customCards) totalPlays.put(c.id(), 0);

        List<Map<String, Object>> tierReports = new ArrayList<>();
        int totalBattles = 0;
        int globalMaxBurst = 0;
        double act1NormalRate = 0;
        double act1EliteRate = 0;
        double act1BossRate = 0;
        double act2BossRate = 0;
        double act3BossRate = 0;

        for (int ti = 0; ti < BENCHMARKS.size(); ti++) {
            BenchmarkTier tier = BENCHMARKS.get(ti);
            int wins = 0;
            int totalTurns = 0;
            int totalHpLeftPct = 0;
            int tierMaxBurst = 0;

            for (int r = 0; r < runs; r++) {
                Random rng = new Random(10007L * (ti + 1) + 31L * r + character.id().hashCode());
                BattleOutcome out = runSingleBattle(character, customCards, pool, tier, rng, totalPlays);
                totalBattles++;
                totalTurns += out.turns;
                if (out.maxTurnDmg > tierMaxBurst) tierMaxBurst = out.maxTurnDmg;
                if (out.won) {
                    wins++;
                    totalHpLeftPct += (int) Math.round(out.hpLeft * 100.0 / Math.max(1, character.maxHp()));
                }
            }

            if (tierMaxBurst > globalMaxBurst) globalMaxBurst = tierMaxBurst;
            double winPct = Math.round(wins * 1000.0 / runs) / 10.0;
            double avgTurns = Math.round(totalTurns * 10.0 / runs) / 10.0;
            double avgHpPct = wins == 0 ? 0.0 : Math.round(totalHpLeftPct * 10.0 / wins) / 10.0;

            switch (tier.key()) {
                case "act1_normal" -> act1NormalRate = winPct;
                case "act1_elite" -> act1EliteRate = winPct;
                case "act1_boss" -> act1BossRate = winPct;
                case "act2_boss" -> act2BossRate = winPct;
                case "act3_boss" -> act3BossRate = winPct;
            }

            Map<String, Object> tr = new LinkedHashMap<>();
            tr.put("key", tier.key());
            tr.put("label", tier.label());
            tr.put("act", tier.act());
            tr.put("runs", runs);
            tr.put("wins", wins);
            tr.put("win_rate", winPct);
            tr.put("avg_turns", avgTurns);
            tr.put("avg_hp_left_pct", avgHpPct);
            tr.put("max_turn_burst", tierMaxBurst);
            tierReports.add(tr);
        }

        // 统计自定义卡牌打出频次与冷板凳卡
        List<Map<String, Object>> cardUsage = new ArrayList<>();
        List<String> underusedCards = new ArrayList<>();
        for (CardDef c : customCards) {
            int plays = totalPlays.getOrDefault(c.id(), 0);
            double avgPerBattle = Math.round(plays * 100.0 / Math.max(1, totalBattles)) / 100.0;
            Map<String, Object> cu = new LinkedHashMap<>();
            cu.put("id", c.id());
            cu.put("name", c.name());
            cu.put("cost", c.cost());
            cu.put("total_plays", plays);
            cu.put("avg_per_battle", avgPerBattle);
            cardUsage.add(cu);
            if (!c.spawnOnly() && avgPerBattle < 0.25) {
                underusedCards.add(c.name() + "(" + c.id() + ")");
            }
        }

        // 综合平衡判定
        String verdict;
        List<String> warnings = new ArrayList<>();
        if (act1BossRate > maxTarget || act3BossRate > 75.0) {
            verdict = "overpowered";
            if (act1BossRate > maxTarget) {
                warnings.add("第1幕 BOSS 胜率 " + act1BossRate + "% 高于目标区间上限 " + maxTarget + "%（偏强）");
            }
            if (act3BossRate > 75.0) {
                warnings.add("初始卡组直面终幕 BOSS 胜率高达 " + act3BossRate + "%，数值明显超模");
            }
        } else if (act1BossRate < minTarget || act1NormalRate < 80.0) {
            verdict = "underpowered";
            if (act1BossRate < minTarget) {
                warnings.add("第1幕 BOSS 胜率 " + act1BossRate + "% 低于目标区间下限 " + minTarget + "%（偏弱）");
            }
            if (act1NormalRate < 80.0) {
                warnings.add("第1幕普通怪胜率仅 " + act1NormalRate + "%，前期生存或输出不足");
            }
        } else if (!underusedCards.isEmpty()) {
            verdict = "needs_tuning";
            warnings.add("存在冷板凳卡（场均打出 < 0.25 次）：" + String.join("、", underusedCards));
        } else {
            verdict = "balanced";
        }
        if (globalMaxBurst > 75) {
            warnings.add("单回合最高爆发达到 " + globalMaxBurst + " 点，可能破坏前期 Boss 节奏");
        }

        long elapsedMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("character_id", character.id());
        report.put("character_name", character.name());
        report.put("runs_per_tier", runs);
        report.put("total_battles", totalBattles);
        report.put("target_act1_boss_band", List.of(minTarget, maxTarget));
        report.put("verdict", verdict);
        report.put("warnings", warnings);
        report.put("act1_normal_win_rate", act1NormalRate);
        report.put("act1_elite_win_rate", act1EliteRate);
        report.put("act1_boss_win_rate", act1BossRate);
        report.put("act2_boss_win_rate", act2BossRate);
        report.put("act3_boss_win_rate", act3BossRate);
        report.put("max_turn_burst", globalMaxBurst);
        report.put("tiers", tierReports);
        report.put("card_usage", cardUsage);
        report.put("underused_cards", underusedCards);
        report.put("duration_ms", elapsedMs);
        return report;
    }

    private record BattleOutcome(boolean won, int turns, int hpLeft, int maxTurnDmg) {}

    private static BattleOutcome runSingleBattle(
            CharacterDef ch,
            List<CardDef> customCards,
            Map<String, CardDef> pool,
            BenchmarkTier tier,
            Random rng,
            Map<String, Integer> totalPlays
    ) {
        double scale = 1.0 + (Math.max(1, tier.act()) - 1) * DEFAULT_ACT_SCALE_STEP;
        int enemyHp = Math.max(1, (int) Math.round(tier.enemy().hp() * scale));
        int enemyBlock = 0;
        int enemyStr = 0;
        int enemyVuln = 0;
        int enemyWeak = 0;

        int playerHp = ch.maxHp();
        int playerBlock = 0;
        int playerStr = 0;
        int playerTempStr = 0;
        int playerVuln = 0;
        int playerWeak = 0;

        // 构筑牌堆：初始卡组 + 模拟第 2/3 幕额外拾取的自定义特色卡（每多 1 幕混入 2 张非 spawnOnly 特色卡）
        List<CardDef> drawPile = new ArrayList<>();
        for (String cid : ch.startDeck()) {
            CardDef def = pool.get(cid);
            if (def != null) drawPile.add(def);
        }
        List<CardDef> rewardable = customCards.stream().filter(c -> !c.spawnOnly()).toList();
        if (!rewardable.isEmpty()) {
            int extraCopies = tier.act() == 1 ? 1 : (tier.act() == 2 ? 2 : 3);
            for (int i = 0; i < extraCopies; i++) {
                drawPile.add(rewardable.get(i % rewardable.size()));
            }
        }
        Collections.shuffle(drawPile, rng);

        List<CardDef> discardPile = new ArrayList<>();
        List<CardDef> hand = new ArrayList<>();

        int atkBonus = 0;
        int blockOnStart = 0;
        int energyPlayThreshold = 0;
        boolean startHand7 = false;
        for (PassiveDef p : ch.passives()) {
            switch (p.kind()) {
                case "atk-bonus" -> atkBonus += p.value();
                case "block-on-turn-start" -> blockOnStart += p.value();
                case "energy-on-play-count" -> energyPlayThreshold = Math.max(1, p.value());
                case "start-hand-7" -> startHand7 = true;
                default -> {}
            }
        }

        int skillCdLeft = 0;
        int maxTurnDmg = 0;
        int turn = 0;
        int maxTurns = 30;

        while (playerHp > 0 && enemyHp > 0 && turn < maxTurns) {
            turn++;
            playerBlock = blockOnStart;
            playerTempStr = 0;
            int energy = 3;
            int cardsPlayedThisTurn = 0;
            int turnDmg = 0;

            int drawCount = (turn == 1 && startHand7) ? 7 : 5;
            drawCards(drawCount, drawPile, discardPile, hand, rng);

            // 敌方本回合意图
            EnemyMove move = tier.enemy().moves().get((turn - 1) % tier.enemy().moves().size());
            int incomingDmg = 0;
            if ("atk".equals(move.kind())) {
                int raw = (int) Math.round(move.amt() * scale) + enemyStr;
                if (enemyWeak > 0) raw = (int) Math.floor(raw * 0.75);
                if (playerVuln > 0) raw = (int) Math.floor(raw * 1.5);
                incomingDmg = Math.max(0, raw) * Math.max(1, move.hits());
            }

            // 主动技能就绪时优先触发
            if (skillCdLeft == 0 && ch.skill() != null) {
                SkillDef sk = ch.skill();
                if ("gain-block".equals(sk.kind()) && incomingDmg > playerBlock) {
                    playerBlock += sk.value();
                    skillCdLeft = sk.cooldown();
                } else if ("draw-cards".equals(sk.kind())) {
                    drawCards(sk.value(), drawPile, discardPile, hand, rng);
                    skillCdLeft = sk.cooldown();
                } else if ("generate-card".equals(sk.kind()) && sk.cardId() != null) {
                    CardDef gen = pool.get(sk.cardId());
                    if (gen != null && hand.size() < 10) {
                        hand.add(gen);
                        skillCdLeft = sk.cooldown();
                    }
                }
            }

            // 玩家贪心启发式出牌循环（防止 0 费无限死循环，单回合最多出 20 张）
            int safety = 0;
            while (enemyHp > 0 && playerHp > 0 && safety < 20) {
                safety++;
                int needBlock = Math.max(0, incomingDmg - playerBlock);
                int bestIdx = -1;
                double bestScore = -1e9;

                for (int i = 0; i < hand.size(); i++) {
                    CardDef c = hand.get(i);
                    if (c.cost() > energy) continue;
                    double sc = scoreCard(c, needBlock, playerHp, ch.maxHp(), playerStr + playerTempStr + atkBonus,
                            playerWeak > 0, enemyVuln > 0, enemyHp + enemyBlock);
                    if (sc > bestScore) {
                        bestScore = sc;
                        bestIdx = i;
                    }
                }
                if (bestIdx < 0 || bestScore <= 0.0) break;

                CardDef played = hand.remove(bestIdx);
                energy -= played.cost();
                cardsPlayedThisTurn++;
                if (totalPlays.containsKey(played.id())) {
                    totalPlays.put(played.id(), totalPlays.get(played.id()) + 1);
                }

                for (CardEffect ef : played.effects()) {
                    switch (ef.type()) {
                        case "damage" -> {
                            int perHit = ef.amount() + playerStr + playerTempStr + atkBonus;
                            if (playerWeak > 0) perHit = (int) Math.floor(perHit * 0.75);
                            if (enemyVuln > 0) perHit = (int) Math.floor(perHit * 1.5);
                            perHit = Math.max(0, perHit);
                            for (int h = 0; h < Math.max(1, ef.hits()); h++) {
                                int blocked = Math.min(enemyBlock, perHit);
                                enemyBlock -= blocked;
                                int hpLoss = perHit - blocked;
                                enemyHp = Math.max(0, enemyHp - hpLoss);
                                turnDmg += perHit;
                            }
                        }
                        case "block" -> playerBlock += ef.amount();
                        case "draw" -> drawCards(ef.amount(), drawPile, discardPile, hand, rng);
                        case "energy" -> energy += ef.amount();
                        case "heal" -> playerHp = Math.min(ch.maxHp(), playerHp + ef.amount());
                        case "self-damage" -> playerHp = Math.max(0, playerHp - ef.amount());
                        case "apply-vuln" -> enemyVuln += ef.amount();
                        case "apply-weak" -> enemyWeak += ef.amount();
                        case "gain-str" -> playerStr += ef.amount();
                        case "gain-temp-str" -> playerTempStr += ef.amount();
                        case "copy-to-discard" -> discardPile.add(played);
                        default -> {}
                    }
                }
                discardPile.add(played);

                if (energyPlayThreshold > 0 && cardsPlayedThisTurn % energyPlayThreshold == 0) {
                    energy += 1;
                }
            }

            if (turnDmg > maxTurnDmg) maxTurnDmg = turnDmg;
            if (enemyHp <= 0) break;

            // 回合结束弃掉手牌
            discardPile.addAll(hand);
            hand.clear();

            // 敌方行动
            enemyBlock = 0;
            switch (move.kind()) {
                case "atk" -> {
                    int dmg = incomingDmg;
                    int blocked = Math.min(playerBlock, dmg);
                    playerBlock -= blocked;
                    playerHp = Math.max(0, playerHp - (dmg - blocked));
                }
                case "block" -> enemyBlock += (int) Math.round(move.amt() * scale);
                case "buff" -> enemyStr += move.amt();
                case "debuff" -> {
                    if ("vuln".equals(move.debuffKind())) playerVuln += move.amt();
                    else playerWeak += move.amt();
                }
                default -> {}
            }

            // 状态衰减
            if (enemyVuln > 0) enemyVuln--;
            if (enemyWeak > 0) enemyWeak--;
            if (playerVuln > 0) playerVuln--;
            if (playerWeak > 0) playerWeak--;
            if (skillCdLeft > 0) skillCdLeft--;
        }

        return new BattleOutcome(enemyHp <= 0 && playerHp > 0, turn, Math.max(0, playerHp), maxTurnDmg);
    }

    private static double scoreCard(
            CardDef c, int needBlock, int hp, int maxHp, int atkMod,
            boolean pWeak, boolean eVuln, int enemyEffHp
    ) {
        double val = 0.0;
        for (CardEffect ef : c.effects()) {
            switch (ef.type()) {
                case "damage" -> {
                    int d = ef.amount() + atkMod;
                    if (pWeak) d = (int) Math.floor(d * 0.75);
                    if (eVuln) d = (int) Math.floor(d * 1.5);
                    int tot = Math.max(0, d) * Math.max(1, ef.hits());
                    val += tot * (tot >= enemyEffHp ? 2.5 : 1.15);
                }
                case "block" -> {
                    int useful = Math.min(needBlock, ef.amount());
                    val += useful * 1.4 + (ef.amount() - useful) * 0.1;
                }
                case "draw" -> val += ef.amount() * 5.5;
                case "energy" -> val += ef.amount() * 7.0;
                case "heal" -> val += Math.min(maxHp - hp, ef.amount()) * 1.5;
                case "self-damage" -> val -= (hp <= ef.amount() + 4 ? 50.0 : ef.amount() * 1.1);
                case "apply-vuln" -> val += ef.amount() * 5.0;
                case "apply-weak" -> val += (needBlock > 0 ? ef.amount() * 5.5 : ef.amount() * 2.0);
                case "gain-str" -> val += ef.amount() * 8.0;
                case "gain-temp-str" -> val += ef.amount() * 3.5;
                case "copy-to-discard" -> val += 1.0;
                default -> {}
            }
        }
        // 0 费正收益卡优先打出；按费效比微调
        return c.cost() == 0 ? val + 4.0 : val / (c.cost() + 0.35);
    }

    private static void drawCards(int n, List<CardDef> drawPile, List<CardDef> discardPile, List<CardDef> hand, Random rng) {
        for (int i = 0; i < n && hand.size() < 10; i++) {
            if (drawPile.isEmpty()) {
                if (discardPile.isEmpty()) break;
                drawPile.addAll(discardPile);
                discardPile.clear();
                Collections.shuffle(drawPile, rng);
            }
            hand.add(drawPile.remove(drawPile.size() - 1));
        }
    }

    private static Map<String, CardDef> mergedPool(List<CardDef> customCards) {
        Map<String, CardDef> m = new LinkedHashMap<>();
        for (CardDef c : BASE_CARDS) m.put(c.id(), c);
        if (customCards != null) {
            for (CardDef c : customCards) m.put(c.id(), c);
        }
        return m;
    }

    private static boolean isEnemyEffect(String type) {
        return "damage".equals(type) || "apply-vuln".equals(type) || "apply-weak".equals(type);
    }

    private static String sanitizeId(String raw) {
        String s = raw == null ? "" : raw.trim().replaceAll("[^a-zA-Z0-9_-]", "");
        return s.length() > 36 ? s.substring(0, 36) : s;
    }

    private static int clampInt(Object raw, int lo, int hi, int dft) {
        if (raw instanceof Number n) {
            int v = (int) Math.floor(n.doubleValue());
            return Math.max(lo, Math.min(hi, v));
        }
        if (raw != null) {
            try {
                int v = (int) Math.floor(Double.parseDouble(String.valueOf(raw).trim()));
                return Math.max(lo, Math.min(hi, v));
            } catch (Exception ignored) {}
        }
        return dft;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
