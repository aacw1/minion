package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolArguments;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.tools.FinishTaskTool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 共享回合引擎：压缩检查点 → 单次模型回合（长重试/零增量闸门/数据异常继续）→
 * 工具批次（取消/止损）→ 下一轮，直到无工具调用、被停止、轮数上限或错误。
 *
 * <p>主代理与子代理共用本类，宿主只提供固有差异：消息归属、请求组装、工具表、
 * UI 出口、用量记账、压缩文案风格、工具批次上下文与会话落盘钩子。
 * 子代理与主代理的剩余差异仅剩“工具白名单不含 task/AskUser/ Skill”、系统提示、
 * UI 事件通道与报告落盘，不再是两套回合实现。</p>
 */
final class TurnEngine {

    /** 纯正文停轮后最多自动续跑的连续次数（不含首次停轮；真正执行过工具后清零） */
    static final int MAX_NO_TOOL_NUDGES = 3;

    enum Status {
        /** 模型不再调用工具，content 为最终正文 */
        DONE,
        /** 达到工具轮数上限（文案由宿主输出） */
        ROUND_LIMIT,
        /** 失败（错误已由引擎/压缩检查点输出；errorMessage 供子代理拼返回文本） */
        ERROR,
        /** 被用户停止或线程中断 */
        INTERRUPTED,
        /** 连续数据异常已用满 2 次（最终错误已由 ModelTurnRunner 输出） */
        ABNORMAL
    }

    static final class Outcome {
        final Status status;
        /** DONE 时的最终正文 */
        final String content;
        /** ERROR 时的展示文案（子代理拼「子代理失败: …」；主代理忽略，错误已输出） */
        final String errorMessage;
        /** ABNORMAL 时最后一次尝试的原始响应报文（子代理失败文案附带；主代理提示已直接输出） */
        final String rawResponse;

        private Outcome(Status status, String content, String errorMessage, String rawResponse) {
            this.status = status;
            this.content = content;
            this.errorMessage = errorMessage;
            this.rawResponse = rawResponse;
        }

        static Outcome done(String content) { return new Outcome(Status.DONE, content, null, null); }
        static Outcome roundLimit() { return new Outcome(Status.ROUND_LIMIT, null, null, null); }
        static Outcome error(String message) { return new Outcome(Status.ERROR, null, message, null); }
        static Outcome interrupted() { return new Outcome(Status.INTERRUPTED, null, null, null); }
        static Outcome abnormal(String rawResponse) { return new Outcome(Status.ABNORMAL, null, null, rawResponse); }
    }

    /** 宿主差异：所有会漂移的机制在引擎内，宿主只做一行适配。 */
    interface Host {
        LlmClient llm();
        List<Message> messages();
        void replaceMessages(List<Message> after);
        /** 每轮请求的完整消息列表（主：system + 历史；子：system 已在历史内） */
        List<Message> baseRequest();
        List<JsonObject> toolSchemas();
        AgentUi ui();
        ContextManager contextManager();
        RetryPolicy retryPolicy();
        int roundLimit();
        int stuckThreshold();
        boolean stopped();
        int consecutiveToolErrors();
        void setConsecutiveToolErrors(int value);
        /** 一次模型回合的全部 usage（含被丢弃的异常回复）：记账 + 用最后一次回灌估算校准 */
        void onUsage(List<Usage> usages, int requestEstimate);
        /** 工具结果入历史后、下一轮请求前（主：注入运行中补充/技能；子：空） */
        void beforeRequest();
        /** 每轮工具结束（主：会话落盘；子：空） */
        void afterToolRound();
        /** 纯正文停轮自动续跑 nudge 入历史后（主：会话落盘；子：空） */
        default void afterNudge() { }
        /** 上下文关键节点变化（主：推送进度圈；子：空） */
        void messagesChanged();
        /** 请求失败且尚未吐出内容时，尝试清图降级（主：清图并返回 true；子：false） */
        boolean degradeImagesOnFailure();
        ToolBatch.Context toolBatchContext();
        CompressionCheckpoint.Style compressionStyle();
    }

    private final Host host;

    TurnEngine(Host host) {
        this.host = host;
    }

    Outcome run() {
        AgentUi ui = host.ui();
        CompressionCheckpoint compression = new CompressionCheckpoint(
                host::messages, host::replaceMessages,
                host.contextManager(), host.retryPolicy(), ui,
                host::stopped, host.compressionStyle());
        int rounds = 0;
        boolean finishEnabled = hasFinishTool(host.toolSchemas());
        int noToolNudges = 0;
        String lastAssistantText = "";
        while (!host.stopped()) {
            if (rounds >= host.roundLimit()) {
                return Outcome.roundLimit(); // 文案由宿主输出（主：警告；子：失败返回）
            }
            CompressionCheckpoint.Result cp = compression.check();
            if (cp.stop == CompressionCheckpoint.Stop.INTERRUPTED) return Outcome.interrupted();
            if (cp.stop == CompressionCheckpoint.Stop.FAILED) {
                return Outcome.error("上下文压缩失败（" + cp.failReason + "）");
            }
            if (cp.stop == CompressionCheckpoint.Stop.HARD_LIMIT) {
                return Outcome.error("上下文已占满窗口且无法压缩");
            }
            if (cp.compressed) host.messagesChanged(); // 压缩完成：进度圈回落

            ModelTurnRunner.Outcome m = ModelTurnRunner.run(
                    host.llm(), host.baseRequest(), host.toolSchemas(),
                    host.retryPolicy(), ui, host::stopped);

            host.onUsage(m.usages, cp.estimate);

            if (m.interrupted) {
                appendPartial(m);
                return Outcome.interrupted();
            }
            if (m.error != null) {
                // 带图请求失败：清图降级纯文本重试（错误已由长重试内部提示的不再重复）
                if (!m.errorShown && noOutput(m) && host.degradeImagesOnFailure()) continue;
                String errorText = m.errorShown ? m.errorDisplay : ModelTurnRunner.displayText(m.error);
                if (!m.errorShown) ui.onError(errorText);
                return Outcome.error(errorText);
            }
            if (m.abnormalExhausted) return Outcome.abnormal(m.rawResponse); // 最终错误已由 ModelTurnRunner 输出

            // assistant 回复（含思考与工具调用）入历史——reasoningContent 回传硬性要求；
            // 无正文且无工具调用的异常回复已被 ModelTurnRunner 丢弃，不会走到这里。
            // 纯空白正文按空处理（避免空 assistant 回传导致 400）。
            boolean blankContent = m.content.trim().isEmpty();
            List<ToolCall> calls = m.toolCalls == null
                    ? Collections.<ToolCall>emptyList() : m.toolCalls;
            if (finishEnabled) {
                List<ToolCall> remaining = new ArrayList<ToolCall>();
                boolean hasFinish = false;
                String summary = "";
                for (ToolCall tc : calls) {
                    if (tc != null && isFinishTask(tc)) {
                        hasFinish = true;
                        if (summary.trim().isEmpty()) summary = finishSummary(tc);
                    } else if (tc != null) {
                        remaining.add(tc);
                    }
                }
                if (hasFinish && remaining.isEmpty()) {
                    // 仅结束工具调用（FinishTask 不上屏、不进 tool_calls 历史、不执行）
                    String finalContent = blankContent ? summary.trim() : m.content;
                    if (!finalContent.trim().isEmpty()) {
                        Message assistantMsg = Message.assistant(finalContent);
                        assistantMsg.reasoningContent = m.thinking.length() == 0 ? null : m.thinking;
                        host.messages().add(assistantMsg);
                        host.messagesChanged();
                        if (host.stopped()) return Outcome.interrupted();
                        if (blankContent) ui.onContent(finalContent); // summary 不在流里，补发成最终回答
                        return Outcome.done(finalContent);
                    }
                    // 正文与 summary 皆空：无效结束，不写空 assistant，按纯正文停轮处理
                    calls = Collections.emptyList();
                } else if (hasFinish) {
                    // 与其它工具同批：忽略 FinishTask，只执行真实工具（不提前结束）
                    calls = remaining;
                } else {
                    calls = m.toolCalls == null
                            ? Collections.<ToolCall>emptyList() : m.toolCalls;
                }
            }
            if (!blankContent || !calls.isEmpty()) {
                Message assistantMsg = Message.assistant(blankContent ? null : m.content);
                assistantMsg.reasoningContent = m.thinking.length() == 0 ? null : m.thinking;
                assistantMsg.toolCalls = calls;
                host.messages().add(assistantMsg);
                host.messagesChanged(); // 回复入历史：进度增长
                if (!blankContent) lastAssistantText = m.content;
            }

            if (host.stopped()) return Outcome.interrupted();
            if (calls.isEmpty()) {
                if (!finishEnabled) return Outcome.done(m.content);
                if (noToolNudges < MAX_NO_TOOL_NUDGES) {
                    noToolNudges++;
                    String nudge = nudgeText(noToolNudges, MAX_NO_TOOL_NUDGES);
                    host.messages().add(Message.nudge(nudge));
                    host.messagesChanged();
                    ui.onNudge(nudge);
                    host.beforeRequest();
                    host.afterNudge();
                    continue;
                }
                ui.onWarning("模型连续 " + MAX_NO_TOOL_NUDGES
                        + " 次未给出有效结束（未调用工具或未调用 FinishTask），已停止自动续跑；"
                        + "可发送“继续”或切换模型");
                return Outcome.done(blankContent ? lastAssistantText : m.content);
            }

            rounds++;
            noToolNudges = 0; // 真正执行了工具（无论成败）：连续纯正文停轮计数清零
            int consecutive = host.consecutiveToolErrors();
            ToolBatch.Result tb = ToolBatch.run(calls, consecutive, host.toolBatchContext());
            host.setConsecutiveToolErrors(tb.consecutiveErrors);
            if (tb.interrupted) return Outcome.interrupted();
            host.messagesChanged(); // 工具结果入历史：进度增长

            // 运行中补充/技能注入：工具结果全部入历史后、卡住提醒与下一轮请求前
            // （中断不注入——半轮 tool_call 未配对时插入 user 消息会破坏契约 400）
            if (!host.stopped()) host.beforeRequest();
            int afterHint = ToolBatch.stuckHintIfNeeded(
                    tb.consecutiveErrors, ui, host.messages(), host.stuckThreshold());
            host.setConsecutiveToolErrors(afterHint);
            host.afterToolRound(); // 工具结果已入历史，每轮落盘一次（主代理；子代理空实现）
        }
        return Outcome.interrupted();
    }

    /** 工具表里是否可用 FinishTask（由 SessionManager 按配置注册；测试/自定义 registry 无它则退回旧行为） */
    private static boolean hasFinishTool(List<JsonObject> schemas) {
        if (schemas == null) return false;
        for (JsonObject s : schemas) {
            if (s == null || !s.has("function") || !s.get("function").isJsonObject()) continue;
            JsonElement name = s.getAsJsonObject("function").get("name");
            if (name != null && name.isJsonPrimitive()
                    && FinishTaskTool.NAME.equalsIgnoreCase(name.getAsString())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFinishTask(ToolCall tc) {
        return tc.name != null && FinishTaskTool.NAME.equalsIgnoreCase(tc.name.trim());
    }

    /** 宽松解析 FinishTask.summary；参数畸形/缺省/非字符串一律当空（有正文时仍可正常结束） */
    private static String finishSummary(ToolCall tc) {
        try {
            JsonObject args = ToolArguments.parse(tc.arguments);
            JsonElement s = args.get("summary");
            if (s != null && s.isJsonPrimitive() && s.getAsJsonPrimitive().isString()) {
                return s.getAsString();
            }
        } catch (Exception ignored) {
            // 参数损坏：若同条回复有正文仍可结束；否则走无效结束 nudge
        }
        return "";
    }

    private static String nudgeText(int attempt, int max) {
        return "[系统提示 " + attempt + "/" + max + "] 你上一条回复既没有调用任何工具，也没有有效调用 "
                + FinishTaskTool.NAME + " 结束任务。\n"
                + "如果任务还没有完成：不要只输出计划、道歉、承诺或“接下来/让我/重新提交”之类的说明；"
                + "现在立即调用所需工具执行下一步。即使你刚发现参数遗漏或调用失败，也要立即实际调用工具重试。"
                + "未完成时不要调用 " + FinishTaskTool.NAME + "。\n"
                + "如果任务已经全部完成：在给用户最终答复的同一条回复中调用 " + FinishTaskTool.NAME
                + "；如果只调用 " + FinishTaskTool.NAME + "，请在 summary 参数中给出最终答复。\n"
                + "如果需要用户决策或补充信息：调用 AskUserQuestion，不要只用文字提问。";
    }

    /** 中断时把已收到的流式内容补进历史；不含 toolCalls（切断的 tool_calls 流不可信）。
     *  空白正文不入历史：仅 reasoning_content 无 content/tool_calls 的 assistant 回传会 400。 */
    private void appendPartial(ModelTurnRunner.Outcome m) {
        if (m.content == null || m.content.trim().isEmpty()) return;
        Message assistantMsg = Message.assistant(m.content);
        assistantMsg.reasoningContent = m.thinking == null || m.thinking.length() == 0 ? null : m.thinking;
        host.messages().add(assistantMsg);
    }

    private static boolean noOutput(ModelTurnRunner.Outcome m) {
        return m.content.length() == 0 && m.thinking.length() == 0;
    }
}
