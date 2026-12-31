package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;

/** 派发子 agent。由 AgentLoop 提供执行器。 */
public class TaskTool implements Tool {

    private final AgentLoop loop;

    public TaskTool(AgentLoop loop) { this.loop = loop; }

    @Override
    public String name() { return "task"; }

    @Override
    public String description() {
        return "把独立子任务委派给子 agent（同轮可并行）；子 agent 不能再派发任务、询问用户、加载技能或修改任务清单。"
                + "报告自动落盘并返回正文（超 8000 字符截断）与完整路径——不要重复落盘，细节用 Read 读取。";
    }

    @Override
    public JsonObject schema() {
        // 只声明 description：旧 prompt 参数全仓无消费点（runner 只读 description），
        // 出现在 schema/描述里会误导模型传无用参数（终审 P3 清理）
        return SchemaGenerator.builder("委派子 agent 任务")
                .string("description", "完整的任务说明与交付要求（不是短标题）")
                .required("description")
                .build();
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (!args.has("description")) return ToolResult.error("缺少 description 参数");
        AgentLoop.SubAgentOutcome result = loop.runSubAgentOutcome(args);
        return result.ok ? ToolResult.success(result.text) : ToolResult.error(result.text);
    }
}
