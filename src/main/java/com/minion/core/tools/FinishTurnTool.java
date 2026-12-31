package com.minion.core.tools;

import com.google.gson.JsonObject;

/**
 * 本轮结束控制工具：模型在本轮答复写完、准备结束本轮时调用，
 * 由回合引擎拦截并直接结束本轮，不产生真实工具调用/工具结果，也不在业务线程执行。
 *
 * <p>生产环境始终注册本工具，系统提示固定要求调用；TurnEngine 按工具表中是否存在本工具
 * 决定是否启用纯正文自动续跑。</p>
 */
public class FinishTurnTool implements Tool {

    public static final String NAME = "FinishTurn";

    @Override
    public String name() { return NAME; }

    @Override
    public String description() {
        return "【重要：必须执行】本轮答复写完后，调用本工具（无参数）结束本轮；最终答复写在正文中。"
                + "本轮工作未完成、还要调用工具或需要用户回答时不要调用；不要与其它工具同时调用。";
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
        return ToolResult.error("FinishTurn 是结束控制工具，由回合引擎处理，不能直接执行");
    }
}
