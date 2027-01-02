package com.minion.core.llm;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/** 脚本化测试桩：addTurn/addTurnWithTools 依次出牌；completeChat 返回 compressResult */
public class FakeLlmClient implements LlmClient {

    public String compressResult = "【摘要】历史对话要点";
    /** 置 true 时 completeChat 抛 LlmException，模拟压缩请求异常（T16 Round1） */
    public boolean throwOnCompleteChat = false;
    /** 置入序号（1 起）的调用返回空串模拟压缩失败；其余返回 compressResult */
    public final List<Integer> failAtCompleteChat = new ArrayList<Integer>();
    /** 每次 completeChat 的 user 消息文本（最后一条），供断言批次内容 */
    public final List<String> completeChatRequests = new ArrayList<String>();
    /** 每次 completeChat 携带的 sessionId（与调用次数一一对应；未包装路径为 null） */
    public final List<String> completeChatSessions = new ArrayList<String>();
    /** 流式回复上报的 usage.inputTokens（默认 10 = 小请求，P1-3 校准会忽略；
     *  需要验证校准回灌时设为真实量级的数值） */
    public int inputTokens = 10;
    private int completeChatCalls = 0;
    private final List<ScriptedTurn> turns = new ArrayList<ScriptedTurn>();
    private int cursor = 0;
    public List<Message> lastRequestMessages = new ArrayList<Message>();
    /** 最近一次 streamChat 请求携带的工具 schema（T15 起记录） */
    public List<JsonObject> lastRequestTools = new ArrayList<JsonObject>();
    /** 每次 streamChat 请求的完整记录（消息 + 工具 schema），供测试断言请求序列 */
    public final List<RequestRecord> requests = new ArrayList<RequestRecord>();

    public static class ScriptedTurn {
        public final List<ToolCall> toolCalls;
        public final String content;
        public final String thinking;
        public final LlmException error;
        public final boolean throwOnCall; // true = streamChat 直接抛 error（响应码异常路径）
        /** 非 null：抛错/回调前先吐这段增量（模拟流式中途断流） */
        public final String partialContent;
        /** 非 null：覆盖 onFinish 的 finishReason（null = 按旧规则 tool_calls/stop） */
        public String finishReason;
        /** 非 null：error 载荷；默认先回调 onServerError，serverErrorAfterContent=true 时先输出 content */
        public String serverErrorCode;
        public String serverErrorMessage;
        /** true：先流式回调 content，再回调 onServerError，最后按空工具列表/stop 收尾（模拟已吐正文后收到 error 帧） */
        public boolean serverErrorAfterContent;
        /** true 且有工具调用时也先流式回调 content（真实响应允许正文与 tool_calls 同轮） */
        public boolean streamContentWithTools;

        public ScriptedTurn(List<ToolCall> toolCalls, String content) {
            this(toolCalls, content, null, null, false);
        }
        public ScriptedTurn(List<ToolCall> toolCalls, String content, String thinking) {
            this(toolCalls, content, thinking, null, false);
        }
        public ScriptedTurn(List<ToolCall> toolCalls, String content, String thinking, LlmException error) {
            this(toolCalls, content, thinking, error, false);
        }
        public ScriptedTurn(List<ToolCall> toolCalls, String content, String thinking,
                            LlmException error, boolean throwOnCall) {
            this(toolCalls, content, thinking, error, throwOnCall, null);
        }
        public ScriptedTurn(List<ToolCall> toolCalls, String content, String thinking,
                            LlmException error, boolean throwOnCall, String partialContent) {
            this.toolCalls = toolCalls;
            this.content = content;
            this.thinking = thinking;
            this.error = error;
            this.throwOnCall = throwOnCall;
            this.partialContent = partialContent;
        }
    }

    public static class RequestRecord {
        public final List<Message> messages;
        public final List<JsonObject> tools;
        /** 本次请求携带的网关 sessionId（经 SessionScopedLlmClient 包装时有值；直接调用为 null） */
        public final String sessionId;
        public RequestRecord(List<Message> messages, List<JsonObject> tools, String sessionId) {
            this.messages = new ArrayList<Message>(messages);
            this.tools = tools == null ? new ArrayList<JsonObject>() : new ArrayList<JsonObject>(tools);
            this.sessionId = sessionId;
        }
    }

    public void addTurn(String content) { turns.add(new ScriptedTurn(null, content)); }

    public void addTurnWithTools(List<ToolCall> toolCalls, String content) {
        turns.add(new ScriptedTurn(toolCalls, content));
    }

    public void addTurnWithTools(List<ToolCall> toolCalls, String content, String thinking) {
        turns.add(new ScriptedTurn(toolCalls, content, thinking));
    }

    /** 同一轮响应既有正文又有工具调用：先 onContent 再 onFinish(toolCalls) */
    public void addTurnWithContentAndTools(List<ToolCall> toolCalls, String content) {
        ScriptedTurn t = new ScriptedTurn(toolCalls, content);
        t.streamContentWithTools = true;
        turns.add(t);
    }

    /** 指定 finishReason 的工具轮（模拟兼容网关/截断流返回 stop） */
    public void addTurnWithToolsAndFinish(List<ToolCall> toolCalls, String content, String finish) {
        ScriptedTurn t = new ScriptedTurn(toolCalls, content, null, null, false, null);
        t.finishReason = finish;
        turns.add(t);
    }

    /** 脚本化失败：streamChat 时以 onError 回调报错（模拟 API 400/500 等） */
    public void addTurnError(String message) {
        turns.add(new ScriptedTurn(null, null, null,
                new LlmException(LlmException.Type.OTHER, message, false)));
    }

    /** 脚本化 throw：streamChat 直接抛异常（模拟 429 等响应码错误，走调用方 catch 路径） */
    public void addTurnThrow(LlmException error) {
        turns.add(new ScriptedTurn(null, null, null, error, true));
    }

    /** 脚本化"已吐字后断流"：回调增量后抛异常（验证失败尝试不提交、原请求可重试） */
    public void addTurnPartialThenThrow(String delta, LlmException error) {
        turns.add(new ScriptedTurn(null, null, null, error, true, delta));
    }

    /** 脚本化 200 响应内的服务端 error 载荷（无正文）：模拟灵豆限额等 SSE/普通 JSON 错误报文 */
    public void addTurnQuota(String code, String message) {
        ScriptedTurn t = new ScriptedTurn(null, "");
        t.serverErrorCode = code;
        t.serverErrorMessage = message;
        turns.add(t);
    }

    /** 模拟 HTTP 200 流已输出正文后收到 error 帧：与 DeepSeekClient 的收口一致（stop + 空工具列表） */
    public void addTurnWithContentThenServerError(String content, String code, String message) {
        ScriptedTurn t = new ScriptedTurn(null, content);
        t.serverErrorCode = code;
        t.serverErrorMessage = message;
        t.serverErrorAfterContent = true;
        turns.add(t);
    }

    @Override
    public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
            throws LlmException {
        streamChat(messages, tools, handler, null);
    }

    @Override
    public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler,
                           String sessionId) throws LlmException {
        lastRequestMessages = new ArrayList<Message>(messages);
        lastRequestTools = tools == null ? new ArrayList<JsonObject>() : new ArrayList<JsonObject>(tools);
        requests.add(new RequestRecord(messages, tools, sessionId));
        ScriptedTurn turn = turns.get(Math.min(cursor, turns.size() - 1));
        cursor++;
        if (turn.error != null) {
            // 先吐增量再失败：与 DeepSeekClient 真实形态一致（readUtf8Line 抛 IOException → throw LlmException）
            if (turn.partialContent != null) handler.onContent(turn.partialContent);
            if (turn.throwOnCall) throw turn.error;
            handler.onError(turn.error);
            return;
        }
        if (turn.serverErrorCode != null && !turn.serverErrorAfterContent) {
            handler.onServerError(turn.serverErrorCode, turn.serverErrorMessage);
        }
        Usage u = new Usage();
        u.inputTokens = inputTokens;
        u.outputTokens = 5;
        // thinking 先于 content/tool_calls 回调（与 DeepSeek SSE 顺序一致）
        if (turn.thinking != null) handler.onThinking(turn.thinking);
        if (turn.serverErrorAfterContent) {
            if (turn.content != null && !turn.content.isEmpty()) handler.onContent(turn.content);
            handler.onServerError(turn.serverErrorCode, turn.serverErrorMessage);
            handler.onFinish("stop", u, new ArrayList<ToolCall>());
            return;
        }
        String finishReason = turn.finishReason != null ? turn.finishReason
                : (turn.toolCalls != null && !turn.toolCalls.isEmpty() ? "tool_calls" : "stop");
        if (turn.toolCalls != null && !turn.toolCalls.isEmpty()) {
            if (turn.streamContentWithTools && turn.content != null && !turn.content.isEmpty()) {
                handler.onContent(turn.content);
            }
            handler.onFinish(finishReason, u, turn.toolCalls);
        } else {
            handler.onContent(turn.content);
            handler.onFinish(finishReason, u, new ArrayList<ToolCall>());
        }
    }

    @Override
    public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
        return completeChat(messages, systemPrompt, null);
    }

    @Override
    public String completeChat(List<Message> messages, String systemPrompt, String sessionId)
            throws LlmException {
        completeChatSessions.add(sessionId);
        if (throwOnCompleteChat) {
            throw new LlmException(LlmException.Type.OTHER, "模拟压缩请求失败", false);
        }
        // 与 DeepSeekClient.completeChat 一致：system 置前，记录完整请求供断言
        List<Message> all = new ArrayList<Message>();
        all.add(Message.system(systemPrompt));
        all.addAll(messages);
        lastRequestMessages = new ArrayList<Message>(all);
        completeChatCalls++;
        String batch = messages.isEmpty() ? ""
                : (messages.get(messages.size() - 1).content == null ? "" : messages.get(messages.size() - 1).content);
        completeChatRequests.add(batch);
        if (failAtCompleteChat.contains(completeChatCalls)) return "";
        return compressResult;
    }

    /** close() 被调用次数（会话删除/退出时资源释放断言） */
    public int closeCount = 0;

    @Override
    public void close() {
        closeCount++;
    }
}
