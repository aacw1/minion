package com.minion.core.tools;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.RecordingUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 内置工具顶层描述预算：优化前（删 WebFetch 后）10 个工具合计 939 字符，此后只减不增。
 * 详细约束放字段说明/错误结果，不要重新把长清单塞回顶层描述。
 */
public class ToolDescriptionBudgetTest {

    private static final int BASELINE_CHARS = 939;
    private static final String[] BUILTINS = {
            "Read", "Write", "Edit", "Glob", "Grep", "Bash",
            "task", "Skill", "TodoWrite", "AskUserQuestion"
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
        Config config = Config.load(tmp.getRoot().toPath());
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), registry,
                new SystemPromptBuilder(tmp.getRoot().getAbsolutePath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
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
