package com.minion.core.llm;

import java.util.List;

public interface StreamHandler {
    default void onThinking(String delta) { }
    default void onContent(String delta) { }
    default void onUsage(Usage usage) { }
    void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls);
    default void onError(LlmException e) { }
    /** 服务端错误载荷（HTTP 200 的 SSE error 事件：`event: error` + 单行 `data:` JSON）；默认忽略 */
    default void onServerError(String code, String message) { }
    /** HTTP 200 响应体的原始行（按读取顺序原样回调，含 data:/event:/空行）；仅用于诊断展示，默认忽略 */
    default void onRawResponseLine(String line) { }
}
