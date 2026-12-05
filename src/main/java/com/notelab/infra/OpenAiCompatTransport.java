package com.notelab.infra;

import com.fasterxml.jackson.databind.JsonNode;
import com.notelab.common.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容协议传输实现（DeepSeek / OpenAI / Qwen）。
 *
 * <p>用量记账经 {@link UsageRecorder} 回调投递给上层，保持 {@code infra} 包零 {@code service} 依赖；
 * 同时支持同步对话、流式对话与 Agent Tool Calling（{@link #completeWithTools}）。
 */
public final class OpenAiCompatTransport implements LlmTransport {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatTransport.class);

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    @FunctionalInterface
    public interface UsageRecorder {
        void record(String model, String key, boolean ok, int status,
                    int promptTokens, int completionTokens, int totalTokens, boolean stream);
    }

    private static volatile UsageRecorder usageRecorder =
            (model, key, ok, status, pt, ct, tt, stream) -> {};

    public static void setUsageRecorder(UsageRecorder recorder) {
        usageRecorder = recorder == null
                ? (model, key, ok, status, pt, ct, tt, stream) -> {}
                : recorder;
    }

    public static final OpenAiCompatTransport INSTANCE = new OpenAiCompatTransport();

    private OpenAiCompatTransport() {}

    // ==================================================================================
    // 非流式（纯文本）
    // ==================================================================================

    @Override
    public String complete(String provider, String model, List<Map<String, String>> messages, int timeoutSec)
            throws Exception {
        List<Map<String, Object>> casted = new ArrayList<>(messages.size());
        for (Map<String, String> m : messages) casted.add(new LinkedHashMap<>(m));
        return completeWithTools(provider, model, casted, null, null, timeoutSec, false).content();
    }

    // ==================================================================================
    // Agent 单步推理（支持 tools / tool_calls / role="tool"）
    // ==================================================================================

    @Override
    public ToolTurn completeWithTools(String provider, String model, List<Map<String, Object>> messages,
                                      List<Map<String, Object>> tools, Object toolChoice,
                                      int timeoutSec, boolean disableThinking) throws Exception {
        List<String> keys = KeyRing.candidates(provider);
        if (keys.isEmpty()) throw new IllegalStateException("平台 " + provider + " 没有配置 API key");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", messages);
        payload.put("stream", false);
        if (tools != null && !tools.isEmpty()) {
            payload.put("tools", tools);
            if (toolChoice != null) payload.put("tool_choice", toolChoice);
        }
        if (disableThinking) payload.put("enable_thinking", false);
        String bodyJson = JsonUtil.write(payload);

        LlmException last = null;
        for (String key : keys) {
            String url = chatUrl(provider);
            HttpResponse<String> resp = HTTP.send(request(url, key, timeoutSec).POST(
                            HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (resp.statusCode() != 200) {
                usageRecorder.record(model, key, false, resp.statusCode(), 0, 0, 0, false);
                LlmException e = new LlmException(resp.statusCode(), resp.body());
                String reason = KeyRing.unusableReason(resp.statusCode(), resp.body());
                if (reason != null) {
                    KeyRing.markUnusable(provider, key, reason);
                    last = e;
                    continue;
                }
                throw e;
            }

            JsonNode json = JsonUtil.parse(resp.body());
            JsonNode u = json.at("/usage");
            usageRecorder.record(model, key, true, 200,
                    u.path("prompt_tokens").asInt(0),
                    u.path("completion_tokens").asInt(0),
                    u.path("total_tokens").asInt(0), false);
            KeyRing.markWorking(provider, key);

            JsonNode choice = json.at("/choices/0");
            JsonNode msgNode = choice.path("message");
            String content = msgNode.path("content").isNull() ? "" : msgNode.path("content").asText("");
            String finishReason = choice.path("finish_reason").asText("");
            List<ToolCall> calls = new ArrayList<>();
            JsonNode tcArr = msgNode.path("tool_calls");
            if (tcArr.isArray()) {
                for (JsonNode tc : tcArr) {
                    JsonNode fn = tc.path("function");
                    calls.add(new ToolCall(
                            tc.path("id").asText(""),
                            fn.path("name").asText(""),
                            fn.path("arguments").asText("{}")
                    ));
                }
            }
            return new ToolTurn(content, calls, finishReason);
        }
        if (last != null) {
            log.warn("[{}] 非流式调用失败：{} 把候选 key 全不可用，最后 HTTP {}（model={}）",
                    provider, keys.size(), last.status, model);
            throw last;
        }
        throw new LlmException(429, "no usable api key");
    }

    // ==================================================================================
    // 流式
    // ==================================================================================

    @Override
    public String stream(String provider, String model, List<Map<String, String>> messages,
                         int timeoutSec, boolean disableThinking, Handler handler) throws Exception {
        List<String> keys = KeyRing.candidates(provider);
        if (keys.isEmpty()) throw new IllegalStateException("平台 " + provider + " 没有配置 API key");

        int[] emitted = {0};
        Handler wrapped = d -> {
            emitted[0]++;
            handler.onDelta(d);
        };
        String lastErr = null;
        for (String key : keys) {
            emitted[0] = 0;
            String err = doStream(provider, model, messages, timeoutSec, disableThinking, key, wrapped);
            if (err == null) {
                KeyRing.markWorking(provider, key);
                return null;
            }
            if (emitted[0] == 0) {
                int status = statusOf(err);
                String reason = KeyRing.unusableReason(status, bodyOf(err));
                if (reason != null) {
                    KeyRing.markUnusable(provider, key, reason);
                    lastErr = err;
                    continue;
                }
            }
            return err;
        }
        if (lastErr != null) {
            log.warn("[{}] 流式调用失败：{} 把候选 key 全不可用，最后错误：{}", provider, keys.size(), lastErr);
        }
        return lastErr;
    }

    private String doStream(String provider, String model, List<Map<String, String>> messages, int timeoutSec,
                            boolean disableThinking, String key, Handler handler) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", messages);
        payload.put("stream", true);
        payload.put("stream_options", Map.of("include_usage", true));
        if (disableThinking) payload.put("enable_thinking", false);

        HttpResponse<java.io.InputStream> resp = HTTP.send(
                request(chatUrl(provider), key, timeoutSec).POST(
                        HttpRequest.BodyPublishers.ofString(JsonUtil.write(payload), StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofInputStream());

        if (resp.statusCode() != 200) {
            String body;
            try (var is = resp.body()) {
                body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                body = "";
            }
            usageRecorder.record(model, key, false, resp.statusCode(), 0, 0, 0, true);
            return "模型返回 HTTP " + resp.statusCode() + "：" + body.substring(0, Math.min(300, body.length()));
        }

        int[] usage = {0, 0, 0};
        try (BufferedReader br = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.equals("[DONE]")) break;
                try {
                    JsonNode node = JsonUtil.parse(data);
                    JsonNode delta = node.at("/choices/0/delta/content");
                    if (!delta.isMissingNode() && !delta.isNull()) {
                        String d = delta.asText();
                        if (!d.isEmpty()) handler.onDelta(d);
                    }
                    JsonNode u = node.at("/usage");
                    if (!u.isMissingNode() && !u.isNull()) {
                        usage[0] = u.path("prompt_tokens").asInt(0);
                        usage[1] = u.path("completion_tokens").asInt(0);
                        usage[2] = u.path("total_tokens").asInt(usage[0] + usage[1]);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        usageRecorder.record(model, key, true, 200, usage[0], usage[1], usage[2], true);
        return null;
    }

    public JsonNode fetchModels(String provider) throws Exception {
        LlmProviders.Provider p = LlmProviders.get(provider);
        if (p == null) throw new IllegalStateException("平台未配置：" + provider);
        String key = p.apiKeys().isEmpty() ? "" : p.apiKeys().get(0);
        if (key.isEmpty()) throw new IllegalStateException("平台 " + provider + " 没有配置 API key");
        String url = p.baseUrl().replaceAll("/+$", "") + "/models";
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + key)
                .GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new LlmException(resp.statusCode(), resp.body());
        return JsonUtil.parse(resp.body());
    }

    private static HttpRequest.Builder request(String url, String key, int timeoutSec) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json");
    }

    private static String chatUrl(String provider) {
        LlmProviders.Provider p = LlmProviders.get(provider);
        String base = p == null ? "" : p.baseUrl();
        return base.replaceAll("/+$", "") + "/chat/completions";
    }

    private static int statusOf(String err) {
        try {
            int s = err.indexOf("HTTP ") + 5;
            int e = err.indexOf('\uff1a', s);
            if (s < 5 || e < 0) return 0;
            return Integer.parseInt(err.substring(s, e).trim());
        } catch (Exception ex) {
            return 0;
        }
    }

    private static String bodyOf(String err) {
        int i = err.indexOf('\uff1a');
        return i >= 0 ? err.substring(i + 1) : "";
    }
}
