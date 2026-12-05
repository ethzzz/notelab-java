package com.notelab.infra;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 协议无关的大模型传输层（支持纯文本同步/流式对话 + OpenAI Tool Calling 结构化单步推理）。
 */
public interface LlmTransport {

    /** 流式增量回调 */
    @FunctionalInterface
    interface Handler {
        void onDelta(String delta);
    }

    /** 模型返回的单次工具调用请求（arguments 保留原始 JSON 字符串，便于解析失败时回喂模型自修） */
    record ToolCall(String id, String name, String arguments) {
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
    record ToolTurn(String content, List<ToolCall> toolCalls, String finishReason) {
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

    /** 非流式纯文本对话；失败抛 {@link LlmException} */
    String complete(String provider, String model, List<Map<String, String>> messages, int timeoutSec)
            throws Exception;

    /** 流式纯文本对话；返回 null 表示正常结束，非 null 为上游错误描述 */
    String stream(String provider, String model, List<Map<String, String>> messages,
                  int timeoutSec, boolean disableThinking, Handler handler) throws Exception;

    /** Agent 单步推理（支持 tools schema、tool_calls 解析与 role="tool" 结构化消息） */
    default ToolTurn completeWithTools(String provider, String model, List<Map<String, Object>> messages,
                                       List<Map<String, Object>> tools, Object toolChoice,
                                       int timeoutSec, boolean disableThinking) throws Exception {
        throw new UnsupportedOperationException("当前协议尚未实现 Tool Calling：" + provider);
    }
}
