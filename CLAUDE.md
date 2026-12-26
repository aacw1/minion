# CLAUDE.md — minion 开发指引

minion 是面向 Win7/JDK8 的单模块 JavaFX 8 桌面代码开发助手，对接 OpenAI 兼容的 deepseek/qwen 模型。GUI 是唯一界面，CLI 已移除。

依赖：gson、okhttp 4.12 / okhttp-sse、aj-mcp-client 1.5（含 jackson/slf4j-simple）、snakeyaml、flexmark 0.62.2、mysql-connector-j 8.0.33、postgresql 42.7.4、ojdbc8、poi-ooxml 5.2.5（log4j-api 经 log4j-to-slf4j 桥接）、jsch 2.28.7；junit4 + mockwebserver 测试。产物 `target/minion-0.1.0.jar` 约 37MB（以实际构建为准；需要含 JavaFX 的 JDK 8）。

## 常用命令

```bash
mvn -o test                         # 离线全量测试（本机约 128 suites / 1453 tests）
mvn -o package '-DskipTests'        # 打包 target/minion-0.1.0.jar
java -jar target/minion-0.1.0.jar   # 或双击；Boot 自带控制台/JDK8/PRISM 自举
```

- 新建/修改配置时：`src/resource/config.properties` 是默认值，`Config.get` 也会按缺省兜底；`workspace.json/model.json/mcp.json/tools.json` 在 jarDir，不是源码目录。
- 任何写入 `src/resource` 的文件注意编码 UTF-8；代码/注释/文档/commit 用中文（commit conventional 格式）。
- 需要离线；不要添加网络下载依赖。

## 包结构（详见 docs/ARCHITECTURE.md）

```text
com.minion
├── Boot / Main              自举、依赖装配、退出收口
├── gui/
│   ├── MainWindow           侧栏/页签/消息区/输入区/运行指示器/C-10 ActivityPane 停靠列
│   ├── chat/                ChatView、ActivityPane、MarkdownAnswerView、MarkdownRenderer、CollapsibleText、MessageTextArea
│   ├── sidebar/             SessionListView、WorkspaceListView、WorkspaceSidebarMetrics
│   ├── input/               InputView、InputChip、SuggestionPopup、CompletionParser
│   ├── command/             CommandDispatcher（/help /skills /skill /compact /tokens）
│   ├── dialog/              SettingsDialog（5 个导航项）、WorkspaceFormDialog；ConfirmSheet 仅兼容遗留
│   ├── plugin/              ToolsPane、DataSourceDialog、SshConnectionsDialog、PluginUi
│   ├── icon/ theme/ confirm/ StatusDot/RunningIndicator/ResizeHelper/TitleBar/EmptyWorkspaceView
│   └── session/             SessionManager、SessionHandle、SessionController、EventList、AutoScrollPolicy、ViewCache
└── core/
    ├── agent/               AgentLoop、SubAgentLoop、TurnEngine、ModelTurnRunner、ToolBatch、ToolCallExecutor、ContextManager、Session、TodoList …
    ├── llm/                 DeepSeekClient、LlmClient、Message、ImagePart、Usage*
    ├── context/             ContextManager、ContextCompressor、TokenCounter
    ├── tools/               Tool 接口、ToolRegistry、10 个内置工具、AtomicFiles、PathLocks、PathsGuard、ToolOutputGate
    │   ├── db/ excel/ docx/ ssh/ plugin/ mcp/  （数据库/Excel/Word/SSH/SFTP 插件与 MCP 代理）
    ├── mcp/                 McpManager、AjMcpClient、MinionStdioTransport、McpStore、McpServer …
    ├── skills/ context/ storage/ config/
    └── storage/SessionStore  JSON 快照 + JSONL 增量日志 + meta + assets
```

## 文档入口

- 用户使用说明/限制：[README.md](README.md)
- 架构与线程/存储/数据流：[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- 开发规约与 API 契约：[docs/CONVENTIONS.md](docs/CONVENTIONS.md)
- 当前完成/待优化状态：[docs/OPTIMIZATION-CHECKLIST-2026-12-26.md](docs/OPTIMIZATION-CHECKLIST-2026-12-26.md)
- 历史审查快照：[docs/archive/optimization/](docs/archive/optimization/)；历史设计/计划：[docs/superpowers/](docs/superpowers/)（不代表现状，以源码/新文档为准）

## 扩展点

- 新增内置工具：实现 `Tool`（name/description/schema/execute/isHighRisk）→ `SessionManager.newRegistry`（或 `AgentLoop` 构造器）注册 → 拒绝/错误路径测试。`isHighRisk` 仍可声明，但当前 `ConfirmGate` 恒放行，不弹确认。
- 新增可插拔工具：实现 `ToolPlugin` → `ToolPluginManager` 装配（excel/docx/mysql/postgresql/oracle/ssh）→ `ToolsPane` 配置入口 → 单测。插件开关只控制 schema/描述注入；不启用不注入。
- 新增 MCP 传输/能力：看 `McpManager.transportFactoryOf`、`AjMcpClient`、`MinionStdioTransport`；连接状态/工具注册由 McpManager。
- 新增技能：`skills/<名>/SKILL.md`（YAML frontmatter name/description/metadata），无需代码；项目级技能目录同名覆盖内置。

## 核心规则（必须保持）

1. **JDK 8 + JavaFX 8**：不用 var、List.of、switch 表达式等 JDK9+ 语法；新依赖要 JDK8 字节码（≤52）且尽量轻，写进设计说明。
2. **API 契约**：assistant 历史 `reasoningContent` 原样回传；`tool_call.id` ↔ `Message.toolCallId` 完整配对；assistant 消息必须有 content 或 toolCalls，半轮在异常/中断/轮数上限时清洗（AskUserQuestion 挂起保留特例）；修复畸形 tool arguments 后写回历史。
3. **工具错误返回失败 `ToolResult`**，LLM/网络错误用 `LlmException`；UI 不抛未处理异常。工具结果入历史前必须走 `ToolOutputGate`。
4. **并发**：工具结果按调用顺序入历史；`ToolRegistry`、取消 `inFlight`、`ToolBatch.activeTools`/ToolBatch 计数有并发不变量；`AtomicFiles`/`PathLocks` 不要绕过。新增共享状态必须说明线程归属；跨线程 UI 一律 `Platform.runLater`。
5. **持久化**：`SessionStore` 是快照+JSONL 增量（每 20 条或消息前缀变化/压缩时重写快照），别直接写 `<id>.json`；图片外置 `.assets`；列表索引 `.meta`。写入前注意 Session 锁及 store 的 synchronized。
6. **权限语义**：空间外读写、跳过确认固定开启，旧确认白名单键被忽略；不要再加会阻塞工具的确认弹窗（ConfirmGate/GUiConfirmUi/ConfirmSheet 仅兼容遗留），不要在设置页恢复旧权限开关。用户已取消 C-05 删除撤销缓冲，删除保持即时。
7. **配置/文档同步**：新增配置在 `Config` 的 getter + 默认资源/README/设置 UI 中同步；更新行为时同步 README/ARCHITECTURE 必要段落；不要往 `tools.json` 放 config.properties 的键。四类 JSON store 用 `AtomicFiles.writeBytes`。
8. **设计先行**：大的功能/架构/协议改动先写 `docs/superpowers/specs/<日期>-<主题>-design.md`，用户确认后实施；旧设计文档可能过期，以当前源码和 `docs/OPTIMIZATION-CHECKLIST-2026-12-26.md` 为准。
9. **验证**：完成前至少 `mvn -o test -q`（或相关全类 + compile，并在最终汇报写清范围）；UI/异步改动同时验证历史回放/取消/关闭等路径；已知未做真实外部服务集成测试要明确写限制。
10. 不自证完成：有测试/构建证据才说完成；不要修改用户未授权范围，历史 spec/plan 除明确整理外尽量保留原文。
