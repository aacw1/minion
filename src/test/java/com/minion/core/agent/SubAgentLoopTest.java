package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.SessionScopedLlmClient;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.UsageTracker;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class SubAgentLoopTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void subAgent_runsOwnLoop_returnsFinalText() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        // 子 agent 无 task 工具
        assertNull(registry.get("task"));
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();

        // 子 agent 内部：工具调用一轮（带 thinking）→ 总结
        ToolCall tc = new ToolCall();
        tc.id = "s1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"子任务\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null, "子agent思考");
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui, null, 1);
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        // 子 agent 请求 = [system, user(任务描述)]
        assertEquals(Message.Role.SYSTEM, llm.lastRequestMessages.get(0).role);
        assertTrue(llm.lastRequestMessages.get(1).content.contains("调研一下"));
        // tool 结果已进入子 agent 自己的消息
        assertTrue(ui.subToolCalls.contains("1:example"));
        // 思考/正文增量必须走子代理通道（编号透传；回归到主通道 onThinking/onContent 时本断言必红）
        assertTrue("子代理思考须走子代理通道: " + ui.subThinking,
                ui.subThinking.contains("子agent思考"));
        assertTrue("子代理正文须走子代理通道: " + ui.subDeltas,
                ui.subDeltas.contains("子任务结果：完成"));
        // Fix Round 1：START 收敛为仅 AgentLoop 派发路径单发——直构 SubAgentLoop（本用例）不再发，
        // 否则真实 GUI 会被派发点与 run() 各发一次渲染成两行开始行
        assertTrue("直构路径不应发 START（由 AgentLoop 派发时统一发）: " + ui.subStarts,
                ui.subStarts.isEmpty());
        assertTrue("完成事件带编号: " + ui.subDones, ui.subDones.contains("1:子任务结果：完成"));
        // 事件走子代理通道；主通道零调用（未串台，含主代理思考/正文通道）
        assertTrue("主通道零调用", ui.toolCalls.isEmpty() && ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
        // C1 契约：第二轮请求中，tool 消息前必须有含对应 tool_call_id 的 assistant tool_calls 消息
        List<Message> round2 = llm.requests.get(1).messages;
        assertEquals(4, round2.size());
        assertEquals(Message.Role.ASSISTANT, round2.get(2).role);
        assertNotNull(round2.get(2).toolCalls);
        assertEquals("s1", round2.get(2).toolCalls.get(0).id);
        assertEquals(Message.Role.TOOL, round2.get(3).role);
        // M3 契约：子 agent 与主循环一致，reasoningContent 必须原样回传（思考模式 + 工具调用否则 400）
        assertEquals("子agent思考", round2.get(2).reasoningContent);
        assertTrue(round2.get(2).toApiJson().has("reasoning_content"));
        assertEquals("子agent思考", round2.get(2).toApiJson().get("reasoning_content").getAsString());
    }

    /** v2：可压量不足 → 暂缓（不调压缩 LLM）+ 子代理全程只提示一次；危险区（≥85%×max）仍强制压缩 */
    @Test
    public void compressLowYield_skipsWithoutLlmAndWarnsOnce() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        ContextManager cm = new ContextManager(1200, llm, 0); // 阈值 828、门槛 60、预算 240、危险区 1020
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.contextManager = cm;
        Message pin = Message.user(ascii(3000)); // 750 token
        pin.pinned = true;
        sub.messages().add(pin);
        for (int i = 0; i < 30; i++) sub.messages().add(Message.user(i < 9 ? "x" : "问" + (i % 10)));
        assertTrue("场景前提：超阈值", cm.shouldCompress(sub.messages()));
        assertFalse("场景前提：可压量不足门槛", cm.worthCompressing(sub.messages()));
        ToolCall tc = new ToolCall();
        tc.id = "t1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"hi\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("子任务完成");
        assertEquals("子任务完成", sub.run());
        assertTrue("可压量不足 → 不调压缩 LLM: " + llm.completeChatRequests,
                llm.completeChatRequests.isEmpty());
        assertEquals("「暂缓」提示全程只一次: " + ui.subNotices,
                1, ui.subNotices.stream().filter(n -> n.contains("自动压缩暂缓")).count());
    }

    /** v2 核心防回归（与主代理同构）：子代理压缩后仍超阈值（保底组自身超预算）之后，任务推进
     *  （新工具轮）使被保底保留的大组滑出保留区、可压量恢复 → 全程**能再次压缩**，且
     *  「压缩后上下文仍占」提示走同一分支但已被去重（子代理全程一次，不阻塞压缩）。
     *
     *  构造（max=50：阈值 34.5、保留预算 10、门槛 2.5、危险区 42.5）：
     *  - 8 组历史消息（48 token）+ 预置大 user 消息 240 字符 = 64 token（最新组，首压保底保留）；
     *  - 首压只能压掉 8 组历史（48）→ 压后 ≈ 34(sys) + 8(task) + 17(摘要) + 64 = 123 ≥ 阈值
     *    → 首次「仍占」并置去重标记；
     *  - 脚本 1 轮工具（example 回显 60 字符 ≈ 45 token 组）：工具组成新保底组，大 user 组滑出保留区
     *    → 第二次压缩压掉该 64 token 大组（压后 ≈ 103 仍 ≥ 阈值）→ 同一「仍占」分支已去重；
     *  - 收尾「子任务完成」：run() 正常返回，未被卡死。
     *  说明：只放 1 轮工具、且工具组偏大（同主代理用例）——否则第 3 次压缩的保留组撑不过阈值，
     *  「仍占」去重分支不会真正被走到。 */
    @Test
    public void compressAfterStillOver_nextToolRoundCompressesAgain() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】子代理历史";
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        ContextManager cm = new ContextManager(50, llm, 0);
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.contextManager = cm;
        sub.retryPolicy = new RetryPolicy(10, 10, 60000);
        for (int i = 0; i < 4; i++) { // 8 组历史 = 48 token
            sub.messages().add(Message.user("历史" + i));
            sub.messages().add(Message.assistant("回复" + i));
        }
        sub.messages().add(Message.user(ascii(240))); // 大 user 消息（64 token，最新组 → 保底保留）
        assertTrue("场景前提：超阈值且已进危险区", cm.shouldCompress(sub.messages()));
        assertEquals("场景前提：首压可压量 = 8 组历史 48 token（大 user 组保底保留）",
                48L, cm.compressibleTokens(sub.messages()));
        ToolCall tc = new ToolCall();
        tc.id = "g1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"" + ascii(60) + "\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("子任务完成");

        String result = sub.run();
        assertTrue("压后仍超硬闸应返回子代理失败: " + result, result.startsWith("子代理失败"));
        assertEquals("压后仍超硬闸，只应发出一次压缩请求", 1, llm.completeChatRequests.size());
        assertFalse("首次压缩不得压掉被保底保留的大 user 组（否则「仍占」不成立）",
                llm.completeChatRequests.get(0).contains(ascii(240)));
        assertEquals("「仍占」提示全程只一次: " + ui.subNotices,
                1, ui.subNotices.stream().filter(n -> n.contains("压缩后上下文仍占")).count());
        assertEquals("压后仍超阈值，不得谎报「降低至」: " + ui.subNotices,
                0, ui.subNotices.stream().filter(n -> n.contains("降低至")).count());
    }

    /** ascii 辅助 */
    private static String ascii(int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append('x');
        return sb.toString();
    }

    /** v2：危险区（≥85%×max）→ 可压量不足门槛也强制压缩一次（保命） */
    @Test
    public void compressForceZone_compressesDespiteLowYield() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        ContextManager cm = new ContextManager(1200, llm, 0); // 危险区 1020
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.contextManager = cm;
        Message pin = Message.user(ascii(3000)); // 750 + 4 开销 = 754 token（不进原子组）
        pin.pinned = true;
        sub.messages().add(pin);
        // 实测 token 口径（每消息 +4）：9 条「x」+19 个填充字符 = 9 token、21 条「问N?」+16 个填充字符 = 10 token，
        // 合计 291；system+任务提示 42、pin 754 → estimate 1087 ≈ 91%（阈值 828、危险区 1020、硬闸 1140）：
        // 落在 [85%,95%) 危险区内且不触硬闸。保留区预算 0.2001×max = 240 只容最近 24 组（237）→ 可压量 54 token
        // （恰为最旧 6 个 9-token 组），既 > 0 又 < 门槛 60，危险区强制压缩才真正有内容可压。
        // 旧版每组 5/6 token（合计 171）在新预算 240 下会全部落进保留区 → 可压量 0、「强制压缩一次」无法成立，
        // 故按实测 token 口径补填充字符把总量拉回区间（阈值/预算/断言语义不变）。
        // pin 取 3000 字符（旧值 4000 → estimate 1337 ≈ 111%，越过硬闸 1140）：本用例只测「危险区 + 低收益」，
        // 估值落在 85%~95% 区间才贴合场景，故按实测收窄。
        for (int i = 0; i < 30; i++) {
            sub.messages().add(Message.user(i < 9 ? "x" + ascii(19) : "问" + (i % 10) + "?" + ascii(16)));
        }
        assertTrue("场景前提：可压量不足但进危险区",
                cm.worthCompressing(sub.messages()) && cm.compressibleTokens(sub.messages()) < 60
                        && cm.compressibleTokens(sub.messages()) > 0);
        llm.addTurn("子任务完成");
        assertEquals("子任务完成", sub.run());
        assertEquals("危险区强制压缩一次", 1, llm.completeChatRequests.size());
        // 本场景压后 estimate ≈1086（≈90%）仍 ≥ 阈值 828 → 命中 v2 事后分支：文案逐字锁定 + 全程只提示一次（不阻塞）
        assertTrue("压后仍超阈值应提示 v2 文案（逐字）: " + ui.subNotices,
                ui.subNotices.stream()
                        .filter(n -> n.matches("压缩后上下文仍占 \\d+%（大输出占满保留区）；有新内容可压时自动重试"))
                        .count() == 1);
    }

    /** I4-① 构造 AgentLoop 后 task 工具自动注册 */
    @Test
    public void agentLoop_autoRegistersTaskTool() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(), null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        assertNotNull(loop);
        assertNotNull(registry.get("task"));
        assertEquals("task", registry.get("task").name());
    }

    /** I4-②③ 生产装配链端到端：构造自动注册 → 默认 runner → buildSystemPrompt → SubAgentLoop → 结果回注主会话 */
    @Test
    public void taskTool_endToEnd_defaultRunner() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 10;
        // 主 agent 出 task 调用牌 → 默认 runner 派发子 agent（子 agent 消费第 2 张牌）
        ToolCall tc = new ToolCall();
        tc.id = "t1";
        tc.name = "task";
        tc.arguments = "{\"description\":\"子任务甲\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("子任务甲完成");
        llm.addTurn("总结");
        loop.runUserTurn("派发");

        // 0:user 1:assistant(tool_calls) 2:tool(子agent结果) 3:assistant(最终)
        List<Message> msgs = loop.messages();
        assertEquals(4, msgs.size());
        assertEquals(Message.Role.TOOL, msgs.get(2).role);
        assertTrue(msgs.get(2).content.contains("子任务甲完成"));
        assertEquals("总结", msgs.get(3).content);

        // 请求序列：0=主agent第1轮（含 task schema），1=子agent（不含 task），2=主agent第2轮
        assertEquals(3, llm.requests.size());
        assertTrue(llm.requests.get(0).tools.stream()
                .anyMatch(t -> "task".equals(t.getAsJsonObject("function").get("name").getAsString())));
        assertTrue(llm.requests.get(1).tools.stream()
                .noneMatch(t -> "task".equals(t.getAsJsonObject("function").get("name").getAsString())));
        assertTrue(llm.requests.get(1).tools.stream()
                .anyMatch(t -> "example".equals(t.getAsJsonObject("function").get("name").getAsString())));
        // 子 agent 请求 = [system, user(任务描述)]，system 包含任务说明
        assertEquals(2, llm.requests.get(1).messages.size());
        assertTrue(llm.requests.get(1).messages.get(1).content.contains("子任务甲"));
        // Fix Round 1：START 恰 1 条且文本为派发描述（不带「任务: 」前缀）——收敛双发后锁死单发不回归
        assertEquals(Collections.singletonList("1:子任务甲"), ui.subStarts);
    }

    /** I4-④ 子 agent 内 task 调用被防御拦截：错误 tool 结果，不派发嵌套子 agent */
    @Test
    public void subAgent_rejectsTaskToolCall() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        class CapturingUi extends RecordingUi {
            final List<com.minion.core.tools.ToolResult> results = new ArrayList<com.minion.core.tools.ToolResult>();
            @Override public synchronized void onSubAgentToolResult(int no, String name,
                                                                    com.minion.core.tools.ToolResult result) {
                super.onSubAgentToolResult(no, name, result);
                results.add(result);
            }
        }
        CapturingUi ui = new CapturingUi();
        // 构造 AgentLoop 让 registry 真实含 task（生产中即此状态）
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 10;

        ToolCall tc = new ToolCall();
        tc.id = "s1";
        tc.name = "task";
        tc.arguments = "{\"description\":\"再派发\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("只做了自己的事");
        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(), llm, registry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), ui, null, 1);
        assertEquals("只做了自己的事", sub.run());
        // 防御拦截：task 调用作为错误 tool 结果回传（子代理通道）
        assertTrue(ui.subToolResults.contains("1:task"));
        com.minion.core.tools.ToolResult err = ui.results.get(0);
        assertFalse(err.ok);
        assertTrue(err.output.contains("task"));
        // 未派发嵌套子 agent：请求仅 2 次（工具轮 + 总结轮），无第三次派发请求
        assertEquals(2, llm.requests.size());
        assertTrue("主通道零调用", ui.toolCalls.isEmpty() && ui.errors.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    @Test
    public void subAgent_loopStopsWhenNoMoreTools() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        llm.addTurn("直接回答");
        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(), llm, registry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi());
        assertEquals("直接回答", sub.run());
    }

    @Test
    public void taskTool_dispatches() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.setSubAgentRunner(args ->
                new SubAgentLoop("sys", args.get("description").getAsString(),
                        tmp.getRoot().getPath(), llm, registry, confirm, ui).run());

        com.minion.core.tools.TaskTool task = new com.minion.core.tools.TaskTool(loop);
        llm.addTurn("子agent结果");
        JsonObject args = JsonParser.parseString("{\"description\":\"完成子任务\"}").getAsJsonObject();
        com.minion.core.tools.ToolResult r = task.execute(args);
        assertTrue(r.ok);
        assertEquals("子agent结果", r.output);
    }

    /** 子 agent 工具集剔除 AskUserQuestion（防嵌套挂起）；违规调用返回错误不挂起 */
    @Test
    public void subAgent_excludesAskUserQuestionTool() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        registry.register(new com.minion.core.tools.AskUserQuestionTool(new RecordingUi()));
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();

        com.minion.core.llm.ToolCall tc = new com.minion.core.llm.ToolCall();
        tc.id = "s1";
        tc.name = "AskUserQuestion";
        tc.arguments = "{\"question\":\"问？\"}";
        llm.addTurnWithTools(java.util.Collections.singletonList(tc), null);
        llm.addTurn("子任务完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui, null, 1);
        sub.run();
        // schema 已剔除（模型不可见）
        for (com.google.gson.JsonObject s : llm.requests.get(0).tools) {
            String name = s.getAsJsonObject("function").get("name").getAsString();
            assertFalse("子 agent 不得暴露 AskUserQuestion", "AskUserQuestion".equals(name));
        }
        // 防御：即使模型违规调用，也返回错误、不挂起（子代理通道）
        assertTrue(ui.subToolResults.contains("1:AskUserQuestion"));
        assertTrue(ui.asksStarted.isEmpty());
        assertTrue("主通道零调用", ui.toolCalls.isEmpty() && ui.errors.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 工具集剔除 Skill（防正文注入主会话）；违规调用返回错误 */
    @Test
    public void subAgent_excludesSkillTool() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();
        // 构造 AgentLoop 让 registry 真实含 Skill（生产中即此状态）
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));

        com.minion.core.llm.ToolCall tc = new com.minion.core.llm.ToolCall();
        tc.id = "s1";
        tc.name = "Skill";
        tc.arguments = "{\"name\":\"brainstorming\"}";
        llm.addTurnWithTools(java.util.Collections.singletonList(tc), null);
        llm.addTurn("子任务完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui, null, 1);
        sub.run();
        // schema 已剔除（模型不可见）
        for (com.google.gson.JsonObject s : llm.requests.get(0).tools) {
            String name = s.getAsJsonObject("function").get("name").getAsString();
            assertFalse("子 agent 不得暴露 Skill", "Skill".equals(name));
        }
        // 防御：即使模型违规调用，也返回错误、不注入主会话（子代理通道）
        assertTrue(ui.subToolResults.contains("1:Skill"));
        for (com.minion.core.llm.Message m : loop.messages()) {
            assertFalse("技能正文不得注入主会话", m.pinned);
        }
        assertTrue("主通道零调用", ui.toolCalls.isEmpty() && ui.errors.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 不得写主会话共享的 TodoList：schema 剔除，违规调用返回错误，主进度不被覆盖/清空。 */
    @Test
    public void subAgent_excludesTodoWrite_doesNotTouchMainTodos() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.session().todos.replace(Collections.singletonList(new TodoList.TodoItem("主任务", true)));

        com.minion.core.llm.ToolCall tc = new com.minion.core.llm.ToolCall();
        tc.id = "s1";
        tc.name = "TodoWrite";
        tc.arguments = "{\"action\":\"update\",\"items\":[]}";
        llm.addTurnWithTools(java.util.Collections.singletonList(tc), null);
        llm.addTurn("子任务完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui, null, 1);
        sub.run();
        for (com.google.gson.JsonObject s : llm.requests.get(0).tools) {
            String name = s.getAsJsonObject("function").get("name").getAsString();
            assertFalse("子 agent 不得暴露 TodoWrite", "TodoWrite".equals(name));
        }
        assertTrue(ui.subToolResults.contains("1:TodoWrite"));
        assertEquals("主任务清单不得被子代理清空/覆盖", 1, loop.session().todos.items.size());
        assertEquals("主任务", loop.session().todos.items.get(0).text);
        assertFalse(loop.session().todos.isDismissed());
    }

    /**
     * 回归：模型热切换后子 agent 必须与主 agent 用同一客户端。
     * 根因——默认 subAgentRunner 的 lambda 写在构造器内，简单名 llm 捕获的是构造器形参
     * （旧客户端引用）而非可变字段 this.llm，导致 setLlm 切模型后主 agent 用新模型、
     * 子 agent 仍用旧模型（实际事故：切 qwen 后子 agent 继续烧 deepseek 额度，402 余额不足）。
     */
    @Test
    public void subAgent_usesLlmClient_afterSetLlm() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient oldLlm = new FakeLlmClient();  // 会话创建时的模型（事故中的 deepseek）
        FakeLlmClient newLlm = new FakeLlmClient();  // setLlm 切换后的模型（事故中的 qwen）
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();
        AgentLoop loop = new AgentLoop(oldLlm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 10;
        loop.setLlm(newLlm); // 模拟设置窗切换模型（SessionManager.applyModelChanged 同路径）

        ToolCall tc = new ToolCall();
        tc.id = "t1";
        tc.name = "task";
        tc.arguments = "{\"description\":\"派发子任务\"}";
        // 切换后主 agent 用 newLlm：第 1 轮发 task → 子 agent 一轮 → 第 2 轮总结
        newLlm.addTurnWithTools(Collections.singletonList(tc), null);
        newLlm.addTurn("子agent结果");
        newLlm.addTurn("主agent总结");
        oldLlm.addTurn("旧模型回答"); // 旧客户端的牌：仅 bug 版本会被子 agent 取走

        loop.runUserTurn("派发");

        assertTrue("子 agent 请求必须出现在切换后的客户端上（system + user(任务) 形态）",
                newLlm.requests.stream().anyMatch(r -> r.messages.size() == 2
                        && r.messages.get(0).role == Message.Role.SYSTEM
                        && r.messages.get(1).content.contains("派发子任务")));
        assertEquals("旧模型客户端不得再收到任何请求（子 agent 尤其不行），实际 "
                + oldLlm.requests.size() + " 次", 0, oldLlm.requests.size());
    }

    /** 子 agent 429 长重试：先 429 后成功，进入重试提示一条走子代理通道，成功后静默恢复，与主循环一致 */
    @Test
    public void subAgent_rateLimit_retryThenSuccess() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        FakeConfirmUi confirmUi = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        ConfirmGate confirm = new ConfirmGate(config, confirmUi);
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 60000); // 测试短退避
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        // 进入重试只提示一条 notice（恢复静默；长重试不逐次刷屏）
        assertTrue("仅一条进入重试提示: " + ui.subNotices,
                ui.subNotices.size() == 1 && ui.subNotices.get(0).contains("自动重试"));
        assertTrue("重试提示不是失败终态: " + ui.subFails, ui.subFails.isEmpty());
        assertEquals("重试成功后只发一次完成事件", 1, ui.subDones.size());
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty() && ui.toolCalls.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 429 持续失败：超总时长后总结停止，不无限重试 */
    @Test
    public void subAgent_rateLimit_exhausted_stopsWithSummary() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 20, 50); // 快速耗尽
        long start = System.currentTimeMillis();
        String result = sub.run();
        assertTrue("应在数百毫秒内停止", System.currentTimeMillis() - start < 5000);
        assertTrue(result.contains("失败"));
        // 第 0 条=进入重试提示，第 1 条=耗尽提示
        assertEquals(2, ui.subNotices.size());
        assertTrue(ui.subNotices.get(1).contains("重试了"));
        assertTrue(ui.subNotices.get(1).contains("仍失败"));
        assertTrue(llm.requests.size() >= 2 && llm.requests.size() <= 5);
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 429 长重试中遇永久性网络错误（retryable=false，DNS 解析失败）：退出重试并终止 */
    @Test
    public void subAgent_rateLimit_thenPermanentNetwork_resetsRetryProgress() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurnThrow(new LlmException(LlmException.Type.NETWORK,
                "网络错误: no-host.invalid（域名无法解析，请检查设置中的 API 地址）", false));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 20, 60000);
        String result = sub.run();
        // 永久性网络错误：不继续退避，立即失败返回，错误文案准确（非"429 重试超时"）
        assertTrue(result.contains("失败"));
        assertTrue(result.contains("域名无法解析"));
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        // 进入重试 1 条 + 永久失败 1 条；不进主通道、不残留重试态
        assertEquals(2, ui.subNotices.size());
        assertTrue(ui.subNotices.get(1).contains("域名无法解析"));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 网络超时：进入长重试，成功后静默恢复（与主循环一致） */
    @Test
    public void subAgent_networkTimeout_retryThenSuccess() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.TIMEOUT, "请求超时：60 秒内未收到模型输出", true));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 60000);
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        assertEquals(2, llm.requests.size());
        assertTrue(ui.subNotices.get(0).contains("网络超时"));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 零增量闸门：已吐字后网络掉断 → 不重试 */
    @Test
    public void subAgent_partialOutputThenNetwork_noRetry() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnPartialThenThrow("半截正文",
                new LlmException(LlmException.Type.NETWORK, "网络错误: Connection reset", true));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 60000);
        sub.run();
        assertEquals(1, llm.requests.size());
        assertTrue(ui.subNotices.stream().noneMatch(n -> n.contains("自动重试")));
        assertEquals(1, ui.subNotices.size());
        assertTrue("已吐出的半截正文须走子代理正文通道: " + ui.subDeltas,
                ui.subDeltas.contains("半截正文"));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 网络类耗尽：总结文案用中文标签前缀 */
    @Test
    public void subAgent_networkTimeout_exhausted_usesLabel() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.TIMEOUT, "请求超时", true));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 50);
        String result = sub.run();
        assertEquals(2, ui.subNotices.size());
        assertTrue(ui.subNotices.get(1).startsWith("网络超时 重试了"));
        assertTrue(result.contains("网络超时"));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 429 重试成功但流中断（onError 回调）：错误已在回调提示（子代理通道末条即失败原因），主通道无重试进度 */
    @Test
    public void subAgent_rateLimit_thenStreamError_noFalseRecovery() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true));
        llm.addTurnError("连接中断"); // 重试请求：streamChat 正常返回但 handler 走 onError 回调

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 60000); // 测试短退避
        String result = sub.run();
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次重试
        // 成功路径静默恢复（主通道无警告/错误/重试进度事件），onError 回调已把错误发到子代理通道；
        // Task 6 起该流中断且无正文 → 视为空报告按失败返回（不得按成功返回、不得发 DONE）
        assertTrue("已提示连接中断: " + ui.subNotices,
                ui.subNotices.stream().anyMatch(n -> n.contains("连接中断")));
        assertTrue("空报告应报失败: " + result, result.startsWith("子代理失败"));
        assertTrue("不得发 DONE: " + ui.subDones, ui.subDones.isEmpty());
        assertTrue("主通道零调用", ui.warnings.isEmpty() && ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 500 服务端报错：进长重试，成功后静默恢复（与主循环一致） */
    @Test
    public void subAgent_serverError500_retryThenSuccess() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(LlmException.of(500, "{\"error\":\"internal\"}"));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 60000); // 测试短固定间隔
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        assertEquals(2, llm.requests.size());
        assertTrue(ui.subNotices.size() == 1);
        assertTrue(ui.subNotices.get(0).contains("500"));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty() && ui.warnings.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 503 服务不可用：500 类纳入长重试（与主循环一致），成功后静默恢复 */
    @Test
    public void subAgent_serverError503_longRetried() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(LlmException.of(503, "unavailable"));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 60000);
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次长重试
        assertTrue(ui.subNotices.size() == 1);
        assertTrue(ui.subNotices.get(0).contains("503"));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty() && ui.warnings.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 2026-12-22：HTTP 200 SSE 服务异常（命中约定关键词）子代理同样走 LONG 长重试，成功后静默恢复 */
    @Test
    public void subAgent_serverResponse200_retryThenSuccess() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        String raw = "{\"error\":{\"code\":\"UnavailableError\",\"message\":\"连接API网关错误\",\"type\":\"server_error\"}}";
        llm.addTurnThrow(new LlmException(LlmException.Type.SERVER_ERROR,
                "服务异常: 连接API网关错误", true, 0, raw));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 1234, 60000); // LONG 用可辨认值
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        assertEquals(2, llm.requests.size()); // 原始请求 + 1 次长重试
        assertEquals(1, ui.subNotices.size());
        assertTrue("子代理进入重试提示应使用「服务异常」标签: " + ui.subNotices,
                ui.subNotices.get(0).contains("服务异常"));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty() && ui.warnings.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 服务异常耗尽：子代理最终提示与返回文本均应附原始报文 */
    @Test
    public void subAgent_serverResponse200_exhausted_includesRawPayload() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        String raw = "{\"error\":{\"code\":\"ServiceUnavailableError\","
                + "\"message\":\"当前模型服务拥挤，响应超时，请稍后再试!\",\"type\":\"server_error\"}}";
        llm.addTurnThrow(new LlmException(LlmException.Type.SERVER_ERROR,
                "服务异常: 当前模型服务拥挤，响应超时，请稍后再试!", true, 0, raw));

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 20, 50);
        String result = sub.run();
        assertEquals(2, ui.subNotices.size()); // 进入重试提示 + 耗尽提示
        assertTrue(ui.subNotices.get(1).startsWith("服务异常 重试了"));
        assertTrue("子代理耗尽提示应附原始报文: " + ui.subNotices.get(1),
                ui.subNotices.get(1).contains(raw));
        assertTrue(result.startsWith("子代理失败"));
        assertTrue("子代理返回文本应附原始报文: " + result, result.contains(raw));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    /** 子 agent 重试循环内错误码切换（429 → 502）：只发首条进入提示，重试最终成功 */
    @Test
    public void subAgent_retry_codeSwitches_suffixFollowsLatestError() throws Exception {
        com.minion.core.config.Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config,
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        llm.addTurnThrow(LlmException.of(429, null));
        llm.addTurnThrow(LlmException.of(429, null));
        llm.addTurnThrow(LlmException.of(502, "{\"message\":\"bad gateway\"}"));
        llm.addTurn("子任务结果：完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下",
                tmp.getRoot().getPath(), llm, registry, confirm, ui);
        sub.retryPolicy = new RetryPolicy(10, 10, 60000);
        String result = sub.run();
        assertEquals("子任务结果：完成", result);
        // 请求序列：原始 429 → 重试1 429 → 重试2 502 → 重试3 成功（FakeLlmClient 每 streamChat 消耗一回合）
        assertEquals(4, llm.requests.size());
        // 只发首条进入提示；"最近错误标签"由耗尽用例覆盖
        assertEquals(1, ui.subNotices.size());
        assertTrue(ui.subNotices.get(0).contains("429"));
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty()
                && ui.thinking.isEmpty() && ui.contentParts.isEmpty());
    }

    // ===== 报告落盘（设计 2026-09-13：先落盘再返回摘要+路径，主代理不再重复落盘）=====

    /** 报告落盘：返回文本 = 全文 + 落盘路径；文件名含编号；文件内容 = 报告全文 */
    @Test
    public void report_dumpedWithNumberedFile() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        llm.addTurn("调研结论：ok");

        java.nio.file.Path reportDir = tmp.newFolder("tmp-session").toPath();
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, reportDir.toString(), 3);
        String result = sub.run();

        assertTrue("返回应含完整正文", result.startsWith("调研结论：ok"));
        assertTrue("返回应含落盘说明与绝对路径", result.contains("完整报告已落盘："));
        java.util.List<java.nio.file.Path> files = new java.util.ArrayList<java.nio.file.Path>();
        try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.list(reportDir)) {
            s.forEach(files::add);
        }
        assertEquals(1, files.size());
        assertTrue("文件名含编号: " + files.get(0),
                files.get(0).getFileName().toString().startsWith("subagent-report-3-"));
        String dumped = new String(java.nio.file.Files.readAllBytes(files.get(0)),
                java.nio.charset.StandardCharsets.UTF_8);
        assertEquals("调研结论：ok", dumped);
        assertTrue("路径在返回文本中: " + result, result.contains(files.get(0).toAbsolutePath().toString()));
    }

    /** 超长报告：只返回前 8000 字符 + 「完整报告 N 字符已落盘」说明（主代理需要细节用 Read） */
    @Test
    public void report_longTruncatedTo8000WithPath() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 9000; i++) big.append('x');
        llm.addTurn(big.toString());

        java.nio.file.Path reportDir = tmp.newFolder("tmp-session").toPath();
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "长报告", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, reportDir.toString(), 1);
        String result = sub.run();

        assertTrue("头部 8000 字符保留", result.startsWith(big.substring(0, 8000)));
        assertFalse("第 8001 字符不应返回", result.startsWith(big.substring(0, 8001)));
        assertTrue("应说明完整长度: " + result.substring(7990, 8100),
                result.contains("完整报告 9000 字符已落盘："));
        assertEquals("活动面板收到未截断完整报告", 1, ui.subFullReports.size());
        assertEquals("1:" + big.toString(), ui.subFullReports.get(0));
        assertTrue("消息区仍使用带落盘路径的摘要",
                ui.subDones.get(0).contains("完整报告 9000 字符已落盘："));
    }

    /** 落盘失败（报告目录指向一个已存在的普通文件 → createDirectories 必失败）：
     *  降级返回全文 + 失败说明（成果不丢，不截断） */
    @Test
    public void report_dumpFailure_returnsFullReport() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        llm.addTurn("短报告");

        java.nio.file.Path notADir = tmp.newFile("not-a-dir").toPath();
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, notADir.toString(), 0);
        String result = sub.run();

        assertTrue(result.startsWith("短报告"));
        assertTrue("应说明落盘失败: " + result, result.contains("报告落盘失败"));
    }

    /** 未接线（reportDir=null，如旧构造器）：原样返回报告，不追加失败说明——旧构造器返回值语义不变 */
    @Test
    public void report_notWired_returnsPlainReport() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        llm.addTurn("短报告");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui); // 旧构造器
        assertEquals("短报告", sub.run());
    }

    /** 空报告不落盘（不产生空文件）；Task 6 起空报告按失败返回，不再按成功返回空串 */
    @Test
    public void report_empty_notDumped() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        llm.addTurn("");

        java.nio.file.Path reportDir = tmp.newFolder("tmp-session").toPath();
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, reportDir.toString(), 2);
        String result = sub.run();

        // 数据异常（空报告）自动继续 2 次仍空 → 失败返回；空报告不落盘
        assertEquals("子代理失败: 模型回复数据异常（连续 2 次无正文输出）", result);
        assertTrue("空报告不得发 DONE: " + ui.subDones, ui.subDones.isEmpty());
        try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.list(reportDir)) {
            assertFalse("空报告不得落盘", s.findAny().isPresent());
        }
    }

    /** 灵豆限额：子代理同样只换文案，仍按 2 次自动继续，失败返回「子代理失败: 灵豆达到限额」 */
    @Test
    public void quotaError_reportsQuotaText() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        // 脚本只放一轮：后续请求会重复最后一轮（FakeLlmClient 语义）→ 连续 3 次都是灵豆限额
        llm.addTurnQuota("RateLimitError", "流量控制###灵豆达到限额");

        java.nio.file.Path reportDir = tmp.newFolder("quota-session").toPath();
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, reportDir.toString(), 2);
        String result = sub.run();

        assertEquals("子代理失败: 灵豆达到限额", result);
        assertTrue("应提示灵豆限额: " + ui.subNotices,
                ui.subNotices.contains("灵豆达到限额"));
        assertTrue("限额不得发 DONE: " + ui.subDones, ui.subDones.isEmpty());
        assertEquals("限额失败必须显式进入失败终态", 1, ui.subFails.size());
        assertEquals("2:" + result, ui.subFails.get(0));
        assertEquals("首次 + 2 次继续", 3, llm.requests.size());
        try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.list(reportDir)) {
            assertFalse("失败不得落盘报告", s.findAny().isPresent());
        }
    }

    /** 中断路径不落盘：run 前已中断 → 中断文案、目录内无文件 */
    @Test
    public void report_interrupted_notDumped() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        java.nio.file.Path reportDir = tmp.newFolder("tmp-session").toPath();
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, reportDir.toString(), 1);
        String result;
        Thread.currentThread().interrupt(); // 模拟主循环 interrupt() 已取消该子代理
        try {
            result = sub.run();
        } finally {
            Thread.interrupted(); // 清理中断标志，避免污染后续测试（surefire 同线程复用）
        }
        assertTrue("中断文案: " + result, result.contains("已中断"));
        assertEquals("中断必须显式进入失败终态", 1, ui.subFails.size());
        assertEquals("1:子 agent 已中断", ui.subFails.get(0));
        try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.list(reportDir)) {
            assertFalse("中断不落盘", s.findAny().isPresent());
        }
    }

    // ===== 子代理上下文压缩（与主代理同策略；任务提示词 pinned 豁免）=====

    /** 超阈值自动压缩：任务提示词（pinned）保留、摘要置前、压缩指令为子代理定制版、提示走子代理通道 */
    @Test
    public void subAgent_compressesOverThreshold_withSubAgentPrompt() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】子代理历史";
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        llm.addTurn("压缩后继续完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "调研一下", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        // 子代理压缩器：同参数 + 子代理定制指令。max=200（阈值 138、保留区预算 0.2001×max = 40）：
        // system 34 + 任务提示词 9 + 12 轮小消息 144 = 187 ≥ 阈值 138 触发压缩；保留区预算 40 → 最近 6 组 36，
        // 压后 = 34 + 9 + 摘要 17 + 36 = 96 < 138 → 真能降到阈值下
        sub.contextManager = new com.minion.core.context.ContextManager(
                200, llm, 0, com.minion.core.context.ContextManager.SUB_AGENT_COMPRESS_SYSTEM);
        for (int i = 0; i < 12; i++) { // 12 组历史（保底 4 组：12 组中至少 8 组可压）
            sub.messages().add(Message.user("步骤" + i));
            sub.messages().add(Message.assistant("结论" + i));
        }

        String result = sub.run();

        assertEquals("压缩后继续完成", result);
        assertEquals("应发生一次压缩（压缩指令文案由 ContextManagerTest 直接覆盖——"
                + "completeChat 的 lastRequestMessages 会被随后的 streamChat 覆盖，此处不断言）",
                1, llm.completeChatRequests.size());
        boolean hasSummary = false, taskPinned = false;
        for (Message m : sub.messages()) {
            if (m.summary) hasSummary = true;
            if (m.pinned && m.content != null && m.content.contains("调研一下")) taskPinned = true;
        }
        assertTrue("摘要应置前存在", hasSummary);
        assertTrue("任务提示词必须 pinned 保留（不被压进摘要）", taskPinned);
        // 提示走子代理通道；主通道无压缩指示器事件（子代理不驱动主指示器）
        // spec 4.2 文案锁定：`已压缩上下文（降低至 x%）`（防回归为无百分比旧文案）
        assertTrue("成功提示应为「已压缩上下文（降低至 x%）」: " + ui.subNotices,
                ui.subNotices.stream().anyMatch(n -> n.matches("已压缩上下文（降低至 \\d+%）")));
        assertTrue(ui.retryProgress.isEmpty());
    }

    /** 保底 4 组滑出后可压（与主代理同构）：暂缓一次后推进 → 最早大组滑出保底 → 自动压缩
     *  （max=200000：阈值 138k、门槛 10k、预算 40k、危险区 170k）。
     *  实测口径：seed 每组 = ceil((2+180000)×0.25)+4 = 45005 token，3 组 + 本轮 user 15004
     *  + system(34) + 任务提示词(8) = 150061 ∈ [138k,170k) → keep=4 恰好占满（可压 0）；
     *  小工具组 = assistant 10 + 回显 6 = 16 token，推进后 5 组：保底 4 组（工具组+user+H1+H2），
     *  H0 滑出 → 可压 45005 ≥ 门槛 10k → 压缩。 */
    @Test
    public void compress_slidesOutOfFourKeep_thenCompresses() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】子代理历史";
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        ContextManager cm = new ContextManager(200000, llm, 0);
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.contextManager = cm;
        sub.retryPolicy = new RetryPolicy(10, 10, 60000);
        for (int i = 0; i < 3; i++) sub.messages().add(Message.user("H" + i + ascii(180000))); // 每组 ≈45k
        sub.messages().add(Message.user(ascii(60000))); // 本轮大 user 15k（最新组）
        assertTrue("场景前提：超阈值未进危险区",
                cm.shouldCompress(sub.messages()) && cm.estimate(sub.messages()) < 170000);
        assertFalse("场景前提：保底 4 组占满可压量 → 暂缓", cm.worthCompressing(sub.messages()));
        assertEquals("保底 4 组占满可压量", 0L, cm.compressibleTokens(sub.messages()));
        ToolCall tc = new ToolCall();
        tc.id = "h1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"hi\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("子任务完成");

        assertEquals("子任务完成", sub.run());

        assertEquals("推进后恰好一次压缩", 1, llm.completeChatRequests.size());
        assertTrue("应压掉滑出保底的最早大组 H0", llm.completeChatRequests.get(0).contains("H0"));
        assertEquals("「暂缓」提示全程一次: " + ui.subNotices,
                1, ui.subNotices.stream().filter(n -> n.contains("自动压缩暂缓")).count());
        assertTrue("主通道零调用", ui.warnings.isEmpty() && ui.errors.isEmpty());
    }

    /** 2026-12-24：子代理压缩请求与对话请求都带同一个子代理 session-id（scoped 包装逐请求传值） */
    @Test
    public void subAgent_compressionAndStream_useSameScopedSessionId() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient raw = new FakeLlmClient();
        SessionScopedLlmClient scoped =
                new SessionScopedLlmClient(raw, "uuid-main-sub-1");
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                scoped, registry, confirm, ui, null, 1);
        sub.retryPolicy = new RetryPolicy(5, 5, 1000); // 重试用小参数
        // 选足够大的窗口：触发压缩，但压后能降到硬闸以下，后续请求仍会发出用于验证 session-id。
        sub.contextManager = new ContextManager(300, scoped, 0, ContextManager.SUB_AGENT_COMPRESS_SYSTEM);
        for (int i = 0; i < 12; i++) {
            sub.messages().add(Message.user(ascii(80)));
            sub.messages().add(Message.assistant(ascii(80)));
        }
        raw.addTurnThrow(new LlmException(LlmException.Type.RATE_LIMIT, "限流", true)); // 首请求 429 → 短重试
        raw.addTurn("子任务完成");

        assertEquals("子任务完成", sub.run());

        assertFalse("应触发压缩请求", raw.completeChatSessions.isEmpty());
        for (String id : raw.completeChatSessions) {
            assertEquals("子代理压缩请求带子代理 session-id", "uuid-main-sub-1", id);
        }
        assertTrue("压缩后模型请求经历一次 429 重试: " + raw.requests.size(), raw.requests.size() >= 2);
        for (FakeLlmClient.RequestRecord r : raw.requests) {
            assertEquals("同一子代理的请求/重试 session-id 相同", "uuid-main-sub-1", r.sessionId);
        }
    }

    /** 压缩失败（不可重试）：中止子代理并返回失败文本；未发送请求；主通道零调用 */
    @Test
    public void subAgent_compressFailure_stopsWithFailureText() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.throwOnCompleteChat = true; // 压缩请求异常（不可重试）
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.contextManager = new com.minion.core.context.ContextManager(
                50, llm, 0, com.minion.core.context.ContextManager.SUB_AGENT_COMPRESS_SYSTEM);
        for (int i = 0; i < 4; i++) {
            sub.messages().add(Message.user("步骤" + i));
            sub.messages().add(Message.assistant("结论" + i));
        }

        String result = sub.run();

        assertTrue("返回失败文本: " + result, result.startsWith("子代理失败: 上下文压缩失败（"));
        assertTrue("失败提示走子代理通道", ui.subNotices.stream().anyMatch(n -> n.contains("上下文压缩失败")));
        assertTrue("压缩失败后不得发送请求", llm.requests.isEmpty());
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty() && ui.toolCalls.isEmpty());
    }

    /** 压缩失败（重试耗尽）：中止子代理并返回「重试了 N 次…仍失败」文本；未发送请求。
     *  与上一用例互补：那条只覆盖不可重试错误（立即失败），本条覆盖可重试错误的墙钟耗尽路径（spec §6）。 */
    @Test
    public void subAgent_compressRetryExhausted_stopsWithFailureText() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = ""; // 恒空摘要 → 恒 EMPTY_RESPONSE（可重试），重试至墙钟耗尽
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.retryPolicy = new RetryPolicy(10, 10, 50); // 小参数快速耗尽（防真等）
        sub.contextManager = new com.minion.core.context.ContextManager(
                50, llm, 0, com.minion.core.context.ContextManager.SUB_AGENT_COMPRESS_SYSTEM);
        for (int i = 0; i < 4; i++) { // 8 组历史（危险区保底 1 组）
            sub.messages().add(Message.user("步骤" + i));
            sub.messages().add(Message.assistant("结论" + i));
        }

        String result = sub.run();

        assertTrue("返回失败文本: " + result, result.startsWith("子代理失败: 上下文压缩失败（"));
        assertTrue("应为重试耗尽原因（含「仍失败」）: " + result,
                result.contains("重试了") && result.contains("仍失败"));
        assertTrue("确实经历过多次重试: " + llm.completeChatRequests.size(),
                llm.completeChatRequests.size() >= 2);
        assertTrue("失败提示走子代理通道", ui.subNotices.stream().anyMatch(n -> n.contains("上下文压缩失败")));
        assertTrue("压缩失败后不得发送请求", llm.requests.isEmpty());
        assertTrue("主通道零调用", ui.errors.isEmpty() && ui.retryProgress.isEmpty() && ui.toolCalls.isEmpty());
    }

    /** 压缩等待期间被中断（偏差 1 的代码分支）：ContextCompressor 检出中断 → 按 spec 4.2 返回「子 agent 已中断」。
     *  注意不能"run() 前置 interrupt"：那样会在 run 循环首个中断检查就返回，覆盖不到压缩分支；
     *  故在压缩请求执行时置位中断标志（模拟主循环同一时刻按下停止），让重试等待的轮询检出声命中。 */
    @Test
    public void subAgent_compressInterruptedWhileWaiting_returnsInterrupted() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        // 压缩请求执行时置位中断标志并抛可重试异常：进入等待 → sink.interrupted() 命中 → INTERRUPTED
        class InterruptingLlm extends FakeLlmClient {
            int compressCalls = 0;
            @Override
            public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
                compressCalls++;
                Thread.currentThread().interrupt(); // 压缩期间收到"停止"
                throw new LlmException(LlmException.Type.RATE_LIMIT, "压缩期间收到停止", true);
            }
        }
        InterruptingLlm llm = new InterruptingLlm();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.retryPolicy = new RetryPolicy(10, 10, 50); // 小参数：等待切片 10ms（中断检查立即可达）
        sub.contextManager = new com.minion.core.context.ContextManager(
                50, llm, 0, com.minion.core.context.ContextManager.SUB_AGENT_COMPRESS_SYSTEM);
        for (int i = 0; i < 4; i++) { // 8 组历史（危险区保底 1 组）
            sub.messages().add(Message.user("步骤" + i));
            sub.messages().add(Message.assistant("结论" + i));
        }

        String result;
        try {
            result = sub.run();
        } finally {
            Thread.interrupted(); // 清理中断标志，避免污染后续测试（surefire 同线程复用）
        }

        assertEquals("中断文案（spec 4.2）", "子 agent 已中断", result);
        assertEquals("应进入过压缩流程（压缩等待中被中断）", 1, llm.compressCalls);
        assertTrue("中断提示走子代理通道: " + ui.subNotices, ui.subNotices.contains("已中断"));
        assertTrue("中断后不得发送请求", llm.requests.isEmpty());
    }

    /** 主代理未启用压缩（contextManager=null）：子代理不压缩（不调 completeChat），行为同旧版 */
    @Test
    public void subAgent_withoutContextManager_noCompress() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        llm.addTurn("完成");

        SubAgentLoop sub = new SubAgentLoop("主系统提示", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.messages().add(Message.user("很多历史")); // 即便消息多也不判断
        String result = sub.run();

        assertEquals("完成", result);
        assertTrue(llm.completeChatRequests.isEmpty());
    }

    /** 子代理压缩器接线（白盒）：主启用压缩 → 子代理压缩器参数与主一致且用定制指令；主未启用 → null */
    @Test
    public void agentLoop_buildSubContextManager_followsMain() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        RecordingUi ui = new RecordingUi();
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        com.minion.core.context.ContextManager cm =
                new com.minion.core.context.ContextManager(50, llm, 0);
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, cm, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));

        com.minion.core.context.ContextManager sub = loop.buildSubContextManager();
        assertNotNull("主启用压缩时子代理必须接线压缩器", sub);
        assertEquals("子代理压缩参数与主代理一致", 50, sub.maxTokens());
        assertEquals("子代理用定制压缩指令", com.minion.core.context.ContextManager.SUB_AGENT_COMPRESS_SYSTEM,
                sub.compressSystem());

        AgentLoop noCm = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        assertNull("主未启用压缩时子代理不压缩", noCm.buildSubContextManager());
    }

    /** 终审 P3：task 工具 schema/描述只声明 description——prompt 参数全仓无消费点（runner 只读
     *  description），从 schema 与描述移除后防误加回 */
    @Test
    public void taskTool_schemaOnlyDescription() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        RecordingUi ui = new RecordingUi();
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        com.minion.core.tools.TaskTool tool = new com.minion.core.tools.TaskTool(loop);
        JsonObject props = tool.schema().getAsJsonObject("properties");
        assertTrue(props.has("description"));
        assertFalse("prompt 参数无消费点，不得出现在 schema", props.has("prompt"));
        assertFalse("描述不得再宣称 prompt 参数", tool.description().contains("prompt"));
        assertTrue("参数字段须说明是完整任务而非短标题",
                props.getAsJsonObject("description").get("description").getAsString().contains("完整"));
        assertFalse("不得再宣称子 agent 有完整工具集", tool.description().contains("完整工具集"));
        assertTrue(tool.description().contains("不能再派发任务"));
        assertTrue(tool.description().contains("8000"));
    }

    /** 终审 P3：长报告截断点落在代理对（emoji）中间时丢弃末尾孤立高代理，不返回畸形字符
     *  （与 OutputDump.tail 的代理对处理对齐） */
    @Test
    public void report_truncationMidSurrogatePair_dropsLoneHighSurrogate() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 7999; i++) big.append('x');
        big.append('\uD83D').append('\uDE00'); // 😀（代理对）：REPORT_MAX_CHARS=8000 截点落在一对中间
        llm.addTurn(big.toString());

        java.nio.file.Path reportDir = tmp.newFolder("tmp-session").toPath();
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "长报告", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, reportDir.toString(), 1);
        String result = sub.run();

        String head = result.substring(0, result.indexOf('\n'));
        assertEquals("孤立高代理必须丢弃（头部 7999 字符）", 7999, head.length());
        assertFalse("末字符不得是孤立高代理",
                Character.isHighSurrogate(head.charAt(head.length() - 1)));
        assertTrue("完整长度说明（8001 字符 = 7999 + 代理对 2）",
                result.contains("完整报告 8001 字符已落盘："));
    }

    /** 有 toolCalls 但 finish 非 tool_calls：工具必须执行（子代理此前会直接把半截正文当报告） */
    @Test
    public void subAgent_nonToolFinish_executesTool() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        RecordingUi ui = new RecordingUi();
        ToolCall tc = new ToolCall();
        tc.id = "s1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"x\"}";
        llm.addTurnWithToolsAndFinish(Collections.singletonList(tc), null, "stop");
        llm.addTurn("完成");
        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(),
                llm, registry, new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui, null, 1);
        assertEquals("完成", sub.run());
        assertTrue("工具应执行: " + ui.subToolCalls, ui.subToolCalls.contains("1:example"));
    }

    /** 仅有思考 → 与主代理一致：丢弃 + 自动继续，第二次有效回复成功；「继续」不落历史 */
    @Test
    public void subAgent_thinkingOnly_autoContinuesThenSucceeds() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        llm.addTurnWithTools(null, "", "只想不写");
        llm.addTurn("子任务完成");

        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        String r = sub.run();

        assertEquals("子任务完成", r);
        assertEquals(2, llm.requests.size());
        assertTrue("应提示模型回复数据异常: " + ui.subNotices,
                ui.subNotices.stream().anyMatch(n -> n.contains("模型回复数据异常")));
        List<Message> retry = llm.requests.get(1).messages;
        assertEquals("继续", retry.get(retry.size() - 1).content);
        for (Message m : sub.messages()) {
            assertNotEquals("「继续」不得写入子代理历史", "继续", m.content);
            if (m.role == Message.Role.ASSISTANT) {
                assertNotNull("空 assistant 不得入历史", m.content);
            }
        }
        assertEquals(1, ui.subDones.size());
    }

    /** 子代理 usage 记入父会话 tracker（P2-3：/tokens 不再低报子代理消耗） */
    @Test
    public void subAgent_usageRecordedIntoParentTracker() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        UsageTracker tracker = new UsageTracker();
        llm.addTurn("报告");

        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1, tracker);
        assertEquals("报告", sub.run());
        assertEquals(10, tracker.sessionInput());  // FakeLlmClient: inputTokens=10
        assertEquals(5, tracker.sessionOutput());  // FakeLlmClient: outputTokens=5
    }

    /** 子代理轮数上限：达到后明确失败并提示，不再无上限空转 */
    @Test
    public void subAgent_roundLimitStopsWithFailure() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        ToolCall tc = new ToolCall();
        tc.id = "s1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"x\"}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);

        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.roundLimit = 1;
        String r = sub.run();

        assertTrue("应明确失败: " + r, r.contains("达到工具轮数上限(1)"));
        assertEquals(1, ui.subToolCalls.size());
        assertTrue(ui.subNotices.stream().anyMatch(n -> n.contains("达到工具轮数上限")));
    }

    /** 连续工具失败达到阈值 → 注入系统提醒并提示（与主代理同口径） */
    @Test
    public void subAgent_consecutiveToolFailures_injectStuckHint() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new AgentLoopTest.FailingTool());
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        ToolCall tc = new ToolCall();
        tc.id = "s1";
        tc.name = "failing";
        tc.arguments = "{}";
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurnWithTools(Collections.singletonList(tc), null);
        llm.addTurn("结束");

        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.stuckThreshold = 2;
        String r = sub.run();

        assertEquals("结束", r);
        assertTrue("应提示工具连续失败: " + ui.subNotices,
                ui.subNotices.stream().anyMatch(n -> n.contains("工具连续失败")));
        boolean hint = false;
        for (Message m : sub.messages()) {
            if (m.content != null && m.content.startsWith("[系统提醒] 你已连续 2 次")) hint = true;
        }
        assertTrue("应注入系统提醒", hint);
    }

    /** 上下文 ≥95% 且无可压缩内容 → 子代理同样不发请求（P2-2 硬闸补齐） */
    @Test
    public void subAgent_contextHardLimit_blocksRequest() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        RecordingUi ui = new RecordingUi();
        llm.addTurn("不会用到");

        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(),
                llm, registry, confirm, ui, null, 1);
        sub.contextManager = new ContextManager(10, llm, 0); // 任务/system 已超 95%
        String r = sub.run();

        assertTrue("应明确失败: " + r, r.contains("上下文已占满窗口"));
        assertTrue("硬闸后不得发送请求", llm.requests.isEmpty());
        assertTrue("应提示 ≥95%: " + ui.subNotices,
                ui.subNotices.stream().anyMatch(n -> n.contains("≥95%")));
    }

    /** 空报告不得按成功返回（否则主代理误判子任务完成） */
    @Test
    public void subAgent_emptyReport_returnsFailure() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry registry = new ToolRegistry();
        RecordingUi ui = new RecordingUi();
        llm.addTurn("");
        SubAgentLoop sub = new SubAgentLoop("sys", "任务", tmp.getRoot().getPath(),
                llm, registry, new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui, null, 1);
        String r = sub.run();
        assertTrue("空报告应报失败: " + r, r.startsWith("子代理失败"));
        assertTrue("不得发 DONE: " + ui.subDones, ui.subDones.isEmpty());
        assertTrue("空回复应按数据异常处理并提示: " + ui.subNotices,
                ui.subNotices.stream().anyMatch(n -> n.contains("模型回复数据异常")));
    }
}
