package com.notelab.dao;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 学习路线配置与 C 端用户进度持久层（MySQL）。
 *
 * <p>三张表：
 * <ul>
 *   <li>{@code study_modules}：B 端配置的学习模块（如 Go、Java、React、Docker 等）；</li>
 *   <li>{@code study_items}：模块内的阶段与章节（带博客原文链接、预计分钟数）；</li>
 *   <li>{@code c_study_progress}：C 端登录用户的逐章学习状态（0 未开始 / 1 学习中 / 2 已完成）与笔记。</li>
 * </ul>
 */
public final class StudyRoadmapDao {

    private StudyRoadmapDao() {}

    // ======================== 模块 CRUD ========================

    public static List<Map<String, Object>> listModules(boolean onlyEnabled) {
        String sql = onlyEnabled
                ? "SELECT id, code, title, group_name, icon, accent_color, description, overview_url, sort_order, enabled, created_at, updated_at "
                  + "FROM study_modules WHERE enabled = 1 ORDER BY sort_order ASC, id ASC"
                : "SELECT id, code, title, group_name, icon, accent_color, description, overview_url, sort_order, enabled, created_at, updated_at "
                  + "FROM study_modules ORDER BY sort_order ASC, id ASC";
        return Db.queryAll(sql);
    }

    public static Map<String, Object> findModuleById(long id) {
        return Db.queryOne(
                "SELECT id, code, title, group_name, icon, accent_color, description, overview_url, sort_order, enabled, created_at, updated_at "
                        + "FROM study_modules WHERE id = ?",
                id);
    }

    public static Map<String, Object> findModuleByCode(String code) {
        return Db.queryOne(
                "SELECT id, code, title, group_name, icon, accent_color, description, overview_url, sort_order, enabled, created_at, updated_at "
                        + "FROM study_modules WHERE code = ?",
                code);
    }

    public static long createModule(String code, String title, String groupName, String icon,
                                    String accentColor, String description, String overviewUrl,
                                    int sortOrder, boolean enabled) {
        return Db.execInsert(
                "INSERT INTO study_modules (code, title, group_name, icon, accent_color, description, overview_url, sort_order, enabled) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                code, title, groupName, icon, accentColor, description, overviewUrl, sortOrder, enabled ? 1 : 0);
    }

    public static int updateModule(long id, String code, String title, String groupName, String icon,
                                   String accentColor, String description, String overviewUrl,
                                   int sortOrder, boolean enabled) {
        return Db.execCount(
                "UPDATE study_modules SET code=?, title=?, group_name=?, icon=?, accent_color=?, description=?, overview_url=?, sort_order=?, enabled=? "
                        + "WHERE id=?",
                code, title, groupName, icon, accentColor, description, overviewUrl, sortOrder, enabled ? 1 : 0, id);
    }

    public static int deleteModule(long id) {
        Db.exec("DELETE FROM c_study_progress WHERE module_id = ?", id);
        Db.exec("DELETE FROM study_items WHERE module_id = ?", id);
        return Db.execCount("DELETE FROM study_modules WHERE id = ?", id);
    }

    // ======================== 章节 CRUD ========================

    public static List<Map<String, Object>> listItemsByModule(long moduleId, boolean onlyEnabled) {
        String sql = onlyEnabled
                ? "SELECT id, module_id, stage_name, item_key, title, article_url, est_minutes, sort_order, enabled, created_at, updated_at "
                  + "FROM study_items WHERE module_id = ? AND enabled = 1 ORDER BY sort_order ASC, id ASC"
                : "SELECT id, module_id, stage_name, item_key, title, article_url, est_minutes, sort_order, enabled, created_at, updated_at "
                  + "FROM study_items WHERE module_id = ? ORDER BY sort_order ASC, id ASC";
        return Db.queryAll(sql, moduleId);
    }

    public static List<Map<String, Object>> listAllItems(boolean onlyEnabled) {
        String sql = onlyEnabled
                ? "SELECT id, module_id, stage_name, item_key, title, article_url, est_minutes, sort_order, enabled, created_at, updated_at "
                  + "FROM study_items WHERE enabled = 1 ORDER BY module_id ASC, sort_order ASC, id ASC"
                : "SELECT id, module_id, stage_name, item_key, title, article_url, est_minutes, sort_order, enabled, created_at, updated_at "
                  + "FROM study_items ORDER BY module_id ASC, sort_order ASC, id ASC";
        return Db.queryAll(sql);
    }

    public static Map<String, Object> findItemById(long id) {
        return Db.queryOne(
                "SELECT id, module_id, stage_name, item_key, title, article_url, est_minutes, sort_order, enabled "
                        + "FROM study_items WHERE id = ?",
                id);
    }

    public static Map<String, Object> findItemByModuleAndKey(long moduleId, String itemKey) {
        return Db.queryOne(
                "SELECT id, module_id, stage_name, item_key, title, article_url, est_minutes, sort_order, enabled "
                        + "FROM study_items WHERE module_id = ? AND item_key = ?",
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

    public static int deleteItem(long id) {
        Db.exec("DELETE FROM c_study_progress WHERE item_id = ?", id);
        return Db.execCount("DELETE FROM study_items WHERE id = ?", id);
    }

    /** 组装完整的「模块 → 章节列表」树，供公开目录与后台列表复用。 */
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
            for (Map<String, Object> it : items) {
                Object m = it.get("est_minutes");
                if (m instanceof Number n) totalMin += n.intValue();
            }
            copy.put("total_minutes", totalMin);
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

    /** 按 item_key 批量解析 (module_code, item_key) -> (item_id, module_id) 映射，供游客本地进度合并使用 */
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
