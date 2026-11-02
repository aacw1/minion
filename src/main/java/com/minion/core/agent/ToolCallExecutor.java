package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.ToolArguments;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;

/**
 * 单工具执行：参数解析 → 工具可用性 → 确认闸门 → 执行 → 异常转错误结果。
 * 主代理与子代理共用一份实现，仅“可用工具集合”由 {@link Policy} 注入
 * （子代理禁用 task / AskUserQuestion / Skill）。
 */
final class ToolCallExecutor {

    private ToolCallExecutor() { }

    /** 可用工具策略：主代理恒放行；子代理拒绝派生子代理/询问用户/加载技能。 */
    interface Policy {
        boolean allow(String name);
        String denyMessage(String name);
    }

    /** 主代理策略：全部放行（无禁用文案） */
    static final Policy ALLOW_ALL = new Policy() {
        @Override public boolean allow(String name) { return true; }
        @Override public String denyMessage(String name) { return "工具不可用: " + name; }
    };

    /** 任何异常均转为错误 ToolResult（单个工具失败不终止回合）。 */
    static ToolResult run(ToolCall call, ToolRegistry registry, ConfirmGate confirmGate,
                          AgentUi ui, Policy policy) {
        try {
            Policy p = policy == null ? ALLOW_ALL : policy;
            if (!p.allow(call.name)) return ToolResult.error(p.denyMessage(call.name));
            Tool tool = registry.get(call.name);
            if (tool == null) return ToolResult.error("工具不存在或已停用: " + call.name);
            JsonObject args;
            try {
                // 宽松解析：容忍尾部杂讯（多余括号/中文标点/第二个 JSON）与未转义换行等模型常见写法
                args = ToolArguments.parse(call.arguments);
            } catch (Exception e) {
                return ToolResult.error("工具参数 JSON 解析失败: " + e.getMessage()
                        + "，请检查 arguments 格式");
            }
            if (!confirmGate.check(tool, args)) {
                String detail = args.has("command") ? args.get("command").getAsString()
                        : (args.has("path") ? args.get("path").getAsString() : args.toString());
                return ToolResult.error("用户拒绝了该操作（" + call.name + " → " + detail + "），请调整方案");
            }
            ui.onToolCall(call.name, args);
            try {
                return tool.execute(args);
            } catch (Exception e) {
                return ToolResult.error("工具执行异常: " + text(e));
            }
        } catch (RuntimeException e) {
            // 防御：参数类型非法等 unchecked 异常不得穿透执行线程
            return ToolResult.error("工具执行异常: " + text(e));
        }
    }

    private static String text(Throwable e) {
        String m = e.getMessage();
        return m == null || m.trim().isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
