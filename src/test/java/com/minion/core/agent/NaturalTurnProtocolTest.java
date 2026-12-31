package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.example.ExampleTool;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 自然停轮：没有 FinishTurn、nudge 或隐藏“继续”消息；合法纯正文直接结束。 */
public class NaturalTurnProtocolTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private FakeLlmClient llm;
    private ToolRegistry registry;
    private RecordingUi ui;

    @Before
    public void setup() {
        llm = new FakeLlmClient();
        registry = new ToolRegistry();
        registry.register(new ExampleTool());
        ui = new RecordingUi();
    }

    private AgentLoop newLoop() {
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                ui, null, new Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 10;
        return loop;
    }

    private static ToolCall example(String text) {
        ToolCall tc = new ToolCall();
        tc.id = "example-1";
        tc.name = "example";
        tc.arguments = "{\"text\":\"" + text + "\"}";
        return tc;
    }

    private static boolean containsTool(List<JsonObject> schemas, String name) {
        for (JsonObject schema : schemas) {
            if (schema.has("function")
                    && schema.getAsJsonObject("function").has("name")
                    && name.equals(schema.getAsJsonObject("function").get("name").getAsString())) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void plainTextEndsImmediately_withoutNudgeOrExtraRequest() {
        llm.addTurn("先说明一下，我接下来会修改文件。");
        AgentLoop loop = newLoop();
        loop.runUserTurn("改文件");

        assertEquals("纯正文自然停轮，只发一次模型请求", 1, llm.requests.size());
        assertEquals(2, loop.messages().size());
        Message answer = loop.messages().get(1);
        assertEquals(Message.Role.ASSISTANT, answer.role);
        assertEquals("先说明一下，我接下来会修改文件。", answer.content);
        assertTrue(answer.toolCalls == null || answer.toolCalls.isEmpty());
        assertTrue(ui.invalidAttempts.isEmpty());
        assertTrue(ui.warnings.isEmpty());
        assertTrue(ui.errors.isEmpty());
    }

    @Test
    public void toolCallContinues_thenNaturalTextEnds() {
        llm.addTurnWithTools(Collections.singletonList(example("x")), null);
        llm.addTurn("全部完成");
        AgentLoop loop = newLoop();
        loop.runUserTurn("做");

        assertEquals(2, llm.requests.size());
        assertEquals(Collections.singletonList("example"), ui.toolCalls);
        List<Message> msgs = loop.messages();
        assertEquals(4, msgs.size()); // user, assistant(tool_calls), tool, assistant(final)
        assertEquals("全部完成", msgs.get(3).content);
        assertTrue(ui.invalidAttempts.isEmpty());
        assertTrue(ui.warnings.isEmpty());
    }

    @Test
    public void finishToolAndPromptAreAbsent_withoutReplacementInstructions() {
        llm.addTurn("答复");
        AgentLoop loop = newLoop();
        loop.runUserTurn("你好");

        assertFalse("工具表不得再注册 FinishTurn",
                containsTool(llm.requests.get(0).tools, "FinishTurn"));
        String system = llm.requests.get(0).messages.get(0).content;
        assertFalse(system.contains("FinishTurn"));
        assertFalse(system.contains("nudge"));
    }

    @Test
    public void subAgentUsesNaturalFinalText_withoutFinishTurnRequirement() {
        llm.addTurn("子任务结果");
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "子任务",
                tmp.getRoot().getPath(), llm, registry, ui, null, 1);

        assertEquals("子任务结果", sub.run());
        assertEquals(1, llm.requests.size());
        String system = llm.requests.get(0).messages.get(0).content;
        assertFalse(system.contains("FinishTurn"));
        assertTrue(ui.subDones.contains("1:子任务结果"));
        assertTrue(ui.subFails.isEmpty());
    }

    @Test
    public void length_truncatedTextIsKeptButTurnIsNotReportedAsNaturalSuccess() {
        llm.addTurnWithToolsAndFinish(null, "已经生成的前半段", "length");
        AgentLoop loop = newLoop();
        loop.runUserTurn("写长文");

        assertEquals(1, llm.requests.size());
        assertEquals("截断文本保留给下一轮上下文", 2, loop.messages().size());
        assertEquals("已经生成的前半段", loop.messages().get(1).content);
        assertTrue(ui.warnings.stream().anyMatch(w -> w.contains("输出达到上限")));
        assertTrue(ui.errors.isEmpty());
    }

    @Test
    public void length_subAgentTruncationIsFailure_notSuccessfulReport() {
        llm.addTurnWithToolsAndFinish(null, "半截报告", "length");
        SubAgentLoop sub = new SubAgentLoop("主系统提示", "写报告",
                tmp.getRoot().getPath(), llm, registry, ui, null, 1);

        String result = sub.run();
        assertTrue(result, result.contains("输出达到上限"));
        assertTrue("截断结果不得按成功报告", ui.subDones.isEmpty());
        assertEquals(1, ui.subFails.size());
    }
}
