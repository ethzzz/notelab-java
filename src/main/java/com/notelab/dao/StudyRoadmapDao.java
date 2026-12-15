package com.notelab.dao;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 学习路线配置、统一正文内容与 C 端用户进度持久层（MySQL）。
 *
 * <p>四张表：
 * <ul>
 *   <li>{@code study_modules}：学习模块（支持 {@code module_kind='roadmap'|'language'}）；</li>
 *   <li>{@code study_items}：模块内的阶段与章节（目录轻查询不含大正文，单节详情按需读取）；</li>
 *   <li>{@code c_study_progress}：C 端登录用户的逐章学习状态（0/1/2）与笔记；</li>
 *   <li>{@code c_lang_progress}：C 端编程语言随堂测验与最近课时进度（v2 文档）。</li>
 * </ul>
 */
public final class StudyRoadmapDao {

    private StudyRoadmapDao() {}

    // ======================== 模块 CRUD ========================

    public static List<Map<String, Object>> listModules(boolean onlyEnabled) {
        String sql = onlyEnabled
                ? "SELECT id, code, title, group_name, module_kind, runner, icon, accent_color, description, overview_url, sort_order, enabled, created_at, updated_at "
                  + "FROM study_modules WHERE enabled = 1 ORDER BY sort_order ASC, id ASC"
                : "SELECT id, code, title, group_name, module_kind, runner, icon, accent_color, description, overview_url, sort_order, enabled, created_at, updated_at "
                  + "FROM study_modules ORDER BY sort_order ASC, id ASC";
        return Db.queryAll(sql);
    }

    public static Map<String, Object> findModuleById(long id) {
        return Db.queryOne(
                "SELECT id, code, title, group_name, module_kind, runner, icon, accent_color, description, overview_url, sort_order, enabled, created_at, updated_at "
                        + "FROM study_modules WHERE id = ?",
                id);
    }

    public static Map<String, Object> findModuleByCode(String code) {
        return Db.queryOne(
                "SELECT id, code, title, group_name, module_kind, runner, icon, accent_color, description, overview_url, sort_order, enabled, created_at, updated_at "
                        + "FROM study_modules WHERE code = ?",
                code);
    }

    public static long createModule(String code, String title, String groupName, String icon,
                                    String accentColor, String description, String overviewUrl,
                                    int sortOrder, boolean enabled) {
        return createModule(code, title, groupName, "roadmap", "none", icon, accentColor, description, overviewUrl, sortOrder, enabled);
    }

    public static long createModule(String code, String title, String groupName, String moduleKind, String runner,
                                    String icon, String accentColor, String description, String overviewUrl,
                                    int sortOrder, boolean enabled) {
        return Db.execInsert(
                "INSERT INTO study_modules (code, title, group_name, module_kind, runner, icon, accent_color, description, overview_url, sort_order, enabled) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                code, title, groupName, moduleKind, runner, icon, accentColor, description, overviewUrl, sortOrder, enabled ? 1 : 0);
    }

    public static int updateModule(long id, String code, String title, String groupName, String moduleKind, String runner,
                                   String icon, String accentColor, String description, String overviewUrl,
                                   int sortOrder, boolean enabled) {
        return Db.execCount(
                "UPDATE study_modules SET code=?, title=?, group_name=?, module_kind=?, runner=?, icon=?, accent_color=?, description=?, overview_url=?, sort_order=?, enabled=? "
                        + "WHERE id=?",
                code, title, groupName, moduleKind, runner, icon, accentColor, description, overviewUrl, sortOrder, enabled ? 1 : 0, id);
    }

    public static int deleteModule(long id) {
        Db.exec("DELETE FROM c_study_progress WHERE module_id = ?", id);
        Db.exec("DELETE FROM study_items WHERE module_id = ?", id);
        return Db.execCount("DELETE FROM study_modules WHERE id = ?", id);
    }

    // ======================== 章节 CRUD（目录轻查询 + 单节全量查询） ========================

    private static final String ITEM_SUMMARY_COLS =
            "id, module_id, stage_name, item_key, title, article_url, est_minutes, sort_order, enabled, "
                    + "source_type, source_ref, code_lang, "
                    + "(CASE WHEN content_md IS NOT NULL AND CHAR_LENGTH(content_md) > 0 THEN 1 ELSE 0 END) AS has_content, "
                    + "(CASE WHEN code_sample IS NOT NULL AND CHAR_LENGTH(code_sample) > 0 THEN 1 ELSE 0 END) AS has_code, "
                    + "(CASE WHEN quiz_json IS NOT NULL AND CHAR_LENGTH(quiz_json) > 2 THEN 1 ELSE 0 END) AS has_quiz, "
                    + "created_at, updated_at";

    public static List<Map<String, Object>> listItemsByModule(long moduleId, boolean onlyEnabled) {
        String sql = onlyEnabled
                ? "SELECT " + ITEM_SUMMARY_COLS + " FROM study_items WHERE module_id = ? AND enabled = 1 ORDER BY sort_order ASC, id ASC"
                : "SELECT " + ITEM_SUMMARY_COLS + " FROM study_items WHERE module_id = ? ORDER BY sort_order ASC, id ASC";
        return Db.queryAll(sql, moduleId);
    }

    public static List<Map<String, Object>> listAllItems(boolean onlyEnabled) {
        String sql = onlyEnabled
                ? "SELECT " + ITEM_SUMMARY_COLS + " FROM study_items WHERE enabled = 1 ORDER BY module_id ASC, sort_order ASC, id ASC"
                : "SELECT " + ITEM_SUMMARY_COLS + " FROM study_items ORDER BY module_id ASC, sort_order ASC, id ASC";
        return Db.queryAll(sql);
    }

    public static Map<String, Object> findItemById(long id) {
        return Db.queryOne("SELECT " + ITEM_SUMMARY_COLS + " FROM study_items WHERE id = ?", id);
    }

    /** 单节完整详情（含正文 Markdown、示例代码、随堂测试 JSON + 所属模块元信息） */
    public static Map<String, Object> findItemDetailById(long id) {
        return Db.queryOne(
                "SELECT i.id, i.module_id, i.stage_name, i.item_key, i.title, i.article_url, i.est_minutes, "
                        + "i.sort_order, i.enabled, i.source_type, i.source_ref, i.content_md, i.code_sample, "
                        + "i.code_lang, i.quiz_json, i.updated_at, "
                        + "m.code AS module_code, m.title AS module_title, m.module_kind, m.runner, m.accent_color "
                        + "FROM study_items i JOIN study_modules m ON m.id = i.module_id WHERE i.id = ?",
                id);
    }

    public static Map<String, Object> findItemByModuleAndKey(long moduleId, String itemKey) {
        return Db.queryOne(
                "SELECT " + ITEM_SUMMARY_COLS + " FROM study_items WHERE module_id = ? AND item_key = ?",
                moduleId, itemKey);
    }

    public static long createItem(long moduleId, String stageName, String itemKey, String title,
                                  String articleUrl, int estMinutes, int sortOrder, boolean enabled) {
        return Db.execInsert(
                "INSERT INTO study_items (module_id, stage_name, item_key, title, article_url, est_minutes, sort_order, enabled) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                moduleId, stageName, itemKey, title, articleUrl, estMinutes, sortOrder, enabled ? 1 : 0);
    }

    public static int updateItem(long id, String stageName, String itemKey, String title,
                                 String articleUrl, int estMinutes, int sortOrder, boolean enabled) {
        return Db.execCount(
                "UPDATE study_items SET stage_name=?, item_key=?, title=?, article_url=?, est_minutes=?, sort_order=?, enabled=? "
                        + "WHERE id=?",
                stageName, itemKey, title, articleUrl, estMinutes, sortOrder, enabled ? 1 : 0, id);
    }

    public static void updateItemContent(long id, String sourceType, String sourceRef,
                                         String contentMd, String codeSample, String codeLang, String quizJson) {
        Db.exec(
                "UPDATE study_items SET source_type=?, source_ref=?, content_md=?, code_sample=?, code_lang=?, quiz_json=? WHERE id=?",
                sourceType, sourceRef, contentMd, codeSample, codeLang, quizJson, id);
    }

    /** 仅更新博客同步正文（保留 Admin 补充的随堂题与示例代码） */
    public static void updateItemBlogMarkdown(long id, String sourceRef, String contentMd) {
        Db.exec(
                "UPDATE study_items SET source_type='blog', source_ref=?, content_md=? WHERE id=?",
                sourceRef, contentMd, id);
    }

    public static int deleteItem(long id) {
        Db.exec("DELETE FROM c_study_progress WHERE item_id = ?", id);
        return Db.execCount("DELETE FROM study_items WHERE id = ?", id);
    }

    /** 组装轻量的「模块 → 章节摘要列表」树（不含正文大字段，供目录与侧栏极速渲染）。 */
    public static List<Map<String, Object>> loadCatalogTree(boolean onlyEnabled) {
        List<Map<String, Object>> modules = listModules(onlyEnabled);
        List<Map<String, Object>> allItems = listAllItems(onlyEnabled);

        Map<Long, List<Map<String, Object>>> byMod = new LinkedHashMap<>();
        for (Map<String, Object> item : allItems) {
            long mid = ((Number) item.get("module_id")).longValue();
            byMod.computeIfAbsent(mid, k -> new ArrayList<>()).add(item);
        }

        List<Map<String, Object>> result = new ArrayList<>(modules.size());
        for (Map<String, Object> mod : modules) {
            Map<String, Object> copy = new LinkedHashMap<>(mod);
            long mid = ((Number) mod.get("id")).longValue();
            List<Map<String, Object>> items = byMod.getOrDefault(mid, List.of());
            copy.put("items", items);
            copy.put("item_count", items.size());
            int totalMin = 0;
            int contentCount = 0;
            for (Map<String, Object> it : items) {
                Object m = it.get("est_minutes");
                if (m instanceof Number n) totalMin += n.intValue();
                Object hc = it.get("has_content");
                if (hc instanceof Number n && n.intValue() > 0) contentCount++;
            }
            copy.put("total_minutes", totalMin);
            copy.put("content_count", contentCount);
            result.add(copy);
        }
        return result;
    }

    // ======================== C 端用户进度 ========================

    public static List<Map<String, Object>> listUserProgress(long cUserId) {
        return Db.queryAll(
                "SELECT p.item_id, p.module_id, p.status, p.note, p.updated_at, m.code AS module_code, i.item_key "
                        + "FROM c_study_progress p "
                        + "LEFT JOIN study_modules m ON m.id = p.module_id "
                        + "LEFT JOIN study_items i ON i.id = p.item_id "
                        + "WHERE p.c_user_id = ? ORDER BY p.updated_at DESC",
                cUserId);
    }

    public static Map<String, Object> findUserItemProgress(long cUserId, long itemId) {
        return Db.queryOne(
                "SELECT id, c_user_id, module_id, item_id, status, note, updated_at "
                        + "FROM c_study_progress WHERE c_user_id = ? AND item_id = ?",
                cUserId, itemId);
    }

    public static void upsertUserProgress(long cUserId, long moduleId, long itemId, int status, String note) {
        Db.exec(
                "INSERT INTO c_study_progress (c_user_id, module_id, item_id, status, note) VALUES (?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE module_id = VALUES(module_id), status = VALUES(status), note = VALUES(note)",
                cUserId, moduleId, itemId, status, note);
    }

    public static int deleteUserModuleProgress(long cUserId, long moduleId) {
        return Db.execCount(
                "DELETE FROM c_study_progress WHERE c_user_id = ? AND module_id = ?",
                cUserId, moduleId);
    }

    public static Map<Long, Map<String, Object>> itemIndexById() {
        List<Map<String, Object>> rows = Db.queryAll(
                "SELECT i.id, i.module_id, i.item_key, m.code AS module_code "
                        + "FROM study_items i JOIN study_modules m ON m.id = i.module_id");
        Map<Long, Map<String, Object>> map = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            map.put(((Number) row.get("id")).longValue(), row);
        }
        return map;
    }

    public static Map<String, Map<String, Object>> itemIndexByCompositeKey() {
        List<Map<String, Object>> rows = Db.queryAll(
                "SELECT i.id, i.module_id, i.item_key, m.code AS module_code "
                        + "FROM study_items i JOIN study_modules m ON m.id = i.module_id");
        Map<String, Map<String, Object>> map = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String key = String.valueOf(row.get("module_code")) + ":" + String.valueOf(row.get("item_key"));
            map.put(key, row);
        }
        return map;
    }

    // ======================== C 端编程语言学习进度 ========================

    public static String findLangProgressJson(long cUserId) {
        Map<String, Object> row = Db.queryOne(
                "SELECT progress_json FROM c_lang_progress WHERE c_user_id = ?",
                cUserId);
        if (row == null || row.get("progress_json") == null) return null;
        return String.valueOf(row.get("progress_json"));
    }

    public static void upsertLangProgressJson(long cUserId, String json) {
        Db.exec(
                "INSERT INTO c_lang_progress (c_user_id, progress_json) VALUES (?, ?) "
                        + "ON DUPLICATE KEY UPDATE progress_json = VALUES(progress_json)",
                cUserId, json);
    }

    public static void deleteLangProgress(long cUserId) {
        Db.exec("DELETE FROM c_lang_progress WHERE c_user_id = ?", cUserId);
    }
}
