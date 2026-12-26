package com.minion.core.agent;

import com.minion.core.context.ContextCompressor;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.Message;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 上下文压缩检查点：评估 → 自动压缩（含瞬时错误长重试）→ 压后复评 → 95% 硬闸 → 提示。
 * 主代理与子代理共用一份流程，差异只在文案风格（{@link Style}）与 UI 出口
 * （子代理经 {@link SubAgentUi} 把提示折叠为【子代理N】notice）。
 */
final class CompressionCheckpoint {

    /** 文案风格：主代理（自动压缩/本轮已停止）与子代理（子代理上下文压缩） */
    enum Style { MAIN, SUB }

    enum Stop { NONE, FAILED, INTERRUPTED, HARD_LIMIT }

    static final class Result {
        Stop stop = Stop.NONE;
        /** 发送前估算（NONE 时有效；压缩成功为压后估算） */
        int estimate;
        /** FAILED 时的原始失败原因（不含调用方前缀） */
        String failReason;
        /** FAILED 是否来自重试耗尽 */
        boolean exhausted;
        /** 本检查点是否真的执行了压缩（调用方据此刷新上下文进度圈） */
        boolean compressed;
    }

    private final Supplier<List<Message>> messages;
    private final Consumer<List<Message>> replace;
    private final ContextManager cm;
    private final RetryPolicy policy;
    private final AgentUi ui;
    private final BooleanSupplier stopped;
    private final Style style;
    /** 压不动/暂缓提示去重（一个回合/一个子代理全程一次）：只控制提示频率，不阻塞压缩 */
    private boolean ineffectiveWarned;

    CompressionCheckpoint(Supplier<List<Message>> messages, Consumer<List<Message>> replace,
                          ContextManager cm, RetryPolicy policy, AgentUi ui,
                          BooleanSupplier stopped, Style style) {
        this.messages = messages;
        this.replace = replace;
        this.cm = cm;
        this.policy = policy;
        this.ui = ui;
        this.stopped = stopped;
        this.style = style;
    }

    Result check() {
        Result r = new Result();
        if (cm == null) return r;
        List<Message> current = messages.get();
        ContextManager.Evaluation eval = cm.evaluate(current);
        ContextManager.Evaluation effective = eval;
        r.estimate = eval.used;
        if (eval.shouldCompress) {
            if (eval.worthCompressing) {
                ui.onCompressingChanged(true);
                ContextCompressor.Result cr;
                try {
                    cr = new ContextCompressor(policy).run(cm, current, new ContextCompressor.Sink() {
                        @Override public void onRetryProgress(RetryProgress p) { ui.onRetryProgress(p); }
                        @Override public boolean interrupted() { return stopped.getAsBoolean(); }
                    });
                } finally {
                    ui.onCompressingChanged(false);
                }
                if (cr.outcome == ContextCompressor.Outcome.OK) {
                    r.compressed = true;
                    replace.accept(cr.messages);
                    ContextManager.Evaluation after = cm.evaluate(cr.messages);
                    r.estimate = after.used;
                    effective = after;
                    if (after.shouldCompress) {
                        // 压后仍超阈值：保留区保底组自身超预算（如最新一轮大输出）或常驻内容过大
                        if (!ineffectiveWarned) {
                            ineffectiveWarned = true;
                            ui.onWarning(ineffectiveText(after.percent()));
                        }
                    } else {
                        ui.onWarning(compressedText(after.percent()));
                    }
                } else if (cr.outcome == ContextCompressor.Outcome.NOTHING) {
                    // 极端竞态下无可压缩：继续本轮请求（超窗由服务端报错兜底）
                } else if (cr.outcome == ContextCompressor.Outcome.INTERRUPTED) {
                    r.stop = Stop.INTERRUPTED;
                    return r;
                } else {
                    r.stop = Stop.FAILED;
                    r.failReason = cr.failReason;
                    r.exhausted = cr.exhausted;
                    ui.onError(failedText(cr.failReason, cr.exhausted));
                    return r;
                }
            } else if (!ineffectiveWarned) {
                // 事前收益门槛不足：本次跳过，不调 LLM；只提示一次，不阻塞后续
                ineffectiveWarned = true;
                ui.onWarning(deferredText(eval.percent()));
            }
        }
        // 发送前硬闸：估算 ≥95%×窗口且本检查点无法靠压缩自救 → 拒绝发送（继续发必然 400）
        if (effective.hardLimit) {
            ui.onError(hardLimitText(effective.percent()));
            r.stop = Stop.HARD_LIMIT;
        }
        return r;
    }

    private String compressedText(int percent) {
        return style == Style.MAIN
                ? "自动压缩已完成，上下文降低至" + percent + "%"
                : "已压缩上下文（降低至 " + percent + "%）";
    }

    private String ineffectiveText(int percent) {
        return style == Style.MAIN
                ? "自动压缩后上下文仍占" + percent + "%（大输出占满保留区）；有新内容可压时自动重试"
                : "压缩后上下文仍占 " + percent + "%（大输出占满保留区）；有新内容可压时自动重试";
    }

    private String deferredText(int percent) {
        return "自动压缩暂缓：可压内容不足（最近内容与常驻提示词已占" + percent
                + "%）；有新内容可压时自动重试";
    }

    private String failedText(String reason, boolean exhausted) {
        if (style == Style.MAIN) {
            return "自动压缩失败：" + reason + (exhausted
                    ? "；本轮已停止" : "；本轮已停止，可稍后重试或新建会话");
        }
        return "上下文压缩失败：" + reason;
    }

    private String hardLimitText(int percent) {
        return style == Style.MAIN
                ? "上下文已占窗口 " + percent + "%（≥95%），本轮未发送：请用 /compact 压缩或新建会话"
                : "上下文已占窗口 " + percent + "%（≥95%），子代理本轮未发送：请缩小任务范围或新建会话";
    }
}
