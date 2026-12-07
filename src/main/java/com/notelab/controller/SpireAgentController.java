package com.notelab.controller;

import com.notelab.common.JsonUtil;
import com.notelab.common.SseUtil;
import com.notelab.infra.LlmException;
import com.notelab.service.LlmGateway;
import com.notelab.service.SpireCombatSimulator;
import com.notelab.service.SpireDesignAgentService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * B 端爬塔工坊「AI 数值设计 + 确定性仿真对局」Multi-Agent 接口（/api/spire-agent/*）。
 *
 * <ul>
 *   <li>{@code POST /api/spire-agent/run}：SSE 流式运行 Designer → Simulator → Critic 多轮收敛闭环；</li>
 *   <li>{@code POST /api/spire-agent/simulate}：纯确定性本地仿真（零大模型消耗），秒出各幕胜率与单卡统计。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/spire-agent")
public class SpireAgentController {

    public static class RunReq {
        public String theme;
        public Integer card_count;
        public Integer max_rounds;
        public Integer runs_per_tier;
        public Integer target_min_pct;
        public Integer target_max_pct;
    }

    public static class SimulateReq {
        public Map<String, Object> character;
        public List<Map<String, Object>> cards;
        public Integer runs_per_tier;
        public Integer target_min_pct;
        public Integer target_max_pct;
    }

    @PostMapping("/simulate")
    public ResponseEntity<Map<String, Object>> simulate(@RequestBody(required = false) SimulateReq req,
                                                        HttpServletRequest request) {
        Map<String, Object> user = AuthUtil.user(request);
        if (user == null) return AuthUtil.unauth();
        if (req == null || req.character == null) {
            return ResponseEntity.status(400).body(Map.of("error", "缺少 character 参数"));
        }

        List<SpireCombatSimulator.CardDef> cards = new ArrayList<>();
        if (req.cards != null) {
            for (Map<String, Object> raw : req.cards) {
                SpireCombatSimulator.CardDef c = SpireCombatSimulator.sanitizeCard(raw);
                if (c != null) cards.add(c);
            }
        }
        SpireCombatSimulator.CharacterDef ch = SpireCombatSimulator.sanitizeCharacter(req.character, cards);
        if (ch == null) {
            return ResponseEntity.status(400).body(Map.of("error", "角色配置缺少合法 id 或 name"));
        }

        int runs = req.runs_per_tier == null ? SpireCombatSimulator.DEFAULT_RUNS_PER_TIER : req.runs_per_tier;
        int minPct = req.target_min_pct == null ? 55 : req.target_min_pct;
        int maxPct = req.target_max_pct == null ? 80 : req.target_max_pct;
        return ResponseEntity.ok(SpireCombatSimulator.simulate(ch, cards, runs, minPct, maxPct));
    }

    @PostMapping("/run")
    public void run(@RequestBody(required = false) RunReq req,
                    HttpServletRequest request,
                    HttpServletResponse response) throws Exception {
        Map<String, Object> user = AuthUtil.user(request);
        if (user == null) {
            jsonError(response, 401, "请先登录管理后台");
            return;
        }
        if (!LlmGateway.available()) {
            jsonError(response, 503, "未配置可用大模型（请先在「系统管理 → 模型与平台」检查配置）");
            return;
        }
        String theme = req == null || req.theme == null ? "" : req.theme.trim();
        if (theme.isEmpty()) {
            jsonError(response, 400, "请输入流派主题或设计需求");
            return;
        }
        if (theme.length() > SpireDesignAgentService.MAX_THEME_CHARS) {
            jsonError(response, 400, "主题描述最多 " + SpireDesignAgentService.MAX_THEME_CHARS + " 字");
            return;
        }

        int cardCount = req.card_count == null ? 5 : req.card_count;
        int maxRounds = req.max_rounds == null ? SpireDesignAgentService.DEFAULT_MAX_ROUNDS : req.max_rounds;
        int runs = req.runs_per_tier == null ? SpireCombatSimulator.DEFAULT_RUNS_PER_TIER : req.runs_per_tier;
        int minPct = req.target_min_pct == null ? 55 : req.target_min_pct;
        int maxPct = req.target_max_pct == null ? 80 : req.target_max_pct;

        SseUtil.prepare(response);
        OutputStream out = response.getOutputStream();

        try {
            SpireDesignAgentService.runMultiAgent(
                    theme, cardCount, maxRounds, runs, minPct, maxPct,
                    ev -> sendSafe(out, ev)
            );
        } catch (LlmException e) {
            sendSafe(out, Map.of("type", "error", "message", "模型调用失败：" + e.messageFull()));
            sendSafe(out, Map.of("type", "done", "rounds", 0, "converged", false, "error", true));
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            sendSafe(out, Map.of("type", "error", "message", "Multi-Agent 执行失败：" + msg));
            sendSafe(out, Map.of("type", "done", "rounds", 0, "converged", false, "error", true));
        }
    }

    private static void sendSafe(OutputStream out, Map<String, Object> obj) {
        try {
            SseUtil.send(out, obj);
        } catch (IOException ignored) {
        }
    }

    private static void jsonError(HttpServletResponse resp, int status, String msg) throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json; charset=utf-8");
        resp.getWriter().write(JsonUtil.write(Map.of("error", msg)));
    }
}
