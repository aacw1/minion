package com.minion.core.llm;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 2026-12-24：固定 session-id 的 LLM 客户端视图（per-request 带值，支持嵌套包装） */
public class SessionScopedLlmClientTest {

    /** 只记录收到的 sessionId 的 delegate */
    private static final class Recorder implements LlmClient {
        final List<String> streamIds = new ArrayList<String>();
        final List<String> completeIds = new ArrayList<String>();
        int cancels;
        int closes;

        @Override public void streamChat(List<Message> m, List<JsonObject> t, StreamHandler h)
                throws LlmException {
            streamChat(m, t, h, null);
        }

        @Override public void streamChat(List<Message> m, List<JsonObject> t, StreamHandler h,
                                         String sessionId) {
            streamIds.add(sessionId);
        }

        @Override public String completeChat(List<Message> m, String systemPrompt)
                throws LlmException {
            return completeChat(m, systemPrompt, null);
        }

        @Override public String completeChat(List<Message> m, String systemPrompt, String sessionId) {
            completeIds.add(sessionId);
            return "ok";
        }

        @Override public void cancel() { cancels++; }
        @Override public void close() { closes++; }
    }

    private static StreamHandler noopHandler() {
        return new StreamHandler() {
            @Override public void onFinish(String f, Usage u, List<ToolCall> t) { }
        };
    }

    private static final List<Message> ONE = Collections.singletonList(Message.user("hi"));

    @Test
    public void oldStyleCallsUseFixedId_lifecycleDelegated() throws Exception {
        Recorder rec = new Recorder();
        SessionScopedLlmClient c = new SessionScopedLlmClient(rec, "u-1");
        c.streamChat(ONE, null, noopHandler());
        assertEquals("u-1", rec.streamIds.get(0));
        assertEquals("ok", c.completeChat(ONE, "sys"));
        assertEquals("u-1", rec.completeIds.get(0));
        c.cancel();
        c.close();
        assertEquals(1, rec.cancels);
        assertEquals(1, rec.closes);
        assertEquals("u-1", c.sessionId());
    }

    @Test
    public void nestedScope_explicitIdPassesThroughOuterWrapper() throws Exception {
        Recorder rec = new Recorder();
        SessionScopedLlmClient main = new SessionScopedLlmClient(rec, "main-uuid");
        SessionScopedLlmClient sub = new SessionScopedLlmClient(main, "main-uuid-sub-2");
        sub.streamChat(ONE, null, noopHandler());
        assertEquals("子代理视图的固定 id 经内层包装透传到 delegate",
                "main-uuid-sub-2", rec.streamIds.get(0));
        sub.completeChat(ONE, "sys");
        assertEquals("main-uuid-sub-2", rec.completeIds.get(0));
        // 显式带 id 的重载原样透传（外层覆盖）
        sub.streamChat(ONE, null, noopHandler(), "explicit");
        assertEquals("explicit", rec.streamIds.get(1));
        sub.completeChat(ONE, "sys", "explicit-2");
        assertEquals("explicit-2", rec.completeIds.get(1));
    }

    @Test
    public void nullFixedIdStaysNull_noHeaderSentByDeepSeek() throws Exception {
        Recorder rec = new Recorder();
        SessionScopedLlmClient c = new SessionScopedLlmClient(rec, null);
        c.completeChat(ONE, "sys");
        assertNull("旧会话无 UUID：视图 id 为 null，DeepSeekClient 不会发 session-id 头",
                rec.completeIds.get(0));
    }
}
