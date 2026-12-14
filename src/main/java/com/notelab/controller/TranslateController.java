package com.notelab.controller;

import com.notelab.service.EventRecorder;
import com.notelab.service.GradeEngine;
import com.notelab.service.TranslateService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C 端英语翻译练习。已发布章节按用户回填进度，提交保留每日记录。
 */
@RestController
@RequestMapping("/api/translate")
public class TranslateController {

    /** 用户译文长度上限 */
    private static final int MAX_EN_LEN = 2000;

    public static class SubmitReq {
        public Long sentence_id;
        public String en_text;
    }

    @GetMapping("/mistakes")
    public ResponseEntity<Map<String, Object>> mistakes(HttpServletRequest request) {
        Map<String, Object> user = CAuthUtil.user(request);
        if (user == null) return CAuthUtil.unauth();
        return ResponseEntity.ok(TranslateService.mistakePractice(CAuthUtil.userId(user)));
    }

    @GetMapping("/chapters")
    public ResponseEntity<Map<String, Object>> chapters(HttpServletRequest request) {
        Map<String, Object> user = CAuthUtil.user(request);
        if (user == null) return CAuthUtil.unauth();
        return ResponseEntity.ok(Map.of("chapters", TranslateService.publishedChapters(CAuthUtil.userId(user))));
    }

    @GetMapping("/chapters/{id}")
    public ResponseEntity<Map<String, Object>> chapter(@PathVariable long id, HttpServletRequest request) {
        Map<String, Object> user = CAuthUtil.user(request);
        if (user == null) return CAuthUtil.unauth();
        Map<String, Object> payload = TranslateService.chapterPayload(CAuthUtil.userId(user), id);
        return payload == null
                ? ResponseEntity.status(404).body(Map.of("error", "章节不存在或未发布"))
                : ResponseEntity.ok(payload);
    }

    /** 旧客户端兼容入口。 */
    @Deprecated
    @GetMapping("/today")
    public ResponseEntity<Map<String, Object>> today(HttpServletRequest request) {
        Map<String, Object> user = CAuthUtil.user(request);
        if (user == null) return CAuthUtil.unauth();
        try {
            return ResponseEntity.ok(TranslateService.todayPayload(CAuthUtil.userId(user), LocalDate.now()));
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", "读取今日练习失败，请稍后重试"));
        }
    }

    // ================= 逐句提交 + 判分 =================

    @PostMapping("/submit")
    public ResponseEntity<Map<String, Object>> submit(@RequestBody(required = false) SubmitReq req,
                                                      HttpServletRequest request) {
        Map<String, Object> user = CAuthUtil.user(request);
        if (user == null) return CAuthUtil.unauth();
        if (req == null || req.sentence_id == null) {
            return ResponseEntity.status(422).body(Map.of("error", "sentence_id 必填"));
        }
        String en = req.en_text == null ? "" : req.en_text.trim();
        if (en.isEmpty()) return ResponseEntity.status(400).body(Map.of("error", "译文不能为空"));
        if (en.length() > MAX_EN_LEN) {
            return ResponseEntity.status(400).body(Map.of("error", "译文最多 " + MAX_EN_LEN + " 字"));
        }
        LocalDate today = LocalDate.now();
        Map<String, Object> sentence = TranslateService.publishedSentence(req.sentence_id);
        if (sentence == null) return ResponseEntity.status(404).body(Map.of("error", "题目不存在或章节未发布"));
        String zh = String.valueOf(sentence.get("zh_text"));
        String ref = sentence.get("ref_en") == null ? "" : String.valueOf(sentence.get("ref_en"));

        // 判分：大模型可用走 AI 批改，不可用自动降级为本地对照/自评（GradeEngine 永不抛异常）
        GradeEngine.Grade grade = GradeEngine.grade(zh, en, ref);

        long uid = CAuthUtil.userId(user);
        try {
            if (!TranslateService.saveGrade(uid, sentence, today, en, grade)) {
                return ResponseEntity.status(404).body(Map.of("error", "题目不存在或章节未发布"));
            }
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", "保存判分结果失败，请稍后重试"));
        }

        // 服务端旁路埋点（PRD-P0 §4.3）：判分提交是权威事件，前端不要再记一次。
        // grade_mode 必带 —— 它是验证「LLM 不可用时是否真的降级到本地判分」的唯一信号。
        Object tierObj = sentence.get("tier");
        EventRecorder.record("c", "translate_submit", uid, request,
                Map.of("tier", tierObj instanceof Number ? ((Number) tierObj).intValue() : 0,
                        "score_bucket", scoreBucket(grade.score),
                        "grade_mode", grade.mode == null ? "" : grade.mode));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sentence_id", req.sentence_id);
        body.put("date", today.toString());
        body.put("en_text", en);
        body.put("mode", grade.mode);
        body.put("accurate", grade.accurate);
        body.put("score", grade.score);
        body.put("corrected", grade.corrected);
        body.put("explanation", grade.explanation);
        body.put("errors", grade.errors);
        body.put("model", grade.model);
        return ResponseEntity.ok(body);
    }

    // ================= 历史 =================

    /**
     * 进度 / 习惯闭环：GET /progress?days=90
     * 每日完成量、正确量、连续练习天数、弱项分布与总体统计。
     * **纯只读聚合，不依赖大模型** —— key 不可用时照样能看进度。
     */
    @GetMapping("/progress")
    public ResponseEntity<Map<String, Object>> progress(@RequestParam(required = false) String days,
                                                        HttpServletRequest request) {
        Map<String, Object> user = CAuthUtil.user(request);
        if (user == null) return CAuthUtil.unauth();
        int d = 90;
        if (days != null && !days.isBlank()) {
            try {
                d = Integer.parseInt(days.trim());
            } catch (NumberFormatException e) {
                return ResponseEntity.status(400).body(Map.of("error", "days 应为整数"));
            }
        }
        // 边界收敛：太小画不出趋势，太大会拖慢聚合
        d = Math.max(7, Math.min(365, d));
        try {
            return ResponseEntity.ok(TranslateService.progressPayload(CAuthUtil.userId(user), d));
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", "读取进度失败，请稍后重试"));
        }
    }

    /** 某天提交列表（date 缺省为今天；非法日期 400） */
    @GetMapping("/history")
    public ResponseEntity<Map<String, Object>> history(@RequestParam(required = false) String date,
                                                       HttpServletRequest request) {
        Map<String, Object> user = CAuthUtil.user(request);
        if (user == null) return CAuthUtil.unauth();
        LocalDate day;
        try {
            day = (date == null || date.isBlank()) ? LocalDate.now() : LocalDate.parse(date.trim());
        } catch (DateTimeParseException e) {
            return ResponseEntity.status(400).body(Map.of("error", "日期格式应为 YYYY-MM-DD"));
        }
        List<Map<String, Object>> items = new ArrayList<>();
        try {
            for (Map<String, Object> sub : TranslateService.listSubmissionsByDate(CAuthUtil.userId(user), day)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", sub.get("id"));
                m.put("sentence_id", sub.get("sentence_id"));
                m.put("group_id", sub.get("group_id"));
                m.put("group_title", sub.get("group_title"));
                m.put("tier", sub.get("tier"));
                m.put("sort_order", sub.get("sort_order"));
                m.put("zh_text", sub.get("zh_text"));
                m.put("en_text", sub.get("en_text"));
                Object accurate = sub.get("accurate");
                m.put("accurate", accurate == null ? null : ((Number) accurate).intValue() == 1);
                m.put("score", sub.get("score"));
                m.put("corrected", sub.get("corrected"));
                m.put("explanation", sub.get("explanation"));
                m.put("errors", TranslateService.parseErrorsArray(
                        sub.get("errors_json") == null ? null : String.valueOf(sub.get("errors_json"))));
                m.put("updated_at", sub.get("updated_at"));
                items.add(m);
            }
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", "读取历史提交失败，请稍后重试"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("date", day.toString());
        body.put("items", items);
        body.put("total", items.size());
        return ResponseEntity.ok(body);
    }

    /** 分数分桶（PRD-P0 §4.2）：把连续分数压成 4 档，便于看板统计分布；未判分 → "na"。 */
    private static String scoreBucket(Integer score) {
        if (score == null) return "na";
        if (score >= 100) return "100";
        if (score >= 90) return "90-99";
        if (score >= 60) return "60-89";
        return "<60";
    }
}
