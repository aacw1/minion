package com.minion.core.tools;

import com.google.gson.JsonObject;

/**
 * 任务结束控制工具（弱模型兼容）：模型在全部任务完成、准备给用户最终答复时调用，
 * 由回合引擎拦截并直接结束本轮，不产生真实工具调用/工具结果，也不在业务线程执行。
 *
 * <p>是否启用不由此类决定：生产环境由 SessionManager 按
 * agent.finishProtocol.enabled 注册；TurnEngine 按工具表中是否存在本工具决定
 * 是否启用结束协议与纯正文自动续跑。工具关闭/不存在时完全回到旧行为。</p>
 */
public class FinishTaskTool implements Tool {

    public static final String NAME = "FinishTask";

    @Override
    public String name() { return NAME; }

    @Override
    public String description() {
        return "【重要：必须执行】任务全部完成后，必须调用本工具（无参数）结束本回合；最终答复写在正文中。"
                + "未完成、还要调用工具或需要用户回答时禁止调用；不要与其它工具同时调用。";
    }

    @Override
    public JsonObject schema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject()); // 无参数：只作本轮结束标记
        return schema;
    }

    @Override
    public ToolResult execute(JsonObject args) {
        // 生产路径由 TurnEngine 在进入 ToolBatch 前拦截；这里只做防御，避免被误执行成“静默成功”。
        return ToolResult.error("FinishTask 是结束控制工具，由回合引擎处理，不能直接执行");
    }

    @Override
    public boolean isHighRisk(JsonObject args) { return false; }
}
