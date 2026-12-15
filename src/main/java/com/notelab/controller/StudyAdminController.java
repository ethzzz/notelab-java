package com.notelab.controller;

import com.notelab.dao.StudyRoadmapDao;
import com.notelab.service.StudyCacheService;
import com.notelab.service.StudyContentSyncService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * B 端学习路线模块与章节配置管理接口（/api/study-admin/**）。
 *
 * <p>写操作完成后自动失效 Redis 目录与单节缓存，保证 C 端立即看到最新配置与正文。
 */
@RestController
@RequestMapping("/api/study-admin")
public class StudyAdminController {

    private final StudyCacheService cache;
    private final StudyContentSyncService syncService;

    public StudyAdminController(StudyCacheService cache, StudyContentSyncService syncService) {
        this.cache = cache;
        this.syncService = syncService;
    }

    @GetMapping("/modules")
    public ResponseEntity<Map<String, Object>> listModules(HttpServletRequest request) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        List<Map<String, Object>> modules = StudyRoadmapDao.loadCatalogTree(false);
        return ResponseEntity.ok(Map.of(
                "modules", modules,
                "redis_ok", cache.ping()));
    }

    @PostMapping("/modules")
    public ResponseEntity<Map<String, Object>> createModule(HttpServletRequest request,
                                                            @RequestBody Map<String, Object> body) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        String code = trim(body.get("code"), 64);
        String title = trim(body.get("title"), 120);
        if (code.isEmpty() || !code.matches("^[a-z0-9][a-z0-9_-]{0,63}$")) {
            return bad("模块标识 code 仅支持小写字母、数字、连字符和下划线");
        }
        if (title.isEmpty()) return bad("模块标题不能为空");
        if (StudyRoadmapDao.findModuleByCode(code) != null) {
            return bad("模块标识已存在：" + code);
        }

        long id = StudyRoadmapDao.createModule(
                code,
                title,
                nonEmpty(trim(body.get("group_name"), 60), "后端与运维"),
                validKind(trim(body.get("module_kind"), 20)),
                nonEmpty(trim(body.get("runner"), 32), "none"),
                nonEmpty(trim(body.get("icon"), 24), "🧭"),
                nonEmpty(trim(body.get("accent_color"), 24), "#3b82f6"),
                trim(body.get("description"), 500),
                trim(body.get("overview_url"), 300),
                toInt(body.get("sort_order"), 0),
                toBool(body.get("enabled"), true));
        cache.evictCatalog();
        return ResponseEntity.ok(Map.of("ok", true, "id", id, "module", StudyRoadmapDao.findModuleById(id)));
    }

    @PutMapping("/modules/{id}")
    public ResponseEntity<Map<String, Object>> updateModule(HttpServletRequest request,
                                                            @PathVariable long id,
                                                            @RequestBody Map<String, Object> body) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        Map<String, Object> existing = StudyRoadmapDao.findModuleById(id);
        if (existing == null) return ResponseEntity.status(404).body(Map.of("error", "模块不存在"));

        String code = trim(body.get("code"), 64);
        String title = trim(body.get("title"), 120);
        if (code.isEmpty() || !code.matches("^[a-z0-9][a-z0-9_-]{0,63}$")) {
            return bad("模块标识 code 仅支持小写字母、数字、连字符和下划线");
        }
        if (title.isEmpty()) return bad("模块标题不能为空");

        Map<String, Object> dup = StudyRoadmapDao.findModuleByCode(code);
        if (dup != null && ((Number) dup.get("id")).longValue() != id) {
            return bad("模块标识已被占用：" + code);
        }

        String defaultKind = existing.get("module_kind") == null ? "roadmap" : String.valueOf(existing.get("module_kind"));
        String defaultRunner = existing.get("runner") == null ? "none" : String.valueOf(existing.get("runner"));

        StudyRoadmapDao.updateModule(
                id,
                code,
                title,
                nonEmpty(trim(body.get("group_name"), 60), "后端与运维"),
                body.containsKey("module_kind") ? validKind(trim(body.get("module_kind"), 20)) : defaultKind,
                body.containsKey("runner") ? nonEmpty(trim(body.get("runner"), 32), "none") : defaultRunner,
                nonEmpty(trim(body.get("icon"), 24), "🧭"),
                nonEmpty(trim(body.get("accent_color"), 24), "#3b82f6"),
                trim(body.get("description"), 500),
                trim(body.get("overview_url"), 300),
                toInt(body.get("sort_order"), 0),
                toBool(body.get("enabled"), true));
        cache.evictCatalog();
        return ResponseEntity.ok(Map.of("ok", true, "module", StudyRoadmapDao.findModuleById(id)));
    }

    @DeleteMapping("/modules/{id}")
    public ResponseEntity<Map<String, Object>> deleteModule(HttpServletRequest request,
                                                            @PathVariable long id) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        if (StudyRoadmapDao.deleteModule(id) == 0) {
            return ResponseEntity.status(404).body(Map.of("error", "模块不存在"));
        }
        cache.evictCatalog();
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/items/{id}")
    public ResponseEntity<Map<String, Object>> getItemDetail(HttpServletRequest request,
                                                             @PathVariable long id) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        Map<String, Object> detail = StudyRoadmapDao.findItemDetailById(id);
        if (detail == null) return ResponseEntity.status(404).body(Map.of("error", "章节不存在"));
        return ResponseEntity.ok(Map.of("item", detail));
    }

    @PostMapping("/modules/{moduleId}/items")
    public ResponseEntity<Map<String, Object>> createItem(HttpServletRequest request,
                                                          @PathVariable long moduleId,
                                                          @RequestBody Map<String, Object> body) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        if (StudyRoadmapDao.findModuleById(moduleId) == null) {
            return ResponseEntity.status(404).body(Map.of("error", "模块不存在"));
        }
        String title = trim(body.get("title"), 200);
        if (title.isEmpty()) return bad("章节标题不能为空");

        String itemKey = trim(body.get("item_key"), 120);
        if (itemKey.isEmpty()) {
            itemKey = "item-" + System.currentTimeMillis();
        }
        if (StudyRoadmapDao.findItemByModuleAndKey(moduleId, itemKey) != null) {
            return bad("该模块下章节标识已存在：" + itemKey);
        }

        long id = StudyRoadmapDao.createItem(
                moduleId,
                nonEmpty(trim(body.get("stage_name"), 100), "基础阶段"),
                itemKey,
                title,
                trim(body.get("article_url"), 400),
                Math.max(1, Math.min(600, toInt(body.get("est_minutes"), 25))),
                toInt(body.get("sort_order"), 0),
                toBool(body.get("enabled"), true));

        if (body.containsKey("content_md") || body.containsKey("code_sample") || body.containsKey("quiz_json")) {
            StudyRoadmapDao.updateItemContent(
                    id,
                    nonEmpty(trim(body.get("source_type"), 20), "admin"),
                    trim(body.get("source_ref"), 200),
                    rawStr(body.get("content_md")),
                    rawStr(body.get("code_sample")),
                    trim(body.get("code_lang"), 32),
                    nonEmpty(rawStr(body.get("quiz_json")), "[]"));
        }
        cache.evictCatalog();
        return ResponseEntity.ok(Map.of("ok", true, "id", id, "item", StudyRoadmapDao.findItemById(id)));
    }

    @PutMapping("/items/{id}")
    public ResponseEntity<Map<String, Object>> updateItem(HttpServletRequest request,
                                                          @PathVariable long id,
                                                          @RequestBody Map<String, Object> body) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        Map<String, Object> existing = StudyRoadmapDao.findItemDetailById(id);
        if (existing == null) return ResponseEntity.status(404).body(Map.of("error", "章节不存在"));
        long moduleId = ((Number) existing.get("module_id")).longValue();

        String title = trim(body.get("title"), 200);
        if (title.isEmpty()) return bad("章节标题不能为空");
        String itemKey = nonEmpty(trim(body.get("item_key"), 120), String.valueOf(existing.get("item_key")));

        Map<String, Object> dup = StudyRoadmapDao.findItemByModuleAndKey(moduleId, itemKey);
        if (dup != null && ((Number) dup.get("id")).longValue() != id) {
            return bad("该模块下章节标识已存在：" + itemKey);
        }

        StudyRoadmapDao.updateItem(
                id,
                nonEmpty(trim(body.get("stage_name"), 100), "基础阶段"),
                itemKey,
                title,
                trim(body.get("article_url"), 400),
                Math.max(1, Math.min(600, toInt(body.get("est_minutes"), 25))),
                toInt(body.get("sort_order"), 0),
                toBool(body.get("enabled"), true));

        if (body.containsKey("content_md") || body.containsKey("code_sample")
                || body.containsKey("code_lang") || body.containsKey("quiz_json")) {
            String srcType = body.containsKey("source_type")
                    ? nonEmpty(trim(body.get("source_type"), 20), "admin")
                    : nonEmpty(rawStr(existing.get("source_type")), "admin");
            String srcRef = body.containsKey("source_ref")
                    ? trim(body.get("source_ref"), 200)
                    : rawStr(existing.get("source_ref"));
            String contentMd = body.containsKey("content_md")
                    ? rawStr(body.get("content_md"))
                    : rawStr(existing.get("content_md"));
            String codeSample = body.containsKey("code_sample")
                    ? rawStr(body.get("code_sample"))
                    : rawStr(existing.get("code_sample"));
            String codeLang = body.containsKey("code_lang")
                    ? trim(body.get("code_lang"), 32)
                    : rawStr(existing.get("code_lang"));
            String quizJson = body.containsKey("quiz_json")
                    ? nonEmpty(rawStr(body.get("quiz_json")), "[]")
                    : nonEmpty(rawStr(existing.get("quiz_json")), "[]");
            StudyRoadmapDao.updateItemContent(id, srcType, srcRef, contentMd, codeSample, codeLang, quizJson);
        }

        cache.evictItemDetail(id);
        cache.evictCatalog();
        return ResponseEntity.ok(Map.of("ok", true, "item", StudyRoadmapDao.findItemById(id)));
    }

    @DeleteMapping("/items/{id}")
    public ResponseEntity<Map<String, Object>> deleteItem(HttpServletRequest request,
                                                          @PathVariable long id) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        if (StudyRoadmapDao.deleteItem(id) == 0) {
            return ResponseEntity.status(404).body(Map.of("error", "章节不存在"));
        }
        cache.evictItemDetail(id);
        cache.evictCatalog();
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 一键从服务器博客仓库同步 MDX 正文到 study_items.content_md（可按 module_id 限定单模块） */
    @PostMapping("/sync-blog")
    public ResponseEntity<Map<String, Object>> syncBlogContent(HttpServletRequest request,
                                                               @RequestBody(required = false) Map<String, Object> body) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        Long moduleId = null;
        if (body != null && body.get("module_id") instanceof Number n && n.longValue() > 0) {
            moduleId = n.longValue();
        }
        try {
            return ResponseEntity.ok(syncService.syncFromBlog(moduleId));
        } catch (IllegalStateException e) {
            return bad(e.getMessage());
        }
    }

    /** 一键将 notelab-b/src/content/learning/*.json 全部编程语言课程迁入统一内容表 */
    @PostMapping("/migrate-languages")
    public ResponseEntity<Map<String, Object>> migrateLegacyLanguages(HttpServletRequest request) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        try {
            return ResponseEntity.ok(syncService.migrateLegacyLanguages());
        } catch (IllegalStateException e) {
            return bad(e.getMessage());
        }
    }

    /**
     * 批量导入学习模块与章节（按 code / item_key 幂等 upsert，保留历史学习进度 id）。
     *
     * <p>支持传入 {@code {"modules": [ { code, title, group_name, icon, accent_color, description, overview_url, sort_order, items: [...] } ]}}
     * 或单个模块对象。
     */
    @PostMapping("/import")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> importModules(HttpServletRequest request,
                                                             @RequestBody Map<String, Object> body) {
        if (AuthUtil.user(request) == null) return AuthUtil.unauth();
        List<Map<String, Object>> list = new ArrayList<>();
        Object rawModules = body.get("modules");
        if (rawModules instanceof List<?> arr) {
            for (Object item : arr) {
                if (item instanceof Map<?, ?> m) list.add((Map<String, Object>) m);
            }
        } else if (body.containsKey("code")) {
            list.add(body);
        }
        if (list.isEmpty()) return bad("请提供有效的 modules 数组或单个模块对象");
        if (list.size() > 30) return bad("单次最多导入 30 个模块");

        int importedModules = 0;
        int importedItems = 0;
        for (int mi = 0; mi < list.size(); mi++) {
            Map<String, Object> m = list.get(mi);
            String code = trim(m.get("code"), 64);
            String title = trim(m.get("title"), 120);
            if (code.isEmpty() || !code.matches("^[a-z0-9][a-z0-9_-]{0,63}$") || title.isEmpty()) {
                return bad("第 " + (mi + 1) + " 个模块缺少合法 code 或 title");
            }
            String groupName = nonEmpty(trim(m.get("group_name"), 60), "后端与运维");
            String moduleKind = validKind(trim(m.get("module_kind"), 20));
            String runner = nonEmpty(trim(m.get("runner"), 32), "none");
            String icon = nonEmpty(trim(m.get("icon"), 24), "🧭");
            String accentColor = nonEmpty(trim(m.get("accent_color"), 24), "#3b82f6");
            String description = trim(m.get("description"), 500);
            String overviewUrl = trim(m.get("overview_url"), 300);
            int sortOrder = toInt(m.get("sort_order"), (mi + 1) * 10);
            boolean enabled = toBool(m.get("enabled"), true);

            Map<String, Object> existingMod = StudyRoadmapDao.findModuleByCode(code);
            long moduleId;
            if (existingMod == null) {
                moduleId = StudyRoadmapDao.createModule(code, title, groupName, moduleKind, runner, icon, accentColor, description, overviewUrl, sortOrder, enabled);
            } else {
                moduleId = ((Number) existingMod.get("id")).longValue();
                StudyRoadmapDao.updateModule(moduleId, code, title, groupName, moduleKind, runner, icon, accentColor, description, overviewUrl, sortOrder, enabled);
            }
            importedModules++;

            Object rawItems = m.get("items");
            if (rawItems instanceof List<?> items) {
                for (int ii = 0; ii < items.size(); ii++) {
                    if (!(items.get(ii) instanceof Map<?, ?> imRaw)) continue;
                    Map<String, Object> im = (Map<String, Object>) imRaw;
                    String itemTitle = trim(im.get("title"), 200);
                    if (itemTitle.isEmpty()) continue;
                    String itemKey = nonEmpty(trim(im.get("item_key"), 120), code + "-" + String.format("%02d", ii + 1));
                    String stageName = nonEmpty(trim(im.get("stage_name"), 100), "基础阶段");
                    String articleUrl = trim(im.get("article_url"), 400);
                    int estMinutes = Math.max(1, Math.min(600, toInt(im.get("est_minutes"), 25)));
                    int itemSort = toInt(im.get("sort_order"), (ii + 1) * 10);
                    boolean itemEnabled = toBool(im.get("enabled"), true);

                    Map<String, Object> existingItem = StudyRoadmapDao.findItemByModuleAndKey(moduleId, itemKey);
                    if (existingItem == null) {
                        StudyRoadmapDao.createItem(moduleId, stageName, itemKey, itemTitle, articleUrl, estMinutes, itemSort, itemEnabled);
                    } else {
                        long itemId = ((Number) existingItem.get("id")).longValue();
                        StudyRoadmapDao.updateItem(itemId, stageName, itemKey, itemTitle, articleUrl, estMinutes, itemSort, itemEnabled);
                    }
                    importedItems++;
                }
            }
        }
        cache.evictCatalog();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("imported_modules", importedModules);
        res.put("imported_items", importedItems);
        return ResponseEntity.ok(res);
    }

    private static ResponseEntity<Map<String, Object>> bad(String msg) {
        return ResponseEntity.badRequest().body(Map.of("error", msg));
    }

    private static String trim(Object o, int max) {
        if (o == null) return "";
        String s = String.valueOf(o).trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static String rawStr(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String validKind(String k) {
        return "language".equalsIgnoreCase(k) ? "language" : "roadmap";
    }

    private static String nonEmpty(String v, String def) {
        return v == null || v.isEmpty() ? def : v;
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

    private static boolean toBool(Object o, boolean def) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        if (o == null) return def;
        String s = String.valueOf(o).trim().toLowerCase();
        if ("true".equals(s) || "1".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s)) return false;
        return def;
    }
}
