package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;

/** 子代理 UI 适配器：共享组件只认 AgentUi，本类把主事件映射为【子代理N】事件。
 *  子代理无主代理的重试指示器/上下文进度圈/提问入口，相应事件丢弃或折叠为一条 notice。 */
final class SubAgentUi implements AgentUi {

    private final AgentUi parent;
    private final int no;
    /** 本轮长重试是否已提示（每个重试会话只提示一次，避免 429 每 5s 刷屏）；
     *  onRetryProgress(attempt=0) 退出重试态时复位 */
    private boolean retryNotified;

    SubAgentUi(AgentUi parent, int no) {
        this.parent = parent;
        this.no = no;
    }

    @Override public void onThinking(String delta) { parent.onSubAgentThinking(no, delta); }
    @Override public void onContent(String delta) { parent.onSubAgentDelta(no, delta); }
    @Override public void onToolCall(String name, JsonObject args) { parent.onSubAgentToolCall(no, name, args); }
    @Override public void onToolResult(String name, ToolResult result) { parent.onSubAgentToolResult(no, name, result); }
    @Override public void onToolCall(String callId, String name, JsonObject args) {
        parent.onSubAgentToolCall(no, callId, name, args);
    }
    @Override public void onToolResult(String callId, String name, ToolResult result) {
        parent.onSubAgentToolResult(no, callId, name, result);
    }
    @Override public void onWarning(String message) { parent.onSubAgentNotice(no, message); }
    @Override public void onNudge(String message) { parent.onSubAgentNotice(no, message); }
    @Override public void onError(String message) { parent.onSubAgentNotice(no, message); }
    @Override public void onSubAgentDone(int no, String summary) { parent.onSubAgentDone(no, summary); }
    @Override public void onSubAgentDone(int no, String report, String summary) {
        parent.onSubAgentDone(no, report, summary);
    }
    @Override public void onSubAgentFailed(int no, String message) { parent.onSubAgentFailed(no, message); }

    @Override public void onRetryProgress(RetryProgress p) {
        if (p.attempt <= 0) { retryNotified = false; return; }
        if (retryNotified) return;
        retryNotified = true;
        String label = p.label != null ? p.label : String.valueOf(p.httpCode);
        parent.onSubAgentNotice(no, label + "，正在按重试策略自动重试…");
    }
}
