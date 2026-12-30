package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.context.ContextCompressor;
import com.minion.core.context.ContextManager;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.SessionScopedLlmClient;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.llm.UsageTracker;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.AskUserQuestionTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 主 agent 循环：请求 → 工具执行 → 回传，直到模型不再调用工具。 */
public class AgentLoop {

    public static final int DEFAULT_ROUND_LIMIT = 1000;

    private volatile LlmClient llm;
    private final ToolRegistry registry;
    /** 工具注册表（供 MCP 连接完成后的补注册：SessionManager 经会话句柄访问） */
    public ToolRegistry registry() { return registry; }
    private final SystemPromptBuilder promptBuilder;
    private final ConfirmGate confirmGate;
    private final AgentUi ui;
    private ContextManager contextManager; // null = 不启用压缩；final 移除
    private final Workspace workspace;
    private final Session session;

    /** 可选：会话自动落盘（Task 18）。null = 不保存 */
    private SessionStore store;

    private volatile boolean interrupted = false;
    /** 应用正在退出（SessionManager.shutdown 在 interrupt 前置位）：半轮清洗保留未回答的提问，
     *  供下次启动重新加载并继续；用户主动停止/删除会话不置位，提问照旧清洗 */
    private volatile boolean closing = false;
    private List<Skill> allSkills = new ArrayList<Skill>();
    /** 稳态缓存：系统提示只随技能快照变化，不必每个模型回合重建/读项目文件。 */
    private volatile String cachedSystemPrompt;
    /** 待注入的技能加载队列（FX 线程 /skill 与工具线程 Skill 工具入队；主循环检查点 drain 后注入历史）。
     *  队列级去重：同名已在队列 → 跳过（同轮防重复插入）；历史级幂等由 Skill 工具报告、模型判断 */
    private final List<SkillLoad> pendingSkillLoads = new ArrayList<SkillLoad>();
    private java.util.function.Function<JsonObject, SubAgentOutcome> subAgentRunner; // Task 15 注入
    /** task 工具结果：ok 决定 ToolResult 成败，非成功子代理才进入连续失败止损。 */
    public static final class SubAgentOutcome {
        public final boolean ok;
        public final String text;
        public SubAgentOutcome(boolean ok, String text) { this.ok = ok; this.text = text; }
    }
    /** 会话临时目录（jarDir/.session/tmp/<会话id>；子代理报告落盘位置；null=测试/未接线不落盘） */
    private volatile String sessionTmpDir;


    public int roundLimit = DEFAULT_ROUND_LIMIT;
    /** 瞬时错误长重试策略（429/超时/网络 5s、500 类 30s；墙钟总时长 12 分钟；测试可覆写小参数） */
    public RetryPolicy retryPolicy = RetryPolicy.transientErrors();
    /** 工具空输出占位（配置 agent.emptyOutput.placeholder 注入；开启时成功空输出发「输出内容为空」占位） */
    public boolean emptyOutputPlaceholder = false;
    /** 连续失败工具计数（成功即清零；注入提醒后重置） */
    private int consecutiveToolErrors = 0;
    public int threads = 4;
    private final ExecutorService pool;
    /** AskUserQuestion 工具实例（构造注册；answerAskUser 经其送达回答） */
    private final com.minion.core.tools.AskUserQuestionTool askUserTool;
    /** 进行中的工具 future（供 interrupt() 取消） */
    private final List<Future<ToolResult>> inFlight = new ArrayList<Future<ToolResult>>();
    /** 真正仍在执行的工具任务计数（Future.cancel 返回后仍可能忽略中断继续跑）；用于新回合 draining 闸门。 */
    private final java.util.concurrent.atomic.AtomicInteger activeTools =
            new java.util.concurrent.atomic.AtomicInteger();

    public AgentLoop(LlmClient llm, ToolRegistry registry,
                     SystemPromptBuilder promptBuilder, ConfirmGate confirmGate, AgentUi ui,
                     ContextManager contextManager, Workspace workspace, Session session) {
        this.llm = llm;
        this.registry = registry;
        this.promptBuilder = promptBuilder;
        this.confirmGate = confirmGate;
        this.ui = ui;
        this.contextManager = contextManager;
        this.workspace = workspace;
        this.session = session;
        // daemon 线程：main() 返回后 JVM 可正常退出（T21 REPL）
        this.pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "minion-tools");
            t.setDaemon(true);
            return t;
        });
        // T15：构造末尾自动注册 task 工具并注入默认子 agent 执行器
        registry.register(new com.minion.core.tools.TaskTool(this));
        registry.register(new com.minion.core.tools.SkillTool(this));
        // 终审修复：TodoWriteTool 按会话自动注册（构造捕获 session.todos 实例引用，
        // restoreSession/startNewSession 原地装载保证引用持续有效——与旧 Main 接线语义一致；
        // 每会话独立 registry 下模型可见 todo 工具，此前仅 TaskTool 自动注册导致 TodoWrite 静默丢失）
        registry.register(new com.minion.core.tools.TodoWriteTool(session.todos));
        // 提问一进入挂起立即落盘：此刻 assistant(tool_calls) 已在历史中，提前保存可保证
        // 即使进程随后被强杀，下次启动仍能从会话文件恢复问题；保存仅序列化稳定历史（工具线程
        // 挂起期间主循环阻塞在批次等待，不写 messages），与轮末保存共用同一把锁
        this.askUserTool = new AskUserQuestionTool(ui, new Runnable() {
            @Override public void run() { saveSession(); }
        });
        registry.register(askUserTool);
        // 模型热切换回归修复：lambda 写在构造器内，简单名 llm 会按作用域规则捕获「构造器形参」
        // （创建会话时的旧客户端引用），导致 setLlm 切模型后主 agent 用新模型、子 agent 仍用旧模型
        // （事故：选 qwen 却由子 agent 烧光 deepseek 额度并报 402 余额不足）。
        // 必须显式 this.llm 读 volatile 字段，才与主循环请求路径（456/485 行）同源。
        subAgentRunner = args -> {
            String desc = args.has("description") ? args.get("description").getAsString() : "无描述";
            int no = nextSubAgentNo(); // 会话内持久递增（重启续编不复用）；与网关子代理 session-id 后缀同源
            ui.onSubAgentStart(no, desc);
            // 子代理的网关 session-id = 主会话 UUID + "-sub-" + N；经独立 scoped 视图，
            // 与主代理/其它并行子代理共用同一底层客户端而互不串值。旧会话无 UUID → null（不发头）。
            String subSessionId = session.sessionUuid == null ? null
                    : session.sessionUuid + "-sub-" + no;
            LlmClient subLlm = new SessionScopedLlmClient(this.llm, subSessionId);
            SubAgentLoop sub = new SubAgentLoop(buildSystemPrompt(), desc, workspace.workDir(),
                    subLlm, registry, confirmGate, ui, sessionTmpDir, no, session.usage);
            sub.emptyOutputPlaceholder = emptyOutputPlaceholder; // 与主循环同开关（子 agent 同请求体风险）
            sub.contextManager = buildSubContextManager(subLlm); // 子代理压缩接线（同用子代理 session-id）
            sub.roundLimit = roundLimit; // 与主代理同一预算（P2-3：子代理不再无上限）
            sub.stuckThreshold = ToolBatch.STUCK_THRESHOLD; // 与其他止损同阈值
            SubAgentLoop.Result r = sub.runDetailed();
            return new SubAgentOutcome(r.ok, r.text);
        };
    }

    /** 运行时切换模型（GUI 弹窗切换模型时调用；下轮请求生效） */
    public void setLlm(LlmClient llm) { this.llm = llm; }

    /** 替换上下文管理器（模型参数热更新时用于换新实例；现有实例变更参数用 contextManager().update） */
    public void setContextManager(ContextManager cm) { this.contextManager = cm; }

    public Session session() { return session; }
    public List<Message> messages() { return session.messages; }
    public UsageTracker usage() { return session.usage; }
    public List<Skill> allSkills() { return allSkills; }
    public void setAllSkills(List<Skill> skills) {
        this.allSkills = skills;
        this.cachedSystemPrompt = null;
    }

    /** 技能加载入队（手动 /skill 与 Skill 工具共用）；同名已在队列 → 跳过（同轮防重复插入） */
    public void offerSkillLoad(Skill skill) { offerSkillLoad(skill, null); }

    /** 技能加载入队（带参数）：参数以「用户参数: <文本>」附加在技能正文后注入；
     *  去重按技能名——同名不同参数连调，第二次跳过（参数以第一次为准） */
    public synchronized void offerSkillLoad(Skill skill, String args) {
        for (SkillLoad q : pendingSkillLoads) {
            if (q.skill.name.equals(skill.name)) return;
        }
        pendingSkillLoads.add(new SkillLoad(skill, args));
    }

    /** 待加载技能与调用参数（JDK8 无 record，私有小类承载） */
    private static class SkillLoad {
        final Skill skill;
        final String args;
        SkillLoad(Skill skill, String args) { this.skill = skill; this.args = args; }
    }

    /** 检查点注入：待加载技能以 <skill> 用户消息（pinned）入历史——同轮下一请求生效；
     *  与补充注入同一语义（中断轮不注入，防半轮 tool_call 未配对时插入 user 消息破坏契约）。
     *  注入前做历史级幂等检查：同名技能正文已在历史（pinned 常驻、压缩豁免）→ 跳过，
     *  防 /skill 命令或失败重试跨轮重复注入导致上下文永久叠加（曾实测同名技能重复加载
     *  后历史出现多条技能正文，压缩无法清除；另注：请求超窗报错后消息仍继续追加，
     *  上下文占比显示可能虚高，并非真的发出超大请求）。 */
    private void drainPendingSkillLoads() {
        List<SkillLoad> queue;
        synchronized (this) {
            if (pendingSkillLoads.isEmpty()) return;
            queue = new ArrayList<SkillLoad>(pendingSkillLoads);
            pendingSkillLoads.clear();
        }
        for (SkillLoad q : queue) {
            boolean alreadyInHistory = false;
            for (Message m : session.messages) {
                if (m.role == Message.Role.USER && m.content != null
                        && m.content.contains("<skill name=\"" + q.skill.name + "\">")) {
                    alreadyInHistory = true;
                    break;
                }
            }
            if (alreadyInHistory) continue; // 历史已含同名技能正文（常驻），不重复注入
            // I-1：注入即发 UI 事件——技能正文整条 content 渲染为一条用户消息（透明可审计，
            // 与 runUserTurn 发用户输入同一语义：session 工作线程调用，事件驱动 live 渲染）
            // 用户参数放 <skill> 标签外：标签内严格等于 SKILL.md 正文（技能定义不变量，
            // 幂等/判重/正文独立处理均不受参数干扰）；参数属调用上下文，紧邻技能块注入
            String content = "<skill name=\"" + q.skill.name + "\">\n"
                    + q.skill.instructions + "\n</skill>";
            if (q.args != null && !q.args.isEmpty()) {
                content += "\n\n用户参数: " + q.args;
            }
            Message msg = Message.skill(content);
            session.messages.add(msg);
            ui.onUserMessage(msg.content);
        }
    }

    /** 启用会话自动落盘（Task 18） */
    public void setSessionStore(SessionStore store) { this.store = store; }

    /** 会话落盘（失败不阻断主流程，仅告警）。按 session 加锁：提问挂起时工具线程会提前保存一次，
     *  与轮末/退出保存（以及 SessionManager 的重命名落盘）串行化，避免同一 tmp 文件并发写 */
    private void saveSession() {
        if (store == null) return;
        synchronized (session) {
            try { store.save(session); }
            catch (Exception e) { ui.onWarning("会话落盘失败: " + e.getMessage()); }
        }
    }

    /** 应用退出前置位：此后轮末半轮清洗保留未回答的 AskUserQuestion（见 scrubHalfTurn） */
    public void beginShutdown() { closing = true; }

    /**
     * 落盘当前会话:先快照当前工作区 cwd 到会话再保存。
     * 此前会话文件 cwd 恒为 null,/resume 后 cd 跨会话持久化静默失效;
     * 所有保存入口(自动落盘/退出保存//new 预保存)统一走本方法。
     */
    public void persistSession() {
        session.cwd = workspace.cwd().toString();
        saveSession();
    }

    /** 当前系统提示（含已加载技能），子 agent 复用 */
    public String buildSystemPrompt() {
        String p = cachedSystemPrompt;
        if (p == null) {
            p = promptBuilder.build(allSkills);
            cachedSystemPrompt = p;
        }
        return p;
    }

    /** 子代理上下文压缩器（无参重载=用主客户端，既有白盒测试/旧调用）：委托带 scoped 客户端版本。 */
    ContextManager buildSubContextManager() {
        return buildSubContextManager(this.llm);
    }

    /** 子代理上下文压缩器：与主代理同参数（主未启用压缩则返回 null=子代理不压缩）；
     *  指令用子代理定制版；systemTokens=0——子代理 system 提示词在 messages 内，由 TokenCounter 统一估算。
     *  每次派发时构建（模型参数热更新后新子代理即生效）；包内可见供测试断言。
     *  @param subLlm 子代理的 scoped 客户端（压缩请求也带子代理的 session-id） */
    ContextManager buildSubContextManager(LlmClient subLlm) {
        ContextManager mainCm = this.contextManager;
        if (mainCm == null) return null;
        return new ContextManager(mainCm.maxTokens(), subLlm, 0,
                ContextManager.SUB_AGENT_COMPRESS_SYSTEM);
    }

    public void setSubAgentRunner(java.util.function.Function<JsonObject, String> runner) {
        // 兼容旧测试/外部注入：只有文本时按成功处理；生产构造器使用 runDetailed 的成败。
        this.subAgentRunner = args -> new SubAgentOutcome(true, runner.apply(args));
    }

    /** 会话临时目录注入（SessionManager 创建/恢复会话时调用；子代理报告落盘位置） */
    public void setSessionTmpDir(String dir) { this.sessionTmpDir = dir; }

    /** 当前会话临时目录（诊断/测试断言用；startNewSession 后应指向新会话 id 目录） */
    String sessionTmpDir() { return sessionTmpDir; }

    /** 会话临时目录 Path（入历史闸门的大输出落盘位置；null=测试/未接线不落盘，闸门降级纯截断） */
    private java.nio.file.Path sessionTmpDirPath() {
        String d = sessionTmpDir;
        return d == null ? null : java.nio.file.Paths.get(d);
    }

    /** 回答 AskUserQuestion（SessionManager.sendAnswer 转发）；无挂起时忽略 */
    public boolean answerAskUser(String answer) {
        session.todos.dismissCompleted(); // 用户回答也是继续输入：上一回合已完成的进度栏不再显示
        return askUserTool.complete(answer);
    }

    /** 会话内下一个子代理编号：持久递增、重启续编不复用（与网关子代理 session-id 后缀 -sub-N 同源）。
     *  用会话对象加锁（并发派发子代理也唯一）；派发前先落盘，防中途退出后重启复用旧编号。 */
    private int nextSubAgentNo() {
        int no;
        synchronized (session) {
            no = ++session.subAgentSeq;
        }
        saveSession();
        return no;
    }

    /** 重启后仍待回答的提问：末尾 assistant 的 AskUserQuestion 工具调用没有对应 TOOL 结果。
     *  toolCallIds 一并返回——回答时按 id 补工具结果，恢复与 API 的 tool_call↔tool 配对契约。 */
    public static final class PendingAsk {
        public final List<String> toolCallIds;
        /** 输入框占位提示（规范化后的问题文本，永不为空） */
        public final String question;

        private PendingAsk(List<String> toolCallIds, String question) {
            this.toolCallIds = toolCallIds;
            this.question = question;
        }
    }

    /** 扫描历史末尾的未回答提问（只读；恢复会话/回答前置校验用）。
     *  末尾必须只有 TOOL 结果，且最近一条非 TOOL 消息是带工具调用的 assistant，否则不算挂起。 */
    public PendingAsk pendingAsk() {
        List<Message> msgs = session.messages;
        int lastOther = -1;
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if (msgs.get(i).role != Message.Role.TOOL) { lastOther = i; break; }
        }
        if (lastOther < 0) return null;
        Message assistant = msgs.get(lastOther);
        if (assistant.role != Message.Role.ASSISTANT || assistant.toolCalls == null) return null;
        java.util.Set<String> answered = new java.util.HashSet<String>();
        for (int i = lastOther + 1; i < msgs.size(); i++) {
            Message t = msgs.get(i);
            if (t.role == Message.Role.TOOL && t.toolCallId != null) answered.add(t.toolCallId);
        }
        List<String> ids = new ArrayList<String>();
        String question = null;
        for (ToolCall tc : assistant.toolCalls) {
            if (!isAnswerableAsk(tc) || answered.contains(tc.id)) continue;
            if (question == null) {
                question = AskUserQuestionTool.normalize(tc.arguments).placeholder();
            }
            ids.add(tc.id);
        }
        return ids.isEmpty() ? null : new PendingAsk(ids, question);
    }

    /** 可恢复的提问调用：工具名匹配且带非空 id（无 id 无法补配对 tool 消息，只能按旧逻辑清洗） */
    private static boolean isAnswerableAsk(ToolCall tc) {
        return tc != null && "AskUserQuestion".equals(tc.name)
                && tc.id != null && !tc.id.isEmpty();
    }

    public void interrupt() {
        interrupted = true;
        llm.cancel(); // 中断进行中的流式请求
        List<Future<ToolResult>> cancelThese;
        synchronized (inFlight) {
            cancelThese = new ArrayList<Future<ToolResult>>(inFlight);
        }
        for (Future<ToolResult> f : cancelThese) {
            f.cancel(true); // 中断执行中的工具，避免等待全部 in-flight 完成
        }
    }

    /** 运行中补充：入挂起队列（随会话落盘），检查点或下次发送时入历史 */
    public void offerSupplement(String text) { offerSupplement(text, null); }

    /** 运行中补充（带图）：文本与图片同步入挂起队列（随会话落盘） */
    public void offerSupplement(String text, List<ImagePart> images) {
        if (text == null || text.trim().isEmpty()) return;
        session.todos.dismissCompleted(); // 补充是用户的新输入：已完成的清单先收起，TodoWrite 后续可重新写入
        synchronized (session.pendingSupplements) {
            session.pendingSupplements.add(text);
            session.pendingSupplementImages.add(images == null
                    ? new ArrayList<ImagePart>() : new ArrayList<ImagePart>(images));
        }
    }

    /** 挂起补充全部入历史并清空队列（UI 事件在点击时已发，此处不再发） */
    private void drainSupplements() {
        List<String> texts;
        List<List<ImagePart>> imgs;
        synchronized (session.pendingSupplements) {
            if (session.pendingSupplements.isEmpty()) return;
            texts = new ArrayList<String>(session.pendingSupplements);
            imgs = new ArrayList<List<ImagePart>>(session.pendingSupplementImages);
            session.pendingSupplements.clear();
            session.pendingSupplementImages.clear();
        }
        for (int i = 0; i < texts.size(); i++) {
            List<ImagePart> images = i < imgs.size() ? imgs.get(i) : null;
            session.messages.add(Message.userSupplement(texts.get(i), images));
        }
    }

    /** 关闭工具执行池（会话删除/应用退出时调用；daemon 线程，shutdownNow 不等任务完成） */
    public void shutdown() {
        pool.shutdownNow();
    }

    /**
     * 等工具池清理完成（应用退出收口用）：interrupt 后正在执行的 Bash 工具会走
     * killTree 清杀子进程，但工具池是 daemon 线程——JVM 不等 daemon 线程，若此处
     * 不等待，JVM 退出时 killTree 可能没执行完，bash 子进程变孤儿继续占 CPU
     * （关窗残留实测根因）。中断后工具任务最多 killTree(5s) + join(5s) 即结束，
     * 限时等待足够；杀不掉的极端情况限时返回，不拖死退出流程。
     */
    public void awaitToolsTerminated(long timeoutMs) {
        try {
            pool.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 压缩结果：OK=已压缩；NOTHING=暂无可压缩；FAILED=失败/中断（已 onError 提示或用户中断） */
    private enum CompressOutcome { OK, NOTHING, FAILED }

    /** 压缩 + 瞬时错误重试（自动压缩与 /compact 共用）：算法复用 ContextCompressor（与子代理同一套），
     *  可被"停止"中断；耗尽或不可重试错误 → onError 并返回 FAILED（调用方中止本轮不发送请求）。
     *  成功不打提示文案（自动压缩与手动压缩文案不同，由调用方各自输出）。
     *  @param manual true=用户手动 /compact（文案「压缩失败：…」，不提"自动"/"本轮已停止"）；
     *                false=主循环自动压缩（文案「自动压缩失败：…；本轮已停止」） */
    private CompressOutcome compressWithRetry(boolean manual) {
        String failPrefix = manual ? "压缩失败：" : "自动压缩失败：";
        String stopTail = manual ? "；可稍后重试或新建会话" : "；本轮已停止，可稍后重试或新建会话";
        String exhaustedTail = manual ? "；可稍后重试或新建会话" : "；本轮已停止";
        ContextCompressor.Result r = new ContextCompressor(retryPolicy).run(
                contextManager, session.messages, new ContextCompressor.Sink() {
                    @Override public void onRetryProgress(RetryProgress p) { ui.onRetryProgress(p); }
                    @Override public boolean interrupted() {
                        // 停止按钮只置 interrupted 标志（不中断工作线程）；线程中断（会话删除/退出收口）同样中止
                        return interrupted || Thread.currentThread().isInterrupted();
                    }
                });
        switch (r.outcome) {
            case OK:
                session.messages = r.messages;
                return CompressOutcome.OK;
            case NOTHING:
                return CompressOutcome.NOTHING;
            case FAILED:
                ui.onError(failPrefix + r.failReason + (r.exhausted ? exhaustedTail : stopTail));
                return CompressOutcome.FAILED;
            default:
                return CompressOutcome.FAILED; // INTERRUPTED：静默（原实现用户中断同样不提示）
        }
    }

    public void compactNow() {
        if (contextManager == null) {
            ui.onWarning("未启用上下文压缩");
            return;
        }
        // 上一轮“停止”留下的标志不能当成这次手动压缩的取消；新操作重新建立本次停止窗口，
        // 压缩期间用户再次点停止仍会置 true 并中止。 
        interrupted = false;
        ui.onCompressingChanged(true);
        CompressOutcome outcome;
        try {
            outcome = compressWithRetry(true); // 手动 /compact：失败文案不带"自动"
        } finally {
            ui.onCompressingChanged(false);
        }
        if (outcome == CompressOutcome.OK) {
            ui.onWarning("已压缩上下文（历史摘要已置前）");
        } else if (outcome == CompressOutcome.NOTHING) {
            ui.onWarning("暂无可压缩内容");
        }
        // FAILED：compressWithRetry 内已 onError 提示（用户中断则静默）
        pushContextStats(); // 压缩结束后刷新进度圈（含失败/无可压缩的原样保留）
    }

    /** 推送上下文统计（GUI 环形进度圈）：contextManager 未启用时不推送 */
    private void pushContextStats() {
        if (contextManager == null) return;
        ui.onContextStats(contextManager.estimate(session.messages), contextManager.maxTokens());
    }

    /** REPL 统计用：上下文估算 */
    public ContextManager contextManager() { return contextManager; }

    /** REPL 渲染用 */
    public AgentUi ui() { return ui; }

    /** 恢复历史会话（Task 21 /resume、-r）：消息引用直接复用；
     *  todo/usage 必须原地装载而非换新实例：Main 注册 TodoWriteTool 时捕获的是
     *  session.todos 实例引用，换实例会让工具继续写已废弃清单（任务状态丢失，同 /new 修复）。 */
    public void restoreSession(Session s) {
        session.messages = s.messages;
        session.id = s.id;
        session.createdAt = s.createdAt;
        session.workDir = s.workDir;
        session.modelName = s.modelName;
        session.title = s.title;
        // 恢复历史：普通半轮残留照旧清洗；未回答的 AskUserQuestion 保留（提问记录 + 待回答状态），
        // 其余未执行完的调用从 assistant.toolCalls 中剔除，保证历史里只剩「待回答提问」这一处缺配对
        scrubHalfTurn(true);
        // 原地整体装载：items 与 dismissed 一起恢复；生产路径 session == saved，不能再用 replace 重置收起态
        if (s.todos != null) session.todos.restoreFrom(s.todos);
        if (s.usage != null) session.usage.restore(s.usage);
        workspace.restore(s.cwd);
        // 挂起补充随会话恢复（旧文件缺字段时 Gson 初始化器已兜底，此处再防御一次）
        session.pendingSupplements = s.pendingSupplements != null
                ? s.pendingSupplements : new ArrayList<String>();
        session.pendingSupplementImages = s.pendingSupplementImages != null
                ? s.pendingSupplementImages : new ArrayList<List<ImagePart>>();
    }

    /** /new:清空当前会话内容并回到工作区根。
     *  todo/usage 必须原地清空而非换新实例：Main 注册 TodoWriteTool 时捕获的是 session.todos
     *  的实例引用，换新实例会让工具继续写已废弃的空清单（任务状态丢失）。
     *  id/createdAt 必须重新生成：旧 id 会话已随 /new 落盘，沿用旧 id 会让新会话的
     *  自动落盘覆盖上一个会话文件。
     *  前置条件（终审 P3）：生产 /new 走 SessionManager.createSession 新建会话（新 AgentLoop，
     *  落盘目录与编号天然正确）；本方法为复用旧实例的接口，子代理状态已在方法内同步
     *  （临时目录换新 id、编号归零），会话落盘等外壳状态仍由调用方负责。 */
    public void startNewSession() {
        session.messages.clear();
        session.pendingSupplements.clear();
        session.todos.clear();
        session.usage.reset();
        session.regenerateId();
        // 复用实例的 /new 路径：Session 已换新 UUID；若主客户端是本会话的 scoped 视图，同步换 id
        //（SessionManager 共用同一视图给 ContextManager，压缩请求也一并跟随）。
        if (llm instanceof SessionScopedLlmClient) {
            ((SessionScopedLlmClient) llm).setSessionId(session.sessionUuid);
        }
        workspace.resetCwd();
        // 子代理状态随新会话重置（终审 P3 潜伏项）：
        // ①编号从 1 起（session.regenerateId() 已把 UUID 重新生成、子代理编号归 0；
        //   防【子代理N】与报告文件名、网关会话头续用旧会话序号）；
        // ②落盘目录换到新 id（否则子代理报告落进旧会话 tmp 目录——旧目录随会话删除后，
        //   新报告会落在无主目录里，可能被启动孤儿清理误删）
        if (sessionTmpDir != null) {
            java.nio.file.Path parent = java.nio.file.Paths.get(sessionTmpDir).getParent();
            if (parent != null) {
                sessionTmpDir = parent.resolve(session.id).toString();
            }
        }
    }

    /**
     * 半轮残留清洗：最近一条 assistant 消息带 toolCalls 但后续 TOOL 结果不完整（工具阶段中断/损坏历史）。
     *
     * <p>默认（用户主动停止 / 删除会话）剥离其 toolCalls，残缺 tool 结果一并移除，纯工具调用空壳
     * 整条移除——否则下轮请求发出「assistant 含 tool_calls 无对应 tool 结果」→ API 400 且非重试。</p>
     *
     * <p>{@code preservePendingAsk=true} 用于「恢复历史」与「应用退出」：未回答的 AskUserQuestion
     * 是用户可见的提问记录，且回答后要按 tool_call_id 补工具结果继续本轮，必须原样保留；
     * 同批里没有结果的其它调用（并行工具尚未执行完）从 toolCalls 中剔除，保证历史只剩
     * 「待回答提问」这一处缺配对。已有结果的调用按工具调用顺序重排 tool 消息，维持 API 契约。</p>
     *
     * <p>空壳判定只看 content：仅思考无正文的 assistant 同样必须移除（DeepSeek 思考模式硬性要求
     * assistant 消息带 content 或 tool_calls，仅 reasoning_content 回传会 400）。</p>
     */
    private void scrubHalfTurn(boolean preservePendingAsk) {
        List<Message> msgs = session.messages;
        int lastOther = -1;
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if (msgs.get(i).role != Message.Role.TOOL) { lastOther = i; break; }
        }
        if (lastOther < 0) return;
        Message m = msgs.get(lastOther);
        if (m.role != Message.Role.ASSISTANT) return; // 末尾不是半轮 assistant：无需清洗
        int need = m.toolCalls == null ? 0 : m.toolCalls.size();
        if (need == 0) {
            // 空壳 assistant 整条移除（无正文且无工具调用——含仅思考消息与旧格式残留），避免空消息进请求；
            // 其后若有历史 TOOL 消息保持原样（外部/旧格式数据，旧实现亦不处理）
            if (m.content == null) msgs.remove(lastOther);
            return;
        }
        // 现有 tool 结果按 id 建索引（历史无成败标记，只关心配对）
        java.util.Map<String, Message> results = new java.util.HashMap<String, Message>();
        for (int i = lastOther + 1; i < msgs.size(); i++) {
            Message t = msgs.get(i);
            if (t.role == Message.Role.TOOL && t.toolCallId != null) results.put(t.toolCallId, t);
        }
        List<ToolCall> keepCalls = new ArrayList<ToolCall>();
        List<Message> keepResults = new ArrayList<Message>();
        boolean missing = false;
        boolean pendingAsk = false;
        for (ToolCall tc : m.toolCalls) {
            if (tc == null) continue;
            Message result = tc.id == null ? null : results.get(tc.id);
            if (result != null) {
                keepCalls.add(tc);
                keepResults.add(result);
            } else if (preservePendingAsk && isAnswerableAsk(tc)) {
                // 未回答提问：保留调用、不补结果，等待重启后用户回答
                keepCalls.add(tc);
                pendingAsk = true;
            } else {
                missing = true; // 未执行完的普通调用：无结果，丢弃调用
            }
        }
        if (!missing) {
            // 全部配对：只做顺序整理（tool 消息按调用顺序排列），保留完整半轮
            m.toolCalls = keepCalls;
            while (msgs.size() > lastOther + 1) msgs.remove(msgs.size() - 1);
            msgs.addAll(keepResults);
            if (m.content == null && m.toolCalls.isEmpty()) msgs.remove(lastOther); // 全 null 调用的空壳
            return;
        }
        if (!pendingAsk) {
            // 没有可恢复提问：沿用旧清洗语义（完全切断半轮，不留下未配对 tool_call）
            m.toolCalls = null;
            while (msgs.size() > lastOther + 1) msgs.remove(msgs.size() - 1);
            if (m.content == null) msgs.remove(lastOther);
            return;
        }
        // 有未回答提问：保留提问调用，丢弃没有结果的普通调用（其 tool 结果也不存在）
        m.toolCalls = keepCalls;
        while (msgs.size() > lastOther + 1) msgs.remove(msgs.size() - 1);
        msgs.addAll(keepResults);
        if (m.content == null && m.toolCalls.isEmpty()) msgs.remove(lastOther);
    }

    public void runUserTurn(String input) { runUserTurn(input, null); }

    public void runUserTurn(String input, List<ImagePart> images) {
        interrupted = false;
        // 上一轮已取消但忽略中断的工具仍在写工作区：有限等待；超时则拒绝开始新回合，防新旧工具并行互相破坏。
        long drainDeadline = System.currentTimeMillis() + 5000;
        while (activeTools.get() > 0 && System.currentTimeMillis() < drainDeadline) {
            try { Thread.sleep(50); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
        if (activeTools.get() > 0) {
            ui.onError("上一轮已取消的工具仍在运行，本轮未开始；请稍后重试（工具完成后即可继续）");
            return;
        }
        // 新一轮用户输入开始：收起上一回合已完成的清单（未完成进度保留；TodoWrite 再写入会重新显示）
        session.todos.dismissCompleted();
        long start = System.currentTimeMillis(); // 统计行：轮次耗时
        // 上次回合遗留的挂起补充先入历史（模型提问自然收尾/中断遗留），与本次输入拼接发送
        drainSupplements();
        drainPendingSkillLoads();
        ui.onUserMessage(ImagePart.displayText(images, input));
        session.messages.add(Message.userWithImages(input, images));
        pushContextStats(); // 用户消息入历史：进度圈即时刷新
        runTurnBody(start);
    }

    /**
     * 回答「重启后仍挂起」的提问并继续本轮：把回答按 tool_call_id 补成 TOOL 消息（配对的工具结果），
     * 立即落盘（防再次关闭丢回答），再走与正常回合相同的循环直到模型结束。
     * 与运行中回答的区别：运行中 AskUserQuestionTool 的 future 还在等待（answerAskUser 唤醒它）；
     * 这里 future 已随上次退出消失，由本方法补历史并续跑。
     *
     * @return false = 历史里已没有待回答提问（调用方回退为普通用户消息）
     */
    public boolean resumePendingAsk(String answer) {
        PendingAsk pending = pendingAsk();
        if (pending == null) return false;
        session.todos.dismissCompleted(); // 用户回答也是继续输入：上一回合已完成的进度栏不再显示
        // 先整形（幂等）：保留待回答提问与已配对结果、剔除同批未执行的普通调用；再补回答结果。
        // 恢复路径已完成清洗，这里兜住「直接调用 resumePendingAsk 且历史未清洗」的边界
        scrubHalfTurn(true);
        String text = answer == null ? "" : answer;
        for (String id : pending.toolCallIds) {
            session.messages.add(Message.toolResult(id, "AskUserQuestion", text));
        }
        scrubHalfTurn(false); // 全部配对：按工具调用顺序重排（此时无缺配对，false 不会误删）
        ui.onAskUserDone(text); // 回答入【输入】段 + 复位回答模式
        // 与运行时路径一致：AskUserQuestion 也有一行 ✅ 工具结果（ChatView 对成功态抑制正文，
        // 不会再显示一遍回答；重启历史重演时该行同样存在，避免两处记录不一致）
        ui.onToolResult("AskUserQuestion", ToolResult.success(text));
        persistSession();       // 先落盘回答，再请求模型：中途再次关闭也不丢
        interrupted = false;
        long start = System.currentTimeMillis();
        drainSupplements();
        drainPendingSkillLoads();
        pushContextStats();
        runTurnBody(start);
        return true;
    }

    /** 回合主体（runUserTurn 与 resumePendingAsk 共用）：循环 → 统一收尾（清洗/落盘/统计） */
    private void runTurnBody(long start) {
        TurnEngine.Outcome outcome = null;
        try {
            // 回合循环/压缩/长重试/数据异常继续/工具批次统一由 TurnEngine 驱动（与子代理同一实现）
            outcome = new TurnEngine(new MainTurnHost()).run();
        } catch (Exception e) {
            ui.onError(errorText("异常: ", e));
        }
        if (outcome != null && outcome.status == TurnEngine.Status.ROUND_LIMIT) {
            ui.onWarning("达到工具轮数上限(" + roundLimit + ")，已停止本轮");
        }
        if (interrupted) {
            ui.onWarning("本轮已被中断");
        } else if (Thread.currentThread().isInterrupted()) {
            ui.onWarning("已中断"); // 会话删除/退出收口：线程中断而非停止按钮
        }
        // 所有退出路径统一清洗：正常结束/轮数上限/错误/中断/异常都不得留下未配对的 toolCalls
        // （防回归：兜住未来新增的出口与异常路径；唯一例外是应用退出时的未回答提问，见方法注释）
        scrubHalfTurn(closing);
        // 所有退出路径的兜底落盘：正常结束 / 轮数上限 / 错误 / 中断 / 异常
        persistSession();
        // 每轮结束统计行（置于 scrubHalfTurn/persistSession 之后：各退出路径的 ctx 估算是清洗半轮后的准确值）
        long elapsed = System.currentTimeMillis() - start;
        int currentCtx = contextManager != null
                ? contextManager.estimate(session.messages)
                : TokenCounter.estimateMessages(session.messages);
        int maxCtx = contextManager != null ? contextManager.maxTokens() : 0;
        ui.onStatsLine(StatsLine.format(session.usage, elapsed, currentCtx, maxCtx));
        ui.onContextStats(currentCtx, maxCtx); // 轮次结束兜底推送（含中断/异常路径）
    }

    /** 异常文案：message 为空时退回类名（NPE 等无消息异常不再显示「异常: null」） */
    static String errorText(String prefix, Exception e) {
        String m = e.getMessage();
        return prefix + (m == null || m.trim().isEmpty() ? e.getClass().getSimpleName() : m);
    }

    /** 失败降级：本次请求含带图消息（历史或挂起补充）且请求失败时，清除全部图片以纯文本重发。
     *  根因修复：图片一旦入历史，模型不支持视觉时（如 DeepSeek 对 image_url 报 400）每次请求
     *  都会重新失败，会话永久卡死——失败即降级，历史图片只清一次，下轮请求不再触发。
     *  返回 true=已降级可重发；false=无图可降，按原失败路径退出。 */
    private boolean degradeImagesOnFailure() {
        boolean hasImages = false;
        for (Message m : session.messages) {
            if (m.images != null && !m.images.isEmpty()) {
                hasImages = true;
                break;
            }
        }
        if (!hasImages) return false;
        for (Message m : session.messages) {
            if (m.images != null) m.images = null;
        }
        // 与 offerSupplement 同锁：FX 线程可能并发入队补充，防止遍历与写入竞争
        synchronized (session.pendingSupplements) {
            for (List<ImagePart> imgs : session.pendingSupplementImages) {
                if (imgs != null) imgs.clear(); // 文本保留，仅弃图
            }
        }
        ui.onWarning("当前模型不支持图片，已自动移除图片并以纯文本重试");
        return true;
    }

    /** 主代理宿主：只做一行适配，回合循环/压缩/重试/工具批次全部在 {@link TurnEngine}。 */
    private final class MainTurnHost implements TurnEngine.Host {
        @Override public LlmClient llm() { return llm; }
        @Override public List<Message> messages() { return session.messages; }
        @Override public void replaceMessages(List<Message> after) { session.messages = after; }
        @Override public List<Message> baseRequest() {
            List<Message> request = new ArrayList<Message>();
            request.add(Message.system(buildSystemPrompt()));
            request.addAll(session.messages);
            return request;
        }
        @Override public List<JsonObject> toolSchemas() { return registry.schemas(); }
        @Override public AgentUi ui() { return ui; }
        @Override public ContextManager contextManager() { return contextManager; }
        @Override public RetryPolicy retryPolicy() { return retryPolicy; }
        @Override public int roundLimit() { return roundLimit; }
        @Override public int stuckThreshold() { return ToolBatch.STUCK_THRESHOLD; }
        @Override public boolean stopped() {
            return interrupted || Thread.currentThread().isInterrupted();
        }
        @Override public int consecutiveToolErrors() { return consecutiveToolErrors; }
        @Override public void setConsecutiveToolErrors(int value) { consecutiveToolErrors = value; }
        @Override public void onUsage(List<Usage> usages, int requestEstimate) {
            for (Usage u : usages) session.usage.record(u);
            // P1-3：真实 input_tokens 回灌估算校准（以本轮请求前的估算为基准；clamp 0.8~1.5，
            // 明显不可信/过小的 usage 自动忽略，见 ContextManager.calibrate）
            if (!usages.isEmpty() && contextManager != null && requestEstimate > 0) {
                Usage last = usages.get(usages.size() - 1);
                // 本地估算兜底不是服务端观测，不能回灌校准（会把系数锁回 1）。
                if (!last.estimated) contextManager.calibrate(last.inputTokens, requestEstimate);
            }
        }
        @Override public void beforeRequest() {
            drainSupplements();
            drainPendingSkillLoads();
        }
        @Override public void afterToolRound() { persistSession(); }
        @Override public void afterNudge() { persistSession(); }
        @Override public void messagesChanged() { pushContextStats(); }
        @Override public boolean degradeImagesOnFailure() {
            return AgentLoop.this.degradeImagesOnFailure();
        }
        @Override public ToolBatch.Context toolBatchContext() { return new MainToolBatchContext(); }
        @Override public CompressionCheckpoint.Style compressionStyle() {
            return CompressionCheckpoint.Style.MAIN;
        }
    }

    /** 主代理的工具批次上下文：并行池 + inFlight 登记，供 interrupt() 取消。 */
    private final class MainToolBatchContext implements ToolBatch.Context {
        @Override public ToolRegistry registry() { return registry; }
        @Override public ConfirmGate confirmGate() { return confirmGate; }
        @Override public AgentUi ui() { return ui; }
        @Override public ExecutorService pool() { return pool; }
        @Override public List<Future<ToolResult>> inFlight() { return inFlight; }
        @Override public java.util.function.BooleanSupplier stopped() {
            return () -> interrupted || Thread.currentThread().isInterrupted();
        }
        @Override public java.nio.file.Path outputDir() { return sessionTmpDirPath(); }
        @Override public ToolCallExecutor.Policy policy() { return ToolCallExecutor.ALLOW_ALL; }
        @Override public List<Message> messages() { return session.messages; }
        @Override public boolean emptyOutputPlaceholder() { return emptyOutputPlaceholder; }
        @Override public void toolStarted() { activeTools.incrementAndGet(); }
        @Override public void toolFinished() { activeTools.decrementAndGet(); }
    }

    /** 派发子 agent（Task 15 由 TaskTool 调用） */
    public String runSubAgent(JsonObject args) {
        return runSubAgentOutcome(args).text;
    }

    public SubAgentOutcome runSubAgentOutcome(JsonObject args) {
        if (subAgentRunner == null) return new SubAgentOutcome(false, "子 agent 不可用");
        return subAgentRunner.apply(args);
    }
}
