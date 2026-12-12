package com.notelab.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.notelab.common.JsonUtil;
import com.notelab.infra.LlmException;
import com.notelab.infra.LlmTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 个人第二大脑（知识闭环 Agent）核心执行器。
 *
 * <p>核心机制：
 * <ol>
 *   <li>接收一段长文、笔记或踩坑复盘 + 用户本地记忆索引（摘录 / 速查卡 / 模板片段）；</li>
 *   <li>运行多步 ReAct + OpenAI Tool Calling 循环：先查重/关联已有记忆与博客文章，再按需提炼
 *       结构化摘录、SM-2 问答速查卡、带 {@code {{变量}}} 的可复用片段；</li>
 *   <li><b>Human-in-the-Loop（人工确认门禁）</b>：所有写类工具（{@code propose_*}）只产生待审核
 *       提案事件并流式推送前端，绝不静默写库；由用户在预览卡编辑勾选后再落入本地记忆库并可选云同步。</li>
 * </ol>
 */
public final class BrainAgentService {

    private static final Logger log = LoggerFactory.getLogger(BrainAgentService.class);

    public static final int DEFAULT_MAX_STEPS = 5;
    public static final int MAX_ALLOWED_STEPS = 6;
    public static final int MAX_CONTENT_CHARS = 12000;
    public static final int MAX_MEMORY_ITEMS = 300;

    private static final Path DEFAULT_BLOG_RSS = Path.of("/var/www/blog/rss.xml");
    private static final long BLOG_CACHE_TTL_MS = 5 * 60 * 1000L;

    private static volatile List<BlogEntry> cachedBlogPosts = List.of();
    private static volatile long cachedBlogAt = 0L;

    /** 便于单测注入 Mock 模型调用 */
    @FunctionalInterface
    public interface ModelCaller {
        LlmTransport.ToolTurn call(List<Map<String, Object>> messages, List<Map<String, Object>> tools);
    }

    /** 用户既有记忆的轻量索引条目（前端从 localStorage 摘取传上来） */
    public record MemoryIndexItem(String id, String kind, String title, String snippet, List<String> tags) {}

    /** 博客 RSS 索引条目 */
    public record BlogEntry(String title, String link, String desc, String pubDate) {}

    /** 待人工确认的知识提案 */
    public record Proposal(
            String proposalId,
            String kind,
            String title,
            String body,
            List<String> tags,
            String source,
            List<String> relatedTitles,
            String duplicateOf
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("proposal_id", proposalId);
            m.put("kind", kind);
            m.put("title", title);
            m.put("body", body);
            m.put("tags", tags);
            if (source != null && !source.isEmpty()) m.put("source", source);
            if (relatedTitles != null && !relatedTitles.isEmpty()) m.put("related_titles", relatedTitles);
            if (duplicateOf != null && !duplicateOf.isEmpty()) m.put("duplicate_of", duplicateOf);
            return m;
        }
    }

    /** 单次运行的最终统计 */
    public record RunSummary(int steps, List<Proposal> proposals, String finalAnswer, long durationMs) {}

    private BrainAgentService() {}

    /** 构造给模型的 5 个标准 OpenAI Function Tool Schema */
    public static List<Map<String, Object>> buildToolSchemas() {
        List<Map<String, Object>> tools = new ArrayList<>();

        tools.add(LlmGateway.functionTool(
                "search_my_memory",
                "检索用户个人知识库中已有的摘录(excerpt)、速查卡(flashcard)与片段(snippet)，用于查重和寻找可关联的旧笔记。提炼前务必先调用。",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "query", Map.of("type", "string", "description", "检索关键词（技术名词、主题或概念）"),
                                "kind", Map.of("type", "string", "enum", List.of("all", "excerpt", "flashcard", "snippet"),
                                        "description", "限定检索类型，默认 all")
                        ),
                        "required", List.of("query")
                )
        ));

        tools.add(LlmGateway.functionTool(
                "search_blog_posts",
                "检索 NoteLab 个人博客已发布的文章，找出与当前输入相关的历史博文链接以便交叉引用。",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "query", Map.of("type", "string", "description", "博客检索关键词")
                        ),
                        "required", List.of("query")
                )
        ));

        tools.add(LlmGateway.functionTool(
                "propose_excerpt",
                "提议一条「知识摘录」进入人工确认队列（不会直接落库）。适合沉淀核心结论、踩坑根因、架构要点。",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "title", Map.of("type", "string", "description", "简洁明确的摘录标题（10~40字）"),
                                "body", Map.of("type", "string", "description", "结构化正文，支持精炼要点与 Markdown"),
                                "tags", Map.of("type", "array", "items", Map.of("type", "string"), "description", "2~5 个短标签"),
                                "source", Map.of("type", "string", "description", "可选来源说明或关联文章链接"),
                                "related_titles", Map.of("type", "array", "items", Map.of("type", "string"),
                                        "description", "可选：关联到的旧笔记或博文标题")
                        ),
                        "required", List.of("title", "body", "tags")
                )
        ));

        tools.add(LlmGateway.functionTool(
                "propose_flashcard",
                "提议一张「SM-2 间隔重复速查卡」进入人工确认队列。title 为提问（正面），body 为精炼准确的答案（背面）。",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "title", Map.of("type", "string", "description", "卡片正面：具体可自测的问题"),
                                "body", Map.of("type", "string", "description", "卡片背面：准确精炼的答案与关键记忆点"),
                                "tags", Map.of("type", "array", "items", Map.of("type", "string"), "description", "2~4 个标签")
                        ),
                        "required", List.of("title", "body", "tags")
                )
        ));

        tools.add(LlmGateway.functionTool(
                "propose_snippet",
                "提议一条「模板/命令片段」进入人工确认队列。可变参数请用 {{变量名}} 占位，方便在片段库一键插值复制。",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "title", Map.of("type", "string", "description", "片段用途标题"),
                                "body", Map.of("type", "string", "description", "命令或代码模板正文，参数用 {{var}} 占位"),
                                "tags", Map.of("type", "array", "items", Map.of("type", "string"), "description", "2~4 个标签")
                        ),
                        "required", List.of("title", "body", "tags")
                )
        ));

        return tools;
    }

    /** 生产入口：使用 LlmGateway("chat") 执行知识闭环 Agent */
    public static RunSummary runDigest(
            String content,
            String mode,
            int maxSteps,
            List<MemoryIndexItem> memoryIndex,
            Consumer<Map<String, Object>> emit
    ) {
        ModelCaller liveCaller = (msgs, tools) ->
                LlmGateway.chatWithTools(LlmGateway.DEFAULT_ALIAS, msgs, tools, "auto", 90, true);
        return runDigestWithCaller(content, mode, maxSteps, memoryIndex, loadBlogPostsCached(), liveCaller, emit);
    }

    /** 可测试核心循环：注入博客索引与 ModelCaller */
    public static RunSummary runDigestWithCaller(
            String rawContent,
            String rawMode,
            int requestedSteps,
            List<MemoryIndexItem> rawMemoryIndex,
            List<BlogEntry> blogPosts,
            ModelCaller caller,
            Consumer<Map<String, Object>> emit
    ) {
        long startNs = System.nanoTime();
        String content = rawContent == null ? "" : rawContent.trim();
        String mode = normalizeMode(rawMode);
        int maxSteps = Math.max(1, Math.min(MAX_ALLOWED_STEPS, requestedSteps <= 0 ? DEFAULT_MAX_STEPS : requestedSteps));
        List<MemoryIndexItem> memoryIndex = rawMemoryIndex == null ? List.of() : rawMemoryIndex;
        List<BlogEntry> blogs = blogPosts == null ? List.of() : blogPosts;

        List<Map<String, Object>> tools = buildToolSchemas();
        List<Proposal> proposals = new ArrayList<>();
        AtomicInteger proposalSeq = new AtomicInteger(1);

        emitSafe(emit, Map.of(
                "type", "start",
                "mode", mode,
                "max_steps", maxSteps,
                "memory_count", memoryIndex.size(),
                "blog_count", blogs.size()
        ));

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", buildSystemPrompt(mode)));
        messages.add(Map.of("role", "user", "content", buildUserPrompt(content, mode, memoryIndex.size(), blogs.size())));

        int stepsUsed = 0;
        String finalAnswer = "";

        for (int step = 1; step <= maxSteps; step++) {
            stepsUsed = step;
            LlmTransport.ToolTurn turn;
            try {
                turn = caller.call(messages, tools);
            } catch (LlmException e) {
                emitSafe(emit, Map.of("type", "error", "message", "模型调用失败：" + e.messageFull()));
                throw e;
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                emitSafe(emit, Map.of("type", "error", "message", "Agent 推理异常：" + msg));
                throw new RuntimeException(msg, e);
            }

            String thought = turn.content() == null ? "" : turn.content().trim();
            if (!turn.hasToolCalls()) {
                finalAnswer = thought;
                emitSafe(emit, Map.of("type", "answer", "content", finalAnswer));
                break;
            }

            if (!thought.isEmpty()) {
                emitSafe(emit, Map.of("type", "step", "step", step, "thought", thought));
            }
            messages.add(turn.toAssistantMessage());

            for (LlmTransport.ToolCall tc : turn.toolCalls()) {
                long t0 = System.nanoTime();
                Map<String, Object> parsedArgs = parseArgs(tc.arguments());
                Map<String, Object> callEv = new LinkedHashMap<>();
                callEv.put("type", "tool_call");
                callEv.put("step", step);
                callEv.put("call_id", tc.id());
                callEv.put("name", tc.name());
                callEv.put("args", parsedArgs != null ? parsedArgs : Map.of("_raw", String.valueOf(tc.arguments())));
                emitSafe(emit, callEv);

                ToolExecResult exec = executeTool(tc.name(), parsedArgs, memoryIndex, blogs, proposals, proposalSeq);
                long toolMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);

                Map<String, Object> resEv = new LinkedHashMap<>();
                resEv.put("type", "tool_result");
                resEv.put("step", step);
                resEv.put("call_id", tc.id());
                resEv.put("name", tc.name());
                resEv.put("ok", exec.ok);
                resEv.put("duration_ms", toolMs);
                resEv.put("summary", exec.summary);
                resEv.put("result", exec.payload);
                emitSafe(emit, resEv);

                if (exec.proposal != null) {
                    emitSafe(emit, Map.of("type", "proposal", "item", exec.proposal.toMap()));
                }

                messages.add(LlmGateway.toolResultMessage(tc.id(), JsonUtil.write(exec.payload)));
            }
        }

        // 达到步数上限且未输出总结时，补一条精炼汇总（不额外浪费多轮）
        if (finalAnswer.isEmpty()) {
            finalAnswer = proposals.isEmpty()
                    ? "已完成检索与分析，但暂未生成待入库提案。你可以补充更多细节或指定提取模式再试一次。"
                    : "已完成查重与提炼，共生成 " + proposals.size() + " 条待确认提案。请在右侧人工审核区编辑或勾选后点击「确认入库」。";
            emitSafe(emit, Map.of("type", "answer", "content", finalAnswer));
        }

        long totalMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        emitSafe(emit, Map.of(
                "type", "done",
                "steps", stepsUsed,
                "proposals_count", proposals.size(),
                "duration_ms", totalMs
        ));
        return new RunSummary(stepsUsed, List.copyOf(proposals), finalAnswer, totalMs);
    }

    private record ToolExecResult(boolean ok, String summary, Map<String, Object> payload, Proposal proposal) {}

    private static ToolExecResult executeTool(
            String name,
            Map<String, Object> args,
            List<MemoryIndexItem> memoryIndex,
            List<BlogEntry> blogs,
            List<Proposal> proposals,
            AtomicInteger proposalSeq
    ) {
        if (args == null) {
            return new ToolExecResult(
                    false,
                    "工具参数 JSON 格式非法，已回传模型自修",
                    Map.of("ok", false, "error", "参数必须是合法 JSON 对象，请修正后重试。"),
                    null
            );
        }
        return switch (name == null ? "" : name) {
            case "search_my_memory" -> execSearchMemory(args, memoryIndex);
            case "search_blog_posts" -> execSearchBlog(args, blogs);
            case "propose_excerpt" -> execPropose("excerpt", args, memoryIndex, proposals, proposalSeq);
            case "propose_flashcard" -> execPropose("flashcard", args, memoryIndex, proposals, proposalSeq);
            case "propose_snippet" -> execPropose("snippet", args, memoryIndex, proposals, proposalSeq);
            default -> new ToolExecResult(
                    false,
                    "未知工具：" + name,
                    Map.of("ok", false, "error", "未知工具 " + name + "，请只使用已声明的工具。"),
                    null
            );
        };
    }

    private static ToolExecResult execSearchMemory(Map<String, Object> args, List<MemoryIndexItem> memoryIndex) {
        String query = str(args.get("query")).trim();
        String kind = str(args.get("kind")).trim().toLowerCase(Locale.ROOT);
        if (kind.isEmpty()) kind = "all";
        if (query.isEmpty()) {
            return new ToolExecResult(false, "query 不能为空", Map.of("ok", false, "error", "query 必填"), null);
        }
        List<Map<String, Object>> matches = searchMemory(memoryIndex, query, kind, 8);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("query", query);
        payload.put("kind", kind);
        payload.put("total_indexed", memoryIndex.size());
        payload.put("matches", matches);
        String summary = matches.isEmpty()
                ? "未在已有记忆中命中「" + query + "」（无重复风险）"
                : "在已有记忆中命中 " + matches.size() + " 条相关内容";
        return new ToolExecResult(true, summary, payload, null);
    }

    private static ToolExecResult execSearchBlog(Map<String, Object> args, List<BlogEntry> blogs) {
        String query = str(args.get("query")).trim();
        if (query.isEmpty()) {
            return new ToolExecResult(false, "query 不能为空", Map.of("ok", false, "error", "query 必填"), null);
        }
        List<Map<String, Object>> matches = searchBlogs(blogs, query, 5);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("query", query);
        payload.put("total_posts", blogs.size());
        payload.put("matches", matches);
        String summary = matches.isEmpty()
                ? "博客中未找到与「" + query + "」直接相关的文章"
                : "命中 " + matches.size() + " 篇相关博客文章";
        return new ToolExecResult(true, summary, payload, null);
    }

    private static ToolExecResult execPropose(
            String kind,
            Map<String, Object> args,
            List<MemoryIndexItem> memoryIndex,
            List<Proposal> proposals,
            AtomicInteger proposalSeq
    ) {
        String title = str(args.get("title")).trim();
        String body = str(args.get("body")).trim();
        if (title.isEmpty() || body.isEmpty()) {
            return new ToolExecResult(
                    false,
                    "提案缺少 title 或 body",
                    Map.of("ok", false, "error", "title 和 body 均不能为空"),
                    null
            );
        }
        List<String> tags = toStringList(args.get("tags"), 6);
        String source = str(args.get("source")).trim();
        List<String> related = toStringList(args.get("related_titles"), 5);

        // 本次运行内同 kind 同 title 去重
        String normTitle = title.toLowerCase(Locale.ROOT);
        for (Proposal existing : proposals) {
            if (existing.kind().equals(kind) && existing.title().toLowerCase(Locale.ROOT).equals(normTitle)) {
                return new ToolExecResult(
                        true,
                        "已存在同名提案，跳过重复暂存：" + title,
                        Map.of("ok", true, "status", "already_staged", "proposal_id", existing.proposalId()),
                        null
                );
            }
        }

        String duplicateOf = findDuplicateTitle(memoryIndex, kind, title);
        String pid = "prop-" + proposalSeq.getAndIncrement();
        Proposal p = new Proposal(pid, kind, title, body, tags, source, related, duplicateOf);
        proposals.add(p);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("status", "staged_for_human_review");
        payload.put("proposal_id", pid);
        payload.put("kind", kind);
        payload.put("title", title);
        if (duplicateOf != null) {
            payload.put("duplicate_warning", "已有同类型相似标题：" + duplicateOf);
        }

        String kindLabel = switch (kind) {
            case "excerpt" -> "摘录";
            case "flashcard" -> "速查卡";
            case "snippet" -> "模板片段";
            default -> kind;
        };
        String summary = "已暂存" + kindLabel + "提案「" + title + "」"
                + (duplicateOf != null ? "（检测到相似旧条目）" : "（待人工确认）");
        return new ToolExecResult(true, summary, payload, p);
    }

    /** 记忆检索（支持空格分词打分，标题权重高于正文与标签） */
    public static List<Map<String, Object>> searchMemory(
            List<MemoryIndexItem> items, String query, String kind, int limit
    ) {
        List<String> tokens = tokenize(query);
        if (tokens.isEmpty() || items == null || items.isEmpty()) return List.of();

        record Scored(MemoryIndexItem item, int score) {}
        List<Scored> scored = new ArrayList<>();
        for (MemoryIndexItem it : items) {
            if (it == null) continue;
            if (!"all".equals(kind) && !kind.equalsIgnoreCase(it.kind())) continue;
            int s = scoreText(it.title(), tokens) * 3
                    + scoreText(String.join(" ", it.tags() == null ? List.of() : it.tags()), tokens) * 2
                    + scoreText(it.snippet(), tokens);
            if (s > 0) scored.add(new Scored(it, s));
        }
        scored.sort((a, b) -> Integer.compare(b.score(), a.score()));

        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, scored.size()); i++) {
            MemoryIndexItem it = scored.get(i).item();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", it.id());
            m.put("kind", it.kind());
            m.put("title", it.title());
            m.put("tags", it.tags() == null ? List.of() : it.tags());
            m.put("snippet", it.snippet() == null ? "" : it.snippet());
            out.add(m);
        }
        return out;
    }

    /** 博客检索 */
    public static List<Map<String, Object>> searchBlogs(List<BlogEntry> posts, String query, int limit) {
        List<String> tokens = tokenize(query);
        if (tokens.isEmpty() || posts == null || posts.isEmpty()) return List.of();

        record Scored(BlogEntry post, int score) {}
        List<Scored> scored = new ArrayList<>();
        for (BlogEntry p : posts) {
            int s = scoreText(p.title(), tokens) * 3 + scoreText(p.desc(), tokens);
            if (s > 0) scored.add(new Scored(p, s));
        }
        scored.sort((a, b) -> Integer.compare(b.score(), a.score()));

        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, scored.size()); i++) {
            BlogEntry p = scored.get(i).post();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("title", p.title());
            m.put("link", p.link());
            m.put("date", p.pubDate());
            m.put("desc", p.desc());
            out.add(m);
        }
        return out;
    }

    /** 检测同 kind 下是否已有完全重名或高度相似的标题 */
    public static String findDuplicateTitle(List<MemoryIndexItem> memoryIndex, String kind, String title) {
        if (memoryIndex == null || title == null) return null;
        String target = title.trim().toLowerCase(Locale.ROOT);
        if (target.isEmpty()) return null;
        for (MemoryIndexItem it : memoryIndex) {
            if (it == null || !kind.equalsIgnoreCase(it.kind()) || it.title() == null) continue;
            String cur = it.title().trim().toLowerCase(Locale.ROOT);
            if (cur.isEmpty()) continue;
            if (cur.equals(target) || (target.length() >= 8 && (cur.contains(target) || target.contains(cur)))) {
                return it.title();
            }
        }
        return null;
    }

    /** 读取服务器 /var/www/blog/rss.xml（5 分钟缓存，本地开发缺失时优雅返回空列表） */
    public static List<BlogEntry> loadBlogPostsCached() {
        long now = System.currentTimeMillis();
        if (now - cachedBlogAt < BLOG_CACHE_TTL_MS && !cachedBlogPosts.isEmpty()) {
            return cachedBlogPosts;
        }
        if (!Files.isRegularFile(DEFAULT_BLOG_RSS)) {
            return List.of();
        }
        try {
            String xml = Files.readString(DEFAULT_BLOG_RSS, StandardCharsets.UTF_8);
            List<BlogEntry> parsed = parseRssXml(xml);
            cachedBlogPosts = parsed;
            cachedBlogAt = now;
            return parsed;
        } catch (Exception e) {
            log.warn("读取博客 RSS 失败：{}", e.getMessage());
            return cachedBlogPosts;
        }
    }

    /** 解析 RSS XML（禁用外部实体，防 XXE） */
    public static List<BlogEntry> parseRssXml(String xml) {
        if (xml == null || xml.isBlank()) return List.of();
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setExpandEntityReferences(false);
            Document doc = f.newDocumentBuilder()
                    .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            NodeList items = doc.getElementsByTagName("item");
            List<BlogEntry> out = new ArrayList<>();
            for (int i = 0; i < items.getLength(); i++) {
                Element el = (Element) items.item(i);
                String title = childText(el, "title");
                String link = childText(el, "link");
                String desc = truncate(childText(el, "description"), 180);
                String pubDate = childText(el, "pubDate");
                if (!title.isEmpty()) {
                    out.add(new BlogEntry(title, link, desc, pubDate));
                }
            }
            return List.copyOf(out);
        } catch (Exception e) {
            log.warn("解析博客 RSS XML 失败：{}", e.getMessage());
            return List.of();
        }
    }

    private static String childText(Element parent, String tag) {
        NodeList list = parent.getElementsByTagName(tag);
        if (list.getLength() == 0) return "";
        String t = list.item(0).getTextContent();
        return t == null ? "" : t.trim();
    }

    private static String buildSystemPrompt(String mode) {
        String focus = switch (mode) {
            case "excerpt" -> "本次重点提炼 1~3 条高质量「知识摘录」（propose_excerpt）。";
            case "flashcard" -> "本次重点提炼 3~5 张适合 SM-2 记忆曲线自测的「速查卡」（propose_flashcard）。";
            case "snippet" -> "本次重点提炼 1~3 条含 {{变量}} 占位符的「模板/命令片段」（propose_snippet）。";
            default -> "本次采用「智能闭环」：结合内容特点，合理产出 1~2 条核心摘录 + 2~4 张高质量速查卡 + 如有可复用命令/配置则抽离 1~2 条带 {{变量}} 的模板片段。";
        };
        return """
                你是 NoteLab 的「个人第二大脑」知识闭环 Agent，帮助用户把零散长文、技术文章或踩坑复盘沉淀为结构化个人知识。
                严格遵守以下工作流：
                1. 【先查重再提炼】收到素材后，第一步先调用 `search_my_memory`（必要时同时调用 `search_blog_posts`）检索用户已有记忆和历史博文，避免重复造轮子，并建立知识关联。
                2. 【精准提议】通过 `propose_excerpt`、`propose_flashcard`、`propose_snippet` 将提炼结果提交到「人工确认队列」。
                   - 速查卡必须是清晰的「提问 → 精炼答案」，不要把整段话直接照搬。
                   - 片段库的命令或代码模板应把主机名、路径、镜像名等可变项抽象成 `{{变量名}}`。
                   - 标签简洁统一（如 `redis`、`nginx`、`react`、`排查复盘`），不要带 `#` 号。
                3. 【收口总结】所有提案提交完成后，用简洁中文汇报：命中了哪些旧笔记/博客、生成了哪些提案、以及建议用户重点关注哪些卡片。
                """ + "\n" + focus;
    }

    private static String buildUserPrompt(String content, String mode, int memCount, int blogCount) {
        return "【当前知识库概览】本地已有记忆 " + memCount + " 条，博客已索引 " + blogCount + " 篇；提取模式：" + mode + "。\n\n"
                + "【待消化素材】\n" + content;
    }

    private static String normalizeMode(String mode) {
        if (mode == null) return "auto";
        String m = mode.trim().toLowerCase(Locale.ROOT);
        return switch (m) {
            case "excerpt", "flashcard", "snippet" -> m;
            default -> "auto";
        };
    }

    private static Map<String, Object> parseArgs(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            return JsonUtil.MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> tokenize(String q) {
        if (q == null || q.isBlank()) return List.of();
        String[] parts = q.trim().toLowerCase(Locale.ROOT).split("[\\s,，、/]+");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            if (!p.isEmpty()) out.add(p);
        }
        return out;
    }

    private static int scoreText(String text, List<String> tokens) {
        if (text == null || text.isEmpty()) return 0;
        String lower = text.toLowerCase(Locale.ROOT);
        int score = 0;
        for (String tk : tokens) {
            if (lower.contains(tk)) score += 1;
        }
        return score;
    }

    private static List<String> toStringList(Object raw, int max) {
        if (!(raw instanceof List<?> list)) return List.of();
        Set<String> out = new LinkedHashSet<>();
        for (Object o : list) {
            String s = str(o).trim();
            if (s.startsWith("#")) s = s.substring(1).trim();
            if (!s.isEmpty()) {
                out.add(s);
                if (out.size() >= max) break;
            }
        }
        return new ArrayList<>(out);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static void emitSafe(Consumer<Map<String, Object>> emit, Map<String, Object> event) {
        if (emit != null) emit.accept(event);
    }
}
