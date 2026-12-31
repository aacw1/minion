package com.minion.core.agent;

import com.minion.core.llm.Usage;
import com.minion.core.tools.ToolResult;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

public class RecordingUi implements AgentUi {
    public final List<String> contentParts = new ArrayList<String>();
    public final List<String> thinking = new ArrayList<String>();
    public final List<String> toolCalls = new ArrayList<String>();
    /** 与 toolCalls 一一对应的工具入参快照（规范化回写后的对象） */
    public final List<JsonObject> toolCallArgs = new ArrayList<JsonObject>();
    public final List<String> toolResults = new ArrayList<String>();
    /** 与 toolResults 一一对应的结果对象（成功/错误行可区分，供契约断言用） */
    public final List<ToolResult> toolResultObjects = new ArrayList<ToolResult>();
    public final List<String> warnings = new ArrayList<String>();
    /** 无效模型尝试提示（onAttemptInvalidated 通道；与普通 warning 分开便于断言边界事件） */
    public final List<String> invalidAttempts = new ArrayList<String>();
    public final List<String> errors = new ArrayList<String>();
    public final List<Usage> usages = new ArrayList<Usage>();
    public final List<String> statsLines = new ArrayList<String>();
    public final List<String> asksStarted = new ArrayList<String>();
    public final List<String> asksDone = new ArrayList<String>();
    public final List<String> supplements = new ArrayList<String>();
    public final List<String> userMessages = new ArrayList<String>();

    // 并行工具执行时 onToolCall 来自多个线程，需同步（ArrayList 非线程安全）
    @Override public synchronized void onUserMessage(String text) { userMessages.add(text); }
    @Override public synchronized void onThinking(String delta) { thinking.add(delta); }
    @Override public synchronized void onContent(String delta) { contentParts.add(delta); }
    @Override public synchronized void onToolCall(String name, JsonObject args) {
        toolCalls.add(name);
        toolCallArgs.add(args == null ? null : args.deepCopy());
    }
    @Override public synchronized void onToolResult(String name, ToolResult result) {
        toolResults.add(name);
        toolResultObjects.add(result); // 保留对象，便于断言成功/「已取消」错误行
    }
    @Override public synchronized void onWarning(String message) { warnings.add(message); }
    @Override public synchronized void onAttemptInvalidated(String message) {
        invalidAttempts.add(message);
        warnings.add(message);
    }
    @Override public synchronized void onError(String message) { errors.add(message); }
    @Override public synchronized void onStatsLine(String line) { statsLines.add(line); }
    @Override public synchronized void onAskUserStart(String question) { asksStarted.add(question); }
    @Override public synchronized void onAskUserDone(String answer) { asksDone.add(answer); }
    @Override public synchronized void onUserSupplement(String text) { supplements.add(text); }

    public final List<Boolean> compressing = new ArrayList<Boolean>();

    @Override public synchronized void onCompressingChanged(boolean compressing) {
        this.compressing.add(compressing);
    }

    public final List<int[]> ctxStats = new ArrayList<int[]>();

    @Override public synchronized void onContextStats(int used, int max) {
        ctxStats.add(new int[]{used, max});
    }

    public final List<RetryProgress> retryProgress = new ArrayList<RetryProgress>();

    /** 瞬时错误长重试进度（attempt ≥ 1 进入/更新；0 退出） */
    @Override public synchronized void onRetryProgress(RetryProgress p) { retryProgress.add(p); }

    /** 重试次数序列（attempt 值，0=复位），供既有断言使用 */
    public synchronized List<Integer> retryAttempts() {
        List<Integer> out = new ArrayList<Integer>();
        for (RetryProgress p : retryProgress) out.add(p.attempt);
        return out;
    }

    // ===== 子代理专用通道（设计 2026-09-13：与主代理分道；主通道断言空 = 未串台）=====
    public final List<String> subStarts = new ArrayList<String>();     // "编号:描述"
    public final List<String> subThinking = new ArrayList<String>();
    public final List<String> subDeltas = new ArrayList<String>();
    public final List<String> subToolCalls = new ArrayList<String>();  // "编号:工具名"
    public final List<String> subToolResults = new ArrayList<String>();
    public final List<String> subDones = new ArrayList<String>();
    /** 子代理完成时同步送达活动面板的未截断完整报告（"编号:报告全文"） */
    public final List<String> subFullReports = new ArrayList<String>();
    /** 子代理失败终态（与运行中的 subNotices 过程提示分开） */
    public final List<String> subFails = new ArrayList<String>();
    public final List<String> subNotices = new ArrayList<String>();

    @Override public synchronized void onSubAgentStart(int no, String d) { subStarts.add(no + ":" + d); }
    @Override public synchronized void onSubAgentThinking(int no, String d) { subThinking.add(d); }
    @Override public synchronized void onSubAgentDelta(int no, String d) { subDeltas.add(d); }
    @Override public synchronized void onSubAgentToolCall(int no, String n, JsonObject a) { subToolCalls.add(no + ":" + n); }
    @Override public synchronized void onSubAgentToolResult(int no, String n, ToolResult r) { subToolResults.add(no + ":" + n); }
    @Override public synchronized void onSubAgentDone(int no, String s) {
        subDones.add(no + ":" + s);
        subFullReports.add(no + ":" + s);
    }
    @Override public synchronized void onSubAgentDone(int no, String report, String summary) {
        subDones.add(no + ":" + summary);
        subFullReports.add(no + ":" + report);
    }
    @Override public synchronized void onSubAgentFailed(int no, String message) {
        subFails.add(no + ":" + message);
    }
    @Override public synchronized void onSubAgentNotice(int no, String m) { subNotices.add(m); }
}
