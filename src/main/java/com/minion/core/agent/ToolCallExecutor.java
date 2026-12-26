package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.ToolArguments;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.AskUserQuestionTool;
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
            // 入参规范化回写（2026-12-24）：解析/容错救回后的结果必须同步回 ToolCall.arguments，
            // 否则 assistant 消息的历史/下一次请求仍带模型原始输出（嵌套 arguments、尾部杂讯、
            // 缺尾闭合等非严格 JSON），网关/模型按规范 JSON 取不到字段，表现为「上下文里的提问丢了」。
            // 所有工具先回写严格合法 JSON；AskUserQuestion 再按 normalize 后的实际提问扁平化
            // （question/header/options/multiSelect），与页面渲染、工具执行三处一致。
            // 本 ToolCall 与 assistantMsg.toolCalls 是同一批对象：此处回写即作用于历史/落盘/重放。
            if ("AskUserQuestion".equals(call.name)) {
                AskUserQuestionTool.Ask ask = AskUserQuestionTool.normalize(args);
                if (!ask.isEmpty()) args = AskUserQuestionTool.canonicalJson(ask);
            }
            call.arguments = args.toString();
            if (!confirmGate.check(tool, args)) {
                String detail = args.has("command") ? args.get("command").getAsString()
                        : (args.has("path") ? args.get("path").getAsString() : args.toString());
                return ToolResult.error("用户拒绝了该操作（" + call.name + " → " + detail + "），请调整方案");
            }
            ui.onToolCall(call.id, call.name, args);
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
