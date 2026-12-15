package com.notelab.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.notelab.common.AppConfig;
import com.notelab.common.JsonUtil;
import com.notelab.dao.StudyRoadmapDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 统一内容同步服务：
 * <ol>
 *   <li>从同机博客仓库（{@code BLOG_REPO_LOCAL}，默认 {@code /root/blog-src}）增量拉取 MDX 正文到 {@code study_items.content_md}；</li>
 *   <li>将历史文件型编程语言课程（{@code notelab-b/src/content/learning/*.json}）幂等迁入统一表（{@code module_kind='language'}）。</li>
 * </ol>
 */
@Service
public class StudyContentSyncService {

    private static final Logger log = LoggerFactory.getLogger(StudyContentSyncService.class);
    private static final Pattern BLOG_SLUG_PATTERN = Pattern.compile("/blog/posts/([a-zA-Z0-9_-]+)/?");
    private static final Pattern FRONTMATTER_PATTERN = Pattern.compile("^---\\r?\\n[\\s\\S]*?\\r?\\n---\\r?\\n?");

    private static final Map<String, String> LANG_COLORS = Map.ofEntries(
            Map.entry("go", "#00add8"),
            Map.entry("java", "#f97316"),
            Map.entry("javascript", "#f59e0b"),
            Map.entry("typescript", "#3178c6"),
            Map.entry("python", "#eab308"),
            Map.entry("rust", "#ea580c"),
            Map.entry("c", "#64748b"),
            Map.entry("lua", "#3b82f6"),
            Map.entry("sql", "#10b981"),
            Map.entry("agent-frontend", "#8b5cf6")
    );

    private final StudyCacheService cache;

    public StudyContentSyncService(StudyCacheService cache) {
        this.cache = cache;
    }

    /** 从博客仓库同步文章正文到 study_items.content_md（不覆盖 Admin 补充的随堂题与示例代码） */
    public Map<String, Object> syncFromBlog(Long moduleId) {
        Path blogRoot = Paths.get(AppConfig.get("BLOG_REPO_LOCAL", "/root/blog-src"));
        Path postsDir = blogRoot.resolve("src/content/posts");
        if (!Files.isDirectory(postsDir)) {
            throw new IllegalStateException("博客文章目录不存在：" + postsDir);
        }

        List<Map<String, Object>> items = moduleId != null
                ? StudyRoadmapDao.listItemsByModule(moduleId, false)
                : StudyRoadmapDao.listAllItems(false);

        int synced = 0;
        int skipped = 0;
        List<String> missing = new ArrayList<>();

        for (Map<String, Object> it : items) {
            long id = ((Number) it.get("id")).longValue();
            String sourceType = str(it.get("source_type"));
            String sourceRef = str(it.get("source_ref"));
            String url = str(it.get("article_url"));
            String slug = "blog".equals(sourceType) && !sourceRef.isEmpty()
                    ? sourceRef
                    : extractBlogSlug(url);
            if (slug.isEmpty()) {
                skipped++;
                continue;
            }

            Path file = resolvePostFile(postsDir, slug);
            if (file == null) {
                if (missing.size() < 20) missing.add(slug);
                continue;
            }

            try {
                String raw = Files.readString(file, StandardCharsets.UTF_8);
                String md = cleanBlogMdx(raw);
                StudyRoadmapDao.updateItemBlogMarkdown(id, slug, md);
                cache.evictItemDetail(id);
                synced++;
            } catch (IOException e) {
                log.warn("读取博客文章失败 {}: {}", file, e.getMessage());
                if (missing.size() < 20) missing.add(slug);
            }
        }

        cache.evictCatalog();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("synced", synced);
        res.put("skipped", skipped);
        res.put("missing", missing);
        res.put("posts_dir", postsDir.toString());
        return res;
    }

    /** 将 notelab-b/src/content/learning/*.json 全部编程语言课程幂等迁入 study_modules + study_items */
    public Map<String, Object> migrateLegacyLanguages() {
        Path dir = Paths.get(AppConfig.learningContentDir());
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("编程语言课程目录不存在：" + dir);
        }

        List<Path> jsonFiles = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(jsonFiles::add);
        } catch (IOException e) {
            throw new IllegalStateException("扫描课程目录失败：" + e.getMessage(), e);
        }

        int migratedModules = 0;
        int migratedItems = 0;
        int modOrder = 200;

        for (Path file : jsonFiles) {
            try {
                String raw = Files.readString(file, StandardCharsets.UTF_8);
                JsonNode root = JsonUtil.MAPPER.readTree(raw);
                String rawCode = root.path("code").asText("").trim();
                String name = root.path("name").asText("").trim();
                if (rawCode.isEmpty() || name.isEmpty()) continue;

                // 用 lang- 前缀彻底避免与系统路线 code（如 java / python / typescript）碰撞
                String modCode = rawCode.startsWith("lang-") ? rawCode : "lang-" + rawCode;
                String icon = nonEmpty(root.path("icon").asText("").trim(), "💻");
                String desc = root.path("desc").asText("").trim();
                String runner = nonEmpty(root.path("runner").asText("").trim(), "none");
                String color = LANG_COLORS.getOrDefault(rawCode, "#6366f1");
                modOrder += 10;

                Map<String, Object> existingMod = StudyRoadmapDao.findModuleByCode(modCode);
                long moduleId;
                if (existingMod == null) {
                    moduleId = StudyRoadmapDao.createModule(
                            modCode, name, "编程语言", "language", runner, icon, color, desc, "", modOrder, true);
                } else {
                    moduleId = ((Number) existingMod.get("id")).longValue();
                    StudyRoadmapDao.updateModule(
                            moduleId, modCode, name, "编程语言", "language", runner, icon, color, desc,
                            str(existingMod.get("overview_url")), modOrder, true);
                }
                migratedModules++;

                JsonNode stages = root.path("stages");
                int sortIdx = 0;
                if (stages.isArray()) {
                    for (JsonNode st : stages) {
                        String stageName = nonEmpty(st.path("name").asText("").trim(), "基础阶段");
                        JsonNode lessons = st.path("lessons");
                        if (!lessons.isArray()) continue;
                        for (JsonNode l : lessons) {
                            String lessonId = l.path("id").asText("").trim();
                            String title = l.path("title").asText("").trim();
                            if (lessonId.isEmpty() || title.isEmpty()) continue;
                            sortIdx++;

                            int minutes = Math.max(5, Math.min(300, l.path("minutes").asInt(25)));
                            String content = l.path("content").asText("");
                            String codeSample = l.path("code").asText("");
                            String codeLang = l.path("lang").asText(rawCode).trim();
                            JsonNode quizNode = l.path("quiz");
                            String quizJson = quizNode.isArray() && !quizNode.isEmpty()
                                    ? JsonUtil.MAPPER.writeValueAsString(quizNode)
                                    : "[]";

                            Map<String, Object> existingItem = StudyRoadmapDao.findItemByModuleAndKey(moduleId, lessonId);
                            long itemId;
                            if (existingItem == null) {
                                itemId = StudyRoadmapDao.createItem(
                                        moduleId, stageName, lessonId, title, "", minutes, sortIdx * 10, true);
                            } else {
                                itemId = ((Number) existingItem.get("id")).longValue();
                                StudyRoadmapDao.updateItem(
                                        itemId, stageName, lessonId, title, str(existingItem.get("article_url")),
                                        minutes, sortIdx * 10, true);
                            }
                            StudyRoadmapDao.updateItemContent(
                                    itemId, "legacy", file.getFileName().toString(),
                                    content, codeSample, codeLang, quizJson);
                            cache.evictItemDetail(itemId);
                            migratedItems++;
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("迁移课程文件失败 {}: {}", file.getFileName(), e.getMessage());
            }
        }

        cache.evictCatalog();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("migrated_modules", migratedModules);
        res.put("migrated_items", migratedItems);
        res.put("source_dir", dir.toString());
        return res;
    }

    public static String extractBlogSlug(String articleUrl) {
        if (articleUrl == null || articleUrl.isEmpty()) return "";
        Matcher m = BLOG_SLUG_PATTERN.matcher(articleUrl);
        return m.find() ? m.group(1) : "";
    }

    private static Path resolvePostFile(Path postsDir, String slug) {
        Path mdx = postsDir.resolve(slug + ".mdx");
        if (Files.isRegularFile(mdx)) return mdx;
        Path md = postsDir.resolve(slug + ".md");
        if (Files.isRegularFile(md)) return md;
        return null;
    }

    /** 剥离 YAML frontmatter 和顶层 MDX import 行，输出干净的标准 Markdown */
    public static String cleanBlogMdx(String raw) {
        if (raw == null) return "";
        String body = FRONTMATTER_PATTERN.matcher(raw).replaceFirst("");
        String[] lines = body.split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder(body.length());
        boolean inFence = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                inFence = !inFence;
                out.append(line).append('\n');
                continue;
            }
            if (!inFence && trimmed.startsWith("import ") && trimmed.contains(" from ")) {
                continue;
            }
            out.append(line).append('\n');
        }
        return out.toString().trim();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String nonEmpty(String v, String def) {
        return v == null || v.isEmpty() ? def : v;
    }
}
