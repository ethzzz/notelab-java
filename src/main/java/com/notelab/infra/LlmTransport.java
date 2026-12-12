package com.notelab.infra;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务调用使用的流式回调与工具消息类型。
 */
public final class LlmTransport {
    private LlmTransport() {}

    /** 流式增量回调 */
    @FunctionalInterface
    public interface Handler {
        void onDelta(String delta);
    }

    /** 模型返回的单次工具调用请求（arguments 保留原始 JSON 字符串，便于解析失败时回喂模型自修） */
    public record ToolCall(String id, String name, String arguments) {
        public Map<String, Object> toOpenAiMap() {
            return Map.of(
                    "id", id == null ? "" : id,
                    "type", "function",
                    "function", Map.of(
                            "name", name == null ? "" : name,
                            "arguments", arguments == null ? "{}" : arguments
                    )
            );
        }
    }

    /** Agent 单步推理结果：正文 + 工具调用列表 + 结束原因 */
    public record ToolTurn(String content, List<ToolCall> toolCalls, String finishReason) {
        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }

        /** 转换为可直接追加进对话历史的 assistant 消息（兼容下一轮 role="tool" 结果回传） */
        public Map<String, Object> toAssistantMessage() {
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("role", "assistant");
            msg.put("content", (content == null || content.isEmpty()) && hasToolCalls()
                    ? null
                    : (content == null ? "" : content));
            if (hasToolCalls()) {
                msg.put("tool_calls", toolCalls.stream().map(ToolCall::toOpenAiMap).toList());
            }
            return msg;
        }
    }
}
