package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolOutputGate;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class AgentLoopTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Config config;
    private FakeLlmClient llm;
    private ToolRegistry registry;
    private RecordingUi ui;

    @org.junit.Before
    public void setup() throws Exception {
        config = Config.load(tmp.getRoot().toPath());
        llm = new FakeLlmClient();
        registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        registry.register(new com.minion.core.tools.BashTool(
                new com.minion.core.tools.Workspace(tmp.getRoot().getPath())));
        ui = new RecordingUi();
    }

    private AgentLoop newLoop() {
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        return loop;
    }

    @Test
    public void singleTurn_noTools() {
        llm.addTurn("好的");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        // 0:user 1:assistant
        assertEquals(2, loop.messages().size());
        assertEquals(Message.Role.USER, loop.messages().get(0).role);
        assertEquals("你好", loop.messages().get(0).content);
        assertEquals(Message.Role.ASSISTANT, loop.messages().get(1).role);
        assertEquals("好的", loop.messages().get(1).content);
        // 请求 = system + 全部历史
        assertEquals(Message.Role.SYSTEM, llm.lastRequestMessages.get(0).role);
        assertEquals(2, llm.lastRequestMessages.size());
        assertEquals(1, ui.contentParts.size());
    }

    @Test
    public void toolLoop_executesAndReturns() {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"hi\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("处理完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("调用一下");
        // 0:user 1:assistant(tool_calls) 2:tool(result) 3:assistant(final)
        List<Message> msgs = loop.messages();
        assertEquals(4, msgs.size());
        assertEquals(Message.Role.TOOL, msgs.get(2).role);
        assertTrue(msgs.get(2).content.contains("echo: hi"));
        assertEquals("处理完成", msgs.get(3).content);
        assertEquals(1, ui.toolCalls.size());
        assertEquals("example", ui.toolCalls.get(0));
        assertEquals(1, ui.toolResults.size());
    }

    /** 旧 1000 轮上限已删除：超过旧上限仍继续，直到模型自然结束。 */
    @Test
    public void toolRoundsBeyondOldLimit_continueUntilNaturalStop() {
        final int rounds = 1001;
        for (int i = 0; i < rounds; i++) {
            ToolCall tc = new ToolCall();
            tc.id = "r" + i;
            tc.name = "example";
            tc.arguments = "{\"text\":\"x\"}";
            llm.addTurnWithTools(Collections.singletonList(tc), null);
        }
        llm.addTurn("全部完成");
        AgentLoop loop = newLoop();
        try {
            loop.runUserTurn("长任务");
        } finally {
            loop.shutdown();
        }
        assertEquals(rounds + 1, llm.requests.size());
        assertEquals(rounds, ui.toolCalls.size());
        assertEquals("全部完成", loop.messages().get(loop.messages().size() - 1).content);
        assertTrue(ui.errors.isEmpty());
        assertTrue(ui.warnings.stream().noneMatch(w -> w.contains("工具轮数上限")));
    }

    /** 成功空输出固定发送占位，不再受配置开关影响。 */
    @Test
    public void emptyToolSuccess_usesFixedPlaceholderInHistory() {
        registry.register(new EmptyOutputTool());
        ToolCall tc = new ToolCall();
        tc.id = "empty1";
        tc.name = "empty";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("处理完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("调用空输出工具");
        List<Message> msgs = loop.messages();
        assertEquals(4, msgs.size());
        assertEquals(Message.Role.TOOL, msgs.get(2).role);
        assertEquals("输出内容为空", msgs.get(2).content);
    }

    /** 入历史闸门：大工具结果（>30000 字符）入历史被截断 + 落盘 + 提示；落盘文件为全量 */
    @Test
    public void toolOutputGate_truncatesAndDumpsBigResult() throws Exception {
        registry.register(new BigOutputTool());
        ToolCall tc = new ToolCall();
        tc.id = "b1";
        tc.name = "big";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("大输出处理完成");
        AgentLoop loop = newLoop();
        Path sessionTmp = tmp.newFolder("session-tmp").toPath();
        loop.setSessionTmpDir(sessionTmp.toString());
        loop.runUserTurn("拉一把大输出");
        // 0:user 1:assistant(tool_calls) 2:tool(已闸门处理) 3:assistant(final)
        Message toolMsg = loop.messages().get(2);
        assertEquals(Message.Role.TOOL, toolMsg.role);
        assertTrue("历史中的工具结果应被截断: " + toolMsg.content.length(),
                toolMsg.content.length() < BigOutputTool.SIZE);
        assertTrue("应提示落盘: " + toolMsg.content, toolMsg.content.contains("完整内容已落盘"));
        assertTrue("应含落盘目录: " + toolMsg.content,
                toolMsg.content.contains(sessionTmp.toAbsolutePath().toString()));
        // 落盘文件为全量
        java.util.List<Path> files = new ArrayList<Path>();
        try (java.util.stream.Stream<Path> s = Files.list(sessionTmp)) {
            s.forEach(files::add);
        }
        assertEquals("应落盘一个文件", 1, files.size());
        assertEquals(BigOutputTool.SIZE,
                new String(Files.readAllBytes(files.get(0)), StandardCharsets.UTF_8).length());
        // GUI 侧仍收到原始结果（截断只作用于入历史）
        assertEquals(1, ui.toolResults.size());
        assertEquals("大输出处理完成", loop.messages().get(3).content);
    }

    /** 闸门白名单：Read 类工具超限只截断+分页提示，不落盘（防"读→落盘→再读"套娃） */
    @Test
    public void toolOutputGate_readLikeTool_notDumped() throws Exception {
        registry.register(new BigOutputReadTool());
        ToolCall tc = new ToolCall();
        tc.id = "r1";
        tc.name = "Read";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("读完");
        AgentLoop loop = newLoop();
        Path sessionTmp = tmp.newFolder("session-tmp-read").toPath();
        loop.setSessionTmpDir(sessionTmp.toString());
        loop.runUserTurn("读大文件");
        Message toolMsg = loop.messages().get(2);
        // 正文截断到 Read 放宽上限 + 分页提示（上限+提示总长已超过 SIZE，不能再按"总长 < SIZE"断言）
        StringBuilder head = new StringBuilder(ToolOutputGate.READ_FULL_MAX_CHARS);
        for (int i = 0; i < ToolOutputGate.READ_FULL_MAX_CHARS; i++) head.append('y');
        assertTrue("正文截断到放宽上限", toolMsg.content.startsWith(head.toString()));
        assertTrue("提示已截断", toolMsg.content.contains("单次上限（" + ToolOutputGate.READ_FULL_MAX_CHARS + " 字符）"));
        assertFalse("读取类不落盘: " + toolMsg.content, toolMsg.content.contains("已落盘"));
        assertFalse("不应产生落盘文件", Files.exists(sessionTmp)
                && sessionTmp.toFile().list() != null && sessionTmp.toFile().list().length > 0);
    }

    /** 大输出测试工具（非白名单：落盘路径） */
    static final class BigOutputTool implements Tool {
        static final int SIZE = 40000;

        @Override public String name() { return "big"; }
        @Override public String description() { return "大输出（测试用）"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) {
            StringBuilder sb = new StringBuilder(SIZE);
            for (int i = 0; i < SIZE; i++) sb.append('x');
            return ToolResult.success(sb.toString());
        }
    }

    /** 成功但没有输出的测试工具 */
    static final class EmptyOutputTool implements Tool {
        @Override public String name() { return "empty"; }
        @Override public String description() { return "空输出（测试用）"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) { return ToolResult.success(""); }
    }

    /** 大输出测试工具（读取类白名单：只截断不落盘）——尺寸跟着 Read 放宽上限走（+1 触发截断） */
    static final class BigOutputReadTool implements Tool {
        static final int SIZE = ToolOutputGate.READ_FULL_MAX_CHARS + 1;

        @Override public String name() { return "Read"; }
        @Override public String description() { return "读取类工具（测试用，名字命中闸门白名单）"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public ToolResult execute(JsonObject args) {
            StringBuilder sb = new StringBuilder(SIZE);
            for (int i = 0; i < SIZE; i++) sb.append('y');
            return ToolResult.success(sb.toString());
        }
    }

    @Test
    public void parallelTools_bothExecuted() {
        ToolCall tc1 = new ToolCall();
        tc1.id = "a1";
        tc1.name = "example";
        tc1.arguments = "{\"text\":\"one\"}";
        ToolCall tc2 = new ToolCall();
        tc2.id = "a2";
        tc2.name = "example";
        tc2.arguments = "{\"text\":\"two\"}";
        llm.addTurnWithTools(Arrays.asList(tc1, tc2), null);
        llm.addTurn("完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("并行");
        Message tool1 = loop.messages().get(2);
        Message tool2 = loop.messages().get(3);
        assertEquals(Message.Role.TOOL, tool1.role);
        assertEquals(Message.Role.TOOL, tool2.role);
        assertTrue(tool1.content.contains("one"));
        assertTrue(tool2.content.contains("two"));
        assertEquals(2, ui.toolCalls.size());
    }

    @Test
    public void interrupt_cancelsInFlightTurn() throws Exception {
        BlockingLlmClient blocking = new BlockingLlmClient();
        blocking.addTurn("长回复");
        AgentLoop loop = new AgentLoop(blocking, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        Thread t = new Thread(() -> loop.runUserTurn("长任务"));
        t.start();
        assertTrue(blocking.entered.await(5, TimeUnit.SECONDS));
        loop.interrupt();
        assertTrue(blocking.cancelled);
        t.join(5000);
        assertFalse(t.isAlive());
        // 0:user 1:assistant（打断前已收到的回复）
        assertEquals(2, loop.messages().size());
        assertTrue(ui.warnings.stream().anyMatch(w -> w.contains("中断")));
    }

    /** 可阻塞的测试客户端：进入请求后等待 interrupt 触发 cancel */
    public static class BlockingLlmClient extends FakeLlmClient {
        public final CountDownLatch entered = new CountDownLatch(1);
        public volatile boolean cancelled = false;

        @Override
        public void cancel() { cancelled = true; }

        @Override
        public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                throws LlmException {
            entered.countDown();
            try { Thread.sleep(300); } catch (InterruptedException e) { }
            super.streamChat(messages, tools, handler);
        }
    }

    /** 需求 15：流式中断——第一轮进入后阻塞等 interrupt()，先回调部分内容再抛异常模拟取消。
     *  直接实现 LlmClient 而非继承 FakeLlmClient：FakeLlmClient 支持脚本化 throw 后覆写可正常抛异常 */
    public static class InterruptibleStreamLlm implements LlmClient {
        public final CountDownLatch entered = new CountDownLatch(1);
        public final CountDownLatch cancelSignal = new CountDownLatch(1);
        public List<Message> lastRequestMessages = new ArrayList<Message>();
        private final List<String> turns = new ArrayList<String>();
        private int cursor = 0;

        public void addTurn(String content) { turns.add(content); }

        @Override public void cancel() { cancelSignal.countDown(); }

        @Override
        public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                throws LlmException {
            lastRequestMessages = new ArrayList<Message>(messages);
            if (entered.getCount() > 0) { // 仅第一轮：阻塞等中断信号
                entered.countDown();
                try {
                    cancelSignal.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                handler.onThinking("已经分析到一半");
                handler.onContent("部分回复内容");
                throw new LlmException(LlmException.Type.OTHER, "模拟中断", false);
            }
            // 第二轮起正常回放（与 FakeLlmClient 出牌语义一致）
            String turn = turns.get(Math.min(cursor, turns.size() - 1));
            cursor++;
            Usage u = new Usage();
            u.inputTokens = 10;
            u.outputTokens = 5;
            handler.onContent(turn);
            handler.onFinish("stop", u, new ArrayList<ToolCall>());
        }

        @Override
        public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return null; // 测试未启用上下文压缩，不会走到
        }
    }

    /** 需求 15：流式中断后，中断前收到的部分回复（含思考）进入历史，且下次请求携带 */
    @Test
    public void interrupt_partialReplyKeptForNextTurn() throws Exception {
        InterruptibleStreamLlm p = new InterruptibleStreamLlm();
        AgentLoop loop = new AgentLoop(p, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        Thread t = new Thread(() -> loop.runUserTurn("长任务"));
        t.start();
        assertTrue("streamChat 未进入", p.entered.await(5, TimeUnit.SECONDS));
        loop.interrupt(); // cancel → cancelSignal 打开 → 流抛异常走中断路径
        t.join(5000);
        assertFalse(t.isAlive());
        // 中断前收到的部分回复与思考进入历史（不含 toolCalls——切断的 tool_calls 流不可信）
        assertEquals(2, loop.messages().size());
        Message a = loop.messages().get(1);
        assertEquals(Message.Role.ASSISTANT, a.role);
        assertEquals("部分回复内容", a.content);
        assertEquals("已经分析到一半", a.reasoningContent);
        assertTrue(a.toolCalls == null || a.toolCalls.isEmpty());
        // 下一次请求携带部分回复（截断前的模型回复进入后续上下文）
        p.addTurn("继续处理");
        loop.runUserTurn("继续");
        boolean found = false;
        for (Message m : p.lastRequestMessages) {
            if (m.role == Message.Role.ASSISTANT && "部分回复内容".equals(m.content)) {
                found = true;
                break;
            }
        }
        assertTrue("部分回复应出现在后续请求中", found);
    }

    @Test
    public void usage_recorded() {
        llm.addTurn("x");
        AgentLoop loop = newLoop();
        loop.runUserTurn("统计");
        assertEquals(15, loop.usage().sessionTotal()); // Fake: input 10 + output 5
    }

    @Test
    public void thinking_reasoningContentInHistory() {
        // 带 thinking 的 turn：assistant 消息 reasoningContent 必须入历史并随请求回传（DeepSeek 硬性要求）
        ThinkingLlmClient thinkingLlm = new ThinkingLlmClient();
        AgentLoop loop = new AgentLoop(thinkingLlm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.runUserTurn("思考题");
        assertEquals(2, loop.messages().size());
        Message assistant = loop.messages().get(1);
        assertEquals(Message.Role.ASSISTANT, assistant.role);
        assertEquals("思考中...", assistant.reasoningContent);
        assertEquals(1, ui.thinking.size());
        // 回传链路：toApiJson 必须带 reasoning_content
        assertTrue(assistant.toApiJson().has("reasoning_content"));
        assertEquals("思考中...", assistant.toApiJson().get("reasoning_content").getAsString());
    }

    /** M2：工具执行阶段中断 → 半轮残留（assistant 带 toolCalls 无完整 tool 结果）不得留在历史 */
    @Test
    public void interrupt_duringToolExecution_leavesNoToolCallsResidue() throws Exception {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "blocker";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        AgentLoop loop = newLoop();
        BlockingTool blocker = new BlockingTool();
        registry.register(blocker);
        Thread t = new Thread(() -> loop.runUserTurn("任务"));
        t.start();
        assertTrue(blocker.entered.await(5, TimeUnit.SECONDS));
        Thread.sleep(200); // 确保 inFlight 已注册完成再中断
        loop.interrupt();
        t.join(5000);
        assertFalse(t.isAlive());
        // 无半轮残留：任何 assistant 消息都不得带 toolCalls（空壳整条移除）
        for (Message m : loop.messages()) {
            assertTrue("残留 toolCalls: " + m.role, m.toolCalls == null || m.toolCalls.isEmpty());
        }
        assertEquals(Message.Role.USER, loop.messages().get(loop.messages().size() - 1).role);
    }

    /** M3：工具阶段中断且带思考——scrub 剥离 toolCalls 后，仅思考无正文的 assistant 空壳
     *  必须整条移除（DeepSeek 思考模式硬性要求 assistant 消息带 content 或 tool_calls，
     *  仅 reasoning_content 回传会 400「content or tool_calls must be set」） */
    @Test
    public void interrupt_duringToolExecution_thinkingOnlyShellRemoved() throws Exception {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "blocker";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null, "思考中");
        AgentLoop loop = newLoop();
        BlockingTool blocker = new BlockingTool();
        registry.register(blocker);
        Thread t = new Thread(() -> loop.runUserTurn("任务"));
        t.start();
        assertTrue(blocker.entered.await(5, TimeUnit.SECONDS));
        Thread.sleep(200); // 确保 inFlight 已注册完成再中断
        loop.interrupt();
        t.join(5000);
        assertFalse(t.isAlive());
        // 仅思考的 assistant 空壳不得留在历史（否则下次发送 400）
        assertEquals(1, loop.messages().size());
        assertEquals(Message.Role.USER, loop.messages().get(0).role);
    }

    /** M3：流式中断时思考已到、正文未到——不得存储仅思考的 assistant 消息（下次发送 400） */
    @Test
    public void interrupt_thinkingOnlyPartial_notStored() throws Exception {
        ThinkingOnlyStreamLlm p = new ThinkingOnlyStreamLlm();
        AgentLoop loop = new AgentLoop(p, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        Thread t = new Thread(() -> loop.runUserTurn("长任务"));
        t.start();
        assertTrue("streamChat 未进入", p.entered.await(5, TimeUnit.SECONDS));
        loop.interrupt();
        t.join(5000);
        assertFalse(t.isAlive());
        // 仅思考的部分回复不得入历史
        assertEquals(1, loop.messages().size());
        assertEquals(Message.Role.USER, loop.messages().get(0).role);
    }

    /** M3：恢复历史会话时，落盘文件里的仅思考 assistant 空壳（旧版本 bug 产物）一并清洗 */
    @Test
    public void restoreSession_removesThinkingOnlyShell() {
        Session saved = Session.create(tmp.getRoot().getPath(), "test-model");
        saved.messages.add(Message.user("任务"));
        Message shell = Message.assistant(null);
        shell.reasoningContent = "思考了一半";
        saved.messages.add(shell);
        AgentLoop loop = newLoop();
        loop.restoreSession(saved);
        assertEquals(1, loop.messages().size());
        assertEquals(Message.Role.USER, loop.messages().get(0).role);
    }

    /** M3：正常路径空回复（无正文无工具调用）不得入历史（同样触发 400 形状） */
    @Test
    public void emptyAssistantReply_notStored() {
        llm.addTurn("");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(1, loop.messages().size());
        assertEquals(Message.Role.USER, loop.messages().get(0).role);
    }

    /** M3 测试桩：进入后阻塞等中断，仅回调思考（无正文）再抛异常模拟取消 */
    public static class ThinkingOnlyStreamLlm implements LlmClient {
        public final CountDownLatch entered = new CountDownLatch(1);
        public final CountDownLatch cancelSignal = new CountDownLatch(1);

        @Override public void cancel() { cancelSignal.countDown(); }

        @Override
        public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                throws LlmException {
            entered.countDown();
            try {
                cancelSignal.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            handler.onThinking("已经分析到一半");
            throw new LlmException(LlmException.Type.OTHER, "模拟中断", false);
        }

        @Override
        public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return null; // 测试未启用上下文压缩，不会走到
        }
    }

    /** M2：restoreSession 对恢复历史做半轮清洗（末条 assistant 含 toolCalls 且无后续 TOOL 结果 → 剥离） */
    @Test
    public void restoreSession_scrubsHalfTurnResidue() {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "example";
        tc.arguments = "{}";
        // 纯工具调用空壳：整条移除
        Session saved = Session.create(tmp.getRoot().getPath(), "test-model");
        saved.messages.add(Message.user("任务"));
        Message half = Message.assistant(null);
        half.toolCalls = Collections.singletonList(tc);
        saved.messages.add(half);
        AgentLoop loop = newLoop();
        loop.restoreSession(saved);
        assertEquals(1, loop.messages().size());
        assertEquals(Message.Role.USER, loop.messages().get(0).role);
        // 带正文的 assistant：保留正文、剥离 toolCalls
        Session saved2 = Session.create(tmp.getRoot().getPath(), "test-model");
        saved2.messages.add(Message.user("任务2"));
        Message half2 = Message.assistant("已分析");
        half2.toolCalls = Collections.singletonList(tc);
        saved2.messages.add(half2);
        AgentLoop loop2 = newLoop();
        loop2.restoreSession(saved2);
        assertEquals(2, loop2.messages().size());
        Message assistant = loop2.messages().get(1);
        assertEquals("已分析", assistant.content);
        assertTrue(assistant.toolCalls == null || assistant.toolCalls.isEmpty());
    }

    /** 技能加载入队（/skill 手动加载路径）：offerSkillLoad → 下轮请求生效（<skill> 消息 pinned 入历史） */
    @Test
    public void offerSkillLoad_injectsSkillMessageNextTurn() {
        AgentLoop loop = newLoop();
        loop.offerSkillLoad(new Skill("brainstorming", "头脑风暴", "正文：先澄清需求", "SKILL.md", Skill.SOURCE_GLOBAL));
        llm.addTurn("好的");
        loop.runUserTurn("开始");
        // 0:user(技能) 1:user(输入) 2:assistant
        List<Message> msgs = loop.messages();
        assertEquals(3, msgs.size());
        assertEquals(Message.Role.USER, msgs.get(0).role);
        assertTrue(msgs.get(0).pinned);
        assertTrue(msgs.get(0).content.contains("<skill name=\"brainstorming\">"));
        assertTrue(msgs.get(0).content.contains("正文：先澄清需求"));
        // 第一轮请求即携带技能正文（runUserTurn 开头 drain；请求 = system + 全部历史）
        assertEquals(3, llm.requests.get(0).messages.size());
        assertTrue(llm.requests.get(0).messages.get(1).content.contains("正文：先澄清需求"));
    }

    /** 同一技能重复入队：同轮仅注入一次 */
    @Test
    public void offerSkillLoad_deduplicatesPendingQueue() {
        AgentLoop loop = newLoop();
        loop.offerSkillLoad(new Skill("review", "审查", "审查正文", "SKILL.md", Skill.SOURCE_GLOBAL));
        loop.offerSkillLoad(new Skill("review", "另一个描述", "审查正文 2", "SKILL.md", Skill.SOURCE_GLOBAL));
        llm.addTurn("好的");
        loop.runUserTurn("开始");
        long pinnedCount = loop.messages().stream()
                .filter(m -> m.pinned && m.content.contains("<skill name=\"review\">")).count();
        assertEquals(1, pinnedCount);
    }

    /** 回归：同名技能跨轮重复加载（/skill 命令反复执行或失败后重试）——历史级幂等，
     *  技能正文（pinned、压缩豁免）不得重复注入。此前 offerSkillLoad 只做队列级去重，
     *  drain 后队列清空，再次加载会重新注入一条技能正文 → 上下文永久叠加 */
    @Test
    public void offerSkillLoad_sameSkillAcrossTurns_doesNotDuplicate() {
        Skill skill = new Skill("brainstorming", "头脑风暴", "正文：先澄清需求", "SKILL.md", Skill.SOURCE_GLOBAL);
        AgentLoop loop = newLoop();
        loop.offerSkillLoad(skill);
        llm.addTurn("好的");
        loop.runUserTurn("第一次");
        long c1 = loop.messages().stream()
                .filter(m -> m.pinned && m.content.contains("<skill name=\"brainstorming\">")).count();
        assertEquals(1, c1);
        // 第二次加载同一技能（模拟 /skill 重复执行）：不得再次注入
        loop.offerSkillLoad(skill);
        llm.addTurn("好的");
        loop.runUserTurn("第二次");
        long c2 = loop.messages().stream()
                .filter(m -> m.pinned && m.content.contains("<skill name=\"brainstorming\">")).count();
        assertEquals("同名技能跨轮重复加载不得重复注入历史", 1, c2);
    }

    /** 回归：接口持续失败（如 401/网络错误）时历史只增用户输入，不得有任何叠加 */
    @Test
    public void interfaceFailure_repeatedTurns_noAccumulation() {
        for (int i = 0; i < 3; i++) {
            llm.addTurnError("401: 认证失败");
        }
        AgentLoop loop = newLoop();
        for (int i = 0; i < 3; i++) {
            loop.runUserTurn("尝试" + i);
        }
        // 3 次失败 = 3 条用户消息，无 assistant/tool/技能消息叠加
        assertEquals(3, loop.messages().size());
        for (Message m : loop.messages()) {
            assertEquals(Message.Role.USER, m.role);
            assertFalse(m.pinned);
        }
        assertEquals(3, ui.errors.size());
    }

    /** 真实网络错误路径（streamChat 抛 retryable 异常，与 DeepSeekClient 断线一致）：
     *  每轮：调工具成功入史 → 下一请求网络失败 → 长重试至耗尽报错收场；用户重发第二轮同构。
     *  验证失败轮的工具结果只入历史一次，无重复叠加（重试 N 次请求后历史仍恰好 3 条/轮）。
     *  ScriptedNetFailLlm 按"请求末尾是否 user 消息"识别轮起始，重试次数交给墙钟自然耗尽，
     *  不受脚本长度/游标漂移影响（NETWORK 纳入长重试后重试轮数不定，线性剧本无法对齐轮边界） */
    @Test
    public void networkFailure_toolTurnThenFail_repeatedTurns_noAccumulation() {
        ScriptedNetFailLlm net = new ScriptedNetFailLlm();
        AgentLoop loop = new AgentLoop(net, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        // NETWORK 已纳入长重试：用短墙钟快速耗尽，避免用例跑 12 分钟。
        // 100ms 而非计划初稿的 25ms——Thread.sleep 精度下 25ms 每轮只够重试 1~2 次，断言偏脆
        loop.retryPolicy = new RetryPolicy(10, 10, 100);
        loop.runUserTurn("任务一");
        loop.runUserTurn("任务二");
        // 每轮：user + assistant(tool_calls) + tool(result) = 3 条；2 轮共 6 条，无叠加
        List<Message> msgs = loop.messages();
        assertEquals("失败轮工具结果不得重复入历史", 6, msgs.size());
        assertEquals(Message.Role.USER, msgs.get(0).role);
        assertEquals(Message.Role.ASSISTANT, msgs.get(1).role);
        assertEquals(Message.Role.TOOL, msgs.get(2).role);
        assertEquals(Message.Role.USER, msgs.get(3).role);
        assertEquals(Message.Role.ASSISTANT, msgs.get(4).role);
        assertEquals(Message.Role.TOOL, msgs.get(5).role);
        // 本用例的真命题是"失败轮工具结果不重复入历史"（上面的 msgs.size()==6）；
        // 长重试的请求次数取决于墙钟与 sleep 精度，只断言"进过长重试"且"退出时复位"
        assertTrue("每轮都进了长重试: calls=" + net.calls, net.calls > 4);
        assertTrue(!ui.retryAttempts().isEmpty());
        assertTrue(ui.retryAttempts().get(0) >= 1);
        assertEquals(Integer.valueOf(0), ui.retryAttempts().get(ui.retryAttempts().size() - 1));
        assertEquals(2, ui.errors.size());
    }

    /** 流式中途网络失败（已吐半截）：原请求自动重试，成功尝试单独提交，半截不入历史。 */
    @Test
    public void networkFailure_midStreamPartialContent_retriesAndCommitsOnlyComplete() throws Exception {
        MidStreamFailLlm net = new MidStreamFailLlm();
        AgentLoop loop = new AgentLoop(net, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals("只提交重试成功的一条 assistant", 2, loop.messages().size());
        assertEquals("完整回复", loop.messages().get(1).content);
        assertEquals(2, net.calls);
        assertEquals(1, ui.invalidAttempts.size());
        assertTrue(ui.errors.isEmpty());
        assertFalse(ui.retryAttempts().isEmpty());
        assertTrue(ui.retryAttempts().get(ui.retryAttempts().size() - 1) == 0);
    }

    /** 每轮结构固定的脚本化网络错误客户端：轮起始请求（历史末尾为 user 消息）回一次工具调用，
     *  此后该轮内其余请求（末尾为 tool 消息，含长重试重发）全部抛 retryable 网络异常，
     *  耗尽与否交给 RetryPolicy 墙钟决定——不依赖线性剧本长度，杜绝游标漂移 */
    public static class ScriptedNetFailLlm implements LlmClient {
        public int calls = 0;

        @Override
        public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                throws LlmException {
            calls++;
            Message last = messages.get(messages.size() - 1);
            if (last.role != Message.Role.USER) {
                // 工具结果已入史：本轮的 LLM 请求一律网络失败（含长重试期间的每次重发）
                throw new LlmException(LlmException.Type.NETWORK, "模拟网络错误", true);
            }
            Usage u = new Usage();
            u.inputTokens = 10;
            u.outputTokens = 5;
            ToolCall tc = new ToolCall();
            tc.id = "c" + calls;
            tc.name = "example";
            tc.arguments = "{\"text\":\"x\"}";
            handler.onFinish("tool_calls", u, Collections.singletonList(tc));
        }

        @Override
        public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return "【摘要】";
        }
    }

    /** 流式中途网络失败客户端：首次请求回调半截 content 后抛网络异常，重试成功。 */
    public static class MidStreamFailLlm implements LlmClient {
        public int calls = 0;
        public List<Message> lastRequest = new ArrayList<Message>();

        @Override
        public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                throws LlmException {
            lastRequest = new ArrayList<Message>(messages);
            calls++;
            if (calls == 1) {
                handler.onThinking("思考中");
                handler.onContent("半截内");
                throw new LlmException(LlmException.Type.NETWORK, "模拟中途断线", true);
            }
            Usage u = new Usage();
            u.inputTokens = 10;
            u.outputTokens = 5;
            handler.onContent("完整回复");
            handler.onFinish("stop", u, new ArrayList<ToolCall>());
        }

        @Override
        public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return "【摘要】";
        }
    }

    /** 技能带参数加载：args 以「用户参数: 」附加在技能正文后注入，下轮请求生效 */
    @Test
    public void offerSkillLoad_withArgs_injectsArgsIntoSkillMessage() {
        AgentLoop loop = newLoop();
        loop.offerSkillLoad(new Skill("brainstorming", "头脑风暴", "正文：先澄清需求", "SKILL.md", Skill.SOURCE_GLOBAL), "帮我设计一个设置页");
        llm.addTurn("好的");
        loop.runUserTurn("开始");
        List<Message> msgs = loop.messages();
        assertEquals(3, msgs.size());
        assertTrue(msgs.get(0).content.contains("<skill name=\"brainstorming\">"));
        assertTrue(msgs.get(0).content.contains("正文：先澄清需求"));
        assertTrue(msgs.get(0).content.contains("用户参数: 帮我设计一个设置页"));
        // 参数在 <skill> 标签外（闭合之后），标签内严格等于技能正文
        assertTrue(msgs.get(0).content.indexOf("</skill>") < msgs.get(0).content.indexOf("用户参数:"));
        // 首轮请求即携带技能正文与参数（请求 = system + 全部历史）
        assertEquals(3, llm.requests.get(0).messages.size());
        assertTrue(llm.requests.get(0).messages.get(1).content.contains("用户参数: 帮我设计一个设置页"));
    }

    /** 同名不同参连续入队：仍按技能名去重（参数以第一次为准） */
    @Test
    public void offerSkillLoad_deduplicatesByNameEvenWithDifferentArgs() {
        AgentLoop loop = newLoop();
        loop.offerSkillLoad(new Skill("review", "审查", "审查正文", "SKILL.md", Skill.SOURCE_GLOBAL), "参数A");
        loop.offerSkillLoad(new Skill("review", "审查", "审查正文", "SKILL.md", Skill.SOURCE_GLOBAL), "参数B");
        llm.addTurn("好的");
        loop.runUserTurn("开始");
        long pinnedCount = loop.messages().stream()
                .filter(m -> m.pinned && m.content.contains("<skill name=\"review\">")).count();
        assertEquals(1, pinnedCount);
        assertTrue(loop.messages().get(0).content.contains("用户参数: 参数A"));
        assertFalse(loop.messages().get(0).content.contains("参数B"));
    }

    /** S5：restoreSession 恢复 usage 与 todos（T21 M6） */
    @Test
    public void restoreSession_restoresUsageAndTodos() {
        Session saved = Session.create(tmp.getRoot().getPath(), "test-model");
        Usage u = new Usage();
        u.inputTokens = 30;
        u.outputTokens = 20;
        u.reasoningTokens = 5;
        saved.usage.record(u);
        saved.todos.replace(Collections.singletonList(new TodoList.TodoItem("写文档", false)));
        AgentLoop loop = newLoop();
        loop.restoreSession(saved);
        assertEquals(50, loop.usage().sessionTotal());
        assertEquals(5, loop.usage().sessionThinking());
        assertEquals(1, loop.session().todos.items.size());
        assertEquals("写文档", loop.session().todos.items.get(0).text);
    }

    /** 已完成的任务清单属于上一回合：用户再发消息进入新回合时收起，但保留任务数据。 */
    @Test
    public void nextUserTurn_dismissesCompletedTodos_keepsData() {
        AgentLoop loop = newLoop();
        loop.session().todos.replace(Arrays.asList(
                new TodoList.TodoItem("A", true), new TodoList.TodoItem("B", true)));
        llm.addTurn("收到");
        loop.runUserTurn("做下一件事");
        assertTrue(loop.session().todos.isDismissed());
        assertEquals(2, loop.session().todos.items.size());
    }

    /** 未完成任务在用户继续发消息后仍应显示，避免中断中的任务丢失进度。 */
    @Test
    public void nextUserTurn_keepsIncompleteTodosVisible() {
        AgentLoop loop = newLoop();
        loop.session().todos.replace(Arrays.asList(
                new TodoList.TodoItem("A", true), new TodoList.TodoItem("B", false)));
        llm.addTurn("继续");
        loop.runUserTurn("继续处理");
        assertFalse(loop.session().todos.isDismissed());
    }

    /** 新回合中 TodoWrite 再次提交完整清单应解除收起态，重新显示进度栏。 */
    @Test
    public void todoWriteInNewTurn_reopensDismissedList() {
        AgentLoop loop = newLoop();
        loop.session().todos.replace(Collections.singletonList(
                new TodoList.TodoItem("A", true)));
        llm.addTurn("收到");
        loop.runUserTurn("新任务");
        assertTrue(loop.session().todos.isDismissed());

        com.minion.core.tools.TodoWriteTool tool =
                new com.minion.core.tools.TodoWriteTool(loop.session().todos);
        tool.execute(JsonParser.parseString(
                "{\"items\":[{\"text\":\"新任务B\",\"done\":false}]}")
                .getAsJsonObject());
        assertFalse(loop.session().todos.isDismissed());
        assertEquals("新任务B", loop.session().todos.items.get(0).text);
    }

    /** 同一回合内 TodoWrite 把所有任务标记完成（没有新的用户消息）不得触发收起，栏应保留「全部完成」。 */
    @Test
    public void todoWriteAllDoneInSameTurn_doesNotDismiss() {
        AgentLoop loop = newLoop();
        com.google.gson.JsonArray items = new com.google.gson.JsonArray();
        JsonObject a = new JsonObject();
        a.addProperty("text", "A"); a.addProperty("done", true);
        JsonObject b = new JsonObject();
        b.addProperty("text", "B"); b.addProperty("done", true);
        items.add(a); items.add(b);
        JsonObject args = new JsonObject();
        args.add("items", items);
        ToolCall tc = new ToolCall();
        tc.id = "todo-all-done";
        tc.name = "TodoWrite";
        tc.arguments = args.toString();
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("完成");
        loop.runUserTurn("做任务");
        assertEquals(2, loop.session().todos.items.size());
        assertFalse("未发新用户消息，完成态进度栏不得被收起",
                loop.session().todos.isDismissed());
    }

    /** 运行中补充也是用户的新输入：已完成的清单同样收起（未完成的不受影响由 dismissCompleted 判断）。 */
    @Test
    public void supplement_dismissesCompletedTodos() {
        AgentLoop loop = newLoop();
        loop.session().todos.replace(Collections.singletonList(
                new TodoList.TodoItem("A", true)));
        loop.offerSupplement("补充一句");
        assertTrue(loop.session().todos.isDismissed());
    }

    /** 收起态随会话恢复：生产路径 session == saved，restoreSession 不能用 replace 重置 dismissed。 */
    @Test
    public void restoreSession_preservesDismissedTodos() {
        Session saved = Session.create(tmp.getRoot().getPath(), "test-model");
        saved.todos.replace(Collections.singletonList(new TodoList.TodoItem("A", true)));
        saved.todos.dismissCompleted();
        assertTrue(saved.todos.isDismissed());
        AgentLoop loop = newLoop();
        loop.restoreSession(saved);
        assertTrue(loop.session().todos.isDismissed());
        assertEquals(1, loop.session().todos.items.size());
    }

    /** T4：restoreSession 恢复会话 cwd（有效路径 → workspace 跟随） */
    @Test
    public void restoreSession_restoresCwd() throws Exception {
        Path sub = tmp.newFolder("sub").toPath();
        Session saved = Session.create(tmp.getRoot().getPath(), "test-model");
        saved.cwd = sub.toString();
        Workspace ws = new Workspace(tmp.getRoot().toPath().toString());
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null, ws,
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.restoreSession(saved);
        assertEquals(sub, ws.cwd());
    }

    /** T4：startNewSession 清空会话内容（消息/任务/统计）并回到工作区根 */
    @Test
    public void startNewSession_clearsSessionAndResetsCwd() throws Exception {
        Workspace ws = new Workspace(tmp.getRoot().toPath().toString());
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null, ws,
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.session().messages.add(Message.user("任务"));
        loop.session().todos.replace(Collections.singletonList(
                new TodoList.TodoItem("写文档", false)));
        Usage u = new Usage();
        u.inputTokens = 10;
        loop.session().usage.record(u);
        Path sub = tmp.newFolder("sub").toPath();
        ws.cd(sub.toString());
        assertEquals(sub, ws.cwd());
        loop.startNewSession();
        assertEquals(0, loop.messages().size());
        assertEquals(0, loop.session().todos.items.size());
        assertEquals(0, loop.usage().sessionTotal());
        assertEquals(tmp.getRoot().toPath(), ws.cwd());
    }

    /** T4:persistSession 落盘前快照当前 cwd。此前会话文件 cwd 恒为 null(所有保存入口
     *  只序列化 session 自身),/resume 后 cd 跨会话持久化静默失效 */
    @Test
    public void persistSession_serializesCurrentCwd() throws Exception {
        Path sub = tmp.newFolder("sub").toPath();
        Path storeDir = tmp.newFolder("sessions").toPath();
        SessionStore store = new SessionStore(storeDir);
        Workspace ws = new Workspace(tmp.getRoot().toPath().toString());
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null, ws,
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.setSessionStore(store);
        ws.cd(sub.toString());
        loop.persistSession();
        // 断言基于落盘文件内容而非内存对象:cd 后会话文件 cwd 必须是子目录绝对路径
        String json = new String(Files.readAllBytes(storeDir.resolve(loop.session().id + ".json")),
                StandardCharsets.UTF_8);
        JsonObject saved = JsonParser.parseString(json).getAsJsonObject();
        assertEquals(sub.toAbsolutePath().normalize().toString(),
                saved.get("cwd").getAsString());
    }

    /** Task 6 回归：startNewSession 重新生成 id/createdAt。旧 id 会话已随 /new 落盘，
     *  新会话若沿用旧 id，后续自动落盘会覆盖上一个会话文件 */
    @Test
    public void startNewSession_regeneratesSessionId() throws Exception {
        AgentLoop loop = newLoop();
        String oldId = loop.session().id;
        String oldCreatedAt = loop.session().createdAt;
        String oldUuid = loop.session().sessionUuid;
        loop.startNewSession();
        assertNotEquals(oldId, loop.session().id);
        assertNotEquals(oldCreatedAt, loop.session().createdAt);
        assertEquals(loop.session().id, loop.session().createdAt); // 与 Session.create 同机制
        assertNotEquals("新会话必须换新的 sessionUuid", oldUuid, loop.session().sessionUuid);
    }

    /** 2026-12-24：复用实例的 /new（startNewSession）后，scoped 主客户端的 session-id 也换新 UUID */
    @Test
    public void startNewSession_updatesScopedClientSessionId() {
        AgentLoop loop = newLoop();
        loop.setLlm(new com.minion.core.llm.SessionScopedLlmClient(llm, loop.session().sessionUuid));
        String oldUuid = loop.session().sessionUuid;
        loop.startNewSession();
        String newUuid = loop.session().sessionUuid;
        assertNotEquals(oldUuid, newUuid);
        llm.addTurn("新会话回复");
        loop.runUserTurn("你好");
        assertEquals(1, llm.requests.size());
        assertEquals("新会话请求必须用新 UUID 作为 session-id", newUuid, llm.requests.get(0).sessionId);
    }

    /** 终审 P3 潜伏项：startNewSession 同步子代理状态——落盘目录换新会话 id、编号归 0（新会话从 1 起） */
    @Test
    public void startNewSession_refreshesSubAgentTmpDirAndSeq() {
        AgentLoop loop = newLoop();
        String oldId = loop.session().id;
        loop.setSessionTmpDir(tmp.getRoot().toPath().resolve("tmp").resolve(oldId).toString());
        JsonObject args = new JsonObject();
        args.addProperty("description", "任务A");
        llm.addTurn("子代理1完成");
        loop.runSubAgent(args); // 默认 runner：编号 1
        assertEquals(Arrays.asList("1:任务A"), ui.subStarts);

        loop.startNewSession();

        assertNotEquals(oldId, loop.session().id);
        assertEquals("新会话子代理编号归 0（下一个从 1 起，header 用新 UUID）",
                0, loop.session().subAgentSeq);
        assertEquals("落盘目录必须指向新会话 id（防落进旧目录被孤儿清理误删）",
                tmp.getRoot().toPath().resolve("tmp").resolve(loop.session().id).toString(),
                loop.sessionTmpDir());
        llm.addTurn("新会话子代理完成");
        loop.runSubAgent(args);
        assertEquals("编号必须从 1 重新开始（不做则续用旧会话序号）",
                Arrays.asList("1:任务A", "1:任务A"), ui.subStarts);
    }

    /** 2026-12-24：子代理网关 session-id = 会话 UUID + "-sub-" + 持久递增编号；
     *  同一子代理的全部请求（多轮工具往返）使用同一个值，不同子代理不同 */
    @Test
    public void subAgent_sessionIds_followSessionUuidAndPersistedSequence() {
        ToolCall tool = new ToolCall();
        tool.id = "e1";
        tool.name = "example";
        tool.arguments = "{\"text\":\"x\"}";
        llm.addTurnWithTools(Collections.singletonList(tool), null);
        llm.addTurn("子任务一完成");
        AgentLoop loop = newLoop();
        String uuid = loop.session().sessionUuid;
        assertNotNull(uuid);
        JsonObject args = new JsonObject();
        args.addProperty("description", "任务一");
        loop.runSubAgent(args);
        assertEquals(1, loop.session().subAgentSeq);
        assertEquals(2, llm.requests.size());
        assertEquals("子代理首轮请求用 -sub-1", uuid + "-sub-1", llm.requests.get(0).sessionId);
        assertEquals("同一子代理第二轮请求仍是同一个 -sub-1",
                uuid + "-sub-1", llm.requests.get(1).sessionId);

        llm.addTurn("子任务二完成");
        args.addProperty("description", "任务二");
        loop.runSubAgent(args);
        assertEquals(3, llm.requests.size());
        assertEquals("第二个子代理必须不同：-sub-2", uuid + "-sub-2", llm.requests.get(2).sessionId);
        assertEquals(2, loop.session().subAgentSeq);
    }

    /** 2026-12-24：旧会话没有 sessionUuid → 子代理同样不发 session-id（不补生成） */
    @Test
    public void oldSessionWithoutUuid_subAgentHasNoSessionId() {
        AgentLoop loop = newLoop();
        loop.session().sessionUuid = null; // 模拟旧会话 JSON 加载后的状态
        llm.addTurn("子完成");
        JsonObject args = new JsonObject();
        args.addProperty("description", "任务");
        loop.runSubAgent(args);
        assertEquals(1, llm.requests.size());
        assertNull("旧会话无 UUID → 子代理请求也不带 session-id", llm.requests.get(0).sessionId);
        assertEquals(1, loop.session().subAgentSeq);
    }

    /** T4 回归：startNewSession 原地清空 todo/usage，Main 注册的 TodoWriteTool
     *  捕获的实例引用在 /new 后仍指向会话清单（换新实例会导致任务状态丢失） */
    @Test
    public void startNewSession_keepsCapturedTodoWriteToolReferenceValid() throws Exception {
        AgentLoop loop = newLoop();
        // 模拟 Main.java 的接线：TodoWriteTool 捕获 session.todos 的实例引用
        com.minion.core.tools.TodoWriteTool tool =
                new com.minion.core.tools.TodoWriteTool(loop.session().todos);
        loop.session().todos.replace(Collections.singletonList(
                new TodoList.TodoItem("写文档", false)));
        loop.startNewSession();
        assertEquals(0, loop.session().todos.items.size());

        JsonObject args = new JsonObject();
        args.addProperty("action", "update");
        com.google.gson.JsonArray items = new com.google.gson.JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("text", "新任务");
        items.add(item);
        args.add("items", items);
        tool.execute(args);
        assertEquals(1, loop.session().todos.items.size());
        assertEquals("新任务", loop.session().todos.items.get(0).text);
    }

    /** T4 回归：restoreSession 原地恢复 todo/usage，Main 注册的 TodoWriteTool
     *  捕获的实例引用在 /resume 后仍指向会话清单（换新实例会导致任务状态丢失） */
    @Test
    public void restoreSession_keepsCapturedTodoWriteToolReferenceValid() {
        AgentLoop loop = newLoop();
        // 模拟 Main.java 的接线：TodoWriteTool 捕获 session.todos 的实例引用
        com.minion.core.tools.TodoWriteTool tool =
                new com.minion.core.tools.TodoWriteTool(loop.session().todos);
        com.minion.core.llm.UsageTracker captured = loop.usage();
        // 保存的会话带任务与统计
        Session saved = Session.create(tmp.getRoot().getPath(), "test-model");
        saved.todos.replace(Collections.singletonList(
                new TodoList.TodoItem("写文档", false)));
        Usage u = new Usage();
        u.inputTokens = 30;
        u.outputTokens = 20;
        u.reasoningTokens = 5;
        saved.usage.record(u);
        loop.restoreSession(saved);
        // 恢复后通过恢复前捕获的引用写入必须落到会话清单（换实例会写入已废弃清单）
        JsonObject args = new JsonObject();
        args.addProperty("action", "update");
        com.google.gson.JsonArray items = new com.google.gson.JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("text", "恢复后的新任务");
        items.add(item);
        args.add("items", items);
        tool.execute(args);
        assertEquals(1, loop.session().todos.items.size());
        assertEquals("恢复后的新任务", loop.session().todos.items.get(0).text);
        // usage 统计同样原地复制：恢复前捕获的引用能看到恢复后的统计（换实例则为 0）
        assertEquals(50, captured.sessionTotal());
        assertEquals(5, captured.sessionThinking());
    }

    /** 阻塞工具：进入 execute 后吞掉中断持续阻塞，保证工具执行阶段的稳定中断路径（M2） */
    public static class BlockingTool implements Tool {
        public final CountDownLatch entered = new CountDownLatch(1);
        @Override public String name() { return "blocker"; }
        @Override public String description() { return "阻塞测试工具"; }
        @Override public JsonObject schema() {
            return com.minion.core.tools.SchemaGenerator.objectSchema("阻塞", new String[0], new String[0]);
        }
        @Override public ToolResult execute(JsonObject args) throws Exception {
            entered.countDown();
            long deadline = System.currentTimeMillis() + 60000;
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(500); } catch (InterruptedException e) { /* 吞掉中断保持阻塞 */ }
            }
            return ToolResult.success("完成");
        }
    }

    /** 闸门工具：execute 阻塞直到 release 后成功返回（供「运行中补充」时序测试） */
    public static class GateTool implements Tool {
        public final CountDownLatch entered = new CountDownLatch(1);
        public final CountDownLatch release = new CountDownLatch(1);
        @Override public String name() { return "gate"; }
        @Override public String description() { return "闸门测试工具"; }
        @Override public JsonObject schema() {
            return com.minion.core.tools.SchemaGenerator.objectSchema("闸门", new String[0], new String[0]);
        }
        @Override public ToolResult execute(JsonObject args) throws Exception {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return ToolResult.success("gate-opened");
        }
    }

    /** 需求1/2：运行中补充在工具结果后注入（supplement=true），第二轮请求可见 */
    @Test
    public void supplement_injectedAfterToolResults() throws Exception {
        GateTool gate = new GateTool();
        registry.register(gate);
        ToolCall tc = new ToolCall();
        tc.id = "g1";
        tc.name = "gate";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("收到补充");
        final AgentLoop loop = newLoop();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop.runUserTurn("开始干活"); }
        });
        t.start();
        assertTrue("工具未进入执行", gate.entered.await(5, TimeUnit.SECONDS));
        loop.offerSupplement("注意边界条件");
        gate.release.countDown();
        t.join(5000);
        assertFalse(t.isAlive());
        // 0:user 1:assistant(toolCalls) 2:tool 3:user(补充) 4:assistant(最终)
        List<Message> msgs = loop.messages();
        assertEquals(5, msgs.size());
        assertEquals(Message.Role.TOOL, msgs.get(2).role);
        assertEquals(Message.Role.USER, msgs.get(3).role);
        assertTrue(msgs.get(3).supplement);
        assertEquals("注意边界条件", msgs.get(3).content);
        assertEquals("收到补充", msgs.get(4).content);
        // 第二轮请求：补充是最后一条（检查点注入后、请求构建前；请求首条为 system）
        List<Message> req2 = llm.requests.get(1).messages;
        assertEquals("注意边界条件", req2.get(req2.size() - 1).content);
        assertTrue(req2.get(req2.size() - 1).supplement);
    }

    /** 需求4：回合自然结束时未注入的补充挂起，下次发送开头合并（顺序：补充→用户输入） */
    @Test
    public void supplement_pendingMergesAtNextSend() {
        llm.addTurn("好的");
        AgentLoop loop = newLoop();
        loop.offerSupplement("补充A");
        loop.offerSupplement("补充B");
        loop.runUserTurn("真实回答");
        List<Message> msgs = loop.messages();
        assertEquals(4, msgs.size());
        assertEquals(Message.Role.USER, msgs.get(0).role);
        assertTrue(msgs.get(0).supplement);
        assertEquals("补充A", msgs.get(0).content);
        assertTrue(msgs.get(1).supplement);
        assertEquals("补充B", msgs.get(1).content);
        assertEquals(Message.Role.USER, msgs.get(2).role);
        assertFalse(msgs.get(2).supplement);
        assertEquals("真实回答", msgs.get(2).content);
        assertEquals("好的", msgs.get(3).content);
    }

    /** 中断不注入（防半轮 tool_call 未配对时插入 user 消息导致 400），挂起保留到下次发送合并 */
    @Test
    public void supplement_interruptKeepsPending() throws Exception {
        GateTool gate = new GateTool();
        registry.register(gate);
        ToolCall tc = new ToolCall();
        tc.id = "g1";
        tc.name = "gate";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("接着来");
        final AgentLoop loop = newLoop();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop.runUserTurn("开始干活"); }
        });
        t.start();
        assertTrue(gate.entered.await(5, TimeUnit.SECONDS));
        loop.offerSupplement("补充A");
        loop.interrupt();
        gate.release.countDown();
        t.join(5000);
        assertFalse(t.isAlive());
        // 中断路径：补充未注入（留在挂起队列）
        for (Message m : loop.messages()) {
            assertFalse("中断轮不应注入补充", m.supplement);
        }
        loop.runUserTurn("接着来");
        List<Message> msgs = loop.messages();
        // 0:user(开始干活) 1:补充A 2:接着来 3:assistant
        assertEquals(4, msgs.size());
        assertTrue(msgs.get(1).supplement);
        assertEquals("补充A", msgs.get(1).content);
        assertEquals("接着来", msgs.get(2).content);
        assertFalse(msgs.get(2).supplement);
    }

    /** 补充带图：pendingSupplementImages 与文本同步入队，合并后 user 消息 images 保留 */
    @Test
    public void supplement_withImages_keepsImagesInMessage() {
        llm.addTurn("好的");
        AgentLoop loop = newLoop();
        ImagePart img = new ImagePart();
        img.mime = "image/png"; img.base64 = "QUJD"; img.name = "截图.png";
        loop.offerSupplement("看图", Collections.singletonList(img));
        loop.runUserTurn("继续");
        List<Message> msgs = loop.messages();
        // 0:user(补充带图) 1:user(输入) 2:assistant
        assertEquals(3, msgs.size());
        assertEquals(Message.Role.USER, msgs.get(0).role);
        assertTrue(msgs.get(0).supplement);
        assertEquals(1, msgs.get(0).images.size());
        assertEquals("截图.png", msgs.get(0).images.get(0).name);
        assertNull(msgs.get(1).images); // 无图输入不产生 images
    }

    /** 带图请求失败（如 DeepSeek 400 不支持 image_url）：自动移除图片降级为纯文本重试，会话恢复可用 */
    @Test
    public void imageFailure_degradesToTextAndRetries() {
        llm.addTurnError("400: 不支持 image_url");
        llm.addTurn("好的，已按文字处理");
        AgentLoop loop = newLoop();
        ImagePart img = new ImagePart();
        img.mime = "image/png"; img.base64 = "QUJD"; img.name = "截图.png";
        loop.runUserTurn("看图", Collections.singletonList(img));
        // 两次请求：第一次带图失败，第二次降级纯文本成功
        assertEquals(2, llm.requests.size());
        // 历史中带图消息 images 已清空（下轮请求不会再触发 400）
        Message user = loop.messages().get(0);
        assertEquals(Message.Role.USER, user.role);
        assertNull(user.images);
        // 降级成功不显示错误，仅提示一次
        assertEquals(0, ui.errors.size());
        assertEquals(1, ui.warnings.size());
        assertTrue(ui.warnings.get(0).contains("图片"));
        // 正常完成：assistant 回复入历史
        assertEquals("好的，已按文字处理", loop.messages().get(1).content);
    }

    /** 降级后仍失败：不无限重试，正常报错退出 */
    @Test
    public void imageFailure_degradeRetryFailsAgain_stopsWithError() {
        llm.addTurnError("400: 不支持 image_url");
        llm.addTurnError("500: 服务错误");
        AgentLoop loop = newLoop();
        ImagePart img = new ImagePart();
        img.mime = "image/png"; img.base64 = "QUJD"; img.name = "截图.png";
        loop.runUserTurn("看图", Collections.singletonList(img));
        // 原请求 + 降级重试各一次，不无限循环
        assertEquals(2, llm.requests.size());
        assertEquals(1, ui.errors.size());
        assertEquals("500: 服务错误", ui.errors.get(0));
    }

    /** 带思考的测试客户端：onThinking + onContent + onFinish */
    public static class ThinkingLlmClient extends FakeLlmClient {
        @Override
        public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) {
            lastRequestMessages = new ArrayList<Message>(messages);
            handler.onThinking("思考中...");
            handler.onContent("回答完毕");
            Usage u = new Usage();
            u.inputTokens = 10;
            u.outputTokens = 5;
            handler.onFinish("stop", u, new ArrayList<ToolCall>());
        }
    }

    private static long stuckHints(List<Message> msgs) {
        return msgs.stream().filter(m ->
                m.role == Message.Role.USER && m.content != null && m.content.contains("[系统提醒]")).count();
    }

    private static ToolCall failingCall(int i) {
        ToolCall tc = new ToolCall();
        tc.id = "f" + i;
        tc.name = "failing";
        tc.arguments = "{}";
        return tc;
    }

    @Test
    public void stuck_30ConsecutiveFailures_injectsReminder() {
        registry.register(new FailingTool());
        for (int i = 0; i < 30; i++) {
            llm.addTurnWithTools(Collections.singletonList(failingCall(i)), null);
        }
        llm.addTurn("好的，我需要用户补充信息");
        AgentLoop loop = newLoop();
        loop.runUserTurn("任务");
        assertEquals(1, stuckHints(loop.messages()));
        Message hint = loop.messages().stream().filter(m ->
                m.role == Message.Role.USER && m.content != null && m.content.contains("[系统提醒]"))
                .findFirst().get();
        assertTrue(hint.content.contains("30 次"));
        assertTrue(loop.messages().get(loop.messages().size() - 1).role == Message.Role.ASSISTANT);
        assertTrue(ui.warnings.stream().anyMatch(w -> w.contains("工具连续失败")));
    }

    @Test
    public void stuck_29Failures_noReminder() {
        registry.register(new FailingTool());
        for (int i = 0; i < 29; i++) {
            llm.addTurnWithTools(Collections.singletonList(failingCall(i)), null);
        }
        llm.addTurn("结束");
        AgentLoop loop = newLoop();
        loop.runUserTurn("任务");
        assertEquals(0, stuckHints(loop.messages()));
    }

    @Test
    public void stuck_successResetsCounter() {
        registry.register(new FailingTool());
        for (int i = 0; i < 10; i++) {
            llm.addTurnWithTools(Collections.singletonList(failingCall(i)), null);
        }
        ToolCall ok = new ToolCall();
        ok.id = "ok";
        ok.name = "example";
        ok.arguments = "{\"text\":\"x\"}";
        llm.addTurnWithTools(Collections.singletonList(ok), null);
        for (int i = 0; i < 29; i++) {
            llm.addTurnWithTools(Collections.singletonList(failingCall(100 + i)), null);
        }
        llm.addTurn("结束");
        AgentLoop loop = newLoop();
        loop.runUserTurn("任务");
        // 成功清零后仅 29 次连续失败，不注入
        assertEquals(0, stuckHints(loop.messages()));
    }

    @Test
    public void stuck_injectionResetsCounter_second30InjectsAgain() {
        registry.register(new FailingTool());
        for (int i = 0; i < 60; i++) {
            llm.addTurnWithTools(Collections.singletonList(failingCall(i)), null);
        }
        llm.addTurn("结束");
        AgentLoop loop = newLoop();
        loop.runUserTurn("任务");
        // 注入后计数重置：60 次失败 → 两次提醒
        assertEquals(2, stuckHints(loop.messages()));
    }

    /** 总是失败的测试工具：驱动连续失败计数 */
    public static class FailingTool implements Tool {
        @Override public String name() { return "failing"; }
        @Override public String description() { return "总是失败的测试工具"; }
        @Override public JsonObject schema() {
            return com.minion.core.tools.SchemaGenerator.objectSchema("失败", new String[0], new String[0]);
        }
        @Override public ToolResult execute(JsonObject args) { return ToolResult.error("模拟失败"); }
    }

    /** 需求 5：每轮结束发射统计行（正常路径） */
    @Test
    public void statsLine_emittedAfterTurn() {
        llm.addTurn("好的");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(1, ui.statsLines.size());
        String line = ui.statsLines.get(0);
        assertTrue(line.startsWith("⏱ "));
        assertTrue(line.contains("in 10"));   // FakeLlmClient: input 10
        assertTrue(line.contains("out 5"));   // FakeLlmClient: output 5
        assertTrue(line.contains("thinking 0"));
        assertTrue(line.contains("ctx "));
    }

    /** 需求 5：中断路径也发射统计行 */
    @Test
    public void statsLine_emittedOnInterrupt() throws Exception {
        BlockingLlmClient blocking = new BlockingLlmClient();
        blocking.addTurn("长回复");
        AgentLoop loop = new AgentLoop(blocking, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        Thread t = new Thread(() -> loop.runUserTurn("长任务"));
        t.start();
        assertTrue(blocking.entered.await(5, TimeUnit.SECONDS));
        loop.interrupt();
        t.join(5000);
        assertFalse(t.isAlive());
        assertEquals(1, ui.statsLines.size());
        assertTrue(ui.statsLines.get(0).startsWith("⏱ "));
    }

    /** 轮询等待条件（挂起回调无 latch 可挂时用） */
    private static void waitFor(java.util.concurrent.Callable<Boolean> cond) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (cond.call()) return;
            Thread.sleep(20);
        }
        fail("条件等待超时");
    }

    /** AskUserQuestion 工具随 AgentLoop 构造自动注册 */
    @Test
    public void agentLoop_autoRegistersAskUserQuestionTool() {
        AgentLoop loop = newLoop();
        assertNotNull(registry.get("AskUserQuestion"));
        assertEquals("AskUserQuestion", registry.get("AskUserQuestion").name());
    }

    /** 需求3/6：AskUserQuestion 挂起 → answerAskUser → 回答作为 TOOL 消息入历史继续本轮 */
    @Test
    public void askUser_suspendThenAnswer_continuesTurn() throws Exception {
        ToolCall q = new ToolCall();
        q.id = "q1";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"选哪个方案？\"}";
        llm.addTurnWithTools(Collections.singletonList(q), null);
        llm.addTurn("按方案B执行");
        final AgentLoop loop = newLoop();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop.runUserTurn("帮我选一下"); }
        });
        t.start();
        waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() { return !ui.asksStarted.isEmpty(); }
        });
        assertTrue(loop.answerAskUser("方案B"));
        t.join(5000);
        assertFalse(t.isAlive());
        // 0:user 1:assistant(toolCalls) 2:tool(回答) 3:assistant(最终)
        List<Message> msgs = loop.messages();
        assertEquals(4, msgs.size());
        assertEquals(Message.Role.TOOL, msgs.get(2).role);
        assertEquals("q1", msgs.get(2).toolCallId);
        assertTrue(msgs.get(2).content.contains("方案B"));
        assertEquals("按方案B执行", msgs.get(3).content);
        // 第二轮请求：tool 消息前紧跟含对应 tool_call_id 的 assistant 消息（API 契约）
        List<Message> req2 = llm.requests.get(1).messages;
        assertEquals(Message.Role.ASSISTANT, req2.get(req2.size() - 2).role);
        assertEquals(Message.Role.TOOL, req2.get(req2.size() - 1).role);
    }

    /** 2026-12-24：容错救回的提问入参必须回写历史/下一次请求（嵌套 arguments 字符串 → 顶层规范 JSON） */
    @Test
    public void askUser_nestedArguments_areWrittenBackToHistoryAndNextRequest() throws Exception {
        ToolCall q = new ToolCall();
        q.id = "q1";
        q.name = "AskUserQuestion";
        q.arguments = "{\"arguments\": \"{\\\"header\\\": \\\"选方案\\\", \\\"question\\\": \\\"选哪个方案？\\\", "
                + "\\\"options\\\": [{\\\"label\\\": \\\"A\\\"}, {\\\"label\\\": \\\"B\\\", \\\"description\\\": \\\"乙\\\"}]}\"}";
        llm.addTurnWithTools(Collections.singletonList(q), null);
        llm.addTurn("按方案B执行");
        final AgentLoop loop = newLoop();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop.runUserTurn("帮我选一下"); }
        });
        t.start();
        waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() { return !ui.asksStarted.isEmpty(); }
        });
        assertEquals("选哪个方案？", ui.asksStarted.get(0));
        assertTrue(loop.answerAskUser("方案B"));
        t.join(5000);
        assertFalse(t.isAlive());

        // 页面事件拿到规范化后的扁平入参
        JsonObject eventArgs = ui.toolCallArgs.get(0);
        assertEquals("选哪个方案？", eventArgs.get("question").getAsString());
        assertFalse("页面事件入参不应再是嵌套 arguments", eventArgs.has("arguments"));

        // 历史 assistant.toolCalls[].arguments 已回写为严格合法 JSON（顶层 question/options）
        Message assistant = loop.messages().get(1);
        JsonObject canonical = JsonParser.parseString(assistant.toolCalls.get(0).arguments).getAsJsonObject();
        assertEquals("选哪个方案？", canonical.get("question").getAsString());
        assertEquals("选方案", canonical.get("header").getAsString());
        assertEquals("A", canonical.getAsJsonArray("options").get(0).getAsJsonObject().get("label").getAsString());
        assertEquals("乙", canonical.getAsJsonArray("options").get(1).getAsJsonObject()
                .get("description").getAsString());
        assertFalse(canonical.has("arguments"));
        assertFalse(canonical.has("multiSelect"));

        // 回答后的下一次请求：assistant 消息的 function.arguments 是规范 JSON，含问题原文
        List<Message> req2 = llm.requests.get(1).messages;
        Message reqAssistant = req2.get(req2.size() - 2);
        assertEquals(Message.Role.ASSISTANT, reqAssistant.role);
        JsonObject api = reqAssistant.toApiJson();
        String apiArgs = api.getAsJsonArray("tool_calls").get(0).getAsJsonObject()
                .getAsJsonObject("function").get("arguments").getAsString();
        assertEquals("选哪个方案？",
                JsonParser.parseString(apiArgs).getAsJsonObject().get("question").getAsString());
    }

    /** 2026-12-24：arguments 包装缺尾闭合（ToolArguments 补全救回）后，同样回写为规范提问入参 */
    @Test
    public void askUser_repairedArguments_areWrittenBackToHistory() throws Exception {
        ToolCall q = new ToolCall();
        q.id = "q2";
        q.name = "AskUserQuestion";
        q.arguments = "{\"arguments\": {\"header\": \"GUI 验收\", \"options\": "
                + "[{\"label\": \"验收通过\", \"description\": \"可以收尾\"}], "
                + "\"question\": \"验收结果如何？\"}";
        llm.addTurnWithTools(Collections.singletonList(q), null);
        llm.addTurn("已验收");
        final AgentLoop loop = newLoop();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop.runUserTurn("请验收"); }
        });
        t.start();
        waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() { return !ui.asksStarted.isEmpty(); }
        });
        assertEquals("验收结果如何？", ui.asksStarted.get(0));
        assertTrue(loop.answerAskUser("验收通过"));
        t.join(5000);
        assertFalse(t.isAlive());

        String stored = loop.messages().get(1).toolCalls.get(0).arguments;
        JsonObject canonical = JsonParser.parseString(stored).getAsJsonObject();
        assertEquals("验收结果如何？", canonical.get("question").getAsString());
        assertEquals("GUI 验收", canonical.get("header").getAsString());
        assertEquals("验收通过", canonical.getAsJsonArray("options").get(0).getAsJsonObject()
                .get("label").getAsString());
        assertEquals("已验收", loop.messages().get(3).content);
    }

    /** 2026-12-24：其它工具经宽松解析后同样回写严格合法 JSON（尾随杂讯被规范化掉），执行语义不变 */
    @Test
    public void toolArguments_lenientParse_isWrittenBackAsStrictJson() {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"hi\"}}。 {\"second\":1}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("调用");
        assertEquals("{\"text\":\"hi\"}", tc.arguments);
        assertEquals("{\"text\":\"hi\"}", loop.messages().get(1).toolCalls.get(0).arguments);
        assertEquals("echo: hi", loop.messages().get(2).content);
        assertEquals("hi", ui.toolCallArgs.get(0).get("text").getAsString());
    }

    /** 需求6：AskUserQuestion 挂起时用户主动停止 → 退出 + 半轮 tool_call 被清洗（不留未配对残留） */
    @Test
    public void askUser_interruptWhileWaiting_scrubsHalfTurn() throws Exception {
        ToolCall q = new ToolCall();
        q.id = "q2";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"选哪个？\"}";
        llm.addTurnWithTools(Collections.singletonList(q), null);
        final AgentLoop loop = newLoop();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop.runUserTurn("帮我选一下"); }
        });
        t.start();
        waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() { return !ui.asksStarted.isEmpty(); }
        });
        loop.interrupt();
        t.join(5000);
        assertFalse(t.isAlive());
        for (Message m : loop.messages()) {
            assertTrue("残留未配对 toolCalls", m.toolCalls == null || m.toolCalls.isEmpty());
        }
    }

    /** 关闭软件时提问挂起：半轮清洗保留提问调用（用户可见记录 + 等待回答），回答后继续本轮 */
    @Test
    public void askUser_shutdownWhileWaiting_keepsPendingAskForResume() throws Exception {
        ToolCall q = new ToolCall();
        q.id = "q6";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"选哪个方案？\",\"options\":[{\"label\":\"A\"},{\"label\":\"B\"}]}";
        llm.addTurnWithTools(Collections.singletonList(q), null);
        final AgentLoop loop = newLoop();
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop.runUserTurn("帮我选一下"); }
        });
        t.start();
        waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() { return !ui.asksStarted.isEmpty(); }
        });
        loop.beginShutdown(); // 模拟应用退出（SessionManager.shutdown 在 interrupt 前置位）
        loop.interrupt();
        t.join(5000);
        assertFalse(t.isAlive());
        // 提问记录完整保留：assistant.toolCalls 不剥离
        List<Message> msgs = loop.messages();
        assertEquals(2, msgs.size());
        Message assistant = msgs.get(1);
        assertEquals(1, assistant.toolCalls.size());
        assertEquals("q6", assistant.toolCalls.get(0).id);
        AgentLoop.PendingAsk pending = loop.pendingAsk();
        assertNotNull("关闭时必须留下待回答提问", pending);
        assertEquals("选哪个方案？", pending.question);
        assertEquals(Collections.singletonList("q6"), pending.toolCallIds);
        // 回答后补 TOOL 消息并继续本轮
        llm.addTurn("按方案B执行");
        assertTrue(loop.resumePendingAsk("方案B"));
        assertEquals(4, loop.messages().size());
        Message answer = loop.messages().get(2);
        assertEquals(Message.Role.TOOL, answer.role);
        assertEquals("q6", answer.toolCallId);
        assertEquals("方案B", answer.content);
        assertEquals("按方案B执行", loop.messages().get(3).content);
        assertNull("回答后不应再判定为待回答", loop.pendingAsk());
    }

    /** 重启恢复：保留未回答提问；同批未执行完的普通调用剔除、已执行结果按调用顺序重排；
     *  回答后补结果并继续本轮（API 契约：每个 tool_call 都有配对 tool 消息） */
    @Test
    public void restoreSession_keepsPendingAsk_andResumePairsToolResult() {
        Session saved = Session.create(tmp.getRoot().getPath(), "test-model");
        saved.messages.add(Message.user("先读文件再问我"));
        Message assistant = Message.assistant(null);
        ToolCall q = new ToolCall();
        q.id = "q7";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"读完了，继续吗？\"}";
        ToolCall read = new ToolCall();
        read.id = "r7";
        read.name = "Read";
        read.arguments = "{\"path\":\"a.txt\"}";
        assistant.toolCalls = new ArrayList<ToolCall>(Arrays.asList(q, read));
        saved.messages.add(assistant);
        saved.messages.add(Message.toolResult("r7", "Read", "文件内容")); // Ask 无结果：待回答
        AgentLoop loop = newLoop();
        loop.restoreSession(saved);
        assertEquals(3, loop.messages().size());
        AgentLoop.PendingAsk pending = loop.pendingAsk();
        assertNotNull(pending);
        assertEquals("读完了，继续吗？", pending.question);
        assertEquals(Collections.singletonList("q7"), pending.toolCallIds);
        // 已执行调用与待回答调用都保留；未执行的普通调用剔除后约定仍成立
        Message restored = loop.messages().get(1);
        assertEquals(2, restored.toolCalls.size());
        // 回答：补 q7 结果，按调用顺序重排（q7 在 r7 之前）
        llm.addTurn("继续执行");
        assertTrue(loop.resumePendingAsk("继续"));
        assertEquals(5, loop.messages().size());
        assertEquals("q7", loop.messages().get(2).toolCallId);
        assertEquals("r7", loop.messages().get(3).toolCallId);
        assertEquals("继续执行", loop.messages().get(4).content);
        // 续跑请求里 assistant(tool_calls) 后紧跟全部配对 TOOL 消息
        List<Message> req = llm.requests.get(llm.requests.size() - 1).messages;
        assertEquals(Message.Role.ASSISTANT, req.get(req.size() - 3).role);
        assertEquals(Message.Role.TOOL, req.get(req.size() - 2).role);
        assertEquals(Message.Role.TOOL, req.get(req.size() - 1).role);
    }

    /** 边界：历史未经过恢复清洗（直接 resumePendingAsk）且同批还有未执行普通调用——
     *  先整形保留提问/剔除无结果调用，再补回答，不得把回答结果一起清掉 */
    @Test
    public void resumePendingAsk_unscrubbedTail_keepsAnswerAndDropsUnexecutedCall() {
        ToolCall q = new ToolCall();
        q.id = "q8";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"继续吗？\"}";
        ToolCall read = new ToolCall();
        read.id = "r8";
        read.name = "Read";
        read.arguments = "{}";
        AgentLoop loop = newLoop();
        loop.messages().add(Message.user("任务"));
        Message assistant = Message.assistant(null);
        assistant.toolCalls = new ArrayList<ToolCall>(Arrays.asList(q, read));
        loop.messages().add(assistant); // 两个调用都没有结果（未清洗历史）
        llm.addTurn("继续");
        assertTrue(loop.resumePendingAsk("继续"));
        // [user, assistant(仅 q8), tool(q8), assistant(继续)]：无结果的 Read 被剔除
        assertEquals(4, loop.messages().size());
        assertEquals(1, loop.messages().get(1).toolCalls.size());
        assertEquals("q8", loop.messages().get(1).toolCalls.get(0).id);
        assertEquals("q8", loop.messages().get(2).toolCallId);
        assertEquals("继续", loop.messages().get(2).content);
    }

    /** Skill 工具调用 → 工具结果入历史 → 检查点注入 <skill> 消息 → 下一轮请求携带（同轮生效，链式衔接） */
    @Test
    public void skillTool_sameTurnEffect() {
        Skill skill = new Skill("brainstorming", "头脑风暴", "正文：先澄清需求", "SKILL.md", Skill.SOURCE_GLOBAL);
        AgentLoop loop = newLoop();
        loop.setAllSkills(Collections.singletonList(skill));
        ToolCall tc = new ToolCall();
        tc.id = "s1";
        tc.name = "Skill";
        tc.arguments = "{\"name\":\"brainstorming\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("按技能继续");
        loop.runUserTurn("开始");
        // 0:user 1:assistant(tool_calls) 2:tool(已加载) 3:user(skill pinned) 4:assistant(最终)
        List<Message> msgs = loop.messages();
        assertEquals(5, msgs.size());
        assertEquals(Message.Role.USER, msgs.get(3).role);
        assertTrue(msgs.get(3).pinned);
        assertTrue(msgs.get(3).content.contains("<skill name=\"brainstorming\">"));
        // 第二轮请求已携带技能正文（最后一条消息）
        List<Message> req2 = llm.requests.get(1).messages;
        assertTrue(req2.get(req2.size() - 1).content.contains("正文：先澄清需求"));
    }

    /** setAllSkills 接线：技能目录进 loop（Skill 工具可访问、子 agent 系统提示词含目录段） */
    @Test
    public void setAllSkills_catalogVisibleInSystemPrompt() {
        AgentLoop loop = newLoop();
        assertEquals(0, loop.allSkills().size());
        loop.setAllSkills(Collections.singletonList(
                new Skill("brainstorming", "头脑风暴", "正文", "SKILL.md", Skill.SOURCE_GLOBAL)));
        assertEquals(1, loop.allSkills().size());
        // 子 agent 复用 buildSystemPrompt：目录段可见
        assertTrue(loop.buildSystemPrompt().contains("brainstorming — 头脑风暴"));
    }

    /** I-1 回归：技能注入时发 UI 事件——live 会话消息区照常渲染为一条用户消息（透明可审计）。
     *  与 runUserTurn 发用户输入同一语义：整条 <skill> 正文内容渲染，不加前缀后缀 */
    @Test
    public void skillInjection_emitsUiEvent() {
        AgentLoop loop = newLoop();
        loop.offerSkillLoad(new Skill("brainstorming", "头脑风暴", "正文：先澄清需求", "SKILL.md", Skill.SOURCE_GLOBAL));
        llm.addTurn("好的");
        loop.runUserTurn("开始");
        assertTrue("技能注入未发 UI 事件",
                ui.userMessages.stream().anyMatch(m ->
                        m.startsWith("<skill name=\"brainstorming\">")
                                && m.contains("正文：先澄清需求")));
    }

    /** M-9 回归：会话预览跳过 pinned 技能消息——技能消息在用户输入之后注入（轮内检查点），
     *  不得污染预览；预览仍取最后一条真实用户消息 */
    @Test
    public void preview_skipsPinnedSkillMessage() {
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        s.messages.add(Message.user("真正的用户消息"));
        s.messages.add(Message.skill("<skill name=\"review\">\n审查正文\n</skill>"));
        assertTrue(s.preview().contains("真正的用户消息"));
        assertFalse(s.preview().contains("审查正文"));
    }

    /** 429 限流长重试：重试进度经 onRetryProgress 进左下角指示器，成功后静默恢复（消息区无警告） */
    @Test
    public void rateLimit_retryThenSuccess_silentRecovery() {
        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000); // 测试短退避
        loop.runUserTurn("任务");
        assertEquals(2, loop.messages().size()); // user + assistant
        assertEquals("最终回复", loop.messages().get(1).content);
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        assertTrue(ui.warnings.isEmpty());     // 成功后静默恢复，不发"已恢复"；重试提示在指示器不进消息区
        // 进度序列：进入重试（第1次）→ 成功退出（0）
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
        assertTrue(ui.errors.isEmpty());
    }

    /** 429 重试成功但流中断（onError 回调路径）：错误由检查点提示，指示器复位 */
    @Test
    public void rateLimit_thenStreamError_noFalseRecovery() {
        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurnError("连接中断"); // 重试请求：streamChat 正常返回但 handler 走 onError 回调
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000); // 测试短退避
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        // 成功路径静默恢复（无警告），onError 回调的流中断错误由检查点提示
        assertTrue(ui.warnings.isEmpty());
        assertEquals(1, ui.errors.size());
        assertTrue(ui.errors.get(0).contains("连接中断"));
        // 指示器复位：进入重试（1）→ 退出（0）
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
    }

    /** 429 持续失败：超总时长后一次性总结并停止，不无限重试 */
    @Test
    public void rateLimit_exhausted_stopsWithSummary() {
        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 20, 50); // SHORT 10ms/次，墙钟 50ms 内耗尽
        long start = System.currentTimeMillis();
        loop.runUserTurn("任务");
        assertTrue("应在数百毫秒内停止", System.currentTimeMillis() - start < 5000);
        assertEquals(1, ui.errors.size());
        assertTrue(ui.errors.get(0).contains("重试了"));
        assertTrue(ui.errors.get(0).contains("仍失败"));
        // 请求数有限：1 原始 + 重试（10ms、20ms、20ms 后耗尽 → 2 次重试）
        assertTrue(llm.requests.size() >= 2 && llm.requests.size() <= 5);
        // 进度序列：1、2（两次重试）… 末位 0（退出重试态复位）
        assertTrue(!ui.retryAttempts().isEmpty());
        assertEquals(Integer.valueOf(0), ui.retryAttempts().get(ui.retryAttempts().size() - 1));
        assertTrue(ui.retryAttempts().get(0) >= 1);
    }

    /** 429 重试等待中 interrupt()：小片轮询，不等待完整间隔，立即退出 */
    @Test
    public void rateLimit_interruptedDuringBackoff_stopsPromptly() throws Exception {
        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(60000, 60000, 3600000L); // 长退避
        Thread t = new Thread(() -> loop.runUserTurn("任务"));
        t.start();
        Thread.sleep(200); // 等首次失败进入退避等待
        long start = System.currentTimeMillis();
        loop.interrupt();
        t.join(5000);
        assertFalse(t.isAlive());
        assertTrue("中断应 ≤1s 响应", System.currentTimeMillis() - start < 1000);
        assertTrue(ui.warnings.stream().anyMatch(w -> w.contains("中断")));
    }

    /** 500 服务端报错：进入长重试，成功后静默恢复（与 429 一致） */
    @Test
    public void serverError500_retryThenSuccess_silentRecovery() {
        llm.addTurnThrow(LlmException.of(500, "{\"error\":\"internal\"}"));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000); // 测试短固定间隔
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        assertTrue(ui.warnings.isEmpty());
        assertTrue(ui.errors.isEmpty());
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
    }

    /** 502 网关报错：进入长重试 */
    @Test
    public void serverError502_retryThenSuccess() {
        llm.addTurnThrow(LlmException.of(502, "{\"message\":\"bad gateway\"}"));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size());
        assertTrue(ui.errors.isEmpty());
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
    }

    /** 503 服务不可用：纳入 500 类长重试（30s 类，测试小参数），成功后静默恢复 */
    @Test
    public void serverError503_longRetried() {
        llm.addTurnThrow(LlmException.of(503, "unavailable"));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次长重试（不再走 0.5s 快速重试）
        assertTrue(ui.warnings.isEmpty());     // 无「自动重试 1 次」
        assertTrue(ui.errors.isEmpty());
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
    }

    /** 2026-12-22：HTTP 200 SSE 服务异常（message 命中约定关键词）→ 进 LONG 长重试；原请求重发、不追加「继续」 */
    @Test
    public void serverResponse200_retryThenSuccess_longDelayAndSameRequest() {
        String raw = "{\"error\":{\"code\":\"ServiceUnavailableError\","
                + "\"message\":\"AI服务内部异常###500 INTERNAL_SERVER_ERROR\",\"type\":\"server_error\"}}";
        llm.addTurnThrow(new LlmException(LlmException.Type.SERVER_ERROR,
                "服务异常: AI服务内部异常###500 INTERNAL_SERVER_ERROR", true, 0, raw));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 1234, 60000); // LONG 用可辨认值：证明是 30 秒类而非 5 秒类
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size());
        assertEquals("最终回复", loop.messages().get(1).content);
        assertTrue(ui.warnings.isEmpty());
        assertTrue(ui.errors.isEmpty());
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
        RetryProgress first = ui.retryProgress.get(0);
        assertEquals(1234L, first.nextDelayMs);
        assertEquals("服务异常", first.label);
        assertEquals(0, first.httpCode);
        assertEquals(raw, first.body);
        // 原请求原样重发：不加「继续」，请求消息与首次完全一致（system + 用户「任务」）
        List<Message> retryRequest = llm.requests.get(1).messages;
        assertEquals(llm.requests.get(0).messages.size(), retryRequest.size());
        assertEquals("任务", retryRequest.get(retryRequest.size() - 1).content);
        for (Message m : retryRequest) assertNotEquals("继续", m.content);
    }

    /** 2026-12-24：新增关键词「模型预测发生异常」同样走 LONG 长重试（30 秒类），成功后静默恢复 */
    @Test
    public void modelPredictAbnormalKeyword_longRetriedAndRecovers() {
        String msg = "(\"codeid\":\"3004080001\",\"Data_Enqr_Rslt\":\"模型预测发生异常!\")";
        String raw = "{\"error\":{\"code\":\"ServiceUnavailableError\",\"message\":\""
                + msg.replace("\"", "\\\"") + "\",\"type\":\"server_error\"}}";
        llm.addTurnThrow(new LlmException(LlmException.Type.SERVER_ERROR,
                "服务异常: " + msg, true, 0, raw));
        llm.addTurn("恢复后的回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 1234, 60000); // LONG 用可辨认值：30 秒类
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size());
        assertEquals("恢复后的回复", loop.messages().get(1).content);
        assertTrue(ui.warnings.isEmpty());
        assertTrue(ui.errors.isEmpty());
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
        assertEquals(1234L, ui.retryProgress.get(0).nextDelayMs);
        assertEquals("服务异常", ui.retryProgress.get(0).label);
        assertEquals(raw, ui.retryProgress.get(0).body);
    }

    /** 服务异常持续失败：墙钟耗尽后停止，最终错误使用「服务异常」标签并附最近一次原始报文 */
    @Test
    public void serverResponse200_exhausted_summaryIncludesRawPayload() {
        String raw = "{\"error\":{\"code\":\"UnavailableError\",\"message\":\"连接API网关错误\",\"type\":\"server_error\"}}";
        llm.addTurnThrow(new LlmException(LlmException.Type.SERVER_ERROR,
                "服务异常: 连接API网关错误", true, 0, raw));
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 20, 50); // 测试小参数快速耗尽
        loop.runUserTurn("任务");
        assertEquals(1, ui.errors.size());
        String err = ui.errors.get(0);
        assertTrue("耗尽总结以「服务异常」开头: " + err, err.startsWith("服务异常 重试了"));
        assertTrue("耗尽总结含仍失败: " + err, err.contains("仍失败"));
        assertTrue("最终错误应附原始报文: " + err, err.contains(raw));
        assertTrue(llm.requests.size() >= 2 && llm.requests.size() <= 5);
        assertEquals(Integer.valueOf(0), ui.retryAttempts().get(ui.retryAttempts().size() - 1));
        RetryProgress first = ui.retryProgress.get(0);
        assertEquals("服务异常", first.label);
        assertEquals(raw, first.body);
        assertTrue("服务异常消耗的是长重试而非数据异常额度（无 1/2 警告）: " + ui.warnings, ui.warnings.isEmpty());
    }

    /** 已吐字后收到服务异常帧同样重试；失败尝试不提交，原始报文保留在重试进度中。 */
    @Test
    public void serverResponse200_afterPartialOutput_retriesAndKeepsRawPayload() {
        String raw = "{\"error\":{\"code\":\"ServiceUnavailableError\","
                + "\"message\":\"当前模型服务拥挤，响应超时，请稍后再试!\",\"type\":\"server_error\"}}";
        llm.addTurnPartialThenThrow("已经吐出的半截正文", new LlmException(LlmException.Type.SERVER_ERROR,
                "服务异常: 当前模型服务拥挤，响应超时，请稍后再试!", true, 0, raw));
        llm.addTurn("重试后的完整回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size());
        assertFalse(ui.retryAttempts().isEmpty());
        assertEquals(1, ui.invalidAttempts.size());
        assertTrue(ui.errors.isEmpty());
        assertEquals(raw, ui.retryProgress.get(0).body);
        assertEquals("重试后的完整回复", loop.messages().get(1).content);
    }

    /** 服务异常长重试不消耗也不重置数据异常 2 次额度 */
    @Test
    public void serverResponse200_betweenAbnormalReplies_doesNotConsumeOrResetQuota() {
        String raw = "{\"error\":{\"code\":\"ServiceUnavailableError\","
                + "\"message\":\"AI服务内部异常###500 INTERNAL_SERVER_ERROR\",\"type\":\"server_error\"}}";
        llm.addTurn("");                                             // 数据异常 1/2
        llm.addTurnThrow(new LlmException(LlmException.Type.SERVER_ERROR,
                "服务异常: AI服务内部异常###500 INTERNAL_SERVER_ERROR", true, 0, raw));
        llm.addTurn("");                                             // 长重试成功，仍是数据异常 2/2
        llm.addTurn("完成");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("你好");
        assertEquals(4, llm.requests.size());
        assertTrue(ui.errors.isEmpty());
        assertTrue(ui.warnings.stream().anyMatch(w -> w.contains("2/2")));
        assertEquals("完成", loop.messages().get(1).content);
    }

    /** 严格关键词：近义但不含三词的 error 帧仍走原「空回复 → 数据异常 2 次继续」，不进长重试 */
    @Test
    public void nearMissServerMessage_notLongRetried() {
        llm.addTurnQuota("ServiceUnavailableError", "服务内部错误"); // 不含约定关键词
        llm.addTurn("好的");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(2, llm.requests.size());
        assertTrue(ui.retryProgress.isEmpty());
        assertEquals(1, ui.warnings.size());
        assertTrue(ui.warnings.get(0).contains("模型回复数据异常"));
        assertEquals("好的", loop.messages().get(1).content);
    }

    /** error 帧前已吐正文：必须作废该尝试并走数据异常 2 次重试，不能把半截正文当最终答复。 */
    @Test
    public void contentThenNonKeywordErrorFrame_discardsContentAndRetries() {
        llm.addTurnWithContentThenServerError("已完成一半，接下来", "ServiceUnavailable", "backend overloaded");
        llm.addTurn("完整回复");
        AgentLoop loop = newLoop();
        loop.runUserTurn("任务");

        assertEquals("首次 + 1 次重试", 2, llm.requests.size());
        assertTrue("不得进入长重试: " + ui.retryProgress, ui.retryProgress.isEmpty());
        assertEquals(1, ui.invalidAttempts.size());
        String warning = ui.invalidAttempts.get(0);
        assertTrue("提示应说明失败原因: " + warning, warning.contains("服务端返回 error 帧"));
        assertTrue("应提示数据异常重试 1/2: " + warning, warning.contains("1/2"));
        assertTrue(ui.errors.isEmpty());
        assertEquals("历史只能有 user 与成功回复", 2, loop.messages().size());
        assertEquals("完整回复", loop.messages().get(1).content);
        assertEquals("重试请求必须与首次完全一致",
                llm.requests.get(0).messages.size(), llm.requests.get(1).messages.size());
    }

    /** 正文后连续 3 次（首次 + 2 次重试）非关键词 error 帧才报错；历史不出现任何半截正文。 */
    @Test
    public void contentThenNonKeywordErrorFrame_threeTimesStopsAsDataAnomaly() {
        for (int i = 0; i < 3; i++) {
            llm.addTurnWithContentThenServerError("半截" + i, "ServiceUnavailable", "backend overloaded");
        }
        AgentLoop loop = newLoop();
        loop.runUserTurn("任务");

        assertEquals(3, llm.requests.size());
        assertTrue("不得进入长重试: " + ui.retryProgress, ui.retryProgress.isEmpty());
        assertEquals(2, ui.invalidAttempts.size());
        assertEquals(1, ui.errors.size());
        assertTrue("最终文案不应再说仍无正文输出: " + ui.errors.get(0),
                ui.errors.get(0).contains("仍未得到有效回复"));
        assertEquals("失败尝试不得进入历史", 1, loop.messages().size());
        for (Message m : loop.messages()) {
            assertNotEquals("继续", m.content);
        }
    }

    /** 正文后收到灵豆限额帧：同样丢弃半截正文并走额度文案的 2 次重试。 */
    @Test
    public void contentThenQuotaFrame_discardsContentAndUsesQuotaText() {
        llm.addTurnWithContentThenServerError("半截正文", "RateLimitError", "流量控制###灵豆达到限额，请稍后再试");
        llm.addTurn("成功回复");
        AgentLoop loop = newLoop();
        loop.runUserTurn("任务");

        assertEquals(2, llm.requests.size());
        assertTrue("不得进入长重试: " + ui.retryProgress, ui.retryProgress.isEmpty());
        assertEquals(1, ui.warnings.size());
        assertEquals("灵豆达到限额", ui.warnings.get(0));
        assertTrue(ui.errors.isEmpty());
        assertEquals(2, loop.messages().size());
        assertEquals("成功回复", loop.messages().get(1).content);
    }

    /** 等待时长按最近一次错误类别：429 → 短等待，500 → 长等待 */
    @Test
    public void retry_delayFollowsLatestErrorKind() {
        llm.addTurnThrow(LlmException.of(429, null));
        llm.addTurnThrow(LlmException.of(500, "{\"error\":\"boom\"}"));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(3, 7, 60000);
        loop.runUserTurn("任务");
        assertEquals(3L, ui.retryProgress.get(0).nextDelayMs); // 429 → SHORT
        assertEquals(7L, ui.retryProgress.get(1).nextDelayMs); // 500 → LONG
    }

    /** 重试循环内错误码切换（429 → 500）：进度携带最近一次错误码/响应体，退出末位复位 */
    @Test
    public void retry_codeSwitches_suffixFollowsLatestError() {
        llm.addTurnThrow(LlmException.of(429, null));
        llm.addTurnThrow(LlmException.of(429, null));
        llm.addTurnThrow(LlmException.of(500, "{\"error\":\"boom\"}"));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        // 请求序列：原始 429 → 重试1 429 → 重试2 500 → 重试3 成功（FakeLlmClient 每 streamChat 消耗一回合）
        assertEquals(4, llm.requests.size());
        // 进度序列：第1次(429) → 第2次(429) → 第3次(500, 带 body) → 退出(0)
        assertEquals(4, ui.retryProgress.size());
        assertEquals(1, ui.retryProgress.get(0).attempt);
        assertEquals(429, ui.retryProgress.get(0).httpCode);
        assertEquals(2, ui.retryProgress.get(1).attempt);
        assertEquals(429, ui.retryProgress.get(1).httpCode);
        assertEquals(3, ui.retryProgress.get(2).attempt);
        assertEquals(500, ui.retryProgress.get(2).httpCode);
        assertEquals("{\"error\":\"boom\"}", ui.retryProgress.get(2).body);
        assertEquals(0, ui.retryAttempts().get(ui.retryAttempts().size() - 1).intValue()); // 末位复位
    }

    /** 网络超时（TIMEOUT）：进入长重试，成功后静默恢复；指示器标签为中文 */
    @Test
    public void networkTimeout_retryThenSuccess() {
        llm.addTurnThrow(new LlmException(LlmException.Type.TIMEOUT, "请求超时：60 秒内未收到模型输出", true));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size());
        assertTrue(ui.errors.isEmpty());
        assertTrue(ui.warnings.isEmpty());
        assertEquals(Arrays.asList(1, 0), ui.retryAttempts());
        assertEquals("网络超时", ui.retryProgress.get(0).label);
    }

    /** 可恢复网络错误（NETWORK retryable=true）：进入长重试 */
    @Test
    public void networkError_retryThenSuccess() {
        llm.addTurnThrow(new LlmException(LlmException.Type.NETWORK, "网络错误: Connection reset", true));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size());
        assertEquals("网络错误", ui.retryProgress.get(0).label);
        assertEquals(0, ui.retryProgress.get(0).httpCode);
        assertTrue(ui.errors.isEmpty());
    }

    /** DNS 解析失败（NETWORK retryable=false）：不重试，一次即报错并给出配置指向 */
    @Test
    public void dnsFailure_noRetryFailsFast() {
        llm.addTurnThrow(new LlmException(LlmException.Type.NETWORK,
                "网络错误: minion-nonexistent.invalid（域名无法解析，请检查设置中的 API 地址）", false));
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(1, llm.requests.size());         // 无重发
        assertTrue(ui.retryAttempts().isEmpty());      // 未进长重试
        assertEquals(1, ui.errors.size());
        assertTrue(ui.errors.get(0).contains("请检查设置中的 API 地址"));
    }

    /** 已吐字后断流也重试原请求：失败尝试不进历史，成功后才提交完整回复。 */
    @Test
    public void partialOutputThenNetwork_retriesSameRequestAndCommitsOnlySuccess() {
        llm.addTurnPartialThenThrow("已经吐出的半截正文",
                new LlmException(LlmException.Type.NETWORK, "网络错误: Connection reset", true));
        llm.addTurn("重试成功的完整答复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size());
        assertFalse(ui.retryAttempts().isEmpty());
        assertEquals(1, ui.invalidAttempts.size());
        assertTrue(ui.errors.isEmpty());
        assertEquals("失败尝试不得进入历史", 2, loop.messages().size());
        assertEquals("重试成功的完整答复", loop.messages().get(1).content);
        assertEquals("重试请求必须与首次请求完全一致",
                llm.requests.get(0).messages.size(), llm.requests.get(1).messages.size());
        for (int i = 0; i < llm.requests.get(0).messages.size(); i++) {
            assertEquals(llm.requests.get(0).messages.get(i).content,
                    llm.requests.get(1).messages.get(i).content);
        }
    }

    /** 已吐字后 503 同样重试原请求，不在界面留下被当成最终答复的半截正文。 */
    @Test
    public void partialOutputThen503_retriesSameRequest() {
        llm.addTurnPartialThenThrow("半截", LlmException.of(503, "unavailable"));
        llm.addTurn("完整结果");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(2, llm.requests.size());
        assertTrue(ui.errors.isEmpty());
        assertEquals(1, ui.invalidAttempts.size());
        assertEquals("完整结果", loop.messages().get(1).content);
    }

    /** 429 → 网络超时混发：指示器标签随最近一次错误切换 */
    @Test
    public void retry_429ToNetworkTimeout_labelFollowsLatest() {
        llm.addTurnThrow(LlmException.of(429, null));
        llm.addTurnThrow(new LlmException(LlmException.Type.TIMEOUT, "请求超时", true));
        llm.addTurn("最终回复");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);
        loop.runUserTurn("任务");
        assertEquals(3, ui.retryProgress.size());
        assertNull(ui.retryProgress.get(0).label);
        assertEquals(429, ui.retryProgress.get(0).httpCode);
        assertEquals("网络超时", ui.retryProgress.get(1).label);
        assertEquals(0, ui.retryProgress.get(1).httpCode);
        assertEquals(0, ui.retryAttempts().get(ui.retryAttempts().size() - 1).intValue());
    }

    /** 网络类耗尽：总结文案用中文标签，不得输出"0 重试了 N 次" */
    @Test
    public void networkTimeout_exhausted_summaryUsesLabel() {
        llm.addTurnThrow(new LlmException(LlmException.Type.TIMEOUT, "请求超时", true));
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 50); // 墙钟 ~5 次内耗尽
        loop.runUserTurn("任务");
        assertEquals(1, ui.errors.size());
        assertTrue(ui.errors.get(0).startsWith("网络超时 重试了"));
        assertTrue(ui.errors.get(0).contains("仍失败"));
    }

    /** 插件停用后模型仍拿旧工具名来调：得到「不存在或已停用」的失败结果，而不是执行 */
    @Test
    public void disabledPluginToolCallReturnsDisabledHint() {
        registry.setGate(new ToolRegistry.PluginGate() {
            @Override public boolean enabled(String pluginId) { return false; }   // 全部插件停用
        });
        registry.register("postgresql", new Tool() {
            @Override public String name() { return "DbPostgresql"; }
            @Override public String description() { return "数据库查询"; }
            @Override public com.google.gson.JsonObject schema() {
                return com.minion.core.tools.SchemaGenerator.objectSchema("数据库查询",
                        new String[]{"action"}, new String[]{"action"});
            }
            @Override public ToolResult execute(com.google.gson.JsonObject args) {
                throw new IllegalStateException("停用的工具不应被执行");
            }
        });
        assertNull("gate 停用后 registry 不应交出该工具", registry.get("DbPostgresql"));
        assertEquals("内置工具（pluginId=null）恒放行，只剩插件工具被挡下",
                2, registry.schemas().size());

        // 假模型仍拿旧名字请求调用（运行中会话下轮请求的典型场景）
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "DbPostgresql";
        tc.arguments = "{\"action\":\"open\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("明白");
        AgentLoop loop = newLoop();
        loop.runUserTurn("打开页面");
        // 0:user 1:assistant(tool_calls) 2:tool(失败结果) 3:assistant(final)
        List<Message> msgs = loop.messages();
        assertEquals(4, msgs.size());
        assertEquals(Message.Role.TOOL, msgs.get(2).role);
        assertTrue("回给模型的应是「不存在或已停用」提示",
                msgs.get(2).content.contains("工具不存在或已停用: DbPostgresql"));
    }

    /** 有 toolCalls 但 finish_reason 非 tool_calls：工具必须执行（旧实现直接 break，且留下半轮残留） */
    @Test
    public void toolCallsWithNonToolFinish_executesTool() {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"hi\"}";
        llm.addTurnWithToolsAndFinish(Collections.singletonList(tc), null, "stop");
        llm.addTurn("处理完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("调用一下");
        assertEquals(1, ui.toolCalls.size());
        assertEquals("example", ui.toolCalls.get(0));
        // 0:user 1:assistant(tool_calls) 2:tool 3:assistant
        assertEquals(4, loop.messages().size());
        assertEquals(Message.Role.TOOL, loop.messages().get(2).role);
        assertEquals("处理完成", loop.messages().get(3).content);
    }

    /** 数据异常（无正文无思考无工具）→ 丢弃 + 原请求重试，第二次成功；不追加“继续”。 */
    @Test
    public void emptyReply_autoContinueThenSucceeds() {
        llm.addTurn("");
        llm.addTurn("好的");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(2, llm.requests.size()); // 首次 + 重试
        assertTrue("应有数据异常系统提示: " + ui.warnings,
                ui.warnings.stream().anyMatch(w -> w.contains("模型回复数据异常") && w.contains("1/2")));
        // 重试请求与首次完全一致，不追加“继续”、不显示额外用户消息
        List<Message> retryReq = llm.requests.get(1).messages;
        assertEquals(llm.requests.get(0).messages.size(), retryReq.size());
        for (int i = 0; i < retryReq.size(); i++) {
            assertEquals(llm.requests.get(0).messages.get(i).content, retryReq.get(i).content);
        }
        assertEquals(1, ui.userMessages.size());
        assertEquals("好的", loop.messages().get(1).content);
        assertEquals("空回复不得入历史", 2, loop.messages().size());
        for (Message m : loop.messages()) assertNotEquals("继续", m.content);
    }

    /** 连续 3 次数据异常（首次 + 2 次重试）→ 明确报错并结束，历史只有 user */
    @Test
    public void emptyReplyThreeTimes_reportsError() {
        llm.addTurn("");
        llm.addTurn("");
        llm.addTurn("");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(3, llm.requests.size()); // 首次 + 2 次继续重试
        assertTrue(ui.errors.stream().anyMatch(e -> e.contains("模型回复数据异常")));
        assertEquals(1, loop.messages().size()); // 只有 user
        // 每次重试都与首次请求一致：不追加“继续”等任何提醒
        for (int i = 1; i < llm.requests.size(); i++) {
            List<Message> req = llm.requests.get(i).messages;
            assertEquals(llm.requests.get(0).messages.size(), req.size());
            for (int j = 0; j < req.size(); j++) {
                assertEquals("第 " + i + " 次重试不得改写请求消息",
                        llm.requests.get(0).messages.get(j).content, req.get(j).content);
            }
        }
    }

    /** 仅思考无正文 → 同样算数据异常：丢弃并继续重试，2 次后明确报错 */
    @Test
    public void thinkingOnlyReply_autoContinueThenReportsError() {
        llm.addTurnWithTools(null, "", "只想了没写");
        llm.addTurnWithTools(null, "", "还是只想");
        llm.addTurnWithTools(null, "", "第三次");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(3, llm.requests.size());
        assertTrue("提示应说明仅有思考: " + ui.warnings,
                ui.warnings.stream().anyMatch(w -> w.contains("仅有思考")));
        assertTrue(ui.errors.stream().anyMatch(e -> e.contains("模型回复数据异常")));
        assertEquals(1, loop.messages().size());
    }

    /** 纯空白正文按空处理：不入历史、走数据异常重试 */
    @Test
    public void whitespaceReply_treatedAsAbnormal_notStored() {
        llm.addTurn("  \n\t");
        llm.addTurn("正常");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(2, llm.requests.size());
        assertEquals("正常", loop.messages().get(1).content);
        assertEquals(2, loop.messages().size());
    }

    /** 限流等瞬时错误不清零/不消耗「数据异常 2 次」额度：中间夹一次 429 仍可继续 */
    @Test
    public void rateLimitBetweenAbnormalReplies_doesNotConsumeQuota() {
        llm.addTurn("");                                        // 异常 1/2
        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurn("");                                        // 长重试成功，仍是异常 2/2
        llm.addTurn("完成");
        AgentLoop loop = newLoop();
        loop.retryPolicy = new RetryPolicy(10, 10, 60000);       // 测试短退避
        loop.runUserTurn("你好");
        assertEquals(4, llm.requests.size());
        assertTrue(ui.errors.isEmpty()); // 2 次额度用满前拿到有效回复
        assertTrue(ui.warnings.stream().anyMatch(w -> w.contains("2/2")));
        assertEquals("完成", loop.messages().get(1).content);
    }

    /** 有效工具调用回复会结束本次异常计数：后续新异常重新从 1/2 起算 */
    @Test
    public void validToolReply_resetsAbnormalQuota() {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"x\"}";
        llm.addTurn("");                                        // 异常 1/2
        llm.addTurnWithTools(Collections.singletonList(tc), null); // 有效回复（工具调用）
        llm.addTurn("");                                        // 新异常 1/2
        llm.addTurn("");                                        // 新异常 2/2
        llm.addTurn("完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("做");
        assertEquals(5, llm.requests.size());
        assertTrue(ui.errors.isEmpty());
        assertEquals("完成", loop.messages().get(loop.messages().size() - 1).content);
    }

    /** 灵豆限额（HTTP 200 error 载荷）：沿用同一套 2 次继续，但提示改为「灵豆达到限额」，
     *  不得显示「模型回复数据异常」，也不得进入 5 秒长重试。 */
    @Test
    public void quotaError_replacesDataAnomalyMessage() {
        for (int i = 0; i < 3; i++) {
            llm.addTurnQuota("RateLimitError", "流量控制###灵豆达到限额，请稍后再试");
        }
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(3, llm.requests.size()); // 首次 + 2 次继续
        assertEquals(2, ui.warnings.size());  // 1/2、2/2 各一条额度提示
        for (String w : ui.warnings) {
            assertEquals("灵豆达到限额", w);
            assertFalse("不得显示数据异常: " + w, w.contains("模型回复数据异常"));
        }
        assertEquals(1, ui.errors.size());
        assertEquals("灵豆达到限额", ui.errors.get(0));
        assertTrue("灵豆限额不得进入 5 秒长重试: " + ui.retryProgress, ui.retryProgress.isEmpty());
        assertEquals("空回复不得入历史", 1, loop.messages().size());
        // 重试原请求：不追加“继续”或额度提示
        for (int i = 1; i < llm.requests.size(); i++) {
            List<Message> req = llm.requests.get(i).messages;
            assertEquals(llm.requests.get(0).messages.size(), req.size());
            for (int j = 0; j < req.size(); j++) {
                assertEquals(llm.requests.get(0).messages.get(j).content, req.get(j).content);
            }
        }
        for (Message m : loop.messages()) assertNotEquals("继续", m.content);
    }

    /** 灵豆限额后第二次正常回复：只提示一次额度，随即成功并入历史 */
    @Test
    public void quotaError_thenSuccess() {
        llm.addTurnQuota("RateLimitError", "流量控制###灵豆达到限额");
        llm.addTurn("好的");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(2, llm.requests.size());
        assertEquals(1, ui.warnings.size());
        assertEquals("灵豆达到限额", ui.warnings.get(0));
        assertTrue(ui.errors.isEmpty());
        assertEquals("好的", loop.messages().get(1).content);
    }

    /** 仅 code 匹配、message 不含关键词：仍按原数据异常提示（灵豆识别边界） */
    @Test
    public void nonQuotaError_keepsDataAnomalyMessage() {
        llm.addTurnQuota("RateLimitError", "请求过于频繁");
        llm.addTurn("好的");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(1, ui.warnings.size());
        assertTrue("应保持原数据异常提示: " + ui.warnings.get(0),
                ui.warnings.get(0).contains("模型回复数据异常"));
        assertTrue(ui.errors.isEmpty());
        assertEquals("好的", loop.messages().get(1).content);
    }

    /** 非中断异常退出（如 UI 回调抛 RuntimeException）也不得留下半轮 toolCalls。
     *  两个工具调用：第一条结果入历史后回调抛异常 → 第二条永远拿不到 TOOL 消息，
     *  历史残留「assistant 带 2 个 toolCalls、只有 1 条 TOOL」——旧实现只在 interrupted 时清洗，
     *  这份半轮会带进下一次请求（400）。 */
    @Test
    public void exceptionExit_leavesNoToolCallsResidue() {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"x\"}";
        ToolCall tc2 = new ToolCall();
        tc2.id = "c2";
        tc2.name = "example";
        tc2.arguments = "{\"text\":\"y\"}";
        llm.addTurnWithTools(Arrays.asList(tc, tc2), null);
        RecordingUi throwing = new RecordingUi() {
            @Override public synchronized void onToolResult(String name, ToolResult result) {
                throw new RuntimeException("boom");
            }
        };
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                throwing, null, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.runUserTurn("任务");
        for (Message m : loop.messages()) {
            assertTrue("残留 toolCalls: " + m.role, m.toolCalls == null || m.toolCalls.isEmpty());
        }
        assertTrue(throwing.errors.stream().anyMatch(e -> e.contains("异常")));
    }

    /** 可中断等待：停止标志为真时，不响应中断的 future 也必须在轮询片内返回 null */
    @Test
    public void awaitToolResult_stopped_returnsNullQuickly() throws Exception {
        java.util.concurrent.FutureTask<ToolResult> never =
                new java.util.concurrent.FutureTask<ToolResult>(
                        () -> ToolResult.success("x")); // 永不 run
        long start = System.currentTimeMillis();
        ToolResult r = Interruptible.await(never, () -> true, 50);
        assertNull(r);
        assertTrue(System.currentTimeMillis() - start < 1000);
    }

    /** 可中断等待：正常完成原样返回 */
    @Test
    public void awaitToolResult_completed_returnsResult() throws Exception {
        java.util.concurrent.FutureTask<ToolResult> ft =
                new java.util.concurrent.FutureTask<ToolResult>(
                        () -> ToolResult.success("ok"));
        ft.run();
        assertEquals("ok", Interruptible.await(ft, () -> false, 50).output);
    }

    /** 可中断等待：Future 正常完成但结果为 null 时兜底为错误结果，不得被当成「已停止」 */
    @Test
    public void awaitToolResult_nullResult_returnsErrorNotStopped() throws Exception {
        java.util.concurrent.FutureTask<ToolResult> ft =
                new java.util.concurrent.FutureTask<ToolResult>(
                        () -> null);
        ft.run();
        ToolResult r = Interruptible.await(ft, () -> false, 50);
        assertNotNull("null 只应保留给已停止/已取消：", r);
        assertFalse(r.ok);
        assertEquals("工具执行失败", r.output);
    }

    /** 中断时未完成工具补发「已取消」结果行（聊天区不留无结果的工具行） */
    @Test
    public void interruptDuringTools_emitsCancelledResult() throws Exception {
        ToolCall tc = new ToolCall();
        tc.id = "c1";
        tc.name = "blocker";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        AgentLoop loop = newLoop();
        BlockingTool blocker = new BlockingTool();
        registry.register(blocker);
        Thread t = new Thread(() -> loop.runUserTurn("任务"));
        t.start();
        assertTrue(blocker.entered.await(5, TimeUnit.SECONDS));
        loop.interrupt();
        t.join(5000);
        assertFalse(t.isAlive());
        assertTrue("应补发已取消结果: " + ui.toolResults,
                ui.toolResults.contains("blocker"));
        // 契约：只补 1 行，且是「已取消」错误行（不是工具成功行）；历史不留未配对的 TOOL 消息
        assertEquals(1, ui.toolResults.size());
        ToolResult cancelled = ui.toolResultObjects.get(0);
        assertFalse("应为错误行: " + cancelled.output, cancelled.ok);
        assertTrue("应含「已取消」: " + cancelled.output, cancelled.output.contains("已取消"));
        for (Message m : loop.messages()) {
            assertNotEquals("历史不应有 TOOL 消息: " + m.content,
                    Message.Role.TOOL, m.role);
        }
    }

    /** 异常 message 为 null 时用类名，不出现「异常: null」 */
    @Test
    public void errorText_nullMessage_usesClassName() {
        assertEquals("异常: NullPointerException",
                AgentLoop.errorText("异常: ", new NullPointerException()));
        assertEquals("异常: boom", AgentLoop.errorText("异常: ", new RuntimeException("boom")));
        assertEquals("工具执行异常: IllegalStateException",
                AgentLoop.errorText("工具执行异常: ", new IllegalStateException()));
    }
}
