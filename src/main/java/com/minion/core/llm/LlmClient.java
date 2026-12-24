package com.minion.core.llm;

import com.google.gson.JsonObject;

import java.util.List;

public interface LlmClient {
    /** 流式对话；handler 回调在调用线程。tools 为空列表/null 表示不带工具。 */
    void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
            throws LlmException;

    /** 带网关会话标识的流式对话（请求头 session-id，用于网关缓存）；
     *  sessionId 为空/null 时等价旧调用（不带该头）。默认忽略 id，保持既有实现/测试桩兼容。 */
    default void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler,
                            String sessionId) throws LlmException {
        streamChat(messages, tools, handler);
    }

    /** 非流式对话（压缩等内部请求），返回 content */
    String completeChat(List<Message> messages, String systemPrompt) throws LlmException;

    /** 带网关会话标识的非流式对话（压缩请求同样带 session-id）；默认忽略 id */
    default String completeChat(List<Message> messages, String systemPrompt, String sessionId)
            throws LlmException {
        return completeChat(messages, systemPrompt);
    }

    /** 中断进行中的请求（Ctrl+C / 用户打断） */
    default void cancel() { }

    /** 释放底层资源（HTTP 连接池/线程）；默认无操作。关闭后不可再发起请求 */
    default void close() { }
}
