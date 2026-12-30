package com.minion.gui.session;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.RetryProgress;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.AskUserQuestionTool;
import com.minion.core.tools.ToolResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** AgentUi → EventList 路由：会话级事件缓冲 */
public class SessionController implements AgentUi {

    private final EventList events = new EventList();
    /** 子代理活动摘要（内存级、最多 100 条）：供活动面板只读展示，不写入主消息历史。 */
    public static final class Activity {
        /** 活动面板日志行的类别（对应 HTML 效果图的 think/tool/ok/err 等着色口径）。 */
        public enum LogKind { THINK, CONTENT, TOOL, OK, ERR, NOTICE }

        /** 结构化日志行（不可变快照）；time 为事件到达时间（epoch 毫秒），legacy 为旧纯文本日志片段。 */
        public static final class LogEntry {
            public final long time;
            public final LogKind kind;
            public final String text;
            final String legacy;

            LogEntry(long time, LogKind kind, String text, String legacy) {
                this.time = time;
                this.kind = kind;
                this.text = text == null ? "" : text;
                this.legacy = legacy == null ? "" : legacy;
            }
        }

        private static final int LOG_MAX_CHARS = 6000;
        public final int no;
        public final String description;
        public final long startedAt = System.currentTimeMillis();
        public volatile long endedAt;
        public volatile boolean done;
        public volatile boolean failed;
        public volatile String report;
        private final List<LogEntry> logEntries = new ArrayList<LogEntry>();
        /** 兼容旧调用：按正文片段记录（连续片段合并为一条日志）。 */
        public synchronized void appendLog(String s) {
            appendChunk(LogKind.CONTENT, s);
        }
        /** 流式思考/正文分片：同类别连续分片合并为一条，避免几千条 token 级日志行。 */
        public synchronized void appendChunk(LogKind kind, String s) {
            if (kind == null || s == null || s.isEmpty()) return;
            long now = System.currentTimeMillis();
            if (!logEntries.isEmpty()) {
                LogEntry last = logEntries.get(logEntries.size() - 1);
                if (last.kind == kind && (kind == LogKind.THINK || kind == LogKind.CONTENT)) {
                    logEntries.set(logEntries.size() - 1,
                            new LogEntry(last.time, kind, last.text + s, last.legacy + s));
                    trimLog();
                    return;
                }
            }
            logEntries.add(new LogEntry(now, kind, s, s));
            trimLog();
        }
        /** 工具/结果/提示等独立日志行：text 供面板展示，legacy 进旧纯文本日志（测试/兼容）。 */
        public synchronized void appendEntry(LogKind kind, String text, String legacy) {
            if (kind == null) return;
            logEntries.add(new LogEntry(System.currentTimeMillis(), kind, text, legacy));
            trimLog();
        }
        private void trimLog() {
            int total = 0;
            for (LogEntry e : logEntries) total += e.legacy.length();
            while (total > LOG_MAX_CHARS && logEntries.size() > 1) {
                total -= logEntries.remove(0).legacy.length();
            }
            if (total > LOG_MAX_CHARS && !logEntries.isEmpty()) {
                LogEntry e = logEntries.get(0);
                int cut = total - LOG_MAX_CHARS;
                String legacy = e.legacy.length() > cut ? e.legacy.substring(cut) : "";
                String text = e.text.length() > cut ? e.text.substring(cut) : "";
                logEntries.set(0, new LogEntry(e.time, e.kind, text, legacy));
            }
        }
        public synchronized String logText() {
            StringBuilder sb = new StringBuilder();
            for (LogEntry e : logEntries) sb.append(e.legacy);
            if (sb.length() > LOG_MAX_CHARS) return sb.substring(sb.length() - LOG_MAX_CHARS);
            return sb.toString();
        }
        /** 面板渲染用快照（不可变 LogEntry 列表的副本，可脱离 SessionController 锁安全遍历）。 */
        public synchronized List<LogEntry> entriesSnapshot() {
            return new ArrayList<LogEntry>(logEntries);
        }
        Activity(int no, String description) { this.no = no; this.description = description; }
    }
    private final java.util.List<Activity> activities = new java.util.concurrent.CopyOnWriteArrayList<Activity>();
    public java.util.List<Activity> activities() { return new java.util.ArrayList<Activity>(activities); }
    private Activity activity(int no) {
        for (Activity a : activities) if (a.no == no) return a;
        Activity a = new Activity(no, "");
        activities.add(a);
        while (activities.size() > 100) activities.remove(0);
        return a;
    }

    /** AskUserQuestion 挂起状态回调（非 null=开始挂起并携带问题；null=回答完成），SessionManager 注入 */
    private volatile java.util.function.Consumer<String> askStateListener;

    public void setAskStateListener(java.util.function.Consumer<String> l) { this.askStateListener = l; }

    /** 上下文压缩状态回调（true=开始，false=结束），SessionManager 注入 */
    private volatile java.util.function.Consumer<Boolean> compressingStateListener;

    public void setCompressingStateListener(java.util.function.Consumer<Boolean> l) { this.compressingStateListener = l; }

    /** 瞬时错误长重试进度回调（attempt ≥ 1 进入/更新；0 退出），SessionManager 注入 */
    private volatile java.util.function.Consumer<RetryProgress> retryStateListener;

    public void setRetryStateListener(java.util.function.Consumer<RetryProgress> l) { this.retryStateListener = l; }
    private volatile Runnable errorListener;
    public void setErrorListener(Runnable l) { this.errorListener = l; }

    /** 上下文统计回调（AgentLoop 关键节点推送），SessionManager 注入 */
    private volatile java.util.function.Consumer<ContextStat> contextStatsListener;

    public void setContextStatsListener(java.util.function.Consumer<ContextStat> l) { this.contextStatsListener = l; }

    /** 上下文统计快照（used/max = 估算 token；估算线程推送，只读） */
    public static class ContextStat {
        public final int used;
        public final int max;
        public ContextStat(int used, int max) {
            this.used = used;
            this.max = max;
        }
    }

    public EventList eventList() { return events; }

    /** 恢复会话时把历史消息灌入事件流：USER→USER_MESSAGE、ASSISTANT→THINKING/CONTENT/TOOL_CALL、
     *  TOOL→TOOL_RESULT；SYSTEM 跳过。思考与工具过程随历史重演——重启恢复后正文/工具调用不缺失 */
    public void replayHistory(List<Message> messages) {
        for (int i = 0; i < messages.size(); i++) {
            Message m = messages.get(i);
            if (m == null || m.role == null) continue;
            if (m.role == Message.Role.USER) {
                if (m.nudge) {
                    // 结束协议的自动续跑提示：不显示成用户输入，按系统提示回放；
                    // 同时作为流式边界，避免中途正文与最终答复在重放时串成一段
                    events.add(new EventList.Ev(EventList.Kind.NUDGE,
                            m.content == null ? "" : m.content, null));
                } else {
                    // 带图消息事件文本拼图片占位（聊天区不渲染图片本体）
                    events.add(new EventList.Ev(m.supplement
                            ? EventList.Kind.USER_SUPPLEMENT : EventList.Kind.USER_MESSAGE,
                            ImagePart.displayText(m.images, m.content), null));
                }
            } else if (m.role == Message.Role.ASSISTANT) {
                if (m.content != null && !m.content.trim().isEmpty()) {
                    // 思考内容先于正文重演：ChatView 的【思考】段只由 THINKING 事件驱动，
                    // 不重演则重启恢复后思考丢失（上下文完好，纯显示缺失）
                    if (m.reasoningContent != null && !m.reasoningContent.isEmpty()) {
                        events.add(new EventList.Ev(EventList.Kind.THINKING, m.reasoningContent, null));
                    }
                    events.add(new EventList.Ev(EventList.Kind.CONTENT, m.content, null));
                    // 历史没有 STATS 事件：有正文且无工具调用的 assistant 消息即最终回答，
                    // 追加界面标记让 ChatView 在重放时同样渲染 Markdown（中断残文同此口径，
                    // 与运行中轮末 STATS 的「仍活跃主代理 REPLY」一致，不持久化完成状态）。
                    if ((m.toolCalls == null || m.toolCalls.isEmpty())
                            && !followedByNudge(messages, i)) {
                        events.add(new EventList.Ev(EventList.Kind.ANSWER_FINAL, null, null));
                    }
                }
                // 工具调用逐个重演（含纯工具调用无正文消息），参数同运行时 onToolCall 格式
                if (m.toolCalls != null) {
                    for (ToolCall tc : m.toolCalls) {
                        if (tc == null) continue;
                        events.add(new EventList.Ev(EventList.Kind.TOOL_CALL, tc.name,
                                tc.arguments == null ? "{}" : tc.arguments, 0, tc.id));
                    }
                }
            } else if (m.role == Message.Role.TOOL && m.name != null) {
                // AskUserQuestion 的回答存于 TOOL 消息 output：先重演回答行（USER_SUPPLEMENT【输入】段）
                // 再 ✅ 行，恢复会话后提问与回答成对显示、顺序与运行时一致。
                // 例外：带 INVALID_PREFIX 的是「提不出提问内容」的失败输出（历史无成败标记），
                // 不能当成用户回答重演，只在 ✅ 行显示原因
                if ("AskUserQuestion".equals(m.name) && m.content != null && !m.content.trim().isEmpty()
                        && !m.content.startsWith(AskUserQuestionTool.INVALID_PREFIX)) {
                    events.add(new EventList.Ev(EventList.Kind.USER_SUPPLEMENT, m.content, null));
                }
                // 新数据有 toolOk；旧会话无成败标记时标记 unknown，不能伪装绿勾。
                String out;
                if (m.toolOk == null) {
                    out = "unknown\n" + (m.content == null ? "" : m.content);
                } else {
                    out = m.toolOk ? "ok\n" + (m.content == null ? "" : m.content)
                            : "error:" + (m.content == null ? "" : m.content);
                }
                events.add(new EventList.Ev(EventList.Kind.TOOL_RESULT, m.name, out,
                        0, m.toolCallId, m.toolOk));
            }
        }
    }

    /** 该 assistant 正文之后紧跟 nudge（内部续跑提示）→ 它是未完成的中途正文，不是最终回答 */
    private static boolean followedByNudge(List<Message> messages, int index) {
        return index + 1 < messages.size()
                && messages.get(index + 1) != null
                && messages.get(index + 1).role == Message.Role.USER
                && messages.get(index + 1).nudge;
    }

    @Override public void onUserMessage(String text) {
        events.add(new EventList.Ev(EventList.Kind.USER_MESSAGE, text, null));
    }
    @Override public void onThinking(String delta) {
        events.add(new EventList.Ev(EventList.Kind.THINKING, delta, null));
    }
    @Override public void onContent(String delta) {
        events.add(new EventList.Ev(EventList.Kind.CONTENT, delta, null));
    }
    @Override public void onToolCall(String name, JsonObject args) {
        events.add(new EventList.Ev(EventList.Kind.TOOL_CALL, name,
                args == null ? "{}" : args.toString()));
    }
    @Override public void onToolCall(String callId, String name, JsonObject args) {
        events.add(new EventList.Ev(EventList.Kind.TOOL_CALL, name,
                args == null ? "{}" : args.toString(), 0, callId));
    }
    @Override public void onToolResult(String name, ToolResult result) {
        events.add(new EventList.Ev(EventList.Kind.TOOL_RESULT, name, resultData(result)));
    }
    @Override public void onToolResult(String callId, String name, ToolResult result) {
        events.add(new EventList.Ev(EventList.Kind.TOOL_RESULT, name, resultData(result), 0,
                callId, result != null && result.ok));
    }

    /** ToolResult → 事件 data（"ok"/"ok\n输出"/"error:原因"；null 降级为成功态空输出）；
     *  主代理与子代理共用——ChatView 解析协议只有一份 */
    private static String resultData(ToolResult result) {
        if (result == null) return "ok";
        return result.ok ? "ok\n" + (result.output == null ? "" : result.output)
                : "error:" + (result.output == null ? "" : result.output);
    }

    /** 单行摘要：折叠空白并截断（超长加省略号，避免截在代理对中间）。 */
    private static String oneLine(String s, int max) {
        if (s == null) return "";
        String t = s.trim().replaceAll("\\s+", " ");
        if (t.length() <= max) return t;
        int end = max;
        if (Character.isHighSurrogate(t.charAt(end - 1))) end--;
        return t.substring(0, end) + "…";
    }

    /** 工具调用参数摘要：优先取常见可读字段，截 60 字；与工具名拼成“工具名 · 摘要”。 */
    private static String toolArgsSummary(JsonObject args) {
        if (args == null) return "";
        String[] keys = {"description", "command", "file_path", "path", "pattern", "query",
                "name", "url", "sql", "keyword"};
        for (String k : keys) {
            String v = primitiveArg(args, k);
            if (!v.isEmpty()) return oneLine(v, 60);
        }
        for (Map.Entry<String, JsonElement> e : args.entrySet()) {
            JsonElement el = e.getValue();
            if (el != null && el.isJsonPrimitive()) {
                String v = oneLine(el.getAsString(), 60);
                if (!v.isEmpty()) return v;
            }
        }
        return "";
    }

    private static String primitiveArg(JsonObject args, String key) {
        if (!args.has(key)) return "";
        JsonElement el = args.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return "";
        String v = el.getAsString();
        return v == null ? "" : v.trim();
    }

    /** 工具结果摘要：成功/失败取输出首行（单行截 120 字），无输出用“工具名 执行成功/失败”。 */
    private static String toolResultSummary(String name, ToolResult result) {
        boolean ok = result != null && result.ok;
        String out = result == null ? "" : oneLine(result.output, 120);
        if (!out.isEmpty()) return out;
        String n = name == null ? "" : name.trim();
        return (n.isEmpty() ? "" : n + " ") + (ok ? "执行成功" : "执行失败");
    }

    // ===== 子代理事件（带编号；思考/正文复用 THINKING/CONTENT kind，靠 subAgentId 区分渲染）=====

    @Override public void onSubAgentStart(int no, String description) {
        Activity a = new Activity(no, description == null ? "" : description);
        activities.removeIf(x -> x.no == no && x.done);
        activities.add(a);
        while (activities.size() > 100) activities.remove(0);
        events.add(new EventList.Ev(EventList.Kind.SUB_AGENT_START, description, null, no));
    }
    @Override public void onSubAgentThinking(int no, String delta) {
        activity(no).appendChunk(Activity.LogKind.THINK, delta);
        // 子代理思考/正文/普通工具细节只在 ActivityPane 展示，不进主消息事件流：
        // ChatView 对它们全部过滤；若仍写入 EventList，长流式子代理几千个 chunk 会把主会话事件挤出 5000 上限，
        // 切换后重建视图时主对话正文整段丢失（只剩被过滤的子代理事件 → 空白）。
    }
    @Override public void onSubAgentDelta(int no, String delta) {
        activity(no).appendChunk(Activity.LogKind.CONTENT, delta);
    }
    @Override public void onSubAgentToolCall(int no, String name, JsonObject args) {
        if ("AskUserQuestion".equals(name)) { // 子代理提问必须进主线（提问不可隐藏）
            events.add(new EventList.Ev(EventList.Kind.TOOL_CALL, name,
                    args == null ? "{}" : args.toString(), no));
        }
    }
    @Override public void onSubAgentToolCall(int no, String callId, String name, JsonObject args) {
        String summary = toolArgsSummary(args);
        String shown = (name == null ? "" : name) + (summary.isEmpty() ? "" : " · " + summary);
        activity(no).appendEntry(Activity.LogKind.TOOL, shown, "\n[工具] " + name + "\n");
        if ("AskUserQuestion".equals(name)) {
            events.add(new EventList.Ev(EventList.Kind.TOOL_CALL, name,
                    args == null ? "{}" : args.toString(), no, callId));
        }
    }
    @Override public void onSubAgentToolResult(int no, String name, ToolResult result) {
        // 子代理普通工具结果只经 Activity 摘要展示；主消息事件流不保存（ChatView 也全部过滤）
    }
    @Override public void onSubAgentToolResult(int no, String callId, String name, ToolResult result) {
        boolean ok = result != null && result.ok;
        activity(no).appendEntry(ok ? Activity.LogKind.OK : Activity.LogKind.ERR,
                toolResultSummary(name, result), "\n" + (ok ? "[结果] " : "[失败] ") + name + "\n");
    }
    @Override public void onSubAgentDone(int no, String summary) {
        onSubAgentDone(no, summary, summary);
    }
    @Override public void onSubAgentDone(int no, String report, String summary) {
        Activity a = activity(no);
        a.done = true;
        // 成功是终态：运行中曾出现的重试/警告提示不能把已完成任务永久标成失败
        a.failed = false;
        a.endedAt = System.currentTimeMillis();
        a.report = report;
        events.add(new EventList.Ev(EventList.Kind.SUB_AGENT_DONE, summary, null, no));
    }
    @Override public void onSubAgentFailed(int no, String message) {
        Activity a = activity(no);
        a.done = false;
        a.failed = true;
        a.endedAt = System.currentTimeMillis();
        a.report = message;
        a.appendEntry(Activity.LogKind.ERR, "执行失败：" + (message == null ? "" : message),
                "\n[失败] " + (message == null ? "" : message));
    }
    @Override public void onSubAgentNotice(int no, String message) {
        // 仅是过程提示（重试/警告等），终态必须由 onSubAgentDone / onSubAgentFailed 明确给出；
        // 否则一次「服务异常，正在重试」会把随后成功的任务永久标成失败。
        if (message != null && !message.isEmpty()) {
            activity(no).appendEntry(Activity.LogKind.NOTICE, message, message);
        }
        // WARNING kind + subAgentId：渲染层按 id 显示【子代理N】，不驱动主代理错误横幅
        events.add(new EventList.Ev(EventList.Kind.WARNING, message, null, no));
    }
    @Override public void onStatsLine(String line) {
        events.add(new EventList.Ev(EventList.Kind.STATS, line, null));
    }
    @Override public void onError(String message) {
        events.add(new EventList.Ev(EventList.Kind.ERROR, message, null));
        Runnable l = errorListener;
        if (l != null) l.run();
    }
    @Override public void onWarning(String message) {
        events.add(new EventList.Ev(EventList.Kind.WARNING, message, null));
    }
    @Override public void onNudge(String message) {
        events.add(new EventList.Ev(EventList.Kind.NUDGE, message, null));
    }
    @Override public void onUserSupplement(String text) {
        events.add(new EventList.Ev(EventList.Kind.USER_SUPPLEMENT, text, null));
    }
    /** 系统行（斜杠命令结果等 GUI 本地事件；非 AgentUi 接口方法，仅命令分发路径使用） */
    public void onSystem(String text) {
        events.add(new EventList.Ev(EventList.Kind.SYSTEM, text, null));
    }
    @Override public void onAskUserStart(String question) {
        if (askStateListener != null) askStateListener.accept(question);
    }
    @Override public void onAskUserDone(String answer) {
        if (askStateListener != null) askStateListener.accept(null);
        // 回答入事件流（USER_SUPPLEMENT 渲染为【输入】段）：消息区提问「❓ 模型向你提问」与回答成对显示；
        // 空回答不投递，与「输入为空不发」一致
        if (answer != null && !answer.isEmpty()) onUserSupplement(answer);
    }
    @Override public void onCompressingChanged(boolean compressing) {
        if (compressingStateListener != null) compressingStateListener.accept(compressing);
    }

    @Override public void onRetryProgress(RetryProgress p) {
        if (retryStateListener != null) retryStateListener.accept(p);
    }

    @Override public void onContextStats(int used, int max) {
        if (contextStatsListener != null) contextStatsListener.accept(new ContextStat(used, max));
    }
}
