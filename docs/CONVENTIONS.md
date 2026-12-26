# minion 开发规约

> 类路径、线程和存储见 [ARCHITECTURE.md](ARCHITECTURE.md)；用户行为与当前限制见 [README.md](../README.md)。本文只写长期协作约定。

## 1. 分层与落位

- `com.minion.Boot/Main` 只做自举与装配；`gui/` 负责 JavaFX 界面和会话协调；`core/` 不依赖 `gui/`（经接口回调）。
- 新工具 → `core/tools`（内置）或 `core/tools/{db,excel,docx,ssh,plugin}` 可插拔；模型/SSE → `core/llm`；会话持久化 → `core/storage`；配置 → `core/config`。
- 工具注册：`SessionManager.newRegistry` 注册文件/命令与可插拔工具，`AgentLoop` 构造器注册 Task/Skill/TodoWrite/AskUserQuestion；MCP 连接成功后由 `McpManager` 动态接入。
- 工具统一实现 `Tool`（name/description/schema/execute/isHighRisk），通过 `SchemaGenerator` 生成 typed schema。`isHighRisk` 仍存在，但当前 `ConfirmGate` 恒放行，不再弹确认。
- `ConfirmSheet`/`GuiConfirmUi`/旧确认配置是兼容遗留，不是新功能可依赖的 UI；不要再把确认弹窗接回工具调用链。

## 2. JDK 8、依赖与代码风格

- 只用 JDK8/JavaFX8 API：不用 `var`、`List.of`、`String.isBlank`、`Process.pid()`、switch 表达式、record 等；pom `source/target=1.8`。
- 依赖必须 JDK8 兼容，避免加重型/Kotlin 依赖；当前 okhttp 全项目统一 **4.12**（含 MCP 库的 okhttp 对齐）。新增依赖在设计文档说明理由、许可证/体积。
- 注释、javadoc、文档、commit message 用中文；commit conventional：`feat/fix/docs/perf/chore/refactor` + 中文摘要。一个逻辑改动一个提交；不要顺手提交无关文件。
- 错误处理：LLM/网络 → `LlmException`；工具 → `ToolResult.error(...)`（可自纠信息）并非抛给 UI；用户取消/参数错误返回明确失败。UI/异步线程不得抛未捕获异常到 FX 线程。
- 资源在 `src/resource`（不是 `src/main/resources`）。图标用 `IconFactory` 的 SVG；颜色/样式进 `theme.css`（JavaFX8 无变量、无 CSS 动画，呼吸动画用 Timeline 并在节点回收前停止）。

## 3. 并发与线程归属

- 每个会话一个 `SessionHandle.pool`（单线程）负责运行/落盘；每个 `AgentLoop` 另有默认 4 线程工具池用于并行工具批次。工具结果按调用顺序写历史和 UI。
- `AgentLoop.interrupt`/取消：`ToolBatch` 提交后锁内二次检查 stopped；tool Callable finally 真实计数 `activeTools`，新回合前最多等 5 秒（超时拒绝本轮）——不要移除这两个取消窗口/draining 点。
- `ToolRegistry` 的 register/get/all/schemas 全 synchronized；新增共享可变状态必须有同步或线程归属说明。
- FX 线程不做磁盘/网络/大序列化。图片读取/编码走 `filePool`；重命名/置顶/归档的元数据保存走会话单线程 `persistAsync`（已删除跳过、后台失败仅 stderr）；长任务用后台线程 + `Platform.runLater` 回调。
- `SessionStore.save/load/list/delete` 同步；调用方通常先 `synchronized(session)`；不要绕过锁直接修改会话文件或绕过 `AtomicFiles`/`PathLocks`。
- UI 生命周期：`MainWindow` 对会话激活、运行、删除、活动面板可见性都有回调；新增跨线程状态记得“切会话归属/隐藏/清理动画”并补回归。

## 4. 模型/工具/存储契约（防回归）

- DeepSeek/千问：历史 assistant 的 `reasoningContent` 原样回传；`tool_call.id` 与 TOOL `toolCallId` 完整配对；assistant 消息必须有 content 或 toolCalls；异常/中断/轮数上限要 `scrubHalfTurn` 清洗不配对半轮；AskUserQuestion 挂起时按恢复语义保留特例。
- 工具调用与结果事件要带唯一 `callId`；`Message.toolOk` 持久化成败，历史 `toolOk==null` 显示未知而非成功；不能回退到仅靠名字配对。
- 修复畸形 tool arguments 后写回历史，保持模型看到的参数与执行/重放一致。历史工具结果入上下文前必须经 `ToolOutputGate` 限长与落盘。
- 上下文压缩的 usage 校准只用非估算 usage；压后仍 ≥95% 要硬闸不发送；手动 `/compact` 要能在停止后执行。
- `SessionStore` 是快照 + JSONL 增量：首次、每 20 条增量、消息前缀变化（压缩/替换/缩短）时重写原子快照并清理旧日志；之后只追加完整元数据 + 新增消息切片。不要直接写 `<id>.json` 绕过 `save`。新增会话持久化字段要注意旧 JSON 缺省为 null/0 的兼容。
- 图片：写盘外置为内容寻址 `.assets/<sha256>.<ext>`，JSON/JSONL 只存 `asset` 引用；旧内联 base64 仍可读；内存/加载恢复 base64；删除会话同时删 `.json/.meta/.jsonl/.assets`。
- 基础配置 `Config.set` 与四类 JSON store 都走原子替换；配置错误要回滚内存并让设置页可感知；后台元数据失败静默记 stderr（避免清理后的迟到 UI 回调）。
- 权限契约：空间外读写、跳过确认固定开启，旧 `confirm.*`/`paths.*.allowOutside` 键被忽略；不要恢复设置项/白名单/确认弹层。删除会话保持立即语义（用户明确取消撤销缓冲）。
- 安全边界：数据库只读守卫、setReadOnly、危险 JDBC URL 属性、CLOB/BLOB 上限、Excel 公式白名单/单元格上限、MCP epoch/有界写线程、Read 64MB/offset、SFTP 覆盖拒绝/临时下载——改动这些路径必须带拒绝/边界测试。

## 5. 协作与验证

- **设计先行**：较大的功能/协议/跨包改造先写 `docs/superpowers/specs/<日期>-<主题>-design.md`，用户确认后实施；历史设计和旧审查只作参考，以源码和当前清单为准。小 bug 可直接修，但不要擅自改用户已取消/排除项。
- **验证**：完成后至少 `mvn -o test -q`（全量）或相关测试类 + 编译；整理文档/非代码改动仍需确认关键事实；UI/异步/存储改动应关注历史重放、取消、关闭、并发与旧会话兼容路径。没有执行的验证不在汇报中声称通过。
- 汇报写清：改了什么、测试命令与真实结果、已知限制；改动源码时同步更新 README/ARCHITECTURE 的必要段落。
- 不提交用户未授权/未跟踪的文件（例如历史 v4 原型、临时截图）；不要重写历史 spec/plan 原文，若要整理先移到 archive 并更新导航。
- 当前基线（2026-12-26）：`mvn -o test -q` → **129 suites / 1454 tests全部通过**；状态与待办在 [OPTIMIZATION-CHECKLIST-2026-12-26.md](OPTIMIZATION-CHECKLIST-2026-12-26.md)。
