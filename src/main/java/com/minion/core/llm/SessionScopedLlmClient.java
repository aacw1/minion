package com.minion.core.llm;

import com.google.gson.JsonObject;

import java.util.List;

/** 固定网关会话标识（请求头 session-id）的 {@link LlmClient} 视图。
 *
 *  <p>主代理与多个并行子代理共用同一底层客户端（会话内只有一个 okhttp 客户端），
 *  session-id 必须随每次请求携带，不能存成客户端可变字段。本类把「一个固定 id + 一个 delegate」
 *  组合成独立视图：主代理 = 会话 UUID，子代理 = UUID-sub-N，压缩沿用各自视图的 id。</p>
 *
 *  <p>支持嵌套包装（子代理视图包主代理视图）：无 sessionId 参数的重载使用本视图固定 id；
 *  带 sessionId 的重载把入参原样透传给 delegate，使外层显式传入的子代理 id 不被内层固定值覆盖。</p>
 */
public final class SessionScopedLlmClient implements LlmClient {

    private final LlmClient delegate;
    /** 本视图固定的 session-id（可为 null：旧会话无 UUID → 不带该请求头） */
    private volatile String sessionId;

    public SessionScopedLlmClient(LlmClient delegate, String sessionId) {
        this.delegate = delegate;
        this.sessionId = sessionId;
    }

    /** 本视图固定的 session-id（诊断/测试用；可为 null） */
    public String sessionId() { return sessionId; }

    /** 会话身份变化时更新固定 id（仅 /new 复用同一 AgentLoop 实例的旧接口路径；
     *  生产新会话走 SessionManager.createSession 新建会话与新包装；该实例被 ContextManager 共享时一并生效）。 */
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }

    @Override
    public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
            throws LlmException {
        delegate.streamChat(messages, tools, handler, sessionId);
    }

    @Override
    public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler,
                           String sessionId) throws LlmException {
        delegate.streamChat(messages, tools, handler, sessionId);
    }

    @Override
    public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
        return delegate.completeChat(messages, systemPrompt, sessionId);
    }

    @Override
    public String completeChat(List<Message> messages, String systemPrompt, String sessionId)
            throws LlmException {
        return delegate.completeChat(messages, systemPrompt, sessionId);
    }

    @Override
    public void cancel() { delegate.cancel(); }

    @Override
    public void close() { delegate.close(); }
}
