package com.minion.core.agent;

public interface AgentUi {
    default void onUserMessage(String text) { }
    default void onThinking(String delta) { }
    default void onContent(String delta) { }
    default void onToolCall(String name, com.google.gson.JsonObject args) { }
    default void onToolResult(String name, com.minion.core.tools.ToolResult result) { }
    /** 带 tool_call id 的新通道；旧实现不覆盖时自动回退到无 id 方法。 */
    default void onToolCall(String callId, String name, com.google.gson.JsonObject args) { onToolCall(name, args); }
    default void onToolResult(String callId, String name, com.minion.core.tools.ToolResult result) { onToolResult(name, result); }
    default void onSubAgentStart(int no, String description) { }
    /** 子代理思考增量（渲染为【子代理N】思考段；与主代理 onThinking 分道，防串台） */
    default void onSubAgentThinking(int no, String delta) { }
    /** 子代理正文增量（渲染为【子代理N】回复段） */
    default void onSubAgentDelta(int no, String delta) { }
    default void onSubAgentToolCall(int no, String name, com.google.gson.JsonObject args) { }
    default void onSubAgentToolResult(int no, String name, com.minion.core.tools.ToolResult result) { }
    default void onSubAgentToolCall(int no, String callId, String name, com.google.gson.JsonObject args) {
        onSubAgentToolCall(no, name, args);
    }
    default void onSubAgentToolResult(int no, String callId, String name, com.minion.core.tools.ToolResult result) {
        onSubAgentToolResult(no, name, result);
    }
    /** 子代理成功完成（兼容旧实现：把 summary 当报告展示） */
    default void onSubAgentDone(int no, String summary) { }
    /** 子代理成功完成：report=未截断完整报告（活动面板展示），summary=返回主代理/消息区摘要（含落盘路径） */
    default void onSubAgentDone(int no, String report, String summary) { onSubAgentDone(no, summary); }
    /** 子代理进入失败终态（与运行中的重试/警告提示区分：不能在提示文案里猜终态） */
    default void onSubAgentFailed(int no, String message) { }
    /** 子代理运行提示（重试/中断/异常等；no 用于消息区【子代理N】标识，不驱动主代理重试指示器） */
    default void onSubAgentNotice(int no, String message) { }
    default void onStatsLine(String line) { }
    default void onError(String message) { }
    default void onWarning(String message) { }
    /** 回合引擎自动续跑：模型只输出正文、未调工具也未有效结束，已追加 nudge 并继续本轮。
     *  与普通 warning 的区别：界面必须把它当新一轮回复边界处理，且显示为【系统】内部提示。 */
    default void onNudge(String message) { onWarning(message); }
    /** 运行中用户补充（UI 事件在点击时发一次；历史注入不再发） */
    default void onUserSupplement(String text) { }
    /** AskUserQuestion 工具开始挂起等待回答 */
    default void onAskUserStart(String question) { }
    /** AskUserQuestion 收到回答（answer 为回答文本；中断路径不回调，由运行态复位兜底） */
    default void onAskUserDone(String answer) { }
    /** 上下文压缩进行中（true=开始，false=结束；同步阻塞压缩前后成对发出） */
    default void onCompressingChanged(boolean compressing) { }
    /** 上下文统计推送（used/max = 估算 token；关键节点：消息入历史/回复完成/工具结果/压缩完成/轮次结束） */
    default void onContextStats(int used, int max) { }
    /** 瞬时错误长重试进度（attempt ≥ 1 进入/更新重试态，httpCode/body 为最近一次失败信息；
     *  attempt == 0 退出重试态恢复轮换） */
    default void onRetryProgress(RetryProgress p) { }
}
