# 删除 WebFetch 工具设计

## 背景

`WebFetchTool` 是无插件门控的常驻内置工具。其描述将“剥离 HTML 标签返回纯文本”写成“生成摘要”，与实现不符；同时 `docs/OPTIMIZATION-BACKLOG.md` 的 P0-10 记录了重定向 SSRF 风险。用户决定不保留该能力，整体删除该工具。

## 改动范围

1. 删除 `src/main/java/com/minion/core/tools/WebFetchTool.java` 及其专属测试 `src/test/java/com/minion/core/tools/WebFetchToolTest.java`。
2. `SessionManager.newRegistry` 不再注册 `WebFetchTool`，普通新会话、恢复会话及子 agent 的工具表均不再包含 `WebFetch`；不保留同名的停用占位工具，也不提供替代实现。
3. `ChatView.toolArgSummary` 删除仅用于 `WebFetch` 的 `url` 参数分支。
4. 同步当前文档与工具计数：内置工具由 11 个变为 10 个。保留历史计划与历史设计文档，不重写历史记录；优化待办 P0-10 标记关闭。

## 不删除的依赖

`okhttp`、`okhttp-sse` 和 `mockwebserver` 仍由 LLM SSE 客户端、MCP 传输和对应测试使用，继续保留。`ChatView` 默认参数摘要中的 `url` 键保留，供其他含 URL 参数的动态工具使用。

## 验证

- 源码、测试及 README / ARCHITECTURE 当前说明不再引用 `WebFetchTool` / `WebFetch`（本设计文档、P0-10 关闭说明与历史计划/设计记录除外）。
- 会话注册的工具清单不再包含 `WebFetch`；其余工具不受影响。
- `mvn -q clean test` 通过，且不再编译或运行 `WebFetchToolTest`。
