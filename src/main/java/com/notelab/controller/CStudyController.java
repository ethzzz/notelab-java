package com.notelab.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.notelab.common.JsonUtil;
import com.notelab.dao.StudyRoadmapDao;
import com.notelab.service.StudyCacheService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C 端学习路线与进度接口（/api/c/study/**）。
 *
 * <ul>
 *   <li>{@code GET /api/c/study/catalog}：匿名公开只读，优先命中 Redis 缓存并支持 ETag/304；</li>
 *   <li>{@code GET /api/c/study/progress}：登录 C 端用户读取进度（Redis Cache-Aside + MySQL）；</li>
 *   <li>{@code PUT /api/c/study/progress}：单章状态/笔记写入 MySQL 并回写 Redis；</li>
 *   <li>{@code POST /api/c/study/progress/merge}：游客登录后静默按并集合并（已完成 > 学习中 > 未开始）；</li>
 *   <li>{@code DELETE /api/c/study/progress/{moduleId}}：重置单个模块的学习进度。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/c/study")
public class CStudyController {

    private final StudyCacheService cache;

    public CStudyController(StudyCacheService cache) {
        this.cache = cache;
    }

    @GetMapping("/catalog")
    public ResponseEntity<Map<String, Object>> catalog(
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        List<Map<String, Object>> modules = cache.getCatalog();
        String source = "redis";
        if (modules == null) {
            modules = StudyRoadmapDao.loadCatalogTree(true);
            cache.putCatalog(modules);
            source = "mysql";
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("modules", modules);
        body.put("source", source);

        String etag = etagOf(modules);
        HttpHeaders headers = new HttpHeaders();
        headers.setETag(etag);
        headers.setCacheControl(CacheControl.noCache());
        if (etag.equals(ifNoneMatch)) {
            return new ResponseEntity<>(headers, HttpStatus.NOT_MODIFIED);
        }
        return new ResponseEntity<>(body, headers, HttpStatus.OK);
    }

    /** 按需读取单节完整正文、示例代码与随堂测验（公开只读 + Redis 单节缓存 + ETag） */
    @GetMapping("/items/{id}")
    public ResponseEntity<Map<String, Object>> itemDetail(
            @PathVariable long id,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        Map<String, Object> detail = cache.getItemDetail(id);
        String source = "redis";
        if (detail == null) {
            Map<String, Object> row = StudyRoadmapDao.findItemDetailById(id);
            if (row == null) {
                return ResponseEntity.status(404).body(Map.of("error", "学习章节不存在"));
            }
            detail = formatItemDetail(row);
            cache.putItemDetail(id, detail);
            source = "mysql";
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("item", detail);
        body.put("source", source);

        String etag = etagOf(detail);
        HttpHeaders headers = new HttpHeaders();
        headers.setETag(etag);
        headers.setCacheControl(CacheControl.noCache());
        if (etag.equals(ifNoneMatch)) {
            return new ResponseEntity<>(headers, HttpStatus.NOT_MODIFIED);
        }
        return new ResponseEntity<>(body, headers, HttpStatus.OK);
    }

    private static Map<String, Object> formatItemDetail(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", ((Number) row.get("id")).longValue());
        out.put("module_id", ((Number) row.get("module_id")).longValue());
        out.put("module_code", row.get("module_code") == null ? "" : String.valueOf(row.get("module_code")));
        out.put("module_title", row.get("module_title") == null ? "" : String.valueOf(row.get("module_title")));
        out.put("module_kind", row.get("module_kind") == null ? "roadmap" : String.valueOf(row.get("module_kind")));
        out.put("runner", row.get("runner") == null ? "none" : String.valueOf(row.get("runner")));
        out.put("accent_color", row.get("accent_color") == null ? "#3b82f6" : String.valueOf(row.get("accent_color")));
        out.put("stage_name", row.get("stage_name") == null ? "" : String.valueOf(row.get("stage_name")));
        out.put("item_key", row.get("item_key") == null ? "" : String.valueOf(row.get("item_key")));
        out.put("title", row.get("title") == null ? "" : String.valueOf(row.get("title")));
        out.put("article_url", row.get("article_url") == null ? "" : String.valueOf(row.get("article_url")));
        out.put("est_minutes", row.get("est_minutes") instanceof Number n ? n.intValue() : 25);
        out.put("source_type", row.get("source_type") == null ? "admin" : String.valueOf(row.get("source_type")));
        out.put("source_ref", row.get("source_ref") == null ? "" : String.valueOf(row.get("source_ref")));
        out.put("content_md", row.get("content_md") == null ? "" : String.valueOf(row.get("content_md")));
        out.put("code_sample", row.get("code_sample") == null ? "" : String.valueOf(row.get("code_sample")));
        out.put("code_lang", row.get("code_lang") == null ? "" : String.valueOf(row.get("code_lang")));

        List<Map<String, Object>> quizList = List.of();
        Object rawQuiz = row.get("quiz_json");
        if (rawQuiz != null) {
            String qs = String.valueOf(rawQuiz).trim();
            if (qs.startsWith("[")) {
                try {
                    quizList = JsonUtil.MAPPER.readValue(qs, new TypeReference<>() {});
                } catch (Exception ignored) {
                }
            }
        }
        out.put("quiz", quizList);
        return out;
    }

    @GetMapping("/progress")
    public ResponseEntity<Map<String, Object>> getProgress(HttpServletRequest request) {
        Map<String, Object> u = CAuthUtil.user(request);
        if (u == null) return CAuthUtil.unauth();
        long uid = CAuthUtil.userId(u);

        Map<String, Object> cached = cache.getUserProgress(uid);
        if (cached != null) {
            Map<String, Object> out = new LinkedHashMap<>(cached);
            out.put("source", "redis");
            return ResponseEntity.ok(out);
        }

        Map<String, Object> fresh = buildUserProgressPayload(uid);
        cache.putUserProgress(uid, fresh);
        Map<String, Object> out = new LinkedHashMap<>(fresh);
        out.put("source", "mysql");
        return ResponseEntity.ok(out);
    }

    @PutMapping("/progress")
    public ResponseEntity<Map<String, Object>> updateProgress(HttpServletRequest request,
                                                              @RequestBody Map<String, Object> body) {
        Map<String, Object> u = CAuthUtil.user(request);
        if (u == null) return CAuthUtil.unauth();
        long uid = CAuthUtil.userId(u);

        long itemId = toLong(body.get("item_id"), toLong(body.get("itemId"), 0));
        if (itemId <= 0) return bad("item_id 必填");

        Map<String, Object> item = StudyRoadmapDao.findItemById(itemId);
        if (item == null) return ResponseEntity.status(404).body(Map.of("error", "学习章节不存在"));
        long moduleId = ((Number) item.get("module_id")).longValue();

        int status = toInt(body.get("status"), -1);
        if (status < 0 || status > 2) return bad("status 必须为 0（未开始）/ 1（学习中）/ 2（已完成）");

        String note;
        if (body.containsKey("note")) {
            note = trim(body.get("note"), 500);
        } else {
            Map<String, Object> old = StudyRoadmapDao.findUserItemProgress(uid, itemId);
            note = old == null || old.get("note") == null ? "" : String.valueOf(old.get("note"));
        }

        StudyRoadmapDao.upsertUserProgress(uid, moduleId, itemId, status, note);
        Map<String, Object> fresh = buildUserProgressPayload(uid);
        cache.putUserProgress(uid, fresh);

        Map<String, Object> out = new LinkedHashMap<>(fresh);
        out.put("ok", true);
        return ResponseEntity.ok(out);
    }

    /**
     * 游客登录后静默按并集合并本地进度：
     * <ul>
     *   <li>状态按 {@code Math.max(云端状态, 本地状态)} 取更高完成度（2 已完成 > 1 学习中 > 0 未开始）；</li>
     *   <li>笔记优先保留云端已有内容，云端为空时采纳本地笔记。</li>
     * </ul>
     */
    @PostMapping("/progress/merge")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> mergeProgress(HttpServletRequest request,
                                                             @RequestBody Map<String, Object> body) {
        Map<String, Object> u = CAuthUtil.user(request);
        if (u == null) return CAuthUtil.unauth();
        long uid = CAuthUtil.userId(u);

        Object rawItems = body.get("items");
        if (!(rawItems instanceof List<?> incoming) || incoming.isEmpty()) {
            Map<String, Object> fresh = buildUserProgressPayload(uid);
            cache.putUserProgress(uid, fresh);
            Map<String, Object> out = new LinkedHashMap<>(fresh);
            out.put("ok", true);
            out.put("merged", 0);
            return ResponseEntity.ok(out);
        }

        Map<Long, Map<String, Object>> byId = StudyRoadmapDao.itemIndexById();
        Map<String, Map<String, Object>> byKey = StudyRoadmapDao.itemIndexByCompositeKey();

        List<Map<String, Object>> existingRows = StudyRoadmapDao.listUserProgress(uid);
        Map<Long, Map<String, Object>> existingByItem = new LinkedHashMap<>();
        for (Map<String, Object> row : existingRows) {
            existingByItem.put(((Number) row.get("item_id")).longValue(), row);
        }

        int mergedCount = 0;
        int limit = Math.min(incoming.size(), 500);
        for (int i = 0; i < limit; i++) {
            if (!(incoming.get(i) instanceof Map<?, ?> mRaw)) continue;
            Map<String, Object> m = (Map<String, Object>) mRaw;

            Map<String, Object> targetItem = null;
            long reqItemId = toLong(m.get("item_id"), toLong(m.get("itemId"), 0));
            if (reqItemId > 0) {
                targetItem = byId.get(reqItemId);
            }
            if (targetItem == null) {
                String modCode = trim(m.get("module_code"), 64);
                String itemKey = trim(m.get("item_key"), 120);
                if (!modCode.isEmpty() && !itemKey.isEmpty()) {
                    targetItem = byKey.get(modCode + ":" + itemKey);
                }
            }
            if (targetItem == null) continue;

            long itemId = ((Number) targetItem.get("id")).longValue();
            long moduleId = ((Number) targetItem.get("module_id")).longValue();
            int localStatus = Math.max(0, Math.min(2, toInt(m.get("status"), 0)));
            String localNote = trim(m.get("note"), 500);
            if (localStatus == 0 && localNote.isEmpty()) continue;

            Map<String, Object> prev = existingByItem.get(itemId);
            int prevStatus = prev == null ? 0 : ((Number) prev.get("status")).intValue();
            String prevNote = prev == null || prev.get("note") == null ? "" : String.valueOf(prev.get("note"));

            int finalStatus = Math.max(prevStatus, localStatus);
            String finalNote = !prevNote.isEmpty() ? prevNote : localNote;

            if (prev == null || finalStatus != prevStatus || !finalNote.equals(prevNote)) {
                StudyRoadmapDao.upsertUserProgress(uid, moduleId, itemId, finalStatus, finalNote);
                mergedCount++;
            }
        }

        Map<String, Object> fresh = buildUserProgressPayload(uid);
        cache.putUserProgress(uid, fresh);

        Map<String, Object> out = new LinkedHashMap<>(fresh);
        out.put("ok", true);
        out.put("merged", mergedCount);
        return ResponseEntity.ok(out);
    }

    @DeleteMapping("/progress/{moduleId}")
    public ResponseEntity<Map<String, Object>> resetModuleProgress(HttpServletRequest request,
                                                                   @PathVariable long moduleId) {
        Map<String, Object> u = CAuthUtil.user(request);
        if (u == null) return CAuthUtil.unauth();
        long uid = CAuthUtil.userId(u);

        StudyRoadmapDao.deleteUserModuleProgress(uid, moduleId);
        Map<String, Object> fresh = buildUserProgressPayload(uid);
        cache.putUserProgress(uid, fresh);

        Map<String, Object> out = new LinkedHashMap<>(fresh);
        out.put("ok", true);
        return ResponseEntity.ok(out);
    }

    // ======================== 编程语言二级目录双轨进度（v2 文档） ========================

    @GetMapping("/lang-progress")
    public ResponseEntity<Map<String, Object>> getLangProgress(HttpServletRequest request) {
        Map<String, Object> u = CAuthUtil.user(request);
        if (u == null) return CAuthUtil.unauth();
        long uid = CAuthUtil.userId(u);

        Map<String, Object> cached = cache.getLangProgress(uid);
        if (cached != null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("progress", normalizeLangDoc(cached));
            out.put("source", "redis");
            return ResponseEntity.ok(out);
        }

        Map<String, Object> doc = loadLangDocFromDb(uid);
        cache.putLangProgress(uid, doc);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("progress", doc);
        out.put("source", "mysql");
        return ResponseEntity.ok(out);
    }

    @PutMapping("/lang-progress")
    public ResponseEntity<Map<String, Object>> saveLangProgress(HttpServletRequest request,
                                                                @RequestBody Map<String, Object> body) {
        Map<String, Object> u = CAuthUtil.user(request);
        if (u == null) return CAuthUtil.unauth();
        long uid = CAuthUtil.userId(u);

        Object rawDoc = body.containsKey("progress") ? body.get("progress") : body;
        Map<String, Object> doc = normalizeLangDoc(rawDoc);
        persistLangDoc(uid, doc);
        cache.putLangProgress(uid, doc);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("progress", doc);
        out.put("source", "redis");
        return ResponseEntity.ok(out);
    }

    /**
     * 游客登录后静默按并集合并编程语言进度：
     * <ul>
     *   <li>{@code d[lessonId]}：逐题位取并集（云端已答保留云端，云端为 null/缺位则采用本地作答）；</li>
     *   <li>{@code last[trackCode]}：云端已有保留云端，云端缺失则采用本地最近学习课时。</li>
     * </ul>
     */
    @PostMapping("/lang-progress/merge")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> mergeLangProgress(HttpServletRequest request,
                                                                 @RequestBody Map<String, Object> body) {
        Map<String, Object> u = CAuthUtil.user(request);
        if (u == null) return CAuthUtil.unauth();
        long uid = CAuthUtil.userId(u);

        Object rawIncoming = body.containsKey("progress") ? body.get("progress") : body;
        Map<String, Object> localDoc = normalizeLangDoc(rawIncoming);
        Map<String, Object> cloudDoc = loadLangDocFromDb(uid);

        Map<String, List<Integer>> cloudD = (Map<String, List<Integer>>) cloudDoc.get("d");
        Map<String, List<Integer>> localD = (Map<String, List<Integer>>) localDoc.get("d");
        Map<String, String> cloudLast = (Map<String, String>) cloudDoc.get("last");
        Map<String, String> localLast = (Map<String, String>) localDoc.get("last");

        int mergedLessons = 0;
        for (Map.Entry<String, List<Integer>> e : localD.entrySet()) {
            String lessonId = e.getKey();
            List<Integer> locSel = e.getValue();
            List<Integer> cldSel = cloudD.get(lessonId);
            if (cldSel == null || cldSel.isEmpty()) {
                cloudD.put(lessonId, new ArrayList<>(locSel));
                mergedLessons++;
                continue;
            }
            int maxLen = Math.max(cldSel.size(), locSel.size());
            List<Integer> combined = new ArrayList<>(maxLen);
            boolean changed = false;
            for (int i = 0; i < maxLen; i++) {
                Integer cv = i < cldSel.size() ? cldSel.get(i) : null;
                Integer lv = i < locSel.size() ? locSel.get(i) : null;
                if (cv != null) {
                    combined.add(cv);
                } else if (lv != null) {
                    combined.add(lv);
                    changed = true;
                } else {
                    combined.add(null);
                }
            }
            trimTrailingNulls(combined);
            if (changed) {
                cloudD.put(lessonId, combined);
                mergedLessons++;
            }
        }

        int mergedLast = 0;
        for (Map.Entry<String, String> e : localLast.entrySet()) {
            if (!cloudLast.containsKey(e.getKey())) {
                cloudLast.put(e.getKey(), e.getValue());
                mergedLast++;
            }
        }

        if (mergedLessons > 0 || mergedLast > 0) {
            persistLangDoc(uid, cloudDoc);
        }
        cache.putLangProgress(uid, cloudDoc);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("merged", mergedLessons + mergedLast);
        out.put("progress", cloudDoc);
        out.put("source", "redis");
        return ResponseEntity.ok(out);
    }

    @DeleteMapping("/lang-progress")
    public ResponseEntity<Map<String, Object>> resetLangProgress(HttpServletRequest request) {
        Map<String, Object> u = CAuthUtil.user(request);
        if (u == null) return CAuthUtil.unauth();
        long uid = CAuthUtil.userId(u);

        StudyRoadmapDao.deleteLangProgress(uid);
        Map<String, Object> emptyDoc = emptyLangDoc();
        cache.putLangProgress(uid, emptyDoc);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("progress", emptyDoc);
        return ResponseEntity.ok(out);
    }

    private Map<String, Object> loadLangDocFromDb(long uid) {
        String raw = StudyRoadmapDao.findLangProgressJson(uid);
        if (raw == null || raw.isEmpty()) return emptyLangDoc();
        try {
            Map<String, Object> parsed = JsonUtil.MAPPER.readValue(raw, new TypeReference<>() {});
            return normalizeLangDoc(parsed);
        } catch (Exception e) {
            return emptyLangDoc();
        }
    }

    private void persistLangDoc(long uid, Map<String, Object> doc) {
        try {
            String json = JsonUtil.MAPPER.writeValueAsString(doc);
            StudyRoadmapDao.upsertLangProgressJson(uid, json);
        } catch (Exception e) {
            throw new RuntimeException("序列化编程语言学习进度失败", e);
        }
    }

    private static Map<String, Object> emptyLangDoc() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("v", 2);
        doc.put("d", new LinkedHashMap<String, List<Integer>>());
        doc.put("last", new LinkedHashMap<String, String>());
        return doc;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeLangDoc(Object raw) {
        Map<String, Object> out = emptyLangDoc();
        if (!(raw instanceof Map<?, ?> m)) return out;
        if (toInt(m.get("v"), 0) != 2) return out;

        Map<String, List<Integer>> dOut = (Map<String, List<Integer>>) out.get("d");
        Object rawD = m.get("d");
        if (rawD instanceof Map<?, ?> dm) {
            int lessonCount = 0;
            for (Map.Entry<?, ?> e : dm.entrySet()) {
                if (++lessonCount > 600) break;
                String lessonId = trim(e.getKey(), 80);
                if (lessonId.isEmpty() || !(e.getValue() instanceof List<?> arr)) continue;
                List<Integer> sel = new ArrayList<>();
                int maxQ = Math.min(arr.size(), 50);
                boolean hasAny = false;
                for (int i = 0; i < maxQ; i++) {
                    Object v = arr.get(i);
                    if (v == null || "".equals(String.valueOf(v).trim())) {
                        sel.add(null);
                    } else {
                        int opt = toInt(v, -1);
                        if (opt >= 0 && opt <= 20) {
                            sel.add(opt);
                            hasAny = true;
                        } else {
                            sel.add(null);
                        }
                    }
                }
                trimTrailingNulls(sel);
                if (hasAny && !sel.isEmpty()) {
                    dOut.put(lessonId, sel);
                }
            }
        }

        Map<String, String> lastOut = (Map<String, String>) out.get("last");
        Object rawLast = m.get("last");
        if (rawLast instanceof Map<?, ?> lm) {
            int count = 0;
            for (Map.Entry<?, ?> e : lm.entrySet()) {
                if (++count > 60) break;
                String code = trim(e.getKey(), 64);
                String lid = trim(e.getValue(), 80);
                if (!code.isEmpty() && !lid.isEmpty()) {
                    lastOut.put(code, lid);
                }
            }
        }
        return out;
    }

    private static void trimTrailingNulls(List<Integer> list) {
        while (!list.isEmpty() && list.get(list.size() - 1) == null) {
            list.remove(list.size() - 1);
        }
    }

    private Map<String, Object> buildUserProgressPayload(long uid) {
        List<Map<String, Object>> rows = StudyRoadmapDao.listUserProgress(uid);
        Map<String, Object> itemsMap = new LinkedHashMap<>();
        int doneCount = 0;
        int learningCount = 0;
        Map<String, Object> recent = null;

        for (Map<String, Object> row : rows) {
            long itemId = ((Number) row.get("item_id")).longValue();
            int status = ((Number) row.get("status")).intValue();
            String note = row.get("note") == null ? "" : String.valueOf(row.get("note"));
            String updatedAt = row.get("updated_at") == null ? "" : String.valueOf(row.get("updated_at"));
            String moduleCode = row.get("module_code") == null ? "" : String.valueOf(row.get("module_code"));
            String itemKey = row.get("item_key") == null ? "" : String.valueOf(row.get("item_key"));

            if (status == 2) doneCount++;
            else if (status == 1) learningCount++;

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("item_id", itemId);
            entry.put("module_id", ((Number) row.get("module_id")).longValue());
            entry.put("module_code", moduleCode);
            entry.put("item_key", itemKey);
            entry.put("status", status);
            entry.put("note", note);
            entry.put("updated_at", updatedAt);
            itemsMap.put(String.valueOf(itemId), entry);

            if (recent == null && status > 0 && !moduleCode.isEmpty()) {
                recent = entry;
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("items", itemsMap);
        payload.put("done_count", doneCount);
        payload.put("learning_count", learningCount);
        payload.put("recent", recent);
        return payload;
    }

    private static String etagOf(Object payload) {
        try {
            byte[] bytes = JsonUtil.MAPPER.writeValueAsBytes(payload);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder("\"");
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            sb.append('"');
            return sb.toString();
        } catch (Exception e) {
            return "\"0\"";
        }
    }

    private static ResponseEntity<Map<String, Object>> bad(String msg) {
        return ResponseEntity.badRequest().body(Map.of("error", msg));
    }

    private static String trim(Object o, int max) {
        if (o == null) return "";
        String s = String.valueOf(o).trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static int toInt(Object o, int def) {
        if (o instanceof Number n) return n.intValue();
        if (o == null) return def;
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long toLong(Object o, long def) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return def;
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
