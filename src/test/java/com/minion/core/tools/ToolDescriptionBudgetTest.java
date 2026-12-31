package com.minion.core.tools;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.RecordingUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.llm.FakeLlmClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 内置工具顶层描述预算：权限/确认提示移除、TodoWrite 与 FinishTurn 文案压缩后，
 * 维持简洁顶层描述，细节放字段说明/错误结果。
 * 其它新增/修改仍应尽量压缩描述，把细节放字段说明/错误结果。
 * 详细约束放字段说明/错误结果，不要重新把长清单塞回顶层描述。
 */
public class ToolDescriptionBudgetTest {

    private static final int BASELINE_CHARS = 1019;
    private static final String[] BUILTINS = {
            "Read", "Write", "Edit", "Glob", "Grep", "Bash",
            "task", "Skill", "TodoWrite", "AskUserQuestion", "FinishTurn"
    };

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void topLevelDescriptionsStayWithinBaseline() {
        Workspace ws = new Workspace(tmp.getRoot().getAbsolutePath());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadTool(ws));
        registry.register(new WriteTool(ws));
        registry.register(new EditTool(ws));
        registry.register(new GlobTool(ws));
        registry.register(new GrepTool(ws));
        registry.register(new BashTool(ws));
        registry.register(new FinishTurnTool());
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry,
                new SystemPromptBuilder(tmp.getRoot().getAbsolutePath() + "/project.md"),
                new RecordingUi(), null, ws,
                Session.create(tmp.getRoot().getAbsolutePath(), "test-model"));
        try {
            int total = 0;
            for (String name : BUILTINS) {
                Tool tool = registry.get(name);
                assertNotNull("缺少内置工具: " + name, tool);
                total += tool.description().length();
            }
            assertTrue("内置工具顶层描述合计 " + total + " 字符，超过基线 "
                    + BASELINE_CHARS + "；请压缩长描述或把细节移到字段说明/错误结果",
                    total <= BASELINE_CHARS);
        } finally {
            loop.shutdown();
        }
    }
}
