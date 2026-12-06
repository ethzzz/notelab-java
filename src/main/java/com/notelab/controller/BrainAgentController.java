package com.notelab.controller;

import com.notelab.common.JsonUtil;
import com.notelab.common.SseUtil;
import com.notelab.infra.LlmException;
import com.notelab.service.BrainAgentService;
import com.notelab.service.EventRecorder;
import com.notelab.service.LlmGateway;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C 端「个人第二大脑」知识闭环 Agent 接口（/api/c/brain/*）。
 *
 * <ul>
 *   <li>{@code GET  /api/c/brain/status}：匿名可用，返回登录态、模型可用性与博客索引数；</li>
 *   <li>{@code POST /api/c/brain/digest}：需 C 端登录，SSE 流式输出 ReAct 工具调用轨迹与待审核提案。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/c/brain")
public class BrainAgentController {

    public static class MemoryIdxReq {
        public String id;
        public String kind;
        public String title;
        public String snippet;
        public List<String> tags;
    }

    public static class DigestReq {
        public String content;
        public String mode;
        public Integer max_steps;
        public List<MemoryIdxReq> memory_index;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(HttpServletRequest request) {
        Map<String, Object> user = CAuthUtil.user(request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("logged_in", user != null);
        body.put("llm_available", LlmGateway.available());
        body.put("blog_posts_indexed", BrainAgentService.loadBlogPostsCached().size());
        body.put("max_steps", BrainAgentService.DEFAULT_MAX_STEPS);
        return ResponseEntity.ok(body);
    }

    @PostMapping("/digest")
    public void digest(@RequestBody(required = false) DigestReq req,
                       HttpServletRequest request,
                       HttpServletResponse response) throws Exception {
        Map<String, Object> user = CAuthUtil.user(request);
        if (user == null) {
            jsonError(response, 401, "请先登录后再使用个人第二大脑 Agent");
            return;
        }
        if (!LlmGateway.available()) {
            jsonError(response, 503, "大模型暂不可用，请检查后台模型与平台配置");
            return;
        }
        String content = req == null || req.content == null ? "" : req.content.trim();
        if (content.isEmpty()) {
            jsonError(response, 400, "请输入要消化的文章、笔记或踩坑记录");
            return;
        }
        if (content.length() > BrainAgentService.MAX_CONTENT_CHARS) {
            jsonError(response, 400, "单次输入最多 " + BrainAgentService.MAX_CONTENT_CHARS + " 字");
            return;
        }

        List<BrainAgentService.MemoryIndexItem> memoryIndex = sanitizeMemoryIndex(req.memory_index);
        int maxSteps = req.max_steps == null ? BrainAgentService.DEFAULT_MAX_STEPS : req.max_steps;
        String mode = req.mode == null ? "auto" : req.mode;

        SseUtil.prepare(response);
        OutputStream out = response.getOutputStream();

        try {
            BrainAgentService.RunSummary summary = BrainAgentService.runDigest(
                    content,
                    mode,
                    maxSteps,
                    memoryIndex,
                    ev -> sendSafe(out, ev)
            );
            EventRecorder.record("c", "brain_agent_digest", CAuthUtil.userId(user), request, Map.of(
                    "mode", mode,
                    "steps", summary.steps(),
                    "proposals", summary.proposals().size(),
                    "duration_ms", summary.durationMs()
            ));
        } catch (LlmException e) {
            // error 事件已在 service 内推送，这里补一条结束信号即可
            sendSafe(out, Map.of("type", "done", "steps", 0, "proposals_count", 0, "error", true));
        } catch (Exception e) {
            sendSafe(out, Map.of("type", "done", "steps", 0, "proposals_count", 0, "error", true));
        }
    }

    private static List<BrainAgentService.MemoryIndexItem> sanitizeMemoryIndex(List<MemoryIdxReq> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<BrainAgentService.MemoryIndexItem> out = new ArrayList<>();
        int limit = Math.min(raw.size(), BrainAgentService.MAX_MEMORY_ITEMS);
        for (int i = 0; i < limit; i++) {
            MemoryIdxReq it = raw.get(i);
            if (it == null || it.title == null || it.title.isBlank()) continue;
            String title = truncate(it.title.trim(), 120);
            String snippet = it.snippet == null ? "" : truncate(it.snippet.trim(), 220);
            String kind = it.kind == null ? "excerpt" : it.kind.trim();
            List<String> tags = it.tags == null ? List.of() : it.tags.stream()
                    .filter(t -> t != null && !t.isBlank())
                    .map(t -> truncate(t.trim(), 32))
                    .limit(8)
                    .toList();
            out.add(new BrainAgentService.MemoryIndexItem(
                    it.id == null ? "" : truncate(it.id.trim(), 64),
                    kind,
                    title,
                    snippet,
                    tags
            ));
        }
        return out;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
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
