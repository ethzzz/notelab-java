package com.notelab.infra;

import com.fasterxml.jackson.databind.JsonNode;
import com.notelab.common.JsonUtil;
import com.notelab.common.RequestLoggingFilter;
import com.notelab.infra.LlmTransport.Handler;
import com.notelab.infra.LlmTransport.ToolCall;
import com.notelab.infra.LlmTransport.ToolTurn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Model Gateway 项目 API。模型别名授权与供应商选择由网关处理。 */
public final class ModelGatewayClient {
    private static final Logger log = LoggerFactory.getLogger(ModelGatewayClient.class);
    private static final ScheduledThreadPoolExecutor STREAM_TIMEOUTS = new ScheduledThreadPoolExecutor(1, r -> {
        Thread thread = new Thread(r, "model-gateway-stream-timeout");
        thread.setDaemon(true);
        return thread;
    });
    static {
        STREAM_TIMEOUTS.setRemoveOnCancelPolicy(true);
    }

    public record Usage(int prompt, int completion, int total) {
        private static final Usage EMPTY = new Usage(0, 0, 0);

        private static Usage from(JsonNode node) {
            int prompt = node.path("prompt_tokens").asInt(0);
            int completion = node.path("completion_tokens").asInt(0);
            return new Usage(prompt, completion, node.path("total_tokens").asInt(prompt + completion));
        }
    }

    @FunctionalInterface
    public interface UsageRecorder {
        void record(String alias, boolean ok, Integer status, Usage usage, boolean stream);
    }

    private final URI api;
    private final String projectKey;
    private final UsageRecorder usageRecorder;

    public ModelGatewayClient(String baseUrl, String projectKey, UsageRecorder usageRecorder) {
        this.api = apiUri(baseUrl);
        this.projectKey = projectKey.trim();
        this.usageRecorder = usageRecorder;
    }

    public boolean configured() {
        return api != null && !projectKey.isEmpty();
    }

    public List<String> models() {
        var response = send(request("models", 10).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new LlmException(response.statusCode(), response.body());
        JsonNode data = parse(response.body()).path("data");
        if (!data.isArray()) throw new LlmException(502, "网关返回的模型清单格式无效");
        List<String> aliases = new ArrayList<>();
        for (JsonNode model : data) {
            if (model.path("id").isTextual()) aliases.add(model.path("id").asText());
        }
        return List.copyOf(aliases);
    }

    public ToolTurn complete(String alias, List<? extends Map<String, ?>> messages, Completion options) {
        Map<String, Object> body = payload(alias, messages, false, options.disableThinking());
        if (options.maxTokens() != null && options.maxTokens() > 0) {
            body.put("max_tokens", options.maxTokens());
        }
        if (options.tools() != null && !options.tools().isEmpty()) {
            body.put("tools", options.tools());
            if (options.toolChoice() != null) body.put("tool_choice", options.toolChoice());
        }
        HttpRequest req = chatRequest(body, options.timeoutSec());
        Integer status = null;
        Usage usage = Usage.EMPTY;
        boolean ok = false;
        try {
            var response = send(req, HttpResponse.BodyHandlers.ofString());
            status = response.statusCode();
            logFallbackIfNeeded(alias, response);
            if (status != 200) throw new LlmException(status, response.body());
            JsonNode json = parse(response.body());
            usage = Usage.from(json.path("usage"));
            ToolTurn turn = toolTurn(json.at("/choices/0"));
            ok = true;
            return turn;
        } finally {
            usageRecorder.record(alias, ok, status, usage, false);
        }
    }

    public record Completion(List<Map<String, Object>> tools, Object toolChoice,
                             int timeoutSec, boolean disableThinking, Integer maxTokens) {
        public Completion(List<Map<String, Object>> tools, Object toolChoice,
                          int timeoutSec, boolean disableThinking) {
            this(tools, toolChoice, timeoutSec, disableThinking, null);
        }
    }

    public String stream(String alias, List<Map<String, String>> messages, int timeoutSec,
                         boolean disableThinking, Handler handler) {
        Map<String, Object> body = payload(alias, messages, true, disableThinking);
        body.put("stream_options", Map.of("include_usage", true));
        HttpRequest req = chatRequest(body, timeoutSec);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        Integer status = null;
        var result = new StreamResult();
        try {
            var response = send(req, HttpResponse.BodyHandlers.ofInputStream());
            status = response.statusCode();
            logFallbackIfNeeded(alias, response);
            try (InputStream input = response.body()) {
                var timedOut = new AtomicBoolean();
                var timeout = STREAM_TIMEOUTS.schedule(() -> {
                    timedOut.set(true);
                    try {
                        input.close();
                    } catch (IOException ignored) {
                    }
                }, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                try {
                    if (status != 200) {
                        return new LlmException(status,
                                new String(input.readNBytes(4096), StandardCharsets.UTF_8)).messageFull();
                    }
                    readStream(input, handler, result);
                } catch (IOException e) {
                    return timedOut.get() ? "模型响应超时" : "模型流式响应中断";
                } finally {
                    timeout.cancel(false);
                }
                if (timedOut.get()) {
                    result.done = false;
                    return "模型响应超时";
                }
                return result.done ? null : "模型流式响应提前结束";
            } catch (IOException e) {
                return "模型流式响应中断";
            }
        } catch (LlmException e) {
            return e.messageFull();
        } finally {
            usageRecorder.record(alias, result.done, status, result.usage, true);
        }
    }

    private static void readStream(InputStream input, Handler handler, StreamResult result) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        var event = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data:")) {
                if (!event.isEmpty()) event.append('\n');
                event.append(line.substring(5).stripLeading());
            } else if (line.isEmpty() && !event.isEmpty()) {
                String data = event.toString().trim();
                event.setLength(0);
                if ("[DONE]".equals(data)) {
                    result.done = true;
                    return;
                }
                if (!data.isEmpty()) acceptEvent(data, handler, result);
            }
        }
    }

    private static void acceptEvent(String data, Handler handler, StreamResult result) {
        JsonNode node = parse(data);
        if (node.hasNonNull("error")) throw new LlmException(502, "网关返回了流式错误");
        if (node.hasNonNull("usage")) result.usage = Usage.from(node.path("usage"));
        String delta = node.at("/choices/0/delta/content").asText("");
        if (!delta.isEmpty()) handler.onDelta(delta);
    }

    private static final class StreamResult {
        private Usage usage = Usage.EMPTY;
        private boolean done;
    }

    private static ToolTurn toolTurn(JsonNode choice) {
        JsonNode message = choice.path("message");
        if (!message.isObject()) throw new LlmException(502, "网关返回的模型响应格式无效");
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : message.path("tool_calls")) {
            JsonNode fn = call.path("function");
            if (fn.isObject()) {
                calls.add(new ToolCall(call.path("id").asText(""), fn.path("name").asText(""),
                        fn.path("arguments").asText("{}")));
            }
        }
        return new ToolTurn(message.path("content").asText(""), List.copyOf(calls),
                choice.path("finish_reason").asText(""));
    }

    private static Map<String, Object> payload(String alias, List<? extends Map<String, ?>> messages,
                                                boolean stream, boolean disableThinking) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", alias);
        body.put("messages", messages);
        body.put("stream", stream);
        if (disableThinking) body.put("enable_thinking", false);
        return body;
    }

    private HttpRequest chatRequest(Map<String, Object> body, int timeoutSec) {
        return request("chat/completions", timeoutSec).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JsonUtil.write(body))).build();
    }

    private HttpRequest.Builder request(String path, int timeoutSec) {
        if (!configured()) throw new LlmException(503, "未配置 model-gateway 项目连接");
        HttpRequest.Builder builder = HttpRequest.newBuilder(api.resolve(path))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Authorization", "Bearer " + projectKey);
        String rid = MDC.get(RequestLoggingFilter.RID_MDC_KEY);
        if (rid != null && !rid.isBlank()) {
            builder.header(RequestLoggingFilter.RID_HEADER, rid);
        }
        return builder;
    }

    private static void logFallbackIfNeeded(String alias, HttpResponse<?> response) {
        if ("1".equals(response.headers().firstValue("X-Gateway-Fallback").orElse(""))) {
            log.info("model-gateway 已自动切换至备选模型（alias={}，status={}）", alias, response.statusCode());
        }
    }

    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler) {
        try {
            return HttpConnection.CLIENT.send(req, handler);
        } catch (HttpTimeoutException e) {
            throw new LlmException(504, "模型响应超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(502, "模型请求已中断");
        } catch (IOException e) {
            throw new LlmException(502, "无法连接 model-gateway");
        }
    }

    private static final class HttpConnection {
        private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    private static JsonNode parse(String body) {
        try {
            JsonNode node = JsonUtil.parse(body);
            if (node != null && node.isObject()) return node;
        } catch (Exception ignored) {
        }
        throw new LlmException(502, "网关返回的 JSON 格式无效");
    }

    private static URI apiUri(String url) {
        try {
            URI uri = URI.create(url.trim().replaceAll("/+$", "") + "/");
            if (("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null
                    && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                    && uri.getPath().endsWith("/v1/")) return uri;
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }
}
