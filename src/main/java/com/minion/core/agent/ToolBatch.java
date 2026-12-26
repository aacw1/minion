package com.minion.core.agent;

import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolOutputGate;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

/**
 * 工具批次执行：提交 → 登记（可被停止取消）→ 分段等待 → 结果入历史/出 UI。
 * 主代理走线程池并行；子代理内联串行（避免多个子代理占满父工具池造成死锁）。
 * 连续失败计数与止损提醒也在这里统一，防止主/子语义漂移。
 */
final class ToolBatch {

    /** 连续工具失败止损阈值：达到后注入提醒让模型停止尝试并请求用户补充信息 */
    static final int STUCK_THRESHOLD = 30;

    private ToolBatch() { }

    /** 宿主上下文：只暴露批次执行需要的最小能力。 */
    interface Context {
        ToolRegistry registry();
        ConfirmGate confirmGate();
        AgentUi ui();
        /** null = 内联串行（子代理）；非 null = 并行批次（主代理） */
        ExecutorService pool();
        /** 供外部 interrupt() 取消的将来任务列表；null = 不登记（子代理靠线程中断） */
        List<Future<ToolResult>> inFlight();
        BooleanSupplier stopped();
        Path outputDir();
        ToolCallExecutor.Policy policy();
        List<Message> messages();
        boolean emptyOutputPlaceholder();
        default void toolStarted() { }
        default void toolFinished() { }
    }

    static final class Result {
        boolean interrupted;
        int consecutiveErrors;
    }

    /**
     * 执行一批工具调用。
     * @param consecutiveErrorsBefore 本批之前的连续失败计数（成功即清零，失败累加）
     * @return 本批结束后的连续失败计数与中断标志
     */
    static Result run(List<ToolCall> calls, int consecutiveErrorsBefore, Context ctx) {
        Result r = new Result();
        r.consecutiveErrors = consecutiveErrorsBefore;
        ExecutorService pool = ctx.pool();
        if (pool == null) runInline(calls, ctx, r);
        else runPooled(calls, ctx, pool, r);
        return r;
    }

    private static void runPooled(List<ToolCall> calls, Context ctx, ExecutorService pool, Result r) {
        List<Future<ToolResult>> futures = new ArrayList<Future<ToolResult>>();
        List<Future<ToolResult>> tracked = ctx.inFlight();
        try {
            // 提交即登记：消除 submit 与 addAll 之间的取消窗口（窗口内 interrupt 拿不到 future）
            for (final ToolCall call : calls) {
                if (ctx.stopped().getAsBoolean()) break;
                Future<ToolResult> f = pool.submit(new java.util.concurrent.Callable<ToolResult>() {
                    @Override public ToolResult call() {
                        ctx.toolStarted();
                        try {
                            return ToolCallExecutor.run(call, ctx.registry(), ctx.confirmGate(),
                                    ctx.ui(), ctx.policy());
                        } finally {
                            ctx.toolFinished();
                        }
                    }
                });
                futures.add(f);
                boolean cancelLate = false;
                if (tracked != null) {
                    synchronized (tracked) {
                        tracked.add(f);
                        // interrupt() 可能在 submit 后、登记前快照完 inFlight：锁内二次检查补取消，堵住丢失窗口
                        if (ctx.stopped().getAsBoolean()) cancelLate = true;
                    }
                } else if (ctx.stopped().getAsBoolean()) {
                    cancelLate = true;
                }
                if (cancelLate) f.cancel(true);
            }
            for (int i = 0; i < futures.size(); i++) {
                ToolResult result;
                try {
                    result = Interruptible.await(futures.get(i), ctx.stopped(), 200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    result = null;
                }
                if (result == null) {
                    cancelRemaining(calls, futures, i, ctx, r);
                    return;
                }
                accept(calls.get(i), result, ctx, r);
            }
            // 提交阶段被停止：未提交的调用没有 future，也要补结果行
            if (futures.size() < calls.size()) {
                for (int j = futures.size(); j < calls.size(); j++) {
                    ctx.ui().onToolResult(calls.get(j).name, ToolResult.error("已取消（用户停止）"));
                }
                r.interrupted = true;
            }
        } finally {
            if (tracked != null) {
                synchronized (tracked) { tracked.clear(); }
            }
        }
    }

    private static void cancelRemaining(List<ToolCall> calls, List<Future<ToolResult>> futures,
                                        int from, Context ctx, Result r) {
        for (int j = from; j < futures.size(); j++) {
            futures.get(j).cancel(true);
            ctx.ui().onToolResult(calls.get(j).name, ToolResult.error("已取消（用户停止）"));
        }
        for (int j = futures.size(); j < calls.size(); j++) {
            ctx.ui().onToolResult(calls.get(j).name, ToolResult.error("已取消（用户停止）"));
        }
        r.interrupted = true;
    }

    private static void runInline(List<ToolCall> calls, Context ctx, Result r) {
        for (int i = 0; i < calls.size(); i++) {
            if (ctx.stopped().getAsBoolean()) {
                for (int j = i; j < calls.size(); j++) {
                    ctx.ui().onToolResult(calls.get(j).name, ToolResult.error("已取消（用户停止）"));
                }
                r.interrupted = true;
                return;
            }
            ToolResult result = ToolCallExecutor.run(calls.get(i), ctx.registry(),
                    ctx.confirmGate(), ctx.ui(), ctx.policy());
            accept(calls.get(i), result, ctx, r);
            if (ctx.stopped().getAsBoolean()) {
                for (int j = i + 1; j < calls.size(); j++) {
                    ctx.ui().onToolResult(calls.get(j).name, ToolResult.error("已取消（用户停止）"));
                }
                r.interrupted = true;
                return;
            }
        }
    }

    private static void accept(ToolCall call, ToolResult result, Context ctx, Result r) {
        if (result.ok) r.consecutiveErrors = 0;
        else r.consecutiveErrors++;
        Message msg = Message.toolResult(call.id, call.name,
                ToolOutputGate.apply(call.name,
                        ToolResult.outputForApi(result.output, ctx.emptyOutputPlaceholder()),
                        ctx.outputDir()));
        msg.toolOk = result.ok;
        ctx.messages().add(msg);
        ctx.ui().onToolResult(call.id, call.name, result);
    }

    /** 连续失败达到阈值：注入系统提醒（user 消息，API 只接受首条 system）并重置计数。
     *  返回新的连续失败计数（注入后为 0，否则原值）。 */
    static int stuckHintIfNeeded(int consecutiveErrors, AgentUi ui, List<Message> messages, int threshold) {
        if (consecutiveErrors < threshold) return consecutiveErrors;
        String hint = "[系统提醒] 你已连续 " + consecutiveErrors
                + " 次工具调用失败。请停止调用工具，向用户说明已尝试的方案、失败原因，"
                + "并列出完成任务还需要用户补充的信息或需要用户选择的方案。";
        messages.add(Message.user(hint));
        ui.onWarning("工具连续失败 " + consecutiveErrors
                + " 次，已提醒模型停止尝试并请求用户补充信息");
        return 0;
    }
}
