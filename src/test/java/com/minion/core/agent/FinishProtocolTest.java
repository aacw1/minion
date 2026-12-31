package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.FinishTaskTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.example.ExampleTool;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 结束工具 FinishTask 与纯正文停轮自动续跑（弱模型兼容） */
public class FinishProtocolTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Config config;
    private FakeLlmClient llm;
    private ToolRegistry registry;
    private RecordingUi ui;
    private ConfirmGate confirm;

    @Before
    public void setup() throws Exception {
        config = Config.load(tmp.getRoot().toPath());
        llm = new FakeLlmClient();
        registry = new ToolRegistry();
        registry.register(new ExampleTool());
        registry.register(new FinishTaskTool());
        ui = new RecordingUi();
        confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
    }

    private AgentLoop newLoop() {
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null,
                new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 10;
        return loop;
    }

    private static ToolCall finish() {
        ToolCall tc = new ToolCall();
        tc.id = "finish-" + System.nanoTime();
        tc.name = FinishTaskTool.NAME;
        tc.arguments = "{}";
        return tc;
    }

    private static ToolCall example(String text) {
        ToolCall tc = new ToolCall();
        tc.id = "example-" + System.nanoTime();
        tc.name = "example";
        tc.arguments = "{\"text\":\"" + text + "\"}";
        return tc;
    }

    private static boolean hasNudge(Message m) {
        return m != null && m.role == Message.Role.USER && m.nudge;
    }

    @Test
    public void finishWithContent_endsWithoutNudgeOrToolHistory() {
        llm.addTurnWithContentAndTools(Collections.singletonList(finish()), "最终答复");
        AgentLoop loop = newLoop();
        loop.runUserTurn("干活");
        assertEquals(1, llm.requests.size());
        assertEquals(2, loop.messages().size());
        Message answer = loop.messages().get(1);
        assertEquals(Message.Role.ASSISTANT, answer.role);
        assertEquals("最终答复", answer.content);
        assertTrue(answer.toolCalls == null || answer.toolCalls.isEmpty());
        assertTrue("FinishTask 不应出现在用户可见工具调用中: " + ui.toolCalls,
                ui.toolCalls.isEmpty());
        assertTrue(ui.contentParts.contains("最终答复"));
        assertTrue(ui.nudges.isEmpty());
        assertTrue(ui.warnings.isEmpty());
        assertTrue(toolSchemaPresent(llm.requests.get(0).tools, FinishTaskTool.NAME));
    }

    @Test
    public void finishAfterFinalText_reusesLastTextAndEnds() {
        llm.addTurn("最终答复");
        llm.addTurnWithTools(Collections.singletonList(finish()), null);
        AgentLoop loop = newLoop();
        loop.runUserTurn("干活");
        assertEquals("正文被 nudge 后只补结束标记：请求 2 次即结束", 2, llm.requests.size());
        assertEquals(1, ui.nudges.size());
        List<Message> msgs = loop.messages();
        assertEquals(3, msgs.size()); // user, assistant 正文, nudge；不得重复追加 assistant
        assertEquals("最终答复", msgs.get(1).content);
        assertTrue(hasNudge(msgs.get(2)));
        long occurrences = 0;
        for (String part : ui.contentParts) if ("最终答复".equals(part)) occurrences++;
        assertEquals("不得补发重复正文", 1, occurrences);
        assertTrue(ui.toolCalls.isEmpty());
        assertTrue(ui.warnings.isEmpty());
    }

    @Test
    public void finishOnlyWithoutAnyText_endsWithoutNudge() {
        llm.addTurnWithTools(Collections.singletonList(finish()), null);
        AgentLoop loop = newLoop();
        loop.runUserTurn("收尾");
        assertEquals("结束标记一到即结束，不再追问正文", 1, llm.requests.size());
        assertEquals(1, loop.messages().size()); // 只有 user，不写空 assistant
        assertTrue(ui.nudges.isEmpty());
        assertTrue(ui.warnings.isEmpty());
    }

    @Test
    public void plainTextStop_nudgesThenToolCallContinues() {
        llm.addTurn("现在提交修改");
        llm.addTurnWithTools(Collections.singletonList(example("编辑完成")), null);
        llm.addTurnWithContentAndTools(Collections.singletonList(finish()), "全部完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("改文件");
        assertEquals(3, llm.requests.size());
        assertEquals(1, ui.nudges.size());
        String nudge = ui.nudges.get(0);
        assertTrue(nudge, nudge.contains("【重要：必须执行】"));
        assertTrue(nudge, nudge.contains("[系统提示 1/3]"));
        assertTrue(nudge, nudge.contains("（无参数）"));
        assertTrue(nudge, nudge.contains("没有调用任何工具"));
        assertTrue(nudge, nudge.contains(FinishTaskTool.NAME));
        assertTrue("要覆盖认错/承诺型停轮: " + nudge, nudge.contains("参数遗漏"));
        assertTrue(nudge, nudge.contains("AskUserQuestion"));

        List<Message> msgs = loop.messages();
        assertEquals(6, msgs.size());
        assertEquals("现在提交修改", msgs.get(1).content);
        assertTrue(msgs.get(1).toolCalls == null || msgs.get(1).toolCalls.isEmpty());
        assertTrue("nudge 必须是带标记的 USER 消息", hasNudge(msgs.get(2)));
        assertEquals(nudge, msgs.get(2).content);
        assertEquals(Message.Role.ASSISTANT, msgs.get(3).role);
        assertEquals("example", msgs.get(3).toolCalls.get(0).name);
        assertEquals(Message.Role.TOOL, msgs.get(4).role);
        assertEquals("全部完成", msgs.get(5).content);
        List<Message> nextReq = llm.requests.get(1).messages;
        assertEquals("下一次请求必须带 nudge", nudge, nextReq.get(nextReq.size() - 1).content);
        assertEquals(Collections.singletonList("example"), ui.toolCalls);
        assertTrue(ui.warnings.isEmpty());
    }

    @Test
    public void finishToolPrompt_isMandatoryAndMarkedImportant() {
        FinishTaskTool tool = new FinishTaskTool();
        assertTrue(tool.description(), tool.description().contains("【重要：必须执行】"));
        assertTrue(tool.description(), tool.description().contains("必须调用本工具（无参数）结束本回合"));
        assertFalse(tool.description(), tool.description().contains("summary"));
        assertEquals("FinishTask 必须无参数（properties 为空）",
                0, tool.schema().getAsJsonObject("properties").entrySet().size());
    }

    @Test
    public void budgetThreeNudges_thenStopsWithWarningAndKeepsText() {
        llm.addTurn("计划一");
        llm.addTurn("计划二");
        llm.addTurn("计划三");
        llm.addTurn("计划四");
        AgentLoop loop = newLoop();
        loop.runUserTurn("做");
        assertEquals("首次 + 3 次 nudge = 4 次请求", 4, llm.requests.size());
        assertEquals(3, ui.nudges.size());
        assertTrue(ui.nudges.get(0).contains("1/3"));
        assertTrue(ui.nudges.get(1).contains("2/3"));
        assertTrue(ui.nudges.get(2).contains("3/3"));
        assertTrue("第 3 次 nudge 后仍纯正文应警告收尾: " + ui.warnings,
                ui.warnings.stream().anyMatch(w -> w.contains("已停止自动续跑") && w.contains("连续 3 次")));
        List<Message> msgs = loop.messages();
        assertEquals(8, msgs.size()); // user + 4 assistant + 3 nudge
        int nudges = 0;
        for (Message m : msgs) if (hasNudge(m)) nudges++;
        assertEquals(3, nudges);
        assertEquals("计划四", msgs.get(msgs.size() - 1).content);
        assertEquals(Message.Role.ASSISTANT, msgs.get(msgs.size() - 1).role);
        assertTrue(ui.toolCalls.isEmpty());
    }

    @Test
    public void nudgeCounterResetsAfterRealToolRound() {
        llm.addTurn("先看");
        llm.addTurnWithTools(Collections.singletonList(example("改")), null);
        llm.addTurn("改完说明");
        llm.addTurnWithContentAndTools(Collections.singletonList(finish()), "最终完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("做");
        assertEquals(4, llm.requests.size());
        assertEquals(2, ui.nudges.size());
        assertTrue(ui.nudges.get(0).contains("[系统提示 1/3]"));
        assertTrue("执行过真实工具后计数必须清零: " + ui.nudges.get(1),
                ui.nudges.get(1).contains("[系统提示 1/3]"));
        assertEquals(Collections.singletonList("example"), ui.toolCalls);
        assertEquals("最终完成", loop.messages().get(loop.messages().size() - 1).content);
    }

    @Test
    public void finishMixedWithOtherTools_isIgnoredAndToolsStillRun() {
        ToolCall ex = example("hi");
        llm.addTurnWithTools(Arrays.asList(ex, finish()), null);
        llm.addTurnWithContentAndTools(Collections.singletonList(finish()), "收尾完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("做");
        assertEquals(2, llm.requests.size());
        assertEquals("FinishTask 不得进入工具执行: " + ui.toolCalls,
                Collections.singletonList("example"), ui.toolCalls);
        List<Message> msgs = loop.messages();
        assertEquals(4, msgs.size()); // user, assistant(仅 example 调用), tool, assistant 最终
        assertEquals(1, msgs.get(1).toolCalls.size());
        assertEquals("example", msgs.get(1).toolCalls.get(0).name);
        assertFalse("FinishTask 不得写进 tool_calls 历史",
                "FinishTask".equalsIgnoreCase(msgs.get(1).toolCalls.get(0).name));
        assertEquals("收尾完成", msgs.get(3).content);
        assertTrue(ui.nudges.isEmpty());
    }

    @Test
    public void withoutFinishTool_keepsOldPlainTextDoneBehavior() {
        ToolRegistry plainRegistry = new ToolRegistry();
        plainRegistry.register(new ExampleTool());
        llm.addTurn("旧行为完成");
        AgentLoop loop = new AgentLoop(llm, plainRegistry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, ui, null, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.runUserTurn("你好");
        assertEquals(1, llm.requests.size());
        assertEquals(2, loop.messages().size());
        assertTrue(ui.nudges.isEmpty());
        assertTrue(ui.warnings.isEmpty());
    }

    @Test
    public void blankReplyStillUsesDataAnomalyRetry_notNudge() {
        llm.addTurn("");
        llm.addTurnWithContentAndTools(Collections.singletonList(finish()), "好的");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");
        assertEquals(2, llm.requests.size());
        assertTrue("空回复走既有数据异常重试，不应产生 nudge", ui.nudges.isEmpty());
        assertEquals("继续", llm.requests.get(1).messages.get(llm.requests.get(1).messages.size() - 1).content);
        assertEquals(2, loop.messages().size());
        assertEquals("好的", loop.messages().get(1).content);
    }

    @Test
    public void subAgent_usesFinishProtocolAndNudges() {
        llm.addTurn("子任务准备");
        llm.addTurnWithContentAndTools(Collections.singletonList(finish()), "子任务完成");
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "子任务",
                tmp.getRoot().getPath(), llm, registry, confirm, ui, null, 1);
        assertEquals("子任务完成", sub.run());
        assertEquals(2, llm.requests.size());
        assertTrue("子代理系统提示应包含 FinishTask 协议",
                llm.requests.get(0).messages.get(0).content.contains(FinishTaskTool.NAME));
        assertTrue(ui.subNotices.stream().anyMatch(n -> n.contains("没有调用任何工具")));
        assertTrue(ui.subDones.contains("1:子任务完成"));
        assertEquals(1, countNudges(sub.messages()));
    }

    @Test
    public void previewSkipsNudgeMessage() {
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        s.messages.add(Message.user("真正的用户输入"));
        s.messages.add(Message.assistant("中途说明"));
        s.messages.add(Message.nudge("[系统提示 1/3] 内部续跑提示"));
        assertEquals("真正的用户输入", s.preview());
    }

    private static int countNudges(List<Message> messages) {
        int n = 0;
        for (Message m : messages) if (hasNudge(m)) n++;
        return n;
    }

    private static boolean toolSchemaPresent(List<JsonObject> schemas, String name) {
        for (JsonObject s : schemas) {
            if (s.has("function") && s.getAsJsonObject("function").has("name")
                    && name.equals(s.getAsJsonObject("function").get("name").getAsString())) {
                return true;
            }
        }
        return false;
    }
}
