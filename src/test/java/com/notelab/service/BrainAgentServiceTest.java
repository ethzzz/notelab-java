package com.notelab.service;

import com.notelab.common.CPermGuard;
import com.notelab.infra.LlmTransport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BrainAgentServiceTest {

    @Test
    void toolSchemasContainAllFiveTools() {
        List<Map<String, Object>> schemas = BrainAgentService.buildToolSchemas();
        assertEquals(5, schemas.size());
        List<String> names = schemas.stream()
                .map(s -> String.valueOf(((Map<?, ?>) s.get("function")).get("name")))
                .toList();
        assertTrue(names.containsAll(List.of(
                "search_my_memory",
                "search_blog_posts",
                "propose_excerpt",
                "propose_flashcard",
                "propose_snippet"
        )));
    }

    @Test
    void searchMemoryAndDuplicateDetectionWork() {
        List<BrainAgentService.MemoryIndexItem> idx = List.of(
                new BrainAgentService.MemoryIndexItem("1", "excerpt", "Nginx SSE 关闭缓冲防卡顿", "proxy_buffering off 必须配置", List.of("nginx", "sse")),
                new BrainAgentService.MemoryIndexItem("2", "flashcard", "SM-2 算法忘记时 interval 如何重置？", "重置为 0，同时降低 ease", List.of("sm2")),
                new BrainAgentService.MemoryIndexItem("3", "snippet", "Docker 查看容器日志", "docker logs -f --tail {{lines}} {{container}}", List.of("docker"))
        );

        var hits = BrainAgentService.searchMemory(idx, "nginx sse", "all", 5);
        assertEquals(1, hits.size());
        assertEquals("1", hits.get(0).get("id"));

        var onlyCards = BrainAgentService.searchMemory(idx, "nginx", "flashcard", 5);
        assertTrue(onlyCards.isEmpty());

        assertEquals("Nginx SSE 关闭缓冲防卡顿",
                BrainAgentService.findDuplicateTitle(idx, "excerpt", "Nginx SSE 关闭缓冲防卡顿"));
        assertNull(BrainAgentService.findDuplicateTitle(idx, "flashcard", "Nginx SSE 关闭缓冲防卡顿"));
    }

    @Test
    void parseRssXmlExtractsItemsSafely() {
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0"><channel>
                  <item>
                    <title>Spring Boot SSE 踩坑记录</title>
                    <link>https://haolo.cloud/blog/posts/sse-pitfalls/</link>
                    <description>总结 Nginx 代理与超时配置</description>
                    <pubDate>Sun, 06 Dec 2026 00:00:00 GMT</pubDate>
                  </item>
                </channel></rss>
                """;
        var posts = BrainAgentService.parseRssXml(xml);
        assertEquals(1, posts.size());
        assertEquals("Spring Boot SSE 踩坑记录", posts.get(0).title());
        assertEquals(1, BrainAgentService.searchBlogs(posts, "SSE Nginx", 5).size());
    }

    @Test
    void fullReactLoopHandlesToolsSelfCorrectionAndProposals() {
        List<BrainAgentService.MemoryIndexItem> mem = List.of(
                new BrainAgentService.MemoryIndexItem("m1", "excerpt", "Nginx SSE 关闭缓冲防卡顿", "proxy_buffering off", List.of("nginx"))
        );
        List<BrainAgentService.BlogEntry> blogs = List.of(
                new BrainAgentService.BlogEntry("Nginx 反向代理实战", "https://haolo.cloud/blog/nginx/", "SSE 与 WebSocket 配置", "2026-10-01")
        );

        AtomicInteger round = new AtomicInteger(0);
        BrainAgentService.ModelCaller mockCaller = (msgs, tools) -> {
            int r = round.incrementAndGet();
            if (r == 1) {
                return new LlmTransport.ToolTurn(
                        "先检索已有记忆和博客",
                        List.of(
                                new LlmTransport.ToolCall("c1", "search_my_memory", "{\"query\":\"nginx sse\"}"),
                                new LlmTransport.ToolCall("c2", "search_blog_posts", "{\"query\":\"nginx\"}")
                        ),
                        "tool_calls"
                );
            }
            if (r == 2) {
                // 故意混入一条坏 JSON 验证自修正，以及一条合法提案
                return new LlmTransport.ToolTurn(
                        "提交摘录与速查卡提案",
                        List.of(
                                new LlmTransport.ToolCall("c3", "propose_excerpt", "{bad json"),
                                new LlmTransport.ToolCall("c4", "propose_excerpt",
                                        "{\"title\":\"Nginx SSE 关闭缓冲防卡顿\",\"body\":\"在 location 中配置 proxy_buffering off\",\"tags\":[\"#nginx\",\"sse\"]}"),
                                new LlmTransport.ToolCall("c5", "propose_flashcard",
                                        "{\"title\":\"Nginx 代理 SSE 为什么会延迟？\",\"body\":\"默认开启 proxy_buffering 会攒满缓冲区才下发\",\"tags\":[\"nginx\",\"sse\"]}"),
                                new LlmTransport.ToolCall("c6", "propose_snippet",
                                        "{\"title\":\"Nginx SSE 代理模板\",\"body\":\"location {{path}} { proxy_buffering off; }\",\"tags\":[\"nginx\"]}")
                        ),
                        "tool_calls"
                );
            }
            return new LlmTransport.ToolTurn("已完成查重并生成 3 条待确认提案。", List.of(), "stop");
        };

        List<Map<String, Object>> events = new ArrayList<>();
        BrainAgentService.RunSummary summary = BrainAgentService.runDigestWithCaller(
                "排查 Nginx 代理 SSE 流式响应卡顿，发现必须加 proxy_buffering off。",
                "auto",
                5,
                mem,
                blogs,
                mockCaller,
                events::add
        );

        assertEquals(3, summary.steps());
        assertEquals(3, summary.proposals().size());
        // 第一条摘录命中重复预警，且 #nginx 已被清洗为 nginx
        BrainAgentService.Proposal p0 = summary.proposals().get(0);
        assertEquals("excerpt", p0.kind());
        assertEquals("Nginx SSE 关闭缓冲防卡顿", p0.duplicateOf());
        assertEquals(List.of("nginx", "sse"), p0.tags());

        // 事件序列包含 start / tool_call / tool_result(ok=false for c3) / proposal / answer / done
        assertTrue(events.stream().anyMatch(e -> "start".equals(e.get("type"))));
        assertTrue(events.stream().anyMatch(e -> "tool_result".equals(e.get("type")) && Boolean.FALSE.equals(e.get("ok"))));
        assertEquals(3, events.stream().filter(e -> "proposal".equals(e.get("type"))).count());
        assertTrue(events.stream().anyMatch(e -> "done".equals(e.get("type"))));
    }

    @Test
    void cPermGuardAllowsBrainEndpointsForLoggedInMembers() {
        assertNull(CPermGuard.denyReason("/api/c/brain/digest", "POST", Set.of()));
        assertNull(CPermGuard.denyReason("/api/c/brain/status", "GET", Set.of()));
    }
}
