# minion 架构

> 对应 2026-12-31 当前源码（182 个主源码 Java 文件、134 个测试类）。历史设计与计划见 `docs/superpowers/`，不代表现状。

## 1. 分层与包结构

```text
com.minion
├── Boot                 自举入口（shade mainClass）：控制台/JDK8/PRISM 探测，重启到合规 JDK
├── Main                 GUI 装配入口；退出收口 manager.shutdown + mcp.shutdown
├── gui/                 JavaFX 8 桌面界面（唯一界面）
│   ├── MainWindow       主窗口、侧栏、页签、输入/消息区接线、状态指示器、C-10 活动面板
│   ├── MinionApp        Application 启动；静态注入 Config/WorkspaceManager/ModelManager/SessionManager
│   ├── TitleBar/ResizeHelper/RunningIndicator/StatusDot/EmptyWorkspaceView
│   ├── sidebar/         SessionListView、WorkspaceListView、WorkspaceSidebarMetrics
│   ├── chat/            ChatView、ActivityPane、TodoProgressPane、MarkdownRenderer、MarkdownAnswerView、CollapsibleText、MessageTextArea 等
│   ├── input/           InputView、InputChip、SuggestionPopup、CompletionParser、文件引用补全/图片块
│   ├── command/         CommandDispatcher（本地斜杠命令）
│   ├── dialog/          SettingsDialog、WorkspaceFormDialog
│   ├── plugin/          ToolsPane、DataSourceDialog、SshConnectionsDialog、PluginUi
│   ├── icon/ theme/     IconFactory、Theme/UiFonts/RenderPipeline
│   └── session/         SessionManager、SessionHandle、SessionController、EventList、AutoScrollPolicy、ViewCache
└── core/
    ├── agent/           AgentLoop、SubAgentLoop、TurnEngine、ModelTurnRunner、ToolBatch、ToolCallExecutor、ContextManager 适配、SystemPromptBuilder、TodoList、Session
    ├── llm/             DeepSeekClient（SSE/长重试/取消）、LlmClient、SessionScopedLlmClient、Message、ImagePart、Usage*
    ├── context/         ContextManager、ContextCompressor、TokenCounter
    ├── tools/           Tool 接口、ToolRegistry、内置工具、ToolOutputGate、AtomicFiles、PathLocks、Workspace、TextFiles 等
    │   ├── db/          DbTool、DbType、SqlGuard、DataSourceValidator、DbExport
    │   ├── excel/       Excel{Read,Write,Edit}Tool、ExcelCellWriter、ExcelPlugin
    │   ├── docx/        Docx{Read,Write,Edit}Tool、DocxPlugin
    │   ├── ssh/         SshExecutor、Ssh/Sftp 工具、SshPlugin
    │   ├── plugin/      ToolPlugin、ToolPluginManager、ToolContext、ToolStore、DbConfig、DbPlugin
    │   └── mcp/         McpProxyTool
    ├── mcp/             McpManager、McpHandle、AjMcpClient、MinionStdioTransport、McpCommands、McpStore、McpServer
    ├── skills/          SkillManager、SkillScanner/SkillSet、Skill
    ├── storage/         SessionStore（JSON+JSONL+meta+assets）、SessionTempCleaner
    └── config/          Config、WorkspaceManager、ModelManager、WorkspacePaths
```

资源目录是 `src/resource`（不是 `src/main/resources`）：`config.properties`、模型模板、`theme/theme.css` 等。依赖：gson、okhttp 4.12/okhttp-sse、aj-mcp-client 1.5、snakeyaml、flexmark 0.62.2、mysql-connector-j 8.0.33、postgresql 42.7.4、ojdbc8、poi-ooxml 5.2.5、jsch 2.28.7、slf4j-simple。仅 JDK 8 / JavaFX 8 API。

## 2. 会话、线程模型与生命周期

- **SessionManager** 是 GUI 会话协调层：持有 `Config`、`WorkspaceManager`、`ModelManager`、workspace 上下文表（`Workspace`/`SessionStore`/工具目录）、会话 `SessionHandle` 和监听器。
- **SessionHandle**：`session` 数据、`AgentLoop`、`SessionController(EventList)`、一个单线程 `pool`（会话工作线程）、独立 `LlmClient`。`running`/`askPending`/`failed`/`unreadDone`/压缩/重试状态是会话级 volatile 状态，UI 只读这些状态渲染。
- **事件**：后台线程回调 `AgentUi` → `SessionController` 写入 `EventList`（带 `callId`、`toolOk`、`subAgentId`）；FX 侧 `ChatView` 分帧重放/消费并推进游标。历史重放将 TOOL 的 `toolOk` 保留：true→success、false→error、null→unknown。子代理的 THINKING/CONTENT/普通 TOOL_CALL/TOOL_RESULT 不写入 `EventList`（只进活动面板内存日志），主事件流仅保留 `SUB_AGENT_START`/`SUB_AGENT_DONE`、WARNING 和子代理 AskUserQuestion 调用；否则流式 chunk 会占满 `EventList` 5000 条上限、挤掉主会话事件，切回重建视图时正文空白。子代理完成时 `onSubAgentDone(no, report, summary)` 把未截断报告送到活动面板，`summary` 仍带落盘路径进消息区/回传主代理；失败由独立 `onSubAgentFailed` 标记终态，不能从 `onSubAgentNotice` 文案关键词推断。
- **自然停轮与无效尝试**：`TurnEngine` 在模型返回合法完整且没有工具调用的 assistant 回复时直接自然完成；不存在结束工具或自动续跑消息。`ModelTurnRunner` 将临时尝试与已提交消息分开：畸形帧、缺终止信号、HTTP 200 error 帧（即使此前已有正文/工具调用）、空回复、瞬时断流等失败尝试不进入历史、不执行工具，先发 `ATTEMPT_INVALIDATED` 切断失败的流式段，再以完全相同的请求重试（历史不追加“继续”/提醒）。命中四约定关键词的 error 帧走长重试；灵豆限额与其他 error 帧按数据异常/限额最多重试 2 次。`ChatView` 把 `ATTEMPT_INVALIDATED` 作为流式轮次边界，仅成功尝试可成为最终回答；`finish_reason=length` 单独记为 `TRUNCATED`，保留正文但不作为自然成功；子代理只有 `DONE` 才算成功。
- **工具线程**：`AgentLoop.pool` 是每个会话的工具池（默认 4 线程）；同批工具可并行提交，但结果按调用顺序进入历史。取消/停止由 `interrupt()` 置 stopped、取消 LLM 或活跃 future；`ToolBatch` 有取消窗口二次检查；`activeTools` 在 Callable finally 中真实计数，新用户回合最多等 5 秒让忽略中断的旧工具退出，超时以错误拒绝本轮。
- **MCP 连接线程**：`McpManager.ensureConnectedAsync` 后台连接；`epochs` 使旧连接/断开后的迟到回调失效；普通 stdio 写帧进入唯一 `mcp-stdio-writer` 线程和 256 有界队列，初始化通知由 `notifyExecutor` 同步直写；状态变化通知 Settings 面板。
- **后台恢复/关闭**：`SessionManager.restoreAllSessionsAsync` 在后台恢复历史，`restoreCompleted` 供 UI 区分“正在恢复”与真实空态；关闭时先停止运行中会话并等待工具池清理，再回收 MCP/临时资源。
- **活动面板**：`SessionController.Activity` 记录最近 100 个子代理（编号/任务说明/起止/终态/完整报告/结构化日志尾部最多 6000 字符：时间 + 类别 THINK/CONTENT/TOOL/OK/ERR/NOTICE + 展示文本，另保留旧纯文本 `logText()` 兼容），仅内存，不写主历史。`ActivityPane` 在 `MainWindow` 的 `HBox(VBox(chatHost, todoPane, inputView), activityPane)` 右侧 388px 独立整列展示（页签栏下方到窗口底部），每秒刷新；打开时左侧正文/任务进度条/输入框整体收窄但保持同一条 740px 内容列对齐。卡片按编号升序且默认全部收起，点击展开/收起：运行中显示“最近日志/实时更新”（时间戳 + 分类着色，连续思考/正文分片合并为一条，工具调用带参数摘要、结果取输出首行），完成显示完整“最终报告”，失败显示“失败详情”错误框（均不显示过程日志，报告不截断，不回退日志）；卡片摘要为任务说明首行截断 + 剩余文字单行副标题，完整任务说明在 Tooltip，不再显示“初始任务”段。子代理细节只在活动面板（`ChatView` 仍防御性过滤原始 subAgentId 事件），且子代理禁用 TodoWrite（防覆盖主会话共享 TodoList）。

## 3. 核心数据流（一轮）

1. `InputView.onSend` 取得文本/图片（`InputChip` 图片），交给 `SessionManager.send` / `CommandDispatcher`（斜杠命令本地执行，不发模型）。
2. `SessionManager.runTurnTask` 在会话单线程设置 `running`、`lastActivityAt`，调用 `AgentLoop.runUserTurn`。用户消息、挂起补充、技能加载先整理入 `Session.messages`。
3. `TurnEngine`（主/子共用）循环：
   - `ModelTurnRunner` 用 `SystemPromptBuilder` + 历史 + `ToolRegistry.schemas` 构造请求，`DeepSeekClient.streamChat` 消费 SSE 并校验每个数据帧、终止信号、finish 原因、工具调用结构/完整 JSON 参数；任一畸形使整次尝试无效并抛可重试的 `MALFORMED_RESPONSE`。HTTP 200 error 帧也终止本次读取；客户端以空工具列表收尾并通知 `onServerError`，由 `ModelTurnRunner` 按 error 帧类别作废尝试并重试（`completeChat` 则抛可重试异常）。
   - 流式增量通过 `AgentUi` 发到 `EventList`；`ChatView` 在 FX 合并队列刷新段，主代理最终回答在轮末转 `MarkdownAnswerView`。
   - 若模型返回工具调用：`ToolBatch` 并行执行 → `ToolOutputGate` 限制入历史长度、超长落盘 → 写 `Message.toolResult` 并持久化 `toolOk` → 交回模型继续。
   - 本轮结束时：合法回复无工具调用即提交 assistant 正文并 `DONE`；有工具调用则执行并继续。`ModelTurnRunner` 对空回复/仅思考、以及非关键词/非灵豆的 HTTP 200 error 帧丢弃后原请求重试最多 2 次（灵豆限额同样 2 次）；超时、断流、命中四约定关键词的服务异常或畸形响应走既有长重试，即使已经流式显示过部分正文也丢弃该尝试并从空累积器重试。`length` 保留正文、丢弃截断的工具调用并返回 `TRUNCATED`；`content_filter` 为拒绝错误；子代理不得把截断/畸形/空结果报成功。
   - `ContextManager` 估算/校准 token，按阈值压缩或触发硬闸；`ToolBatch` 连续失败注入止损提醒。
4. 轮末输出统计行（`STATS`）、持久化会话、刷新 `SessionHandle` 状态；`MainWindow` 更新状态图形（运行中 spinner、完成绿点/失败红点/提问黄点）、页签标题。出错时 `SessionController.onError` 标 `failed` 并在聊天区显示错误横幅。
5. 用户停止：`SessionManager.stop` 设置停止标志并调用 `AgentLoop.interrupt`；已提交的工具 future 取消；未提交/取消的调用补充错误结果，半轮历史清洗；手动 `/compact` 在停止后重新运行不受旧停止标志影响。

## 4. 存储模型（D-01）

目录 `<jarDir>/session/<workspaceName>/`：

| 文件 | 作用 |
|---|---|
| `<id>.json` | 完整原子快照（唯一 `.json.tmp` + ATOMIC_MOVE），含 `persistRevision`、消息、todos、usage、pending 补充等 Session 字段。 |
| `<id>.jsonl` | 增量日志，每行 `_type=delta` + `persistRevision` + 完整元数据 + 仅本次新增的 `messages` 切片；一次保存仅追加新增消息。 |
| `<id>.meta` | `SessionMeta`（id/createdAt/preview），列表恢复优先读取，避免整份会话解析；旧会话无 meta 回退整 JSON。 |
| `<id>.assets/<sha256>.<ext>` | 会话图片资产，内容寻址去重；新写盘只存 `ImagePart.asset`，内存与加载时可按需还原 base64。 |

- **保存**：`SessionStore.save` 首次/结构变化/每 20 条增量时重写原子快照并清理日志；否则把当前消息尾切片替换后序列化为 delta 追加（不重写整份快照）。追加前对已保存前缀做消息指纹比对：压缩/截断/替换导致前缀变化立即回退全量快照，避免错误拼接历史。
- **加载**：快照 JSON + `persistRevision` 之后严格连续的日志行；旧 revision 被快照覆盖跳过；日志损坏/截断尾部在最后完整行停止。加载后恢复外部图片资产；旧内联 base64 仍可读取并在下一次保存迁出。
- **删除**：同时删除 `.json/.meta/.jsonl/.assets`；临时目录由 `SessionTempCleaner` 兜底。元数据（重命名/置顶/归档）经会话单线程 `persistAsync` 保存，已删除会话跳过，后台失败只 stderr。
- 这是会话级增量日志，不是数据库 WAL；没有跨进程文件锁。

## 5. 配置、安全与工具装配

- `Config.load` 资源默认值 + jarDir 外部覆盖，首次生成 `config.properties`；`Config.set` 临时文件 + 原子替换，失败回滚并返回 false。`workspace.json/model.json/mcp.json/tools.json` 均走 `AtomicFiles.writeBytes` 唯一临时名原子写。
- `ModelConfig.agileUserId` 存在每个模型的 `model.json` 条目中（旧条目缺失为 null，按未配置处理）；`SessionManager.newLlm` 把它传入 `DeepSeekClient`，统一请求构造在值非空时加 `agile-user-id` 请求头（主代理/子代理/压缩请求共用，deepseek/qwen 均发送），留空不发；模型修改/激活经 `applyModelChanged` 换新客户端后下一轮生效。
- `WorkspaceManager.load` 跳过空名坏项；缺失/非法/相对 `workDir` 按 jarDir 兜底；`WorkspacePaths.resolve` 相对项目目录解析 `projectMd/projectSkillsDir`，修复 CWD 漂移。
- **授权与路径**：确认弹层、危险命令判定与工作区路径守卫已全部移除；`Tool` 不再有高危声明，工具调用不弹确认。设置只保留技能目录、发送键、模型/MCP/工具管理。Read/Write/Edit/Glob/Grep、Excel/Word、SSH 本地路径和 Bash 纯 `cd` 均可访问任意本地路径；非权限类安全/正确性限制仍保留（SQL 只读校验、Excel 公式 DDE/外部引用防护、格式/编码限制、Read 64MB 上限、SFTP 下载/改名不覆盖已有目标等）。
- **工具注册**：`SessionManager.newRegistry` 注册 Read/Write/Edit/Glob/Grep/Bash 与可插拔工具（经 `ToolPluginManager.gate` 按 `tools.json` 启用，拉模式过滤）；`AgentLoop` 构造器注册 Task/Skill/TodoWrite/AskUserQuestion；MCP 工具由 McpManager 连接成功后接入。`ToolRegistry` 的 register/get/all/schemas/contains 同步。
- **内置工具边界**：`AtomicFiles` 唯一临时文件原子替换/失败普通替换校验；`PathLocks` 256 stripe，Windows 路径小写归一；Read 64MB 上限；ToolOutputGate 30k/Read 100k；Bash 超时与 locale 探测；Glob/Grep 预算。
- **插件**：Excel 公式纯计算函数白名单 + 200k 单元格写入预检；Docx 原子写与长度上限；数据库 SQL 守卫拒绝多语句、SELECT INTO、EXPLAIN PLAN/ANALYZE 等，setReadOnly 失败拒绝，危险 JDBC URL 属性拒绝，结果/CLOB/BLOB 限长；SSH/SFTP `.part` 临时下载、拒绝覆盖已有目标，host key 不校验且凭据明文（不属已修范围）。
- **MCP**：`McpManager` 管理 `McpServer.State` 与工具表；`AjMcpClient` 封装库客户端，`MinionStdioTransport` 自研 stdio 传输，SSE/Streamable HTTP 用库；连接/重连/状态通过 Settings 列表呈现。

## 6. 关键界面与交互约束

- **C-09 过程折叠**：轮末 `ChatView.foldCompletedTurn` 让最终答复与主代理最近 6 个工具调用卡保持可见；更早的工具卡、思考卡、子代理卡及所有中间回复正文折叠到原位插入的“工作过程 · N 步”摘要（N 为被折叠条目数）。摘要纳入 `segs`/`getChildren` 同步、200 段截断与焦点治理；重放 `ANSWER_FINAL` 同样尝试；最终回答、log-error/log-warn、提问、系统统计与用户输入永不隐藏。即使只折叠 1 条也显示摘要，没有折叠项时不显示。摘要点击挂在 row 的 `MOUSE_CLICKED` 事件过滤器（捕获阶段）：摘要正文是 MessageTextArea，真实皮肤会消费冒泡点击，挂在 `setOnMouseClicked` 会收不到。
- **C-10**：`SessionController.Activity` 由 onSubAgentStart/Thinking/Delta/ToolCall/ToolResult/Done/Failed/Notice 更新；`onSubAgentNotice` 只追加过程提示，终态必须由 Done/Failed 显式给出（重试提示不能提前判失败）。`ActivityPane` 按 HTML 预览显示顶栏（呼吸点/统计/筛选计数着色）、默认收起的卡片、按编号升序列表、底部提示与彩色图例；运行中展开显示结构化“最近日志/实时更新”，完成显示完整“最终报告/已结束”，失败显示“失败详情/已结束”错误框（不回退日志、不截断报告，不显示“初始任务”段）；`ChatView.onEventFx` 过滤 `subAgentId>0` 的 THINKING/CONTENT/TOOL_RESULT 及普通 TOOL_CALL，只保留开始/完成摘要以及警告/错误/AskUserQuestion。每会话活动仅内存，面板可关闭/切会话收起。
- **Todo 进度栏**：`TodoProgressPane` 位于左侧聊天列 `chatHost` 与输入框之间（活动面板打开/关闭时都与正文、输入框保持同一条 740px 内容列对齐）；外层透明、内层 `todo-card` 最大宽 740px 居中、两侧留 24px，与 `InputView` 的 740px 内容列对齐（窄窗口随宽度收缩）。每秒从 `Session.todos.snapshot()`（TodoList 读写同步）取快照，仅当清单非空且未被收起（`dismissed`）时显示。折叠一行显示 `ProgressBar` 完成比、当前未完成任务与展开控件；点击/Enter/Space 展开任务列表（ScrollPane 最大高188px），占据高度使上方 `chatHost` 收缩。用 sessionId+展开态+任务文本指纹避免重复重建，切会话自动折叠。用户继续输入（`AgentLoop.runUserTurn` / `offerSupplement` / `answerAskUser` / `resumePendingAsk` 与会话本地斜杠命令）调用 `TodoList.dismissCompleted()`：只在清单非空且全部完成时标记 `dismissed`，保留 items 并将状态随 Session 持久化；未完成清单不受影响，TodoWrite 再次 `replace` 写入新清单时解除收起重新显示。已完成且未收起的清单忽略空 items 替换（模型轮末空清空不会让进度栏未发消息就消失）；`SubAgentLoop.SUB_POLICY` 禁用 TodoWrite，防子代理写共享 `Session.todos`；`restoreSession` 用 `restoreFrom` 整体复制 items+dismissed，不能重置收起态。
- **会话顶部工具按钮**：搜索按钮切换标题与内联 TextField；视图按钮直接切换 `SessionListView.showArchived`，tooltip/accessibleText 随状态在“点击显示归档/点击隐藏归档”间切换。“子代理活动 N”按钮只在当前会话有内存 Activity 时可见（定时/激活时同步）。
- **滚动**：`AutoScrollPolicy` 的 userPaused 状态与 vvalue 监听解耦；上滚暂停追尾，vvalue≥0.999 或“回到底部”按钮/新一轮发送重置。Dock 是运行指示器和回到底部按钮。
- **输入**：`InputView` 草稿按 sessionId 独立保存（文本、光标、chips、粘贴/占位状态），bindSession 切换保存/恢复，发送同步异常回滚；图片编码后台线程，回来校验当前会话及数量；设置窗按钮为“关闭/保存”，基础设置的技能目录在点「保存」时写入并关闭窗口（保存失败弹错且不关窗），发送键勾选即时写回配置，模型/MCP/工具操作即时生效。基础设置只包含技能目录与发送键，不再有任务结束协议或访问策略开关。

## 7. 扩展点

- 新增内置工具：实现 `Tool` → 在 `SessionManager.newRegistry`（或 `AgentLoop` 构造器）注册 → 加参数错误与取消路径测试。
- 新增可插拔工具：实现 `ToolPlugin` → `ToolPluginManager` 装配 → `ToolsPane`/PluginUi 一行配置入口 → 单测；开关只控制 schema/描述注入（`newRegistry` 拉模式过滤）。
- 新增 MCP 传输/工具：在 `McpManager.transportFactoryOf` 接传输；工具由 `McpManager` 连接后自动代理注册。
- 新增技能：`skills/<名>/SKILL.md` + YAML frontmatter；或者项目级目录；无需代码。
- 新增 GUI：放 `gui/`，跨线程回调必须 `Platform.runLater`；不直接依赖 core 内部实现细节；保留 JDK8 / JavaFX8 API。
- 新增配置：`Config.get` 默认值 + `src/resource/config.properties`（除非特定文档说明缺省即可）+ README/设置 UI；工具/模型/MCP 配置放对应 JSON store，不进 config.properties。

## 8. 常量与验证

- 工具并行池默认 4；`ToolBatch.STUCK_THRESHOLD=30`；压缩触发/保留/危险区阈值见 `ContextManager`；`DeepSeekClient` READ_TIMEOUT=300s、first-token=240s、重试墙钟=12min；`SessionStore.SNAPSHOT_EVERY=20`；Read 64MB/工具输出 30k/100k；MCP reconnect 超时 10s；C-10 活动最多100条/日志尾部6000字符。
- 当前测试：`mvn -o test` → 134 suites / 1436 tests，0 failures/errors/skipped；`mvn -o package -DskipTests` 成功（2026-12-31）。真实外部网络/数据库/MCP/SSH 未做自动化集成；只做临时文件/mock/本地进程测试。
- 完整实施与待办见 [OPTIMIZATION-CHECKLIST-2026-12-26.md](OPTIMIZATION-CHECKLIST-2026-12-26.md)；当前使用说明见 [README.md](../README.md)。
