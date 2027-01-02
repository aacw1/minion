package com.minion.core.llm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class DeepSeekClientTest {

    private MockWebServer server;

    @Before
    public void setup() { server = new MockWebServer(); }

    @After
    public void teardown() throws Exception { server.shutdown(); }

    private DeepSeekClient newClient() {
        return newClient("deepseek", true, "max");
    }

    private DeepSeekClient newClient(String provider, boolean thinking, String reasoningEffort) {
        return new DeepSeekClient(server.url("/").toString(),
                "sk-test", "deepseek-v4-flash", thinking, reasoningEffort, provider);
    }

    private DeepSeekClient newClientWithAgile(String provider, String agileUserId) {
        return new DeepSeekClient(server.url("/").toString(), "sk-test", "deepseek-v4-flash",
                true, "max", provider, agileUserId);
    }

    /** 2026-12-24：带 sessionId 的流式请求发送 session-id 头；旧重载 / null / 空白不发该头 */
    @Test
    public void sessionIdHeader_sentOnStreamWhenProvided() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n";
        for (int i = 0; i < 3; i++) {
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setChunkedBody(sse, 1));
        }
        DeepSeekClient client = newClient();
        try {
            StreamHandler handler = new StreamHandler() {
                @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
            };
            String id = "11111111-1111-4111-8111-111111111111";
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, handler, id);
            RecordedRequest req = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(req);
            assertEquals("带 sessionId 的请求必须发送 session-id 头", id, req.getHeader("session-id"));

            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, handler);
            RecordedRequest legacy = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(legacy);
            assertNull("旧 3 参重载不得发送 session-id 头", legacy.getHeader("session-id"));

            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, handler, "   ");
            RecordedRequest blank = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(blank);
            assertNull("空白 sessionId 不得发送 session-id 头", blank.getHeader("session-id"));
        } finally {
            client.close();
        }
    }

    /** 2026-12-24：压缩用 completeChat 带 sessionId 时同样发送 session-id 头；不带则无该头 */
    @Test
    public void sessionIdHeader_sentOnCompleteChatWhenProvided() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"summary\"}}]}\n\ndata: [DONE]\n\n";
        for (int i = 0; i < 2; i++) {
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setChunkedBody(sse, 1));
        }
        DeepSeekClient client = newClient();
        try {
            String id = "22222222-2222-4222-8222-222222222222";
            assertEquals("summary", client.completeChat(
                    Collections.<Message>singletonList(Message.user("hi")), "sys", id));
            RecordedRequest req = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(req);
            assertEquals("压缩请求同样必须发送 session-id 头", id, req.getHeader("session-id"));

            assertEquals("summary", client.completeChat(
                    Collections.<Message>singletonList(Message.user("hi")), "sys"));
            RecordedRequest legacy = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(legacy);
            assertNull("旧 2 参 completeChat 不得发送 session-id 头", legacy.getHeader("session-id"));
        } finally {
            client.close();
        }
    }

    /** 云桌面编号：模型配置非空时主/子代理流式请求与压缩请求都带 agile-user-id；6 参旧构造/空白不发。 */
    @Test
    public void agileUserIdHeader_sentOnModelRequestsWhenProvided_blankOrLegacyOmitted() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n";
        for (int i = 0; i < 5; i++) {
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setChunkedBody(sse, 1));
        }
        final StreamHandler handler = new StreamHandler() {
            @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
        };
        DeepSeekClient qwen = newClientWithAgile("qwen", " desk-qwen ");
        DeepSeekClient deepseek = newClientWithAgile("deepseek", "desk-ds");
        DeepSeekClient blank = newClientWithAgile("deepseek", "   ");
        DeepSeekClient legacy = newClient();
        try {
            qwen.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, handler, "sid-1");
            RecordedRequest r1 = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(r1);
            assertEquals("qwen 请求应带 agile-user-id（去首尾空白）", "desk-qwen", r1.getHeader("agile-user-id"));
            assertEquals("session-id 行为不变", "sid-1", r1.getHeader("session-id"));

            assertEquals("ok", qwen.completeChat(Collections.<Message>singletonList(Message.user("hi")), "sys"));
            RecordedRequest r2 = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(r2);
            assertEquals("压缩请求同样应带 agile-user-id", "desk-qwen", r2.getHeader("agile-user-id"));

            deepseek.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, handler);
            RecordedRequest r3 = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(r3);
            assertEquals("deepseek 请求应带 agile-user-id", "desk-ds", r3.getHeader("agile-user-id"));

            legacy.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, handler);
            RecordedRequest r4 = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(r4);
            assertNull("旧 6 参构造不得发送 agile-user-id", r4.getHeader("agile-user-id"));

            blank.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, handler);
            RecordedRequest r5 = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(r5);
            assertNull("空白 agileUserId 不得发送该头", r5.getHeader("agile-user-id"));
        } finally {
            qwen.close();
            deepseek.close();
            blank.close();
            legacy.close();
        }
    }

    @Test
    public void streamChat_parsesDeltasAndFinish() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"思考片段\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"，世界\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{}}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50,\"completion_tokens_details\":{\"reasoning_tokens\":20}}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final StringBuilder thinking = new StringBuilder();
        final StringBuilder content = new StringBuilder();
        final CountDownLatch done = new CountDownLatch(1);
        final List<Object> out = new ArrayList<Object>();

        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")),
                null, new StreamHandler() {
                    @Override
                    public void onThinking(String delta) { thinking.append(delta); }
                    @Override
                    public void onContent(String delta) { content.append(delta); }
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        out.add(finishReason);
                        out.add(usage);
                        done.countDown();
                    }
                });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("思考片段", thinking.toString());
        assertEquals("你好，世界", content.toString());
        assertEquals("stop", out.get(0));
        Usage usage = (Usage) out.get(1);
        assertEquals(100, usage.inputTokens);
        assertEquals(50, usage.outputTokens);
        assertEquals(20, usage.reasoningTokens);

        RecordedRequest req = server.takeRequest();
        String body = req.getBody().readUtf8();
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        assertEquals("deepseek-v4-flash", json.get("model").getAsString());
        assertTrue(json.get("stream").getAsBoolean());
        assertEquals("max", json.get("reasoning_effort").getAsString());
        assertEquals("enabled", json.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(json.has("stream_options")); // deepseek 零回归：不发送 stream_options
    }

    @Test
    public void streamChat_parsesToolCallDeltas() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"Read\",\"arguments\":\"\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"path\\\":\\\"a\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\".txt\\\"}\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final CountDownLatch done = new CountDownLatch(1);
        final List<Object> out = new ArrayList<Object>();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("读文件")),
                null, new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        out.add(finishReason);
                        out.add(toolCalls);
                        done.countDown();
                    }
                });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("tool_calls", out.get(0));
        List<ToolCall> tcs = (List<ToolCall>) out.get(1);
        assertEquals(1, tcs.size());
        assertEquals("call_1", tcs.get(0).id);
        assertEquals("Read", tcs.get(0).name);
        assertEquals("{\"path\":\"a.txt\"}", tcs.get(0).arguments);
    }

    @Test
    public void request_roundTripsReasoningContent() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        Message assistant = Message.assistant("已分析");
        assistant.reasoningContent = "历史思考";
        List<Message> messages = new ArrayList<Message>();
        messages.add(Message.user("继续"));
        messages.add(assistant);
        newClient().streamChat(messages, null, new StreamHandler() {
            @Override
            public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
        });
        RecordedRequest req = server.takeRequest();
        String body = req.getBody().readUtf8();
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        assertEquals("历史思考", json.getAsJsonArray("messages").get(1).getAsJsonObject()
                .get("reasoning_content").getAsString());
    }

    @Test
    public void httpError_mapsToLlmException() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(429).setBody("rate limited"));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("x")), null,
                    new StreamHandler() {
                        @Override
                        public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                    });
            fail("should throw");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.RATE_LIMIT, e.type);
            assertTrue(e.retryable);
        }
    }

    @Test
    public void completeChat_returnsContent() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"摘要结果\"}}]}\n\ndata: [DONE]\n\n", 1));
        String r = newClient().completeChat(Collections.<Message>singletonList(Message.user("压缩")), "你是一个压缩器");
        assertEquals("摘要结果", r);
    }

    @Test
    public void cancel_killsAllInFlightRequests() throws Exception {
        // 两个并发请求都延迟响应体，保持 in-flight；cancel() 必须同时取消两者（多子 agent 并行安全）
        // 注：body 延迟 2s，确保 cancel 后 server 侧线程在 teardown 5s 等待窗口内自然结束
        server.enqueue(new MockResponse().setBodyDelay(2, TimeUnit.SECONDS)
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\ndata: [DONE]\n\n", 1));
        server.enqueue(new MockResponse().setBodyDelay(2, TimeUnit.SECONDS)
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"y\"}}]}\n\ndata: [DONE]\n\n", 1));
        final DeepSeekClient client = newClient();
        final List<String> outcomes = Collections.synchronizedList(new ArrayList<String>());
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    client.streamChat(Collections.<Message>singletonList(Message.user("x")), null,
                            new StreamHandler() {
                                @Override
                                public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                            });
                    outcomes.add("ok");
                } catch (LlmException e) {
                    outcomes.add(e.type.name());
                }
            }
        };
        Thread t1 = new Thread(task);
        Thread t2 = new Thread(task);
        t1.start();
        t2.start();
        // 两个请求都已到达 server（= 都已进入 execute，call 已在 in-flight 集合中）
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS));
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS));
        client.cancel(); // 必须同时取消两个在途请求
        t1.join(5000);
        t2.join(5000);
        assertFalse(t1.isAlive());
        assertFalse(t2.isAlive());
        assertEquals(2, outcomes.size());
        for (String o : outcomes) assertEquals("NETWORK", o);
    }

    /**
     * qwen 流式每 chunk 的 delta 同时携带 content 与 reasoning_content 字段（另一个为空字符串，
     * 非 null）。空字符串增量不得转发给 handler——否则 ChatView 每正文 chunk 追加一段，
     * 界面表现为"同一段问候语不停重复"（qwen3.8-max 线上实证）。
     */
    @Test
    public void streamChat_ignoresEmptyStringDeltas() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"\",\"reasoning_content\":\"We\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"\",\"reasoning_content\":\" need answer\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"Hello! How\",\"reasoning_content\":\"\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\" can I help you\",\"reasoning_content\":\"\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"\",\"reasoning_content\":\"\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final StringBuilder thinking = new StringBuilder();
        final StringBuilder content = new StringBuilder();
        final List<String> thinkingDeltas = new ArrayList<String>();
        final List<String> contentDeltas = new ArrayList<String>();
        final CountDownLatch done = new CountDownLatch(1);
        newClient("qwen", true, "max").streamChat(
                Collections.<Message>singletonList(Message.user("asdasd")), null,
                new StreamHandler() {
                    @Override public void onThinking(String delta) {
                        thinking.append(delta);
                        thinkingDeltas.add(delta);
                    }
                    @Override public void onContent(String delta) {
                        content.append(delta);
                        contentDeltas.add(delta);
                    }
                    @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        done.countDown();
                    }
                });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        // 累积不变（空串 append 无影响），但增量不得把空字符串转发给 UI
        assertEquals("We need answer", thinking.toString());
        assertEquals("Hello! How can I help you", content.toString());
        for (String d : thinkingDeltas) assertFalse("思考增量不得为空串: " + d, d.isEmpty());
        for (String d : contentDeltas) assertFalse("正文增量不得为空串: " + d, d.isEmpty());
    }

    /** S7：reasoning_tokens 为 null 时不得崩溃（getAsInt 抛 UOE → 整轮流中断） */
    @Test
    public void streamChat_reasoningTokensNull_doesNotCrash() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{}}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50,\"completion_tokens_details\":{\"reasoning_tokens\":null}}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final CountDownLatch done = new CountDownLatch(1);
        final StringBuilder content = new StringBuilder();
        final Usage[] usage = new Usage[1];
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")),
                null, new StreamHandler() {
                    @Override
                    public void onContent(String delta) { content.append(delta); }
                    @Override
                    public void onFinish(String finishReason, Usage u, List<ToolCall> toolCalls) {
                        usage[0] = u;
                        done.countDown();
                    }
                });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("你好", content.toString());
        assertEquals(100, usage[0].inputTokens);
        assertEquals(50, usage[0].outputTokens);
        assertEquals(0, usage[0].reasoningTokens); // null 守卫：不解析为 0
    }

    @Test
    public void streamChat_emptyChoicesChunkStillParsesUsage() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50,\"completion_tokens_details\":{\"reasoning_tokens\":20}}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final CountDownLatch done = new CountDownLatch(1);
        final List<Object> out = new ArrayList<Object>();
        final StringBuilder content = new StringBuilder();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")),
                null, new StreamHandler() {
                    @Override
                    public void onContent(String delta) { content.append(delta); }
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        out.add(finishReason);
                        out.add(usage);
                        done.countDown();
                    }
                });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("你好", content.toString());
        assertEquals("stop", out.get(0));
        Usage usage = (Usage) out.get(1);
        assertEquals(100, usage.inputTokens);
        assertEquals(50, usage.outputTokens);
        assertEquals(20, usage.reasoningTokens);
    }

    // ===== 多供应商：thinkingParams 纯函数 =====

    @Test
    public void thinkingParams_deepseekEnabled() {
        JsonObject p = DeepSeekClient.thinkingParams("deepseek", true, "max");
        assertNotNull(p);
        assertEquals("enabled", p.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("max", p.get("reasoning_effort").getAsString());
    }

    @Test
    public void thinkingParams_deepseekDisabled_returnsNull() {
        assertNull(DeepSeekClient.thinkingParams("deepseek", false, "max"));
    }

    @Test
    public void thinkingParams_qwenEnabled() {
        JsonObject p = DeepSeekClient.thinkingParams("qwen", true, "max");
        assertNotNull(p);
        assertTrue(p.get("enable_thinking").getAsBoolean());
        assertFalse(p.has("thinking"));
        assertEquals("max", p.get("reasoning_effort").getAsString());
    }

    @Test
    public void thinkingParams_qwenEnabled_xhigh() {
        JsonObject p = DeepSeekClient.thinkingParams("qwen", true, "xhigh");
        assertNotNull(p);
        assertTrue(p.get("enable_thinking").getAsBoolean());
        assertEquals("xhigh", p.get("reasoning_effort").getAsString());
    }

    @Test
    public void thinkingParams_qwenDisabled() {
        JsonObject p = DeepSeekClient.thinkingParams("qwen", false, "max");
        assertNotNull(p);
        assertFalse(p.get("enable_thinking").getAsBoolean());
    }

    @Test
    public void thinkingParams_unknownProvider_fallsBackToDeepseek() {
        JsonObject p = DeepSeekClient.thinkingParams("other", true, "max");
        assertNotNull(p);
        assertEquals("enabled", p.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("max", p.get("reasoning_effort").getAsString());
    }

    // ===== 多供应商：qwen 请求体 =====

    @Test
    public void request_qwenEnabled_sendsEnableThinkingAndStreamOptions() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        newClient("qwen", true, "max").streamChat(
                Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                });
        RecordedRequest req = server.takeRequest();
        JsonObject json = JsonParser.parseString(req.getBody().readUtf8()).getAsJsonObject();
        assertTrue(json.get("enable_thinking").getAsBoolean());
        assertFalse(json.has("thinking"));
        assertEquals("max", json.get("reasoning_effort").getAsString());
        assertTrue(json.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
    }

    @Test
    public void request_qwenDisabled_sendsEnableThinkingFalse() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        newClient("qwen", false, "max").streamChat(
                Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                });
        RecordedRequest req = server.takeRequest();
        JsonObject json = JsonParser.parseString(req.getBody().readUtf8()).getAsJsonObject();
        assertFalse(json.get("enable_thinking").getAsBoolean());
        assertTrue(json.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
    }

    @Test
    public void request_unknownProvider_fallsBackToDeepseekBody() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        newClient("other", true, "max").streamChat(
                Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                });
        RecordedRequest req = server.takeRequest();
        JsonObject json = JsonParser.parseString(req.getBody().readUtf8()).getAsJsonObject();
        assertEquals("enabled", json.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("max", json.get("reasoning_effort").getAsString());
        assertFalse(json.has("enable_thinking"));
        assertFalse(json.has("stream_options"));
    }

    @Test
    public void request_deepseekDisabled_sendsNoThinkingParams() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        newClient("deepseek", false, "max").streamChat(
                Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                });
        RecordedRequest req = server.takeRequest();
        JsonObject json = JsonParser.parseString(req.getBody().readUtf8()).getAsJsonObject();
        assertFalse(json.has("thinking"));
        assertFalse(json.has("reasoning_effort"));
        assertFalse(json.has("enable_thinking"));
        assertFalse(json.has("stream_options"));
    }

    /** 无任何响应：首增量看门狗在阈值内 cancel 请求，归类 TIMEOUT（不得误判为 NETWORK） */
    @Test
    public void streamChat_noFirstDeltaWithinThreshold_throwsTimeout() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        DeepSeekClient c = newClient();
        c.firstTokenTimeoutMs = 300;
        try {
            c.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, new StreamHandler() {
                @Override public void onThinking(String delta) { }
                @Override public void onContent(String delta) { }
                @Override public void onFinish(String f, Usage u, List<ToolCall> t) { }
            });
            fail("应在阈值内判定超时");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.TIMEOUT, e.type);
            assertTrue(e.retryable);
            assertTrue(e.getMessage(), e.getMessage().contains("内未收到模型输出"));
        } finally {
            c.close();
        }
    }

    /** 阈值内正常吐字：看门狗不得干扰流式（子线程提前 cancel，后续 chunk 照常） */
    @Test
    public void streamChat_firstDeltaInTime_watchdogStaysQuiet() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"世界\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        DeepSeekClient c = newClient();
        c.firstTokenTimeoutMs = 2000;
        final StringBuilder out = new StringBuilder();
        try {
            c.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, new StreamHandler() {
                @Override public void onContent(String delta) { out.append(delta); }
                @Override public void onFinish(String f, Usage u, List<ToolCall> t) { }
            });
        } finally {
            c.close();
        }
        assertEquals("你好世界", out.toString());
    }

    /** 用户 cancel：仍是网络错误而非超时（保证调用方按 interrupted 分支走，不进长重试） */
    @Test
    public void streamChat_userCancel_isNetworkNotTimeout() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        final DeepSeekClient c = newClient();
        c.firstTokenTimeoutMs = 60000; // 看门狗远不到期
        final LlmException[] thrown = new LlmException[1];
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    c.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, new StreamHandler() {
                        @Override public void onContent(String delta) { }
                        @Override public void onFinish(String f, Usage u, List<ToolCall> x) { }
                    });
                } catch (LlmException e) {
                    thrown[0] = e;
                }
            }
        });
        t.start();
        Thread.sleep(300);
        c.cancel();
        t.join(5000);
        assertNotNull(thrown[0]);
        assertEquals(LlmException.Type.NETWORK, thrown[0].type);
        c.close();
    }

    /** 域名解析失败：永久性网络故障，retryable=false（主/子循环据此短路不重试） */
    @Test
    public void unresolvableHost_isNonRetryableNetworkError() {
        DeepSeekClient c = new DeepSeekClient("http://minion-nonexistent-host.invalid/v1/chat/completions",
                "sk-test", "m", false, "low", "deepseek");
        try {
            c.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, new StreamHandler() {
                @Override public void onContent(String delta) { }
                @Override public void onFinish(String f, Usage u, List<ToolCall> t) { }
            });
            fail("解析不出的域名必须报错");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.NETWORK, e.type);
            assertFalse("DNS 失败属永久性故障，不得进长重试", e.retryable);
            assertTrue(e.getMessage(), e.getMessage().contains("请检查设置中的 API 地址"));
        } finally {
            c.close();
        }
    }

    /** HTTP 200 之外的成功码但无响应体（204 无 body）→ EMPTY_RESPONSE 且可重试（按 500 类） */
    @Test
    public void emptyResponseBody_isRetryableEmptyResponse() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(204));
        DeepSeekClient client = new DeepSeekClient(
                server.url("/v1/chat/completions").toString(), "sk-test", "m",
                false, null, "deepseek");
        try {
            client.streamChat(Collections.singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override
                        public void onFinish(String f, Usage u, List<ToolCall> t) { }
                    });
            fail("应抛 EMPTY_RESPONSE");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.EMPTY_RESPONSE, e.type);
            assertTrue(e.retryable);
        } finally {
            client.close();
        }
    }

    /** 有工具参数但 finish_reason 为 stop（兼容网关/代理）：归一为 tool_calls，防主循环丢弃工具调用 */
    @Test
    public void streamChat_toolCallsWithStopFinish_normalized() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
                + "\"type\":\"function\",\"function\":{\"name\":\"Read\",\"arguments\":\"{}\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));
        final List<Object> out = new ArrayList<Object>();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("读文件")),
                null, new StreamHandler() {
                    @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> tcs) {
                        out.add(finishReason);
                        out.add(tcs);
                    }
                });
        assertEquals("tool_calls", out.get(0));
        assertEquals(1, ((List<?>) out.get(1)).size());
    }

    /** 流被截断（无 [DONE] 也无 finish_reason）：不得把半轮 tool_calls 当成功返回。 */
    @Test
    public void streamChat_truncatedStreamWithToolCalls_throwsMalformed() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c2\","
                + "\"type\":\"function\",\"function\":{\"name\":\"Read\",\"arguments\":\"{}\"}}]}}]}\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));
        try {
            newClient().streamChat(Collections.<Message>singletonList(Message.user("读文件")),
                    null, new StreamHandler() {
                        @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> tcs) {
                            fail("截断流不应正常 onFinish");
                        }
                    });
            fail("缺少终止信号应抛 MALFORMED_RESPONSE");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
            assertTrue(e.retryable);
        }
    }

    /** P0-2：服务端发完 [DONE] 后保持连接（Content-Length 不补足）时，必须在 [DONE] 立即收尾，
     *  而不是阻塞到 READ_TIMEOUT（旧实现 300s 后抛 TIMEOUT，已渲染回复不入历史）。 */
    @Test
    public void streamChat_doneFrame_endsEvenIfPeerKeepsConnectionOpen() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"完整回复\"}}]}\n\n"
                + "data: [DONE]\n\n";
        MockResponse resp = new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse)
                .setSocketPolicy(SocketPolicy.KEEP_OPEN);
        // setBody 会写真实 Content-Length；手工调大模拟“对端不再补数据也不关连接”
        resp.setHeader("Content-Length", String.valueOf(sse.length() + 8192));
        server.enqueue(resp);

        final DeepSeekClient client = newClient();
        final StringBuilder content = new StringBuilder();
        final LlmException[] thrown = new LlmException[1];
        final CountDownLatch finished = new CountDownLatch(1);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                            new StreamHandler() {
                                @Override public void onContent(String delta) { content.append(delta); }
                                @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
                            });
                } catch (LlmException e) {
                    thrown[0] = e;
                } finally {
                    finished.countDown();
                }
            }
        });
        t.setDaemon(true);
        t.start();
        try {
            assertTrue("[DONE] 后应立即收尾，不得阻塞等对端关连接",
                    finished.await(2, TimeUnit.SECONDS));
        } finally {
            client.cancel();
            client.close();
            t.join(2000);
        }
        assertNull(thrown[0]);
        assertEquals("完整回复", content.toString());
    }

    /** P0-2：`[DONE]` 之后即使还有 data 帧也不再追加（协议已终止） */
    @Test
    public void streamChat_dataAfterDone_ignored() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"前\"}}]}\n\n"
                + "data: [DONE]\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"后\"}}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        final StringBuilder content = new StringBuilder();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override public void onContent(String delta) { content.append(delta); }
                    @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
                });
        assertEquals("前", content.toString());
    }

    /** 任一畸形帧即使出现在开头，也不能跳过坏帧继续接收后面的正常完成。 */
    @Test
    public void streamChat_anyMalformedFrame_throwsMalformed() throws Exception {
        String sse = "data: ping\n\n"
                + "data: {\"choices\":[\n\n"
                + "data: <html>502 Bad Gateway</html>\n\n"
                + "data: {\"choices\":[1]}\n\n"   // 合法 JSON 但 choices 元素不是对象：同样不得穿透
                + "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                            fail("畸形帧不得正常 onFinish");
                        }
                    });
            fail("任一畸形帧应抛 MALFORMED_RESPONSE");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
            assertTrue(e.retryable);
        } finally {
            client.close();
        }
    }

    /** 单个畸形帧就足够使整次响应无效，不再有“连续 5 个”阈值。 */
    @Test
    public void streamChat_singleMalformedFrame_noOutput_throwsMalformed() throws Exception {
        String sse = "data: ping\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
                    });
            fail("畸形帧应抛 MALFORMED_RESPONSE");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
            assertTrue(e.retryable);
            assertTrue(e.getMessage(), e.getMessage().contains("非法 SSE 数据帧"));
        } finally {
            client.close();
        }
    }

    /** 已收到正文后出现畸形帧：仍整次无效，不得降级成正常完成（正文可曾流式展示，由上层丢弃）。 */
    @Test
    public void streamChat_malformedAfterContent_throwsMalformed() throws Exception {
        StringBuilder sse = new StringBuilder("data: {\"choices\":[{\"delta\":{\"content\":\"正文\"}}]}\n\n");
        sse.append("data: {\"choices\":[\n\n");
        sse.append("data: {\"choices\":[{\"delta\":{\"content\":\"后文\"}}]}\n\n");
        sse.append("data: [DONE]\n\n");
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse.toString(), 1));
        final StringBuilder content = new StringBuilder();
        final List<Object> finishes = new ArrayList<Object>();
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onContent(String delta) { content.append(delta); }
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { finishes.add(f); }
                    });
            fail("已有正文也不能吞掉畸形帧后完成");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
        } finally {
            client.close();
        }
        assertEquals("正文", content.toString());
        assertTrue("畸形后不得再按正常完成提交", finishes.isEmpty());
    }

    /** 工具调用参数半截后遇到畸形帧：本次无效，绝不返回半截 tool_calls。 */
    @Test
    public void streamChat_malformedAfterToolCalls_throwsMalformed() throws Exception {
        StringBuilder sse = new StringBuilder(
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
                        + "\"type\":\"function\",\"function\":{\"name\":\"Read\",\"arguments\":\"{\\\"path\\\":\\\"a\""
                        + "}}]}}]}\n\n");
        sse.append("data: ping\n\n");
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse.toString(), 1));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
                    });
            fail("工具调用参数可能被截断时必须抛 MALFORMED_RESPONSE");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
        } finally {
            client.close();
        }
    }

    /** length 是显式截断结果：保留正文、丢弃全部工具调用、仍上报 usage，不伪装成正常 stop。 */
    @Test
    public void streamChat_length_returnsTruncatedTextWithoutToolCalls() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"半截正文\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
                + "\"type\":\"function\",\"function\":{\"name\":\"Read\",\"arguments\":\"{\\\"path\\\":\\\"a\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}],"
                + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":7}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        final String[] finish = new String[1];
        final List<ToolCall> calls = new ArrayList<ToolCall>();
        final Usage[] used = new Usage[1];
        final StringBuilder content = new StringBuilder();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override public void onContent(String delta) { content.append(delta); }
                    @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                        finish[0] = f;
                        used[0] = u;
                        calls.addAll(tcs);
                    }
                });
        assertEquals("半截正文", content.toString());
        assertEquals("length", finish[0]);
        assertTrue("截断的工具调用不得交给执行层", calls.isEmpty());
        assertEquals(7, used[0].outputTokens);
    }

    /** 未知 finish_reason 是协议异常，不按正常正文接受。 */
    @Test
    public void streamChat_unknownFinishReason_throwsMalformed() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"正文\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"weird\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                            fail("未知 finish_reason 不得正常 onFinish");
                        }
                    });
            fail("应抛 MALFORMED_RESPONSE");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
            assertTrue(e.retryable);
        } finally {
            client.close();
        }
    }

    /** 合法 JSON 但字段类型错误（choices/content）同样整次无效，不能静默当空增量跳过。 */
    @Test
    public void streamChat_wrongFieldTypes_throwMalformed() throws Exception {
        String[] badFrames = {
                "{\"choices\":\"bad\"}",
                "{\"choices\":[{\"delta\":{\"content\":123}}]}",
                "{\"choices\":[{\"delta\":{\"tool_calls\":{}}}]}",
                "{\"choices\":[{\"delta\":{}}],\"usage\":\"bad\"}"
        };
        for (String bad : badFrames) {
            String sse = "data: " + bad + "\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            server.enqueue(new MockResponse()
                    .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
            DeepSeekClient client = newClient();
            try {
                client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                        new StreamHandler() {
                            @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                                fail("字段类型畸形的帧不得被跳过: " + bad);
                            }
                        });
                fail("应抛 MALFORMED_RESPONSE: " + bad);
            } catch (LlmException e) {
                assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
            } finally {
                client.close();
            }
        }
    }

    /** 声明的工具调用缺完整参数：按可重试协议异常处理，不能作为完整工具批次交给执行层。 */
    @Test
    public void streamChat_incompleteToolArguments_throwsMalformed() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
                + "\"type\":\"function\",\"function\":{\"name\":\"Read\",\"arguments\":\"{\\\"path\\\":\\\"a\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                            fail("半截工具参数不得正常 onFinish");
                        }
                    });
            fail("应抛 MALFORMED_RESPONSE");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
            assertTrue(e.retryable);
        } finally {
            client.close();
        }
    }

    /** 懒初始化：构造/关闭不创建 OkHttpClient（启动恢复历史会话时不触发 JDK SSL/JCE 初始化） */
    @Test
    public void constructor_doesNotCreateHttpClientUntilFirstUse() {
        DeepSeekClient c = new DeepSeekClient("http://127.0.0.1:1/v1/chat/completions",
                "sk-test", "deepseek-v4-flash", true, "max", "deepseek");
        assertFalse(c.httpInitialized());
        c.close();
        assertFalse(c.httpInitialized());
    }

    /** 灵豆限额：HTTP 200 的 SSE error 帧 → onServerError 上报原始 code/message，流按正常完成收尾 */
    @Test
    public void streamChat_sseQuotaErrorFrame_reportsServerError() throws Exception {
        String sse = "data: {\"error\":{\"code\":\"RateLimitError\","
                + "\"message\":\"流量控制###灵豆达到限额，请稍后再试\",\"type\":\"RateLimit\"}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        final String[] got = new String[2];
        final StringBuilder content = new StringBuilder();
        final List<String> finishes = new ArrayList<String>();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override public void onServerError(String code, String message) {
                        got[0] = code;
                        got[1] = message;
                    }
                    @Override public void onContent(String delta) { content.append(delta); }
                    @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { finishes.add(f); }
                });
        assertEquals("RateLimitError", got[0]);
        assertTrue(got[1], got[1].contains("灵豆达到限额"));
        assertEquals("", content.toString());
        assertEquals(1, finishes.size());
    }

    /** 用户 Postman 实测格式：event: error 行 + 单行 data: JSON（event: 行本身跳过） */
    @Test
    public void streamChat_eventErrorSingleLineQuota_reportsServerError() throws Exception {
        String sse = "event: error\n"
                + "data: {\"error\":{\"code\":\"RateLimitError\",\"message\":\"灵豆达到限额\"}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        final String[] got = new String[2];
        final List<String> finishes = new ArrayList<String>();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override public void onServerError(String code, String message) {
                        got[0] = code;
                        got[1] = message;
                    }
                    @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { finishes.add(f); }
                });
        assertEquals("RateLimitError", got[0]);
        assertTrue(got[1], got[1].contains("灵豆达到限额"));
        assertEquals(1, finishes.size());
    }

    /** 已吐正文后收到 error 帧：正文已流式显示无法撤回，但客户端必须上报 error 并以空工具列表收尾。 */
    @Test
    public void streamChat_contentThenQuotaFrame_reportsErrorAndEmptyTools() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"部分\"}}]}\n\n"
                + "data: {\"error\":{\"code\":\"RateLimitError\",\"message\":\"灵豆达到限额\"}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        final StringBuilder content = new StringBuilder();
        final List<String> finishes = new ArrayList<String>();
        final List<ToolCall> finishedTools = new ArrayList<ToolCall>();
        final String[] got = new String[2];
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override public void onServerError(String code, String message) {
                        got[0] = code;
                        got[1] = message;
                    }
                    @Override public void onContent(String delta) { content.append(delta); }
                    @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                        finishes.add(f);
                        finishedTools.addAll(tcs);
                    }
                });
        assertEquals("RateLimitError", got[0]);
        assertEquals("灵豆达到限额", got[1]);
        assertEquals("部分", content.toString());
        assertEquals(1, finishes.size());
        assertEquals("stop", finishes.get(0));
        assertTrue("error 帧后不得把工具调用交给上层", finishedTools.isEmpty());
    }

    /** 已吐正文后收到非关键词 error 帧：停止读取后续帧，上报服务器错误，空工具列表收尾；是否重试由 ModelTurnRunner 决定。 */
    @Test
    public void streamChat_contentThenNonKeywordErrorFrame_reportsErrorAndEmptyTools() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"部分\"}}]}\n\n"
                + "data: {\"error\":{\"code\":\"ServiceUnavailable\",\"message\":\"backend overloaded\"}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        final StringBuilder content = new StringBuilder();
        final List<String> finishes = new ArrayList<String>();
        final List<ToolCall> finishedTools = new ArrayList<ToolCall>();
        final List<String> rawLines = new ArrayList<String>();
        final String[] got = new String[2];
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override public void onRawResponseLine(String line) { rawLines.add(line); }
                    @Override public void onServerError(String code, String message) {
                        got[0] = code;
                        got[1] = message;
                    }
                    @Override public void onContent(String delta) { content.append(delta); }
                    @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                        finishes.add(f);
                        finishedTools.addAll(tcs);
                    }
                });
        assertEquals("ServiceUnavailable", got[0]);
        assertEquals("backend overloaded", got[1]);
        assertEquals("部分", content.toString());
        assertEquals(1, finishes.size());
        assertEquals("stop", finishes.get(0));
        assertTrue(finishedTools.isEmpty());
        assertTrue("error 帧后不应继续读取 [DONE] 等后续帧",
                rawLines.stream().noneMatch(line -> line.contains("[DONE]")));
    }

    /** 已吐正文后收到命中四关键词的 error 帧：仍抛 SERVER_ERROR（长重试），不再正常 onFinish。 */
    @Test
    public void streamChat_contentThenKeywordErrorFrame_throwsServerErrorWithRawBody() throws Exception {
        String raw = "{\"error\":{\"code\":\"ServiceUnavailableError\","
                + "\"message\":\"AI服务内部异常###500 INTERNAL_SERVER_ERROR\",\"type\":\"server_error\"}}";
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"部分\"}}]}\n\n"
                + "data: " + raw + "\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        final boolean[] finishCalled = {false};
        final StringBuilder content = new StringBuilder();
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onContent(String delta) { content.append(delta); }
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                            finishCalled[0] = true;
                        }
                    });
            fail("已吐正文后命中关键词仍应抛 SERVER_ERROR");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.SERVER_ERROR, e.type);
            assertTrue(e.retryable);
            assertEquals(raw, e.body);
        } finally {
            client.close();
        }
        assertEquals("部分", content.toString());
        assertFalse("命中抛错后不得再正常 onFinish", finishCalled[0]);
    }

    /** 工具调用增量后收到 error 帧：不进入工具参数校验，onFinish 只拿到空工具列表。 */
    @Test
    public void streamChat_toolCallsThenErrorFrame_finishesWithEmptyToolList() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                + "\"type\":\"function\",\"function\":{\"name\":\"Read\",\"arguments\":\"{}\"}}]}}]}\n\n"
                + "data: {\"error\":{\"code\":\"ServiceUnavailable\",\"message\":\"backend overloaded\"}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        final List<ToolCall> finishedTools = new ArrayList<ToolCall>();
        final List<String> finishes = new ArrayList<String>();
        final String[] got = new String[1];
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override public void onServerError(String code, String message) { got[0] = message; }
                    @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                        finishes.add(f);
                        finishedTools.addAll(tcs);
                    }
                });
        assertEquals("backend overloaded", got[0]);
        assertEquals(1, finishes.size());
        assertEquals("stop", finishes.get(0));
        assertTrue("error 帧前的工具调用不得交给上层", finishedTools.isEmpty());
    }

    /** completeChat 同样不能把 error 帧后的部分正文当成功摘要。 */
    @Test
    public void completeChat_contentThenNonKeywordOrQuotaErrorFrame_throwsRetryableMalformed() throws Exception {
        String[] errors = {
                "{\"error\":{\"code\":\"ServiceUnavailable\",\"message\":\"backend overloaded\"}}",
                "{\"error\":{\"code\":\"RateLimitError\",\"message\":\"灵豆达到限额\"}}"
        };
        for (String error : errors) {
            String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"部分摘要\"}}]}\n\n"
                    + "data: " + error + "\n\n"
                    + "data: [DONE]\n\n";
            server.enqueue(new MockResponse()
                    .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
            DeepSeekClient client = newClient();
            try {
                client.completeChat(Collections.<Message>singletonList(Message.user("压缩")), "system");
                fail("error 帧后不得返回部分摘要");
            } catch (LlmException e) {
                assertEquals(LlmException.Type.MALFORMED_RESPONSE, e.type);
                assertTrue(e.retryable);
                assertTrue(e.getMessage(), e.getMessage().contains("已丢弃部分摘要"));
            } finally {
                client.close();
            }
        }
    }

    /** 按确认边界：429 形态维持原限流分类（灵豆识别只针对 HTTP 200 的 error 载荷） */
    @Test
    public void http429_quotaBody_stillRateLimit() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(429).setBody(
                "{\"error\":{\"code\":\"RateLimitError\",\"message\":\"流量控制###灵豆达到限额\"}}"));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
                    });
            fail("429 应抛 RATE_LIMIT");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.RATE_LIMIT, e.type);
        } finally {
            client.close();
        }
    }

    /** 2026-12-22：HTTP 200 SSE error 帧 message 字面命中约定关键词 → 抛 SERVER_ERROR 进 30 秒长重试 */
    @Test
    public void streamChat_sseServiceErrorKeywords_throwServerErrorWithRawBody() throws Exception {
        final String[] messages = {
                "AI服务内部异常###500 INTERNAL_SERVER_ERROR",
                "连接API网关错误",
                "当前模型服务拥挤，响应超时，请稍后再试!"
        };
        final String[] codes = {"ServiceUnavailableError", "UnavailableError", "ServiceUnavailableError"};
        for (int i = 0; i < messages.length; i++) {
            String data = "{\"error\":{\"code\":\"" + codes[i] + "\",\"message\":\""
                    + messages[i] + "\",\"type\":\"server_error\"}}";
            String sse = (i == 0 ? "event: error\n" : "") + "data: " + data + "\n\n";
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setChunkedBody(sse, 1));
            final boolean[] finishCalled = {false};
            DeepSeekClient client = newClient();
            try {
                client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                        new StreamHandler() {
                            @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                                finishCalled[0] = true;
                            }
                        });
                fail("命中关键词应抛 SERVER_ERROR: " + messages[i]);
            } catch (LlmException e) {
                assertEquals(LlmException.Type.SERVER_ERROR, e.type);
                assertTrue(e.retryable);
                assertEquals(0, e.httpCode);
                assertTrue("异常消息应带服务端原文: " + e.getMessage(), e.getMessage().contains(messages[i]));
                assertEquals("body 应为触发异常的原始 data JSON", data, e.body);
            } finally {
                client.close();
            }
            assertFalse("命中抛错后不得再正常 onFinish", finishCalled[0]);
        }
    }

    /** 2026-12-24：error.message 字面含「模型预测发生异常」（message 为带转义引号的嵌套文本）同样抛 SERVER_ERROR */
    @Test
    public void streamChat_sseModelPredictAbnormal_throwsServerErrorWithRawBody() throws Exception {
        String message = "(\"codeid\":\"3004080001\",\"Data_Enqr_Rslt\":\"模型预测发生异常!\")";
        String data = "{\"error\":{\"code\":\"ServiceUnavailableError\",\"message\":\""
                + message.replace("\"", "\\\"") + "\",\"type\":\"server_error\"}}";
        String sse = "event: error\ndata: " + data + "\n\n";
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));
        final boolean[] finishCalled = {false};
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                            finishCalled[0] = true;
                        }
                    });
            fail("message 含『模型预测发生异常』应抛 SERVER_ERROR");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.SERVER_ERROR, e.type);
            assertTrue(e.retryable);
            assertEquals(0, e.httpCode);
            assertTrue("异常消息应带服务端原文: " + e.getMessage(),
                    e.getMessage().contains("模型预测发生异常"));
            assertEquals("body 应为触发异常的原始 data JSON", data, e.body);
            // 结构化解析后的 error.message 字符串里含关键词（不是扫原始 data 文本）
            assertEquals(message, JsonParser.parseString(e.body).getAsJsonObject()
                    .getAsJsonObject("error").get("message").getAsString());
        } finally {
            client.close();
        }
        assertFalse("命中抛错后不得再正常 onFinish", finishCalled[0]);
    }

    /** 不扩词、不匹配 code/type/近似文本（含空格变体）：仍按原逻辑上报后正常收尾 */
    @Test
    public void streamChat_sseNearMissMessages_keepLegacyPath() throws Exception {
        final String[] messages = {"服务内部错误", "连接 API 网关错误", "响应超时"};
        for (int i = 0; i < messages.length; i++) {
            // code 故意用关键词之一：证明只看 error.message
            String data = "{\"error\":{\"code\":\"模型服务拥挤\",\"message\":\"" + messages[i]
                    + "\",\"type\":\"server_error\"}}";
            String sse = "event: error\ndata: " + data + "\n\ndata: [DONE]\n\n";
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setChunkedBody(sse, 1));
            final boolean[] finishCalled = {false};
            final String[] gotMessage = {null};
            DeepSeekClient client = newClient();
            try {
                client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                        new StreamHandler() {
                            @Override public void onServerError(String code, String message) {
                                gotMessage[0] = message;
                            }
                            @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) {
                                finishCalled[0] = true;
                            }
                        });
            } finally {
                client.close();
            }
            assertEquals("未命中关键词仍只上报 onServerError", messages[i], gotMessage[0]);
            assertTrue("未命中关键词仍正常空回复收尾: " + messages[i], finishCalled[0]);
        }
    }

    /** 仅 HTTP 200 流内检测：非 2xx 响应体即使含关键词也仍按 HTTP 状态码分类 */
    @Test
    public void streamChat_non200BodyWithKeyword_keepsStatusClassification() throws Exception {
        String body = "{\"error\":{\"code\":\"ServiceUnavailableError\","
                + "\"message\":\"AI服务内部异常###500 INTERNAL_SERVER_ERROR\"}}";
        server.enqueue(new MockResponse().setResponseCode(400).setBody(body));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
                    });
            fail("400 应抛 BAD_REQUEST");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.BAD_REQUEST, e.type);
            assertFalse(e.retryable);
            assertEquals(400, e.httpCode);
        } finally {
            client.close();
        }
        server.enqueue(new MockResponse().setResponseCode(500).setBody(body));
        client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null,
                    new StreamHandler() {
                        @Override public void onFinish(String f, Usage u, List<ToolCall> tcs) { }
                    });
            fail("500 应抛 OTHER");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.OTHER, e.type);
            assertTrue(e.retryable);
            assertEquals(500, e.httpCode);
        } finally {
            client.close();
        }
    }
}
