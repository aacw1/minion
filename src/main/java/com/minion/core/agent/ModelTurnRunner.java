package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 单次模型回合：流式 + 瞬时错误长重试 + 无效尝试原请求重试。
 * 主代理与子代理共用一份实现，从根上消除“重试/空回复策略改一处漏一处”的漂移。
 *
 * <p>异常判定：正文为空白（含纯空白）且无工具调用，无论有没有思考，均视为数据异常：
 * 丢弃该回复（不写历史），界面给系统提示，并以完全相同的请求重试，最多连续
 * {@link #MAX_ABNORMAL_REPLIES} 次（不追加“继续”等任何模型可见内容）。计数只存在于本次调用内：
 * 收到有效回复即结束；限流/超时等瞬时错误走长重试，不计数也不重置。</p>
 *
 * <p>HTTP 200 响应里的服务端 error 载荷经 {@link StreamHandler#onServerError} 上报；任何 error
 * 帧都使本次尝试无效（即使已收到正文/工具调用也不得提交）。灵豆限额（code=RateLimitError 且 message
 * 含「灵豆达到限额」）复用同一套 2 次继续重试，只把提示/最终错误文案换成 {@link #QUOTA_TEXT}；
 * 其余非关键词 error 帧同样走数据异常 2 次立即继续，不进入长重试。</p>
 *
 * <p>HTTP 200 error 帧的 message 命中约定四关键词时，客户端抛 {@code SERVER_ERROR}；
 * 本类按瞬时错误走 LONG 长重试（30 秒/次、墙钟 12 分钟），不占数据异常 2 次额度，
 * 并在重试指示器与最终失败文案中保留原始 error JSON 报文。</p>
 */
final class ModelTurnRunner {

    /** 连续数据异常的最大继续重试次数（不含首次请求） */
    static final int MAX_ABNORMAL_REPLIES = 2;

    /** 灵豆限额文案：服务端以 HTTP 200 的 error 载荷返回时替换「模型回复数据异常」 */
    static final String QUOTA_TEXT = "灵豆达到限额";

    private ModelTurnRunner() { }

    /** 一次模型回合的结果：成功、被停止、失败或异常重试耗尽。 */
    static final class Outcome {
        String content = "";
        String thinking = "";
        List<ToolCall> toolCalls = Collections.emptyList();
        String finish;
        /** 每次尝试的 usage（含被丢弃的异常回复），由调用方统一记账 */
        final List<Usage> usages = new ArrayList<Usage>();
        LlmException error;
        /** 长重试总结/非瞬时失败的展示文案（已通过 ui 输出；子代理用它拼返回文本） */
        String errorDisplay;
        boolean interrupted;
        /** 失败文案已在内部通过 ui 输出（长重试总结/非瞬时失败），调用方不得重复报错 */
        boolean errorShown;
        /** 连续数据异常已用满 2 次，最终错误已通过 ui.onError 输出 */
        boolean abnormalExhausted;
        /** 本次流收到过 HTTP 200 error 帧：整次尝试无效，已收到的正文/工具调用都不得提交 */
        boolean serverErrorFrame;
        /** 模型输出达到上限（finish_reason=length）：正文已保留，但本轮不是自然完成 */
        boolean truncated;
        /** 最近一次尝试收到的灵豆限额标记（null=非限额）；复用数据异常 2 次流程，仅替换文案 */
        String quotaMessage;
        /** 最近一次请求收到的原始响应报文（逐行原样拼接，无正文异常时换行附在提示后） */
        String rawResponse = "";
    }

    /** 单次请求的累加器（异常继续时整体换新，避免上一轮的正文/思考串入） */
    private static final class Acc {
        final StringBuilder content = new StringBuilder();
        final StringBuilder thinking = new StringBuilder();
        List<ToolCall> toolCalls;
        String finish;
        LlmException callbackError;
        boolean inRetry;
        /** 本次流上报的灵豆限额标记（每次新建 handler 时清空，不把上一次流的标记带进重试） */
        String quotaMessage;
        /** 本次流是否收到过 HTTP 200 error 帧（任何 error 帧都使尝试无效；与是否有正文无关） */
        boolean serverErrorFrame;
        /** 本次流的原始响应报文（每次新建 handler 时换新，不把上一次流的报文带进重试） */
        StringBuilder rawResponse = new StringBuilder();

        StreamHandler handler(AgentUi ui, List<Usage> usages) {
            quotaMessage = null;
            serverErrorFrame = false;
            rawResponse = new StringBuilder();
            return new StreamHandler() {
                @Override public void onRawResponseLine(String line) {
                    rawResponse.append(line).append('\n');
                }
                @Override public void onThinking(String delta) {
                    resetRetryIndicator(ui);
                    thinking.append(delta);
                    ui.onThinking(delta);
                }
                @Override public void onContent(String delta) {
                    resetRetryIndicator(ui);
                    content.append(delta);
                    ui.onContent(delta);
                }
                @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> tcs) {
                    resetRetryIndicator(ui);
                    finish = finishReason;
                    if (usage != null) usages.add(usage);
                    toolCalls = tcs;
                }
                @Override public void onError(LlmException e) {
                    finish = "error";
                    callbackError = e;
                }
                @Override public void onServerError(String code, String message) {
                    // 任何 error 帧都意味着本次响应无效：即使此前已输出正文/工具调用，也不能当正常结束。
                    serverErrorFrame = true;
                    // 灵豆限额：只在文案层标记；重试次数/等待策略仍由外层异常与数据异常分支决定
                    if (LlmException.isQuotaError(code, message)) quotaMessage = QUOTA_TEXT;
                }
            };
        }

        /** 重试成功后的首个流式回调：立即复位指示器（与旧主循环语义一致） */
        void resetRetryIndicator(AgentUi ui) {
            if (inRetry) {
                inRetry = false;
                ui.onRetryProgress(RetryProgress.none());
            }
        }

        boolean hasVisibleOutput() {
            return content.length() > 0 || thinking.length() > 0;
        }

        /** 丢弃本次失败尝试的全部累积状态，重试必须从空累积器开始。 */
        void resetAttempt() {
            content.setLength(0);
            thinking.setLength(0);
            toolCalls = null;
            finish = null;
            callbackError = null;
            quotaMessage = null;
            serverErrorFrame = false;
            rawResponse = new StringBuilder();
        }
    }

    static Outcome run(LlmClient llm, List<Message> baseRequest, List<JsonObject> tools,
                       RetryPolicy policy, AgentUi ui, BooleanSupplier stopped) {
        Outcome out = new Outcome();
        int abnormal = 0;
        while (true) {
            if (stopped.getAsBoolean()) {
                out.interrupted = true;
                return out;
            }
            if (!attempt(llm, baseRequest, tools, policy, ui, stopped, out)) return out;
            // error 帧优先级高于 length/content_filter/普通正文：整次尝试无效，统一走下方数据异常分支。
            if (!out.serverErrorFrame && "length".equals(out.finish)) {
                out.truncated = true;
                out.toolCalls = Collections.emptyList(); // 截断的调用一律不执行
                return out;
            }
            if (!out.serverErrorFrame && "content_filter".equals(out.finish)) {
                String text = "模型拒绝回答（finish_reason=content_filter），本轮未提交该回复";
                ui.onAttemptInvalidated(text);
                out.error = new LlmException(LlmException.Type.OTHER, text, false);
                out.errorShown = true;
                out.errorDisplay = text;
                return out;
            }
            boolean blank = out.content.trim().isEmpty() && out.toolCalls.isEmpty();
            if (!out.serverErrorFrame && !blank) return out;
            if (abnormal >= MAX_ABNORMAL_REPLIES) {
                if (out.quotaMessage != null) {
                    // 灵豆限额：沿用同一套「连续 2 次」流程，只把提示从数据异常改为额度文案；
                    // 借既有 error 通道返回 → 主代理不再重复提示、子代理拼「子代理失败: 灵豆达到限额」
                    ui.onError(out.quotaMessage);
                    out.error = new LlmException(LlmException.Type.OTHER, out.quotaMessage, false);
                    out.errorShown = true;
                    out.errorDisplay = out.quotaMessage;
                    return out;
                }
                ui.onError(withRawResponse("模型回复数据异常：连续 " + MAX_ABNORMAL_REPLIES
                        + " 次自动重试仍未得到有效回复，本轮已停止（可重试、切换模型或关闭思考模式）",
                        out.rawResponse));
                out.abnormalExhausted = true;
                return out;
            }
            abnormal++;
            if (out.quotaMessage != null) {
                ui.onAttemptInvalidated(out.quotaMessage);
            } else {
                ui.onAttemptInvalidated(withRawResponse("模型回复数据异常（" + blankReason(out) + "），已丢弃该回复并自动继续重试（"
                        + abnormal + "/" + MAX_ABNORMAL_REPLIES + "）", out.rawResponse));
            }
            // 重试与首次请求逐字一致：不追加 user("继续") 或任何提醒。
        }
    }

    private static String blankReason(Outcome out) {
        if (out.serverErrorFrame) return "服务端返回 error 帧";
        String reason = out.thinking.trim().isEmpty() ? "无正文、无思考" : "仅有思考、正文为空";
        return out.finish == null ? reason : reason + "，finish=" + out.finish;
    }

    /** 提示文案后换行附上原始响应报文；无报文（或仅空白）时保持原文，不留下空行 */
    static String withRawResponse(String message, String rawResponse) {
        if (rawResponse == null) return message;
        String raw = rawResponse.trim();
        return raw.isEmpty() ? message : message + "\n" + raw;
    }

    /** 未内部提示的失败展示文本：服务异常换行附原始 error 报文，其余异常原样 */
    static String displayText(LlmException e) {
        return withServerPayload(e.getMessage(), e);
    }

    /** SERVER_ERROR 在文案末尾换行附原始报文 body；其余异常保持原文 */
    private static String withServerPayload(String text, LlmException e) {
        return e.type == LlmException.Type.SERVER_ERROR ? withRawResponse(text, e.body) : text;
    }

    /** 执行一次请求（含瞬时错误长重试）；返回 false 时 out 已设置 interrupted 或 error。 */
    private static boolean attempt(LlmClient llm, List<Message> request, List<JsonObject> tools,
                                   RetryPolicy policy, AgentUi ui, BooleanSupplier stopped, Outcome out) {
        out.content = "";
        out.thinking = "";
        out.toolCalls = Collections.emptyList();
        out.finish = null;
        out.error = null;
        out.errorDisplay = null;
        out.errorShown = false;
        out.quotaMessage = null;
        out.serverErrorFrame = false;
        out.rawResponse = "";

        Acc acc = new Acc();
        StreamHandler handler = acc.handler(ui, out.usages);
        while (true) {
            try {
                llm.streamChat(request, tools, handler);
                break;
            } catch (LlmException e) {
                if (stopped.getAsBoolean()) {
                    copy(acc, out);
                    out.interrupted = true;
                    return false;
                }
                if (RetryPolicy.isTransient(e)) {
                    if (acc.hasVisibleOutput()) {
                        ui.onAttemptInvalidated("模型回复无效或不完整，正在重新请求");
                    }
                    acc.resetAttempt();
                    if (!longRetry(llm, request, tools, policy, ui, stopped, out, acc, e)) return false;
                    break;
                }
                if (acc.hasVisibleOutput()) {
                    ui.onAttemptInvalidated("模型回复无效或不完整，本次回复已丢弃");
                    acc.resetAttempt();
                }
                copy(acc, out);
                out.error = e;
                return false;
            }
        }

        if ("error".equals(acc.finish)) {
            copy(acc, out);
            out.error = acc.callbackError != null ? acc.callbackError
                    : new LlmException(LlmException.Type.OTHER, "请求失败", false);
            return false;
        }
        copy(acc, out);
        return true;
    }

    /**
     * 瞬时错误长重试：按最近一次错误类别等待（429/超时/网络 5s、500 类/空响应/数据异常 30s），
     * 墙钟总时长 12 分钟。已显示的部分输出也允许重试：失败尝试先切断展示并清空累积器，
     * 不进入历史、不拼接进下一次回复。
     * 返回 true 表示重试成功，false 时 out 已设置 interrupted / error（含已输出文案的 errorShown）。
     */
    private static boolean longRetry(LlmClient llm, List<Message> request, List<JsonObject> tools,
                                     RetryPolicy policy, AgentUi ui, BooleanSupplier stopped,
                                     Outcome out, Acc acc, LlmException first) {
        int attempts = 0;
        long retryStart = System.currentTimeMillis();
        LlmException last = first;
        acc.inRetry = true;
        try {
            while (true) {
                attempts++;
                long delay = policy.delayMs(RetryPolicy.kindOf(last));
                ui.onRetryProgress(RetryProgress.from(attempts, last, delay));
                try {
                    if (!Interruptible.sleep(delay, stopped)) {
                        copy(acc, out);
                        out.interrupted = true;
                        return false;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    copy(acc, out);
                    out.interrupted = true;
                    return false;
                }
                long elapsed = System.currentTimeMillis() - retryStart;
                if (policy.isExhausted(elapsed)) {
                    String summary = RetryProgress.tag(last) + " 重试了 " + attempts + " 次，持续 "
                            + (elapsed / 60000) + " 分钟仍失败，已停止重试";
                    summary = withServerPayload(summary, last);
                    if (acc.hasVisibleOutput()) {
                        ui.onAttemptInvalidated("模型回复无效或不完整，已停止重试");
                        acc.resetAttempt();
                    }
                    ui.onError(summary);
                    copy(acc, out);
                    out.error = last;
                    out.errorDisplay = summary;
                    out.errorShown = true;
                    return false;
                }
                try {
                    llm.streamChat(request, tools, acc.handler(ui, out.usages));
                    return true;
                } catch (LlmException re) {
                    if (stopped.getAsBoolean()) {
                        copy(acc, out);
                        out.interrupted = true;
                        return false;
                    }
                    if (!RetryPolicy.isTransient(re)) {
                        if (acc.hasVisibleOutput()) {
                            ui.onAttemptInvalidated("模型回复无效或不完整，本次回复已丢弃");
                            acc.resetAttempt();
                        }
                        String text = "请求失败: " + re.getMessage();
                        text = withServerPayload(text, re);
                        ui.onError(text);
                        copy(acc, out);
                        out.error = re;
                        out.errorDisplay = text;
                        out.errorShown = true;
                        return false;
                    }
                    if (acc.hasVisibleOutput()) {
                        ui.onAttemptInvalidated("模型回复无效或不完整，正在重新请求");
                    }
                    acc.resetAttempt();
                    last = re; // 仍可重试：指示器标签/等待时长随最近一次失败更新
                }
            }
        } finally {
            // 与旧主循环一致：首个流式增量/onFinish 已复位时不再重复发 none（否则指示器序列多一个 0）
            if (acc.inRetry) {
                acc.inRetry = false;
                ui.onRetryProgress(RetryProgress.none());
            }
        }
    }

    private static void copy(Acc acc, Outcome out) {
        out.content = acc.content.toString();
        out.thinking = acc.thinking.toString();
        out.toolCalls = acc.toolCalls == null ? Collections.<ToolCall>emptyList() : acc.toolCalls;
        out.finish = acc.finish;
        out.quotaMessage = acc.quotaMessage;
        out.serverErrorFrame = acc.serverErrorFrame;
        out.rawResponse = acc.rawResponse.toString();
    }
}
