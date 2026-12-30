package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.Usage;
import com.minion.core.llm.UsageTracker;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.OutputDump;
import com.minion.core.tools.FinishTaskTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

/** 子 agent：独立消息数组 + 主工具集（无 task/AskUserQuestion/Skill/TodoWrite），返回最终文本。
 *  与主循环共用 {@link ModelTurnRunner}（长重试/零增量闸门/数据异常继续）、
 *  {@link ToolBatch}（工具执行/取消/止损）与 {@link CompressionCheckpoint}（压缩/硬闸），
 *  机制层不再有第二套实现；差异仅剩系统提示、消息归属、UI 出口、工具白名单与报告落盘。 */
public class SubAgentLoop {

    private static final String SUB_SYSTEM_SUFFIX =
            "\n\n你是一个子 agent。只负责完成上述任务，完成后用最终文本总结结果（不要客套）。";
    /** 启用结束协议时的子代理后缀：显式要求 FinishTask，避免子代理也出现“只输出报告不调工具”的停轮 */
    private static final String SUB_SYSTEM_SUFFIX_FINISH =
            "\n\n你是一个子 agent。只负责完成上述任务，完成后用最终文本总结结果（不要客套），"
                    + "并在同一条回复中调用 " + FinishTaskTool.NAME + " 结束；"
                    + "如果只调用 " + FinishTaskTool.NAME + "，请把最终报告放在 summary 参数里。";

    /** 报告返回上限（字符）：超长报告只把头部返回主代理，完整内容落盘（硬编码常量，不进配置） */
    static final int REPORT_MAX_CHARS = 8000;

    /** 子代理禁用工具策略：不派生子代理、不询问用户、不加载技能（正文会污染主会话队列）、
     *  不写 TodoWrite（与主代理共享同一个 Session.todos，会覆盖主会话进度栏）；
     *  子代理另有独立消息历史，没有自己的 todo UI。 */
    private static final ToolCallExecutor.Policy SUB_POLICY = new ToolCallExecutor.Policy() {
        @Override public boolean allow(String name) {
            String n = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
            return !"task".equals(n) && !"askuserquestion".equals(n)
                    && !"skill".equals(n) && !"todowrite".equals(n);
        }
        @Override public String denyMessage(String name) {
            String n = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
            if ("task".equals(n)) return "子 agent 不可再派发子 agent（task 工具已禁用）";
            if ("askuserquestion".equals(n)) return "子 agent 不可询问用户（AskUserQuestion 工具已禁用）";
            if ("skill".equals(n)) return "子 agent 不可加载技能（Skill 工具已禁用）";
            if ("todowrite".equals(n)) return "子 agent 不可修改主会话任务清单（TodoWrite 工具已禁用）";
            return "工具不可用: " + name;
        }
    };

    private final LlmClient llm;
    private final ToolRegistry registry;
    private final ConfirmGate confirmGate;
    private final AgentUi ui;
    /** 报告落盘目录（会话 tmp：jarDir/.session/tmp/<会话id>；null=不落盘，返回原文） */
    private final String reportDir;
    /** 子代理编号（会话内递增；报告文件名与消息标识用） */
    private final int no;
    /** 父会话用量 tracker（与主代理共享：/tokens 与统计行不再低报子代理消耗；null=不记账） */
    private final UsageTracker usageTracker;
    /** 子代理事件适配器：共享组件只认 AgentUi，本类把事件映射为【子代理N】 */
    private final SubAgentUi subUi;
    /** 瞬时错误长重试策略（与主循环一致：429/超时/网络 5s、500 类/数据异常 30s，墙钟 12 分钟） */
    public RetryPolicy retryPolicy = RetryPolicy.transientErrors();
    /** 工具空输出占位（AgentLoop 创建时注入；开启时成功空输出发「输出内容为空」占位） */
    public boolean emptyOutputPlaceholder = false;
    /** 上下文压缩器（AgentLoop 派发时注入：与主代理同参数同策略；null=不压缩） */
    public ContextManager contextManager;
    /** 轮数上限（AgentLoop 派发时与主代理同值；P2-3 起子代理不再无上限） */
    public int roundLimit = AgentLoop.DEFAULT_ROUND_LIMIT;
    /** 连续工具失败止损阈值（与主代理同值） */
    public int stuckThreshold = ToolBatch.STUCK_THRESHOLD;

    private final List<Message> messages = new ArrayList<Message>();
    private int consecutiveToolErrors = 0;
    /** 停止信号：子代理靠执行线程中断（主代理 interrupt() 取消 Task 工具 future） */
    private final BooleanSupplier stoppedSignal = new BooleanSupplier() {
        @Override public boolean getAsBoolean() { return Thread.currentThread().isInterrupted(); }
    };

    /** 旧签名（不落盘、不记账，供不关心落盘的测试/调用方）：委托新构造 */
    public SubAgentLoop(String systemPrompt, String taskDescription, String workDir,
                        LlmClient llm, ToolRegistry registry, ConfirmGate confirmGate, AgentUi ui) {
        this(systemPrompt, taskDescription, workDir, llm, registry, confirmGate, ui, null, 0, null);
    }

    public SubAgentLoop(String systemPrompt, String taskDescription, String workDir,
                        LlmClient llm, ToolRegistry registry, ConfirmGate confirmGate, AgentUi ui,
                        String reportDir, int no) {
        this(systemPrompt, taskDescription, workDir, llm, registry, confirmGate, ui, reportDir, no, null);
    }

    public SubAgentLoop(String systemPrompt, String taskDescription, String workDir,
                        LlmClient llm, ToolRegistry registry, ConfirmGate confirmGate, AgentUi ui,
                        String reportDir, int no, UsageTracker usageTracker) {
        this.llm = llm;
        this.registry = registry;
        this.confirmGate = confirmGate;
        this.ui = ui;
        this.reportDir = reportDir;
        this.no = no;
        this.usageTracker = usageTracker;
        this.subUi = new SubAgentUi(ui, no);
        boolean finishEnabled = registry.get(FinishTaskTool.NAME) != null;
        messages.add(Message.system(systemPrompt
                + (finishEnabled ? SUB_SYSTEM_SUFFIX_FINISH : SUB_SYSTEM_SUFFIX)));
        Message task = Message.user("任务: " + taskDescription);
        task.pinned = true; // 任务提示词压缩豁免（设计要求：任务不能被压掉）
        messages.add(task);
    }

    /** 消息数组（压缩判断/测试断言用） */
    public List<Message> messages() { return messages; }

    /** 报告落盘目录 Path（入历史闸门的大输出落盘位置；null=未接线不落盘，闸门降级纯截断） */
    private java.nio.file.Path reportDirPath() {
        String d = reportDir;
        return d == null ? null : java.nio.file.Paths.get(d);
    }

    /** 结构化运行结果：主代理需要区分报告成功与失败（不能再把所有返回文本包成成功）。 */
    public static final class Result {
        public final boolean ok;
        public final String text;
        Result(boolean ok, String text) { this.ok = ok; this.text = text; }
    }

    public String run() { return runDetailed().text; }

    public Result runDetailed() {
        TurnEngine.Outcome out;
        try {
            // 回合循环/压缩/长重试/数据异常继续/工具批次统一由 TurnEngine 驱动（与主代理同一实现）
            out = new TurnEngine(new SubTurnHost()).run();
        } catch (Exception e) {
            String msg = "子代理异常: " + e.getMessage();
            ui.onSubAgentNotice(no, "运行异常：" + e.getMessage());
            ui.onSubAgentFailed(no, msg);
            return new Result(false, msg);
        }
        if (out.status == TurnEngine.Status.DONE) {
            String ret = persistReport(out.content);
            // 活动面板展示完整原始报告；回传主代理/消息区的 ret 可能为 8000 字截断 + 落盘路径
            ui.onSubAgentDone(no, out.content == null ? "" : out.content, ret);
            return new Result(true, ret);
        }
        if (out.status == TurnEngine.Status.INTERRUPTED) {
            String msg = "子 agent 已中断";
            ui.onSubAgentNotice(no, "已中断");
            ui.onSubAgentFailed(no, msg);
            return new Result(false, msg);
        }
        if (out.status == TurnEngine.Status.ROUND_LIMIT) {
            String msg = "子代理失败: 达到工具轮数上限(" + roundLimit + ")";
            ui.onSubAgentNotice(no, msg);
            ui.onSubAgentFailed(no, msg);
            return new Result(false, msg);
        }
        if (out.status == TurnEngine.Status.ABNORMAL) {
            String msg = ModelTurnRunner.withRawResponse("子代理失败: 模型回复数据异常（连续 "
                    + ModelTurnRunner.MAX_ABNORMAL_REPLIES + " 次无正文输出）", out.rawResponse);
            ui.onSubAgentNotice(no, msg);
            ui.onSubAgentFailed(no, msg);
            return new Result(false, msg);
        }
        // ERROR：错误已由 TurnEngine/压缩检查点经 subUi 输出，这里只拼返回文本
        String msg = "子代理失败: " + (out.errorMessage == null ? "请求失败" : out.errorMessage);
        ui.onSubAgentFailed(no, msg);
        return new Result(false, msg);
    }

    /** 报告落盘并返回给主代理的文本：报告一律先落盘（主代理按路径 Read 细节，避免重复落盘浪费一轮上下文）；
     *  短报告全文 + 路径；超长报告截断到 REPORT_MAX_CHARS + 「完整报告 N 字符已落盘」；
     *  落盘失败降级返回全文 + 失败说明（成果不丢）。空报告不落盘原样返回；reportDir=null（未接线）
     *  视为旧语义原样返回——既有测试与降级路径不受影响。 */
    String persistReport(String report) {
        if (report == null || report.trim().isEmpty()) return report == null ? "" : report;
        if (reportDir == null) return report; // 未接线：原样返回（不算失败）
        java.nio.file.Path dumped = OutputDump.write(java.nio.file.Paths.get(reportDir),
                "subagent-report-" + no, report);
        if (dumped == null) {
            return report + "\n\n（报告落盘失败，以上为完整内容）";
        }
        String head;
        if (report.length() <= REPORT_MAX_CHARS) {
            head = report;
        } else {
            head = report.substring(0, REPORT_MAX_CHARS);
            // 截点可能落在代理对（emoji）中间：丢弃末尾孤立高代理，避免返回文本出现畸形字符
            // （与 OutputDump.tail 的代理对处理对齐；主代理按落盘路径取全文，损失可忽略）
            if (Character.isHighSurrogate(head.charAt(head.length() - 1))) {
                head = head.substring(0, head.length() - 1);
            }
        }
        String note = report.length() <= REPORT_MAX_CHARS
                ? "完整报告已落盘："
                : "完整报告 " + report.length() + " 字符已落盘：";
        return head + "\n\n（" + note + dumped.toAbsolutePath() + "，可用 Read 查看）";
    }

    /** 子 agent 工具集 = registry 全部工具 schema，剔除 task / AskUserQuestion / Skill / TodoWrite */
    private List<JsonObject> subAgentTools() {
        List<JsonObject> list = new ArrayList<JsonObject>();
        for (JsonObject s : registry.schemas()) {
            String name = s.getAsJsonObject("function").get("name").getAsString();
            if (!SUB_POLICY.allow(name)) continue;
            list.add(s);
        }
        return list;
    }

    /** 子代理宿主：只做一行适配，回合循环/压缩/重试/工具批次全部在 {@link TurnEngine}。 */
    private final class SubTurnHost implements TurnEngine.Host {
        @Override public LlmClient llm() { return llm; }
        @Override public List<Message> messages() { return messages; }
        @Override public void replaceMessages(List<Message> after) {
            messages.clear();
            messages.addAll(after); // 稳定引用：压缩结果整体替换内容
        }
        @Override public List<Message> baseRequest() { return new ArrayList<Message>(messages); }
        @Override public List<JsonObject> toolSchemas() { return subAgentTools(); }
        @Override public AgentUi ui() { return subUi; }
        @Override public ContextManager contextManager() { return contextManager; }
        @Override public RetryPolicy retryPolicy() { return retryPolicy; }
        @Override public int roundLimit() { return roundLimit; }
        @Override public int stuckThreshold() { return stuckThreshold; }
        @Override public boolean stopped() { return stoppedSignal.getAsBoolean(); }
        @Override public int consecutiveToolErrors() { return consecutiveToolErrors; }
        @Override public void setConsecutiveToolErrors(int value) { consecutiveToolErrors = value; }
        @Override public void onUsage(List<Usage> usages, int requestEstimate) {
            // P2-3：usage 记入父会话 tracker（含被丢弃异常回复的消耗），并回灌子代理估算校准
            for (Usage u : usages) {
                if (usageTracker != null) usageTracker.record(u);
            }
            if (!usages.isEmpty() && contextManager != null && requestEstimate > 0) {
                Usage last = usages.get(usages.size() - 1);
                if (!last.estimated) contextManager.calibrate(last.inputTokens, requestEstimate);
            }
        }
        @Override public void beforeRequest() { }
        @Override public void afterToolRound() { }
        @Override public void messagesChanged() { }
        @Override public boolean degradeImagesOnFailure() { return false; }
        @Override public ToolBatch.Context toolBatchContext() {
            return new SubToolBatchContext(stoppedSignal);
        }
        @Override public CompressionCheckpoint.Style compressionStyle() {
            return CompressionCheckpoint.Style.SUB;
        }
    }

    /** 子代理工具批次上下文：内联串行（避免多个子代理占满父工具池导致死锁）+ 工具白名单。 */
    private final class SubToolBatchContext implements ToolBatch.Context {
        private final BooleanSupplier stopped;

        SubToolBatchContext(BooleanSupplier stopped) { this.stopped = stopped; }

        @Override public ToolRegistry registry() { return registry; }
        @Override public ConfirmGate confirmGate() { return confirmGate; }
        @Override public AgentUi ui() { return subUi; }
        /** 内联串行：不嵌套使用父代理工具池 */
        @Override public ExecutorService pool() { return null; }
        @Override public List<Future<ToolResult>> inFlight() { return null; }
        @Override public BooleanSupplier stopped() { return stopped; }
        @Override public java.nio.file.Path outputDir() { return reportDirPath(); }
        @Override public ToolCallExecutor.Policy policy() { return SUB_POLICY; }
        @Override public List<Message> messages() { return messages; }
        @Override public boolean emptyOutputPlaceholder() { return emptyOutputPlaceholder; }
    }
}
