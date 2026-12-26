# CLAUDE.md — minion 开发指引

minion：类 Claude Code 的代码开发助手（GUI），Java 实现，对接多供应商 LLM（deepseek/qwen，OpenAI 兼容协议）。
JDK 8 + Maven 单模块。GUI 为唯一界面（JavaFX 8，JDK 自带 jfxrt）。依赖：gson、okhttp 4.12、okhttp-sse 4.12、aj-mcp-client 1.5（MCP 标准客户端，含 jackson/slf4j-simple）、snakeyaml、flexmark 0.62.2，mysql-connector-j 8.0.33（排除 protobuf-java）、postgresql 42.7.4、ojdbc8 21.9.0.0，poi-ooxml 5.2.5（Excel/Word 读写，JDK8；排除 log4j-api，经 log4j-to-slf4j 2.21.1 路由到 slf4j-simple；fat jar 共约 37MB；shade ServicesResourceTransformer + 显式 Class.forName 双保险）；数据库仅只读查询、每次新建连接不落池（测试：junit4、mockwebserver 4.12）。

## 常用命令

    mvn package   # 构建（产物 target/minion-0.1.0.jar，含依赖；必须 JDK8 含 JavaFX）
    mvn test      # 运行测试
    软件运行位置: 工作空间\minion-0.1.0.jar   # 启动 GUI（jar 自举：自动开控制台、自动探测/切换 JDK 8；双击 jar 亦可）
    代码位置: 工作空间

## 包结构（详见 docs/ARCHITECTURE.md）

    com.minion
    ├── Boot        自举入口（shade mainClass）：PRISM/控制台/JDK8 探测与自动切换 → Main
    ├── Main         入口：装配配置/技能/可插拔工具/MCP → SessionManager → MinionApp；退出钩子统一收口（manager.shutdown + mcpManager.shutdown）
    ├── gui/         JavaFX 界面
    │   ├── MainWindow        主窗口（无边框自绘标题栏 TitleBar、GridPane 25%/75% 不可拖拽、ResizeHelper 缩放、状态点呼吸动画 StatusDot）
    │   ├── EmptyWorkspaceView  无工作空间引导（workspace.json 缺失/空列表时替换消息区空白占位）
    │   ├── MinionApp         Application 启动（静态注入 Config/WorkspaceManager/ModelManager/SessionManager）
    │   ├── sidebar/          SessionListView（会话列表）、WorkspaceListView（工作空间列表）
    │   ├── chat/             ChatView（消息区）、MarkdownRenderer + BlockNodeFactory（flexmark 渲染）
    │   ├── input/            InputView（0.618 黄金比例居中大框+竖分割线+@//补全弹层）、SuggestionPopup、CompletionParser
    │   ├── command/          CommandDispatcher（斜杠命令本地分发，结果入事件流不发 LLM）
    │   ├── dialog/           SettingsDialog（设置窗五页签）、ConfirmSheet（高危确认底部卡片）
    │   ├── theme/            Theme（弹窗深色挂载）
    │   ├── confirm/          GuiConfirmUi（Platform.runLater 投递 ConfirmSheet，poll 等待）
    │   ├── plugin/           ToolsPane（设置窗「工具」页，excel 第一行、docx 第二行）、DataSourceDialog、SshConnectionsDialog、PluginUi
    │   └── session/          SessionManager（多会话并行/工作空间 CRUD）、SessionHandle、EventList
    └── core/
        ├── agent/   AgentLoop（主循环，构造器自动注册 TaskTool/TodoWriteTool）、SubAgentLoop、Session、TodoList
        ├── llm/     DeepSeekClient（SSE 流式，close() 释放 okhttp）、LlmClient 接口（cancel/close 默认空实现）、Message（reasoningContent 原样回传）
        ├── tools/   Tool 接口 + 10 个内置工具 + ToolRegistry（带插件 gate）+ db/（只读数据库）+ excel/（Excel 读写）+ docx/（Word 读写）+ plugin/（可插拔工具）+ mcp/（McpProxyTool）、SchemaGenerator、ConfirmGate、PathsGuard
        ├── mcp/     MCP 客户端：McpManager（状态机/惰性连接/路由）、AjMcpClient（aj-mcp-client 包装，三传输）、McpCommands、McpJson、McpStore（mcp.json）、McpServer
        ├── skills/  SkillManager（scanTree 递归扫描）、SkillSet（内置+项目合并快照）、Skill（YAML frontmatter 解析）
        ├── context/ 上下文压缩、token 统计
        ├── storage/ 会话落盘（原子写）
        └── config/  Config（config.properties）、WorkspaceManager（workspace.json 原子写；缺失/损坏为空列表，不建默认空间）、ModelManager（model.json）、WorkspacePaths（相对路径按项目路径解析）

## 扩展点

- 新增工具：实现 `Tool`（name/description/schema/execute/isHighRisk）→ SessionManager.newRegistry 注册；高危加 isHighRisk
- 新增可插拔工具：实现 `ToolPlugin` → ToolPluginManager 装配（tools.json 段名=pluginId 标签，顺序即设置页行序；excel 固定第一行、docx 固定第二行）→ ToolsPane 加一行 → 附单测
- 新增技能：`skills/<名>/SKILL.md` + YAML frontmatter（name/description/metadata），无需代码
- 新增 GUI 界面：gui/ 内新组件；跨线程回调一律 Platform.runLater 包装

## 核心规约（详见 docs/CONVENTIONS.md）

1. JDK 8 兼容；新依赖必须 JDK8 兼容且在设计文档写明理由（flexmark 用 0.62.2，0.64.x 为 Java 11 字节码）
2. 新代码落位：工具→core/tools、界面→gui、模型→core/llm；core 内经接口+构造注入，不新增循环依赖
3. 错误处理：LLM 错误抛 LlmException；工具错误返回失败 ToolResult 给模型自调
4. API 契约（防回归）：reasoning_content 原样回传；tool_call↔tool 消息完整配对，否则 400
5. 新增配置项同步 src/resource/config.properties 默认值与外部生成逻辑；可插拔工具启停/数据源配置属 tools.json（ToolStore/ToolPluginManager 管理），不进 config.properties
6. 设计先行：功能先写 docs/superpowers/specs/<日期>-<主题>-design.md，用户确认后再实施
7. 完成前自查：mvn compile + 相关测试通过；改动同步更新 README 与设计文档
8. 新增可插拔工具必须四件套齐备（接口实现 / ToolPluginManager 装配 / ToolsPane 一行 / 单测）；设置页工具开关=描述注入开关，不启用绝不注入

## 文档与约定

- 架构/类路径：docs/ARCHITECTURE.md；开发规约：docs/CONVENTIONS.md；使用说明：README.md
- 资源目录是 src/resource（非 src/main/resources，pom 已配置）
- 文档、注释、commit 均用中文（commit 用 conventional 格式）
- 设计文档在 docs/superpowers/specs/，实施计划在 docs/superpowers/plans/
