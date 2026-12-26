# minion 架构 — 功能类路径

> 后续开发的类路径与扩展点指引。开发规约见 [CONVENTIONS.md](CONVENTIONS.md)，用户使用见 [README.md](../README.md)。
> 若本文与代码不一致，以代码为准并更新本文。

## 1. 包结构总览

```
com.minion
├── Boot                    自举启动器（shade 打包入口）：PRISM/控制台/JDK8 探测与重启，--relaunched 防循环
├── Main                    入口：装配配置/技能/可插拔工具/MCP/GUI，启动 JavaFX 主窗口（GUI 为唯一界面，CLI 已移除）
├── gui/                    JavaFX 界面：主窗口、侧栏、聊天渲染、输入、弹窗、确认、图标、会话管理、plugin/（工具页与配置弹窗）
└── core/
    ├── agent/              TurnEngine（共享回合引擎：压缩→模型回合→工具批次→下一轮，主/子共用）、AgentLoop（主代理壳）、SubAgentLoop（子 agent 壳：报告落盘+带编号事件）、ModelTurnRunner（单次模型回合：流式+长重试+零增量闸门+数据异常继续，主/子共用）、ToolBatch + ToolCallExecutor（工具批执行/取消/止损，主/子共用）、CompressionCheckpoint（压缩检查点，主/子共用）、Interruptible（可中断等待）、SubAgentUi（子代理事件适配）、Session、TodoList、SystemPromptBuilder、TitleGenerator、RetryPolicy（重试策略：按类别 5s/30s、墙钟 12 分钟）、RetryProgress（重试进度值对象）
    ├── llm/                DeepSeekClient（SSE 流式，内置 deepseek/qwen 思考参数适配）、Message、ImagePart（图片内容块，content 数组化）、ToolCall、Usage、UsageTracker
    ├── tools/              Tool 接口、ToolRegistry（带插件 gate）、10 个内置工具、db/（只读数据库）、excel/（Excel 读写）、docx/（Word 读写）、plugin/（可插拔工具）、mcp/（McpProxyTool）、PathsGuard
    ├── mcp/                MCP 客户端：McpManager（状态机/惰性连接/路由）、AjMcpClient（aj-mcp-client 包装，传输工厂+重试+诊断）、MinionStdioTransport（stdio 传输：读循环容错/UTF-8/LF 帧/握手通知脱离读线程/退出诊断）、McpCommands、McpJson、McpStore（mcp.json）、McpServer
    ├── skills/             SkillManager（scanTree 递归扫描）、SkillSet（内置+项目合并快照）、Skill（YAML frontmatter 解析）
    ├── context/            ContextManager、ContextCompressor、TokenCounter
    ├── storage/            SessionStore、SessionTempCleaner
    └── config/             Config、WorkspaceManager、ModelManager（workspace.json / model.json）、WorkspacePaths（相对路径按项目路径解析）
```

## 2. 各包职责与关键类

### com.minion（根）

- `Boot`：shade 打包入口（自举启动器：PRISM/控制台/JDK8 探测与重启，--relaunched 防循环），直启或子进程调用 `Main` 进入正常装配；默认 `prism.order=es2,sw`（可用 `-Dprism.order` / `MINION_PRISM` 覆盖）
- `Main`：程序入口。装配 Config / WorkspaceManager / ModelManager / SkillManager（技能扫描）/ McpManager（MCP，惰性连接）/ ToolPluginManager（可插拔工具）/ GuiConfirmUi，构造 `SessionManager`（deferRestore=true，只建空间上下文）后 `MinionApp.start` 启动 JavaFX；窗口显示后历史会话在后台恢复。退出钩子统一收口：manager.shutdown（会话+LLM+MCP 子进程）。`Config.jarDir()` 为 jar 所在目录（配置文件与会话目录基准）。

### gui/

| 类 | 职责 |
|---|---|
| MinionApp | JavaFX 启动（Application），静态注入 Config/WorkspaceManager/ModelManager/SessionManager |
| MainWindow | 主窗口：无边框自绘标题栏（TitleBar）+ 固定 286px 侧栏（会话区 61.8% / 工作空间区 38.2% 黄金比例分高、工作空间按 38px 整行取整（默认 760 高 6 行，非空固定占份额、空列表 1 行，超出内部滚动，见 `gui/sidebar/WorkspaceSidebarMetrics` 与 docs/superpowers/specs/2026-12-21-侧栏黄金比例-design.md），右侧页签栏+消息区+输入区（外包 StackPane 承载 ConfirmSheet））；关闭确认 confirmClose 由关闭按钮与系统关闭共用；右侧顶部页签栏（tabs-bar，空页签整行隐藏，右侧附当前工作空间面包屑）selectedItem 监听激活会话（启动/切空间用 suppressingTabSelect 补齐页签防误激活，关页签自动激活邻接会话）；消息区贴底自动滚动经 AutoScrollPolicy；会话视图缓存为 `ViewCache`（LRU 上限 4，淘汰/删除/切空间回调 `bind(false)` 解绑事件流，防 20 个会话 = 4000 个 TextArea 常驻）；页签状态点/Tooltip 每页签复用同一节点（running/askPending 变化按黄/绿/空闲 update 颜色与呼吸，关闭时 stopPulse——旧实现每次 updateTab 新建 Circle 且不停旧 Timeline，每回合约泄漏一个无限动画）；页签右键菜单（Tab.contextMenu，关闭其他/关闭所有，均只关页签不删会话；批量关闭统一确认一次、一次性 removeAll 防邻页签自动激活复活、单页签 × 复用同一收尾；见 docs/superpowers/specs/2026-12-17-页签右键关闭-design.md）；消息区视口缓存按实际管线分流（sw 开 CacheHint.SPEED、es2 关，见 RenderPipeline）；运行指示器归属 `indicatorSession`（点击会话行/页签立即切换、事件按句柄过滤；压缩/重试/运行起点（runStartedAt）快照存于 SessionHandle，切换会话不串台，已用时按会话起点续计不归零）；运行指示器改底部居中 740px 对齐 Dock 胶囊（滚动层外，不随正文滚走，新增已用时）；无工作空间时空状态由 `applyWorkspaceAvailability()` 单一入口切换（正文 480px `EmptyWorkspaceView` 引导卡、输入区隐藏、会话新建禁用、侧栏空提示） |
| TitleBar | 自绘标题栏：珊瑚品牌标 + 应用名 + 静态模型 pill（绿点 + 模型名）+ 设置/最小化/最大化/关闭图标按钮（拖动移动/双击最大化；模型切换仍走设置窗） |
| ResizeHelper | 无边框窗口边缘/四角拖拽缩放（8 个透明区域） |
| RenderPipeline | 运行时管线探测（反射 `GraphicsPipeline.getPipeline()`，回退 `prism.order` 首项）：`isSoftware()` 仅用于消息区视口缓存开关（sw 开、es2 关） |
| sidebar/SessionListView、WorkspaceListView | 会话/工作空间列表（新建、切换；会话项悬停重命名/删除；会话状态点绿=运行中/黄=等待回答且带呼吸，`updateStatus` 只更新当前可见 cell 不整表重建；工作空间项悬停修改/删除（重命名并入修改弹窗）；当前工作空间名称右侧主色圆点标记（SVG）；名称用 cell-text 样式类显式上色；会话时间 60 秒周期刷新，isHoverButton 防按钮点击误切换；工作空间可拖拽排序；会话项非悬停显示最近消息时间；会话项长标题/摘要省略号截断（无横向滚动条）） |
| sidebar/TimeFormatter | 消息时间格式化：ts 与 now 的相对距离（<1min→"1m"、<1h→"Nm"、<24h→"Nh"、≥24h→"Nd"），ts<=0（旧数据）返回 null 不显示 |
| chat/ChatView（消息流：用户右侧气泡 / AI 头像+正文 / 思考卡 / 工具卡 / 错误横幅 / 系统脚注；正文列 740px 上限居中，流式/中间输出行内为只读 MessageTextArea（最终回答为 MarkdownAnswerView）；正文高度自适应无内部滚动条）、MarkdownRenderer、BlockNodeFactory、MarkdownAnswerView、StreamingPlainText | 每会话一个 ChatView 绑定其 EventList（重建 + bind 重放存量）；**最终回答 Markdown（2026-12-23）**：仅主代理轮末仍活跃的 REPLY（运行中由 STATS 触发）或历史重放中「有正文且无 toolCalls」的 assistant 消息（随后追加 `ANSWER_FINAL` 标记）在定稿时由 `MarkdownAnswerView` 渲染为结构化 JavaFX 富文本（BlockNodeFactory 对段落/列表/表格内 Text 显式 setFill，样式类 md-*；标题、粗斜体/删除线、行内代码、有序/无序列表、引用、表格、代码块、分隔线）；流式期间与思考/工具卡/子代理/工具调用前过渡文字仍为纯文本 `MessageTextArea`。最终回答底部「复制回答」复制原始 Markdown（流式缓冲清空后仍可复制），「纯文本」切回同一只读 TextArea 保留原生拖选/Ctrl+C；渲染后从 activeStreams 移除主代理 REPLY 引用，下一轮 USER_MESSAGE 不会覆盖回纯文本，之后一直保持 Markdown。AskUserQuestion 提问渲染委托 core `AskUserQuestionTool.normalize`（键名写错/数组退化成字符串/整份参数被再包一层 arguments/参数标记吞正文皆可救回，永不产出空白），摘要行带 header，提问段无视 500 字折叠阈值恒展开（超 4000 才折叠），`toolResultBody(name,data)` 对 AskUserQuestion 成功态抑制正文（回答已由【输入】段渲染，失败态仍显示）；子代理事件按 `subAgentId` 渲染（回复名前显示【子代理N】；工具/子任务卡头部带「子代理N」徽标），视觉由 `log-*` 语义色与中性卡片表面表达，不再使用整段彩色控制台行；流式缓冲/思考定稿/轮次边界均按 id 分组隔离（并发子代理不串台），重新加载会话不重演子代理过程；折叠段（`CollapsibleText`）折叠时不把文本交给内容体 TextArea（宽 0 的 TextArea 仍会被 JavaFX 皮肤布局，含 U+FFFD 等特定文本会让 PrismTextLayout 越界并中断整个 Scene 布局 pass，表现为整页错乱），正文写入统一经 `ChatText.sanitize`（U+FFFD→`?`）；**流式渲染（P1-4/P1-5）**：回复正文走 `StreamingPlainText` 按行增量展平（已完成行只处理一次，每帧只处理新增行），合并窗口按累计字符自适应（<2 万 80ms / 2~5 万 150ms / ≥5 万 250ms），中间回答（工具调用边界）与子代理段定稿仍用一次精确 `toPlainText` 覆盖；主代理最终回答在轮末 STATS（或历史 `ANSWER_FINAL`）由 MarkdownAnswerView 渲染为富文本；事件经 `CoalescingQueue` 合并投递（后台线程只入队，FX 线程一次排空整批，不再逐 chunk runLater），流式写入跳过「布局后双 runLater 精校」只保留定稿精校；**v3 交互层**：主代理每轮 USER_MESSAGE/USER_SUPPLEMENT 后只在首段有效输出前插入一次 `.ai-head-row`（头像+minion），回复正文不再重复身份头；思考卡改引用式；TOOL_CALL 与同名 TOOL_RESULT 按 `(subAgentId, 工具名)` 合并为单卡（默认折叠、失败整卡泛红；展开按「入参（完整原始参数，只读可选中）/ 变更预览（仅 Edit/Write 的非空 diff）/ 结果」分区，结果到达只更新结果分区并补成功/失败图标，不覆盖入参、不清选区、不折叠卡片；折叠态各分区不挂载不持有文本；重放历史不显示伪耗时，AskUserQuestion 不合并仍展开）；用户后续轮次 `.msg-user-row-follow` 增加轮间留白 |
| input/InputView | 输入区 740px 上限居中大框（与正文同宽；上=块行+输入框、下=底部操作行：上传按钮左+36px 百分比外显 ContextRing+40px 圆形发送按钮右，LCD 抗锯齿）：发送/换行按 `input.enterSends` 切换（默认 Enter 发送、Ctrl+Enter 换行；取消勾选则 Ctrl+Enter 发送、Enter 换行），下方为跟随配置的键帽 HBox 提示；Esc 关闭补全弹层；键盘经 capture 过滤器处理（弹层 ↑↓/Enter/Tab 选择优先于 TextArea 默认行为）；按钮状态机（提问挂起空输入=深色弱回答箭头），有内容发送/补充/回答=珊瑚主按钮（btn-send-full）、空输入=深色弱按钮（btn-send-dim）、运行中终止=珊瑚方块（btn-stop）；**终止仅鼠标点击方块按钮**（键盘空输入只弹 3 秒「输入内容为空」提示不终止，按钮聚焦 Space/Enter 在 STOP 模式亦被拦截）；回形针上传按钮（FileChooser 选图→5MB/3 张校验→base64 建 IMAGE 块），带图消息跳过斜杠命令直发 send，回答模式带图拦截提示；发送走 SessionManager.dispatchCommand（斜杠命令本地分发） |
| input/SuggestionPopup、CompletionParser、Slash/FileSuggester | 补全弹层（Popup+ListView 锚定大框上方同宽；↑↓/Enter/Tab/Esc/鼠标 cell 级确认）+ 触发解析（/、@ 词首、/skill 前一词三模式）+ 数据提供（5 内置命令+技能条目、工作空间全量文件遍历：跳过点目录与 .gitignore 忽略、字典序、单次最多 2 万条（超限提前收敛）、每工作空间独立 5 分钟缓存，会话绑定预热/过期先用旧缓存异步刷新）+ 过滤排序（前缀优先→短路径→字典序；`Suggestion.lower` 构造期缓存小写，十万级列表不再逐条 toLowerCase）。缓存为不可变列表、遍历全程在锁外（ConcurrentHashMap）：FX 线程敲键读缓存不被后台扫描阻塞（P0-6） |
| input/InputChip | 输入块模型与纯逻辑（compose 组装发送文本、粘贴 >1000 字符变块阈值、粘贴块光标处占位符原位展开、弹层模式→块类型映射） |
| command/CommandDispatcher | 斜杠命令本地分发（/help /skills /skill /compact /tokens）：结果经 SYSTEM 事件渲染，永不发给 LLM；/compact 提交会话工作线程执行 |
| dialog/SettingsDialog、ConfirmSheet | 设置窗（左列 ListView 导航：基础设置/模型/MCP/工具/关于 + StackPane 内容切换；导航列 minWidth 120 防 HBox 空间不足时被 HGrow 内容压塌；基础设置 HBox 行布局标签固定 160 宽（去 ScrollPane——裁剪内灰阶 AA 致发虚），仅保留 skills.dir、发送键与「应用」）；MCP 页：服务器列表（状态点（SVG 圆点）绿/橙/红/灰 + 传输 + 工具数/失败原因 + 启用开关）+ 新建/编辑/删除/重连，表单支持 stdio 命令/参数/环境变量与 sse URL/请求头（传输切换联动禁用）；模型页已激活模型名称右侧主色圆点标记（SVG）；连接线程回调经 Platform.runLater 刷新列表。**2026-12-26 起**：空间外读、空间外写、跳过确认固定常开，设置不展示；确认白名单整项移除，`ConfirmSheet`/`GuiConfirmUi` 类暂留但无生产调用路径（ConfirmGate 始终放行）；基础页「应用」保存不关窗 |
| theme/Theme | 弹窗深色样式挂载（Dialog 不继承 Scene 样式表）；挂载后同时写入 UiFonts 解析出的字体族 |
| theme/UiFonts | JavaFX 8 字体回退兜底：CSS 的 -fx-font-family 只取首个族、缺失即落到 System（后面的族不尝试），故从 Font.getFamilies() 按序选 Microsoft YaHei UI → 微软雅黑 → Microsoft YaHei → SimHei/SimSun/宋体 → Segoe UI → System，并以行内样式写到主根节点/弹窗 DialogPane；修 Win7 无 YaHei UI 时正文箭头/符号变方块（内容与剪贴板不受影响） |
| icon/IconFactory | SVG 图标工厂：25 个 Material Symbols Outlined 24×24 path 常量 + 工厂方法（每图标带 .icon-* 样式类）+ size() 等比缩放；全部界面图标集中于此，颜色/尺寸由 theme.css 控制，不依赖系统字体（Win7 缺字形环境不再显示方块；v3 新增 folder 用于工作空间面包屑）；RunningIndicator 齿轮亦经此迁移（IconFactory.gear + .running-indicator-gear） |
| confirm/GuiConfirmUi | 确认交互实现：工具线程 ask → Platform.runLater 投递 ConfirmSheet → take() 无限阻塞等待点击（不阻塞 FX 线程；无 GUI 环境防御性 REJECT） |
| session/SessionManager | 会话外壳与装配中枢（见 §3）；构造默认同步恢复（单测/基准），GUI 路径传 deferRestore=true 只建空间上下文，窗口显示后 `restoreAllSessionsAsync()` 后台恢复并通知 `Listener.onSessionsRestored()`（上下文 sessions 用 CopyOnWriteArrayList、技能缓存用 ConcurrentHashMap 保证并发安全）；**session-id 接线（2026-12-24）**：创建/恢复/换模型都用 `scoped(newLlm(mc), session.sessionUuid)`（= `SessionScopedLlmClient` 固定会话 UUID 的视图）并把同一视图交给 ContextManager/AgentLoop/SessionHandle；换模型重新包裹同一 UUID，旧会话 null 不带该头 |
| session/SessionHandle | 会话句柄（状态/id/title/running/askPending/stopRequested + 指示器会话级快照 compressing/retryProgress + 专属线程池 + loop/controller） |
| session/SessionController | 会话侧事件源，输出到该会话 EventList；onAskUserDone 把 AskUserQuestion 回答投递为 USER_SUPPLEMENT 事件（【输入】段，与提问成对显示）；子代理事件带编号路由（思考→THINKING、正文→CONTENT、工具→TOOL_CALL/TOOL_RESULT、提示→WARNING、起止→SUB_AGENT_START/DONE，均置 `Ev.subAgentId`）；replayHistory(List\<Message\>) 把历史消息转 Ev 灌入事件流（USER→USER_MESSAGE、ASSISTANT 非空 content→CONTENT，无 toolCalls 时随后追加 `ANSWER_FINAL` 最终回答标记、AskUserQuestion 的 TOOL 消息先重演回答再成功标记（内容以 `AskUserQuestionTool.INVALID_PREFIX` 开头的失败输出不重演为回答，避免伪装成用户发言）、跳过 SYSTEM/空消息），restoreSessions 恢复后调用 |
| session/EventList | 事件缓冲：工作线程写、FX 线程读（`bind(true)` 全量重放）；`Ev.subAgentId`（0=主代理）区分事件主人，供渲染层加【子代理N】前缀与按 id 隔离流式缓冲；`ANSWER_FINAL` 为历史重放时最终回答的界面标记（不持久化，运行中由 STATS 触发）；容量上限 `MAX_EVENTS=5000`（超限从头部丢弃最旧事件并把数量记入 `base`，视图游标是**绝对序号**、rebind 时钳制到 `base`：丢弃后不重放已丢历史、也不丢新事件；锁内快照因此封顶 5000 个引用） |
| session/AutoScrollPolicy | 消息区自动滚动贴底策略（纯逻辑，无 JavaFX 依赖，归一化语义）：sync(vvalue,eps) 滚动位置变化重算贴底（动态容差 eps=screens×视口高/可滚动行程，screens 由 MainWindow.FOLLOW_SCREENS=2.0 给定，随内容变长收窄；eps>=1 恒贴底），forceFollow() 用户发消息强制贴底；MainWindow 监听 vvalue + 内容节点 layoutBounds 高度变化驱动置底（vmax 恒 1.0 不可用，无 onVmaxChanged） |
| WheelScrollAccelerator | 正文消息区滚轮加速：ScrollEvent 过滤器把滚轮增量换算为固定像素（每格 100px，Windows WHEEL_DELTA=40 基准，平滑滚轮小数增量连续换算），setVvalue + consume 阻止皮肤默认比例滚动；Ctrl/Shift 修饰或无滚动行程放行皮肤；MainWindow 构造 chatScroll 后 attach 一次（换 content 无需重挂） |
| plugin/ToolsPane、DataSourceDialog、SshConnectionsDialog、PluginUi | 设置窗「工具」页（每行=显示名+状态文案+启用开关+配置入口；行顺序由 ToolPluginManager 决定，excel 固定第一行、docx 第二行；开关/下拉改动即落 tools.json）+ 数据源管理弹窗（新建/修改/删除/测试连接）+ ssh 连接管理弹窗 + 表单共用件（row/errorLabel/alert/parsePositiveInt） |

### core/agent/

| 类 | 职责 |
|---|---|
| TurnEngine | **共享回合引擎**（主/子同一实现）：`CompressionCheckpoint`（评估+压缩+95% 硬闸）→ `ModelTurnRunner`（流式/长重试/零增量闸门/数据异常继续）→ assistant 入历史 → `ToolBatch`（工具执行/取消/止损，结果过 `ToolOutputGate`）→ 下一轮，直到无工具调用/停止/轮数上限/错误；`Host` 只提供固有差异（消息归属、请求组装、工具表、UI、用量记账、落盘与补充注入钩子、压缩文案风格、工具批次上下文）；`Outcome` 返回 DONE/ROUND_LIMIT/ERROR/INTERRUPTED/ABNORMAL |
| AgentLoop | 主代理壳：追加用户消息 + `MainTurnHost` 适配（消息=session.messages、请求=system+历史、补充/技能注入、每轮落盘、进度圈、图片降级、并行工具池+inFlight、usage 记账与校准）+ 收尾（scrubHalfTurn/persist/统计行）；轮数上限 DEFAULT_ROUND_LIMIT=1000；TaskTool 在此注册；数据异常丢弃与「继续」重试在 TurnEngine 内统一；**提问落盘恢复**：AskUserQuestion 进入挂起时即时落盘（`AskUserQuestionTool` 的 onSuspend 钩子），应用退出时 `scrubHalfTurn(true)` 保留未回答提问（用户主动停止仍清洗），恢复会话检测 `pendingAsk()` 进入回答模式，回答经 `resumePendingAsk` 补配对 TOOL 结果后继续本轮；**子代理编号与 session-id（2026-12-24）**：派发时 `++session.subAgentSeq`（会话内持久递增、重启续编不复用、派发前 saveSession），子代理用 `SessionScopedLlmClient(this.llm, 会话UUID-sub-N)`，子压缩器 `buildSubContextManager(subLlm)` 同用该视图（无参重载保留供白盒测试） |
| SubAgentLoop | 子 agent 壳：独立 system prompt + 消息数组 + 工具白名单（task/Skill/AskUserQuestion 不提供——schema 剔除 + 调用防御，防无限递归与上下文污染）；START 事件仅由 AgentLoop 派发时发一次；`SubTurnHost` 适配后与主代理共用同一个 `TurnEngine`（压缩/长重试/异常回复继续/轮数/止损/usage 全部同一实现）；报告一律先落盘（`subagent-report-<编号>-*.txt`）返回摘要+路径；事件经 `SubAgentUi` 适配为 `AgentUi.onSubAgent*(int no, …)`（编号会话内递增） |
| ModelTurnRunner | 单次模型回合（主/子共用）：流式累加 + 瞬时错误长重试（按类别 5s/30s、墙钟 12 分钟、零增量闸门）+ 回复数据异常识别（正文 `trim` 空白且无工具调用）→ 丢弃并重建请求副本（末尾临时 `user("继续")`）最多 2 次；HTTP 200 的 error 载荷（灵豆限额：code=RateLimitError 且 message 含「灵豆达到限额」）由客户端上报，复用同一套 2 次继续、只把提示/最终错误改为「灵豆达到限额」，不进 5 秒长重试；HTTP 200 SSE error 帧 message 字面命中「服务内部异常/连接API网关错误/模型服务拥挤/模型预测发生异常」四词 → 客户端抛 `SERVER_ERROR` → 走既有 LONG 长重试（30 秒/次、墙钟 12 分钟、不占 2 次继续额度、不追加「继续」），标签「服务异常」，进度与耗尽/失败文案附原始 error JSON 报文（2026-12-22；2026-12-24 新增第四词）；数据异常的每次警告与最终错误在原文后换行附上该次 HTTP 200 原始响应体（`StreamHandler.onRawResponseLine` 逐行回调，含 `event:`/`data:` 及非 SSE 原文）；返回 content/thinking/toolCalls/usage/finish/error/interrupted；「继续」不落历史 |
| ToolBatch / ToolCallExecutor | 工具批执行（主：4 线程池并行 + inFlight 登记可取消；子：内联串行防父池死锁）与单工具执行（参数解析→工具白名单→确认闸门→执行→异常转 ToolResult）统一实现；结果统一过 `ToolOutputGate` 入历史、UI 出结果；连续失败计数 + ≥30 次注入系统提醒；**入参规范化回写（2026-12-24）**：`ToolArguments.parse` 成功后所有工具把解析结果（严格合法 JSON）写回 `call.arguments`，AskUserQuestion 再以 `normalize` 后的 `canonicalJson` 扁平入参（question/header/options/multiSelect）回写——同一 ToolCall 对象即历史/落盘/下一请求/重放的数据，保证上下文=页面=实际执行 |
| CompressionCheckpoint | 压缩检查点（主/子共用）：评估 → 值得压则 `ContextCompressor`（含长重试）→ 压后复评/提示 → 估算 ≥95% 硬闸；主/子仅文案风格不同，提示经 `AgentUi`（子代理由 `SubAgentUi` 折叠为 notice） |
| Interruptible | 可中断等待：100ms 片轮询停止标志的 `sleep` + 200ms 分段等待工具 Future 的 `await`；主/子/压缩共用 |
| Session | 会话状态：消息列表、统计（pendingSupplements 运行中补充队列 + pendingSupplementImages 补充图片队列，随会话落盘）；**sessionUuid**（新会话 `UUID.randomUUID()`，网关 session-id 主代理值；旧会话缺失=null 不发送、不补生成；`regenerateId` 重新生成）与 **subAgentSeq**（会话内子代理已分到的最大编号，持久递增、重启续编不复用，`regenerateId` 归 0）随会话 JSON 落盘 |
| TodoList | 任务清单（TodoWrite 工具的后端） |
| SystemPromptBuilder | system prompt 组装：内置提示词 → 项目主说明文件（未配置则整段不注入）→ 技能列表 → 已加载技能；工作目录段仍支持注入读/写 `BooleanSupplier`（供单测），**生产构造固定传入恒 true，明确空间外可读写**；规则 5 与目录段明确 Edit 的 `path/oldString/newString` 三必填与“会话当前目录”相对路径基准 |
| StatsLine | 统计行格式化：耗时 · in/out/thinking（UsageTracker 会话累计）· ctx 上下文占比（"⏱ " 前缀由 GUI 渲染层剥离为计时器图标）；formatTokens 缩写（<1000 原样/整千 "900k"/≥10 万整 k/其余 "7.8k"） |

### core/llm/

| 类 | 职责 |
|---|---|
| LlmClient / DeepSeekClient | SSE 流式请求（内置 deepseek/qwen 思考参数适配）；HTTP 连接 30s / 读取 300s（写死常量）；首增量看门狗 240s（从发出请求到首个有效增量，超时抛 TIMEOUT 进长重试；首个增量到达后由 READ_TIMEOUT 管 chunk 间隔）；识别 HTTP 200 的 SSE error 事件（`event: error` 行 + 单行 `data:` JSON；普通 `data:` 帧内的单行 `error` 也识别）经 `StreamHandler.onServerError` 上报；仅当 `error.message` 字面包含约定四关键词之一（服务内部异常/连接API网关错误/模型服务拥挤/模型预测发生异常）时抛 `LlmException.Type.SERVER_ERROR`（body=该条 data JSON 原文，httpCode=0），其余 error 帧仍只上报不打断流；非 2xx 状态码分类不变；HTTP 200 响应体逐行经 `StreamHandler.onRawResponseLine` 回调（含非 `data:` 行与畸形帧），供数据异常提示附带原始报文；**session-id 头（2026-12-24）**：`LlmClient` 新增带 sessionId 的 `streamChat`/`completeChat` 默认重载，DeepSeekClient 在 sessionId 非空（非空白）时给请求加 `.header("session-id", sessionId)`，`completeChat(…, id)` 透传给内部 streamChat；旧重载委托 id=null（不发头） |
| SessionScopedLlmClient（2026-12-24） | 固定 session-id 的 LlmClient 视图（delegate + id）：无 id 重载用自己的固定 id 调 delegate 的带 id 重载，带 id 重载原样透传（支持子代理包主代理的嵌套包装）；cancel/close 委托 delegate。主/子并行共享底层客户端而 per-request 带各自固定值（主=会话 UUID、子=UUID-sub-N、压缩同理） |
| Message | 消息模型（role/content/reasoningContent/toolCalls/toolCallId/name/summary/ts/images）；ts 为创建时间戳（毫秒，四个工厂方法打点，随会话 JSON 落盘，旧数据 ts==0 向后兼容）；assistant 的 reasoningContent 必须原样回传（DeepSeek 硬性要求）；user 带图时 toApiJson 输出 content 数组（text + image_url，OpenAI 兼容视觉协议） |
| ImagePart | 图片内容块（mime/base64/name；MAX_FILE_BYTES=5MB、MAX_IMAGES=3、IMAGE_TOKENS=500 粗估；displayText 拼「图片：<名>」占位） |
| ToolCall / Usage / UsageTracker | 工具调用增量解析；按轮+会话累计 input/output/thinking |

### core/tools/

- `Tool` 接口（name/description/schema/execute/isHighRisk）→ 10 个内置实现：ReadTool、WriteTool、EditTool、GlobTool、GrepTool、BashTool、TaskTool、SkillTool、TodoWriteTool、AskUserQuestionTool
- `ToolRegistry`：注册表（name 小写索引）；`schemas()` 生成 OpenAI function calling 格式
- `SchemaGenerator`：Java 结构 → JSON Schema；`builder(description)` 链式 API 显式声明 string/integer/boolean 属性与必填项；旧的全 string 重载保留。内置工具顶层描述总长由 `ToolDescriptionBudgetTest` 锁定 ≤939 字符（当前 880）
- `ConfirmGate`：高危确认（Write 覆盖已有文件 / Edit 始终 / Bash 命中危险命令表）；确认交互经 `ConfirmUi` 接口注入（GUI 下为 GuiConfirmUi）
- `ConfirmGate` / `ConfirmUi` 位于 `core/tools/confirm/` 子包
- `PathsGuard`：文件工具路径限制。读工具走 `errorIfOutsideRead`（工作路径 + 额外放行目录 + 只读放行目录 + 技能目录 + 会话临时目录），写工具走 `errorIfOutside`（不含只读放行目录）；技能目录可配置为工作路径外的绝对路径。`Workspace.extraAllowedDirs()`（volatile 替换语义）放行项目级技能目录、`extraReadDirs()` 只读放行会话存储目录（`<jarDir>/session/<空间名>`，写仍拒绝）——`SessionManager.buildCtx` 按当前空间配置热更新（renameWorkspace 换目录同步替换），文件工具据此可读项目技能源文件（Read 按绝对路径读）与会话落盘文件；`inside(dir, p)` 在 dir 尚未创建时退化为规范化路径词法前缀比较（惰性创建的放行目录不误报越界，路径已存在仍走 toRealPath 真实校验）
- `TextFiles`：文本编码辅助——UTF-8 严格解码优先，失败自动降级 GBK（Windows 记事本 ANSI 保存的常见编码）；ReadTool/GrepTool/EditTool 统一复用，EditTool 按实际编码写回不破坏文件（两码均失败时 EditTool 返回「文件编码已损坏」失败结果交模型自救，不再抛 unchecked 穿透）
- `WalkBudget`：**Grep/Glob 遍历预算器**（包内可见，Grep/Glob 共用）——时间 30s / 条目 20 万 / 深度 64 三层预算 + `toRealPath` 目录环去重（Java 8 在 Windows 不把 junction 当符号链接，会被递归进入）+ 中断检查（`cancel(true)` 后遍历线程能真正退出，不再占死 4 线程工具池）+ 跳过计数（无权限项/超大文件/二进制）。`visitFileFailed` 兜底让「拒绝访问」目录只跳过该项而不是整次 Grep/Glob 抛 IOException 失败；Glob 多根（工作区 + 技能目录）共享时间/条目预算但去重集合按根独立。截断/跳过说明追加在结果末尾（无跳过时零文案变化）。设计见 `docs/superpowers/specs/2026-10-26-grep-glob-遍历有界化-design.md`
- `AtomicFiles`：Write/Edit 的**原子落盘**——先写同目录唯一临时文件（`<名>.mt<nanoTime>-<线程id>.tmp`）再 `Files.move` 覆盖：`ATOMIC_MOVE` 优先，Windows 上目标被其它句柄持读（编辑器/IDE/杀软/并发 Read）抛 `AccessDeniedException` 时**降级 `REPLACE_EXISTING`**（实测探针3-E）；tmp 写入因文件名变长触 `MAX_PATH` 时降级直接写目标（防"原本能写变写不了"回归）；失败路径 `finally` 清理 tmp；写后校验目标长度，不一致即报错——绝不静默留坏文件。读者要么看到旧文件要么看到新文件，不会看到半截内容
- `PathLocks`：**进程内按规范化路径串行化**（256 条 striped `ReentrantLock` 按 `hashCode` 取模，可重入，避免 map 无限增长）。必要性：`AgentLoop:661-665` 把同轮 tool_call 先全部 submit 到池宽 4 的线程池再逐个收结果——**收集是顺序的、执行是并行的**，两次 Edit 的"读-改-写"交错会静默丢更新（实测 4 线程 60 轮 240 处改动仅生效 61 处）并产生残留尾部坏字节（事故 0x89 成因）。锁覆盖读-改-写全周期，且**必须在所有 `ConfirmGate` 调用之后获取**（确认会阻塞等用户点击，持锁等待会挂死其他写者）；`tryLock` 30s 超时返回「文件正被其他操作占用」失败结果。跨进程不在范围内（`FileLock` 与 `ATOMIC_MOVE` 冲突），由 `AtomicFiles` 保证不产坏文件
- `ShellLocale`：bash 编码一次性探测（进程级缓存）——让「命令脚本编码 + 注入的 locale」与 bash 实际 charset 对上。候选序：不注入(UTF-8) → `LC_ALL/LANG=C.UTF-8` → `zh_CN.UTF-8` → 脚本改按 ANSI(GBK) 写；判定=探针 `ls 中文目录` exit==0 且输出含预期中文名；全失败/异常回退不注入（等价探测前行为）。修 Win7 老 msys 默认 ANSI 导致的中文路径乱码（BashTool 调用，`cmd /c` 分支不探测）
- `OutputDump`：工具输出超限 / 子代理报告落盘公共类——写会话临时目录 `<jarDir>/.session/tmp/<sessionId>/`（`write(Path tmpDir, ...)` 失败返回 null 降级）、`tail` 供截断显示读取；**清理不做**：文件生命周期=会话生命周期（SessionManager 删会话递归删除；启动孤儿兜底 `SessionTempCleaner.cleanOrphans(sessionRoot, tmpRoot, 1h)`）
- `ToolOutputGate`：**入历史闸门**（`ToolBatch` 工具结果写历史前唯一入口，主/子共用）——单条上限 MAX_CHARS=30000（与 Bash/Grep/DB 同口径），未超原样返回；Read 放宽至 READ_FULL_MAX_CHARS=100000（仍不落盘）；Grep/Glob 与生产类维持 30000；读取类白名单 {Read, Grep, Glob} 只截断 + 「请用 offset/limit 分页继续读取」**不落盘**（防"读→落盘→再读"套娃）；其余截断 + `OutputDump.write` 落盘 + 路径提示（落盘失败降级文案）；代理对边界安全（高代理回退一位）。GUI 展示不受影响（闸门只改入历史副本）
- `ReadTool`：UTF-8 严格解码优先；失败（如 GBK 文件）自动降级重读，输出首行标注「[GBK 编码文件，已自动转码显示]」，标注不占行号与 offset/limit 计数。**自限**：单次输出上限 MAX_OUTPUT_CHARS=30000（超出提示「已显示第 A-B 行（共 N 行），请用 offset=B 继续读取」）、单行上限 MAX_LINE_CHARS=2000（超长行截断并标注总长），default limit=2000 行；**`full=true`**：单次上限 FULL_MAX_OUTPUT_CHARS=100000，单行上限由 2000 放宽到约 100000（**超过约 10 万字符的单行仍截断并提示改用 Bash**，不支持行内续读）；正文按 `FULL_MAX_OUTPUT_CHARS - FULL_TAIL_RESERVE(128)` 累积，保证「内容 + 全部尾提示」≤ 100000 从而逐字通过入历史闸门（首行即装不下时兜底裁剪到同一预算内，保留行号前缀与「交 Bash」说明）。**不存在文件提示**：目标在任一读放行范围内（工作区/额外放行/只读放行/技能目录/会话临时目录，或越界读开关开、本会话已放行 `ConfirmGate.readOutsideAllowed`）→ 纯「文件不存在: p」；范围之外才附「路径在工作目录之外，访问将被拒绝」+ 当前工作目录（防模型编造路径误入其他项目）
- `core/tools/mcp/` 子包：`McpProxyTool`（MCP 工具适配器——元数据透传 + 调用委托 McpManager 路由，失败映射 ToolResult.error 给模型自调；不弹高危确认）
- `core/tools/db/` 子包：**只读数据库**（mysql/postgresql/oracle）。`SqlGuard` SQL 白名单（去前导注释、拒多语句/INTO OUTFILE/FOR UPDATE/LOCK IN SHARE MODE）；`DbExecutor`（新建连接即用即关、setReadOnly(true)、maxRows=100 探测截断、queryTimeout=300s、Oracle 表清单限定 getUserName()）；`DbTool` 三个工具实例（动态 description 只带当前数据源名称与按类型的 action 能力提示，不拼接 JDBC URL；`full` 字段说明重查规则；PG 的 action/table 按能力动态收敛）；`DataSourceConfig`/`DataSourceValidator`（标识名唯一、URL 须 `jdbc:` 前缀）；`DbType` 枚举（MySQL 8.0.33 / PostgreSQL 42.7.4 / Oracle 21 OJDBC 驱动，双保险显式 Class.forName）
- `core/tools/excel/` 子包：**Excel 读写**（可插拔 excel 插件）。`ExcelPlugin`（id=excel，设置页第一行，无前置配置、默认关闭）；`ExcelReadTool`（.xlsx/.xls/.xlsm；工作表/范围/公式缓存值/日期格式/Markdown 表格，读取上限 30MB、默认 200×50、输出 30000 字符；read-only 模式）；`ExcelWriteTool`（新建/覆盖 .xlsx，多工作表、表头样式、列宽、公式/日期，公式 evaluateAll 缓存；PathLocks + 原子替换）；`ExcelEditTool`（改单元格/追加行/建工作表，保留未改内容；编辑前整读进内存避免 Windows 文件句柄锁；保存前 evaluateAll 重算旧公式；PathLocks + 原子替换）；`ExcelSupport`（A1 地址/范围解析、工作表选择、数字格式化、扩展名/上限、原子保存）、`ExcelCellWriter`（JSON 值→POI Cell、日期样式、控制字符与 DDE/外部引用校验）。依赖 Apache POI 5.2.5（JDK8；log4j-api 经 log4j-to-slf4j 路由到 slf4j-simple）
- `core/tools/docx/` 子包：**Word 读写**（可插拔 docx 插件）。`DocxPlugin`（id=docx，设置页第二行，无前置配置、默认关闭）；`DocxReadTool`（.docx → Markdown：outlineLvl/样式识别标题、numID 识别列表、GFM 表格、可选页眉页脚；读取上限 30MB、输出 30000 字符）；`DocxWriteTool`（Markdown → .docx：标题/段落/列表/表格/代码块/引用/分隔线/分页，A4/宋体/1.5 倍行距/首行缩进；PathLocks + 原子替换）；`DocxEditTool`（replace 查找替换 / tableCells 改单元格 / appendMarkdown 追加；保留未改内容；PathLocks + 原子替换）；`DocxSupport`（扩展名/大小/原子保存/文本清洗/A4 页面）、`DocxMarkdownWriter`（flexmark AST → XWPF，真实 Word 编号与表格边框）、`DocxTextReplace`（run 级文本替换）。复用 Apache POI 5.2.5 XWPF 与 flexmark 0.62.2，不新增依赖
- `core/tools/plugin/` 子包：**可插拔工具**。`ToolPlugin` 接口（id/displayName/statusText/enabled/setEnabled/createTools/onConfigChanged）；`ToolContext`（workspace/skillsDir/tmpDir/confirmGate，不含 manager——避免循环引用）；`ExcelPlugin`（Excel 三工具）、`DocxPlugin`（Word 三工具）、`DbPlugin`（数据源 CRUD/当前切换/测试连接，改动即落盘）、`SshPlugin`（连接 CRUD/当前切换）；`ToolPluginManager`（装配 6 插件，顺序 excel/docx/mysql/postgresql/oracle/ssh + 实现 `ToolRegistry.PluginGate`：启用判定唯一来源，null/未知 id 保守放行；全局单例，Main 装配，SessionManager 与设置窗共用，监听只用于 GUI 刷新，不参与生效链路）；`ToolStore`（tools.json 原子写，key=excel/docx/mysql/postgresql/oracle/ssh，仿 McpStore 的 .bak 损坏备份）；`DbConfig`（enabled + 数据源列表/当前）/`ExcelConfig`/`DocxConfig`（enabled）。**生效链路（拉模式）**：`SessionManager.newRegistry` 无条件把插件工具注册进每会话 registry 并打 pluginId 标签 + `registry.setGate(manager)`；`schemas()/get()/all()` 取用时按 gate 过滤——改开关后已运行会话的下一轮 AgentLoop 请求自然只取到已启用的工具，无需遍历会话、无竞态
- `example/ExampleTool`：新工具模板示例（未注册）

### core/mcp/（MCP 客户端核心，基于 aj-mcp-client 1.5 标准实现，JDK8）

- `McpManager`：状态机（DISCONNECTED/CONNECTING/CONNECTED/FAILED）+ 惰性连接（幂等去重）+ 全局工具表（重连开始与失败时清空，防陈旧工具表）+ call 路由（未连接先同步重连 ≤10s，连接层异常自动断开待下次重建）+ `save()` + shutdown；`addListener` 连接线程回调（GUI 层 Platform.runLater 刷新）
- `AjMcpClient`：包装库客户端——`McpClient.builder().transport(t).protocolVersion(v)` 完成握手/版本协商/JSON-RPC 帧；协议版本优先最新 2025-06-18（工厂模式重试时按 2025-03-26 → 2024-11-05 降级）；`tools/list`（游标分页）与 `tools/call` 走同一 transport 的原始请求取 JsonNode 转 gson（inputSchema 零损耗；非 text 内容序列化为 JSON 文本）；传输失败抛 `McpConnectionException`（区别于工具业务错误）。另有传输工厂构造器 `AjMcpClient(TransportFactory)`：连接失败 500ms 后重试、最多 3 次（每次重建传输/进程），失败原因自动附加传输诊断（服务器 stderr 末尾 + 被跳过的非协议输出）
- `MinionStdioTransport`：minion 自实现 stdio 传输（继承库公开抽象基类 `McpTransport`，不覆盖第三方类）——读循环对非 JSON 行/协议帧异常记录后跳过（不杀读线程）；UTF-8 显式读写；消息帧固定以单个 LF 结束（不随平台发 CRLF）；`sendRequestWithResponse` 前清理 null 的 `params._meta`；`initialize` 响应后在专用写线程发 `notifications/initialized`（不在读线程，服务器响应后即退不再误判握手失败）；stdout EOF/进程不可用错误附退出码 + stderr 与非协议行（各留最近 20 行）
- `McpTransports` 工厂逻辑在 `McpManager.transportFactoryOf`（每次连接尝试新建实例，配合重试）：stdio → `MinionStdioTransport`（命令经 `McpCommands` 组装，Windows npx→cmd /c）；sse → `HttpMcpTransport`（旧版 endpoint 事件握手）；streamable → `StreamableHttpTransport`（`Mcp-Session-Id`/`MCP-Protocol-Version` 头 + 请求头）
- `McpCommands`：stdio 命令组装（Windows `.cmd/.bat` 自动 `cmd /c` 包装，PATH 探测 npx→npx.cmd）
- `McpJson`：Jackson JsonNode → gson 转换（仅转换不解析）
- `McpStore`：jarDir/mcp.json 单文件多服务器（原子写，损坏备份 .bak）
- `McpServer`：配置字段（name/transport(stdio|sse|streamable)/command/args/env/url/headers/enabled）+ transient 状态
- `McpToolInfo` / `McpException` / `McpConnectionException`：工具元数据 / 业务异常 / 连接层异常

### core/skills/ · core/context/ · core/storage/ · core/config/

- `SkillManager`：扫描 `skills/<名>/SKILL.md`（superpowers 格式）或 `skills/<名>.skill.md`，YAML frontmatter 解析；`scanTree(root, maxDepth, maxCount)` 递归扫描任意目录树（跳过 .git/node_modules/target 等噪声目录，深度/数量触顶截断并回告警，不抛异常），产出带 `[项目]` 来源标注的技能
- `SkillSet`：内置技能 + 项目级技能合并器——`resolve(projectDir)` 每次实扫（SkillSet 自身无缓存；调用方 `SessionManager` 按空间缓存扫描结果、配置变更时失效），同名（忽略大小写）项目级覆盖内置，产出**不可变快照**；`[项目]` 技能排在内置之前
- `ContextManager` / `TokenCounter`：上下文压缩（达 maxContextTokens×0.69 触发；按**原子组**切割——有工具调用的 assistant 与其后 tool 结果捆一组、普通 user/assistant 各自一组，保留区按 token 预算 0.2001×max ≈ 0.20×max（比例 0.29×触发阈值）从最新往前保留、常态保底最近 4 组（危险区降 1 组），其余早期组整体并入摘要；`compressibleTokens`（可压量）/ `worthCompressing`（5%×max 收益门槛、85%×max 危险区豁免）；摘要置前（固定小节结构化文本，不设字数上限；包装语声明为既定背景、要求不复述），全部旧摘要并入输入；单次调用不递归，失败抛 LlmException 由调用方按重试策略处理，耗尽中止本轮）；压缩指令可定制（默认主代理版，子代理传 `SUB_AGENT_COMPRESS_SYSTEM` 定制版）；**P1-3**：`evaluate(messages)` 一次扫描返回 `Evaluation{used/max/groups/keep/take/compressible/shouldCompress/worthCompressing/forceZone/hardLimit/percent}`（兼容入口 shouldCompress/worthCompressing/compressibleTokens/estimate 内部委托，语义不变）；`calibrate(actualInputTokens, 请求前估算)` 用真实 usage 修正估算（比值 clamp 0.8~1.5、EMA 0.5，usage < 200 token 或比值越界 0.5~3.0 时忽略）；`HARD_LIMIT_RATIO=0.95` 发送前硬闸；`TokenCounter` 按 code point 估算、CJK 覆盖假名/谚文/扩展 A-B/兼容与全角区、emoji 1.5 token/个（ASCII 与 BMP 汉字权重不变）
- `ContextCompressor`：压缩执行器（单次 `compress` + 瞬时错误长重试——分类间隔/墙钟 12 分钟/100ms 中断轮询；主代理自动压缩、/compact 与子代理压缩共用，成功/无可压缩/失败/中断由 `Result` 返回，文案由调用方决定）
- `SessionStore`：目录 `session/<workSpaceName>/`；`<id>.json` 为原子写基础快照，`<id>.jsonl` 为后续保存追加的增量日志（元数据 + 新增消息），每 20 条增量或消息前缀改写/压缩时重写快照并清理旧日志；`<id>.meta` 是列表轻量索引（id/创建时间/摘要），`<id>.assets/<sha256>.<ext>` 是内容寻址的图片附件。旧版纯 JSON 会话可直接读取；加载时按 `persistRevision` 重放连续日志，损坏/截断的日志尾部停止于最后一条完整记录。D-01
- `SessionTempCleaner`：启动孤儿兜底清理——`.session/tmp` 下无对应 `session/*/*.json` 且 mtime 超 1 小时的会话目录递归删除（正常删除由 SessionManager 删会话/工作空间时递归清理；生命周期=会话生命周期，取代旧 3 天过期）
- `Config`：config.properties（classpath 默认值 + jar 同目录外部覆盖，首次运行自动生成）
- `WorkspaceManager` / `ModelManager`：workspace.json / model.json（jar 同目录，单文件多条目）；`workspace.json` **缺失或损坏 → 空列表 + `.bak` 备份，不再自动建默认工作空间**（无工作空间时正文显示 `EmptyWorkspaceView` 引导创建，输入区隐藏；`currentName` 可为 null），数组顺序即侧栏显示顺序，`WorkspaceManager.move(name, newIndex)` 拖拽排序持久化（越界返回 false 不改列表；SessionManager.moveWorkspace 转发但不发通知，避免拖拽时清空聊天区）；`model.json` 缺失自动生成、损坏备份后重建

## 3. 会话管理与线程模型（gui/session/SessionManager）

```
用户输入 → InputView → SessionManager.dispatchCommand(handle, text)
  → 斜杠命令命中 → 本地执行 + USER_MESSAGE 回显 + SYSTEM 结果事件（不入 LLM 历史）
  → 非命令 → send：该会话专属工作线程（SessionHandle.pool）执行：
      titlePending 时先摘要生成标题 → AgentLoop.runUserTurn(text)
  → AgentLoop 每步（thinking/正文/工具调用/完成）写到 SessionController → 会话 EventList
  → FX 线程 ChatView.bind(true) 重放渲染；onSessionRunningChanged 刷新页签/输入区
```

- **每会话一个 AgentLoop + 独占工作线程**（真并行，切换工作空间/会话不打断后台运行）
- **启动两段式**（2026-10-31）：`Main` 只装配配置/技能/空间上下文并立即显示窗口；历史会话由 `restoreAllSessionsAsync` 在后台恢复（JSON → AgentLoop → replayHistory），完成后侧栏刷新。`DeepSeekClient` 的 OkHttpClient 懒到首个请求才创建，避免在启动路径上触发 JDK SSL/JCE 的一次性初始化（Windows 网卡枚举 + 策略校验，实测约 0.5~0.8s）
- **每工作空间一套上下文**（WorkspaceCtx：Workspace/SessionStore/ConfirmGate 空间级共享），恢复/新建会话时经 `SessionManager.newRegistry` 注册工具——**每会话独立 ToolRegistry**（TaskTool 绑定本会话 loop，防 task 事件串流）
- **会话级技能快照**：`Main` 启动扫内置技能 → `SessionManager` 建/恢复会话时 `SkillSet.resolve(项目级技能目录)`（项目覆盖同名内置，`WorkspacePaths` 按各空间 workDir 解析相对路径；结果按空间缓存，配置变更时失效）→ **不可变快照**塞进 `AgentLoop.setAllSkills` → `SystemPromptBuilder` 每轮渲染快照（`[项目]/[内置]` 标注 + 目录行）。快照随会话固化，切换工作空间/改配置互不串台、只对新会话生效；`/skills` 与 `@`/`/` 补全读 `SessionManager.currentSkills()`（激活会话快照；无会话时按当前空间缓存结果实算）
- **MCP 接线**：newRegistry 对每个启用服务器触发 `ensureConnectedAsync`（首次建会话即后台预连接，不阻塞界面）；连接完成（McpManager.Listener）补注册该服务器工具进所有存活会话的 registry（AgentLoop 每轮动态 `registry.schemas()`，下一轮即可被模型调用）；与内置工具/其它服务器重名跳过并计数 skippedTools——重连/兜底重复注册时本服务器已注册工具幂等跳过不计跳过数（否则设置页「N 工具」误显示 0）；新建/恢复会话另有兜底补注册（覆盖连接完成于会话注册前毫秒级竞态）
- **事件缓冲**：工作线程只写 EventList，FX 线程读取渲染（UI 不被工具执行阻塞）
- **确认交互**：GuiConfirmUi 经 Platform.runLater 投递 ConfirmSheet，工具线程 take() 无限等点击（不阻塞 FX 线程；点击结果即决策，无超时竞态）；无 GUI 环境防御性 REJECT
- 会话落盘：`loop.setSessionStore(store)` 每轮/退出兜底落盘；关闭窗口 `shutdown()` 终止全部运行中会话（有运行中会话先弹确认）
- **资源生命周期**：每会话一个 DeepSeekClient（`LlmClient.close()` 取消 in-flight + `dispatcher().executorService().shutdown()` + `connectionPool().evictAll()`，幂等）；会话删除/工作空间删除/`shutdown()` 三处释放，退出钩子统一收口（`manager.shutdown()`）——否则 okhttp 连接池非 daemon 清理线程把 JVM 拖住约 5 分钟
- **模型变更**：经 `SessionManager.applyModelChanged()` 全量 propagate（换 LlmClient + ContextManager.update，旧客户端延迟回收）

## 4. 核心数据流

```
用户输入 → InputView → SessionManager.dispatchCommand（命令本地/消息 send）→ 会话工作线程 → AgentLoop
  1. 追加 user 消息；TokenCounter 估算达阈值 → 自动压缩
  2. 流式请求（thinking / 正文 / tool_calls 增量 → EventList → UI 渲染；ChatView 流式缓冲在轮次边界——用户消息/补充/工具调用——重置，防多轮回复文本跨轮累积拼接）
  3. toolCalls 非空 → 执行工具（同回合并行；Bash 超时 120s；高危经 ConfirmGate→GuiConfirmUi 弹窗）→ tool 消息回传 → 下一轮
     执行依据只认 toolCalls 非空，finish_reason 不作门槛；DeepSeekClient 在 toolCalls 非空时把 finish_reason 归一为 tool_calls（网关/截断流写成 stop 也不丢工具调用）
  4. toolCalls 为空 → 本轮完成 → 落盘
  5. 任何退出路径（正常结束 / 轮数上限 / 错误 / 中断 / 异常）都经 scrubHalfTurn 清洗未配对的 tool_calls，历史中不留半轮；
     唯一例外：应用退出时未回答的 AskUserQuestion 保留（用户可见的提问记录 + 待回答状态），下次启动重演提问段并进入回答模式，
     回答后补配对 TOOL 结果继续本轮（用户主动停止不保留）
```

细节时序见 `docs/superpowers/specs/2026-08-08-minion-design.md` §7。

## 5. 依赖方向

- `gui` 可依赖 `core` 任意包；`core` 不依赖 `gui`（确认交互经 `ConfirmUi` 接口注入，实现 `GuiConfirmUi` 在 gui 侧）
- `core` 内包之间经接口 + 构造注入协作；唯一反向依赖：`TaskTool`（tools）→ `AgentLoop`（agent），经构造注入实现
- 新增工具/技能走 §6 扩展点，不改变依赖方向

## 6. 扩展点

### 新增工具

1. 实现 `Tool` 接口（name/description/schema/execute + 默认 isHighRisk=false）
2. 涉及路径限制的用 `PathsGuard` 校验；高危操作实现 `isHighRisk`（走 ConfirmGate）
3. 在 `SessionManager.newRegistry` 注册 `registry.register(new XxxTool(...))`（每会话 registry；TaskTool 由 AgentLoop 注册）
4. 附测试 `src/test/java/com/minion/core/tools/XxxToolTest.java`（JDK8 语法、JUnit4）

### 新增技能

- 无需代码：`skills/<名>/SKILL.md` + YAML frontmatter（name/description/metadata），SkillManager 自动发现

### 新增 GUI 功能

- 视图放 `gui/` 对应子包（主窗口组装在 MainWindow.show）；会话事件经 SessionController 写入 EventList，视图用 `bind` 重放
- 新增弹窗放 `gui/dialog/`；静态注入经 `MinionApp` 传递，不在视图内直接 new 核心对象

### 新增可插拔工具（设置 → 工具 可见、可启停）

1. 实现 `ToolPlugin`（id 唯一 → tools.json 段名 = registry 插件标签；enable 落盘用注入的 saver）
2. `ToolPluginManager` 里装配：`store.<id>Config()` 新配置键 + 构造插件实例 + 加进 `plugins()` 列表
3. 设置页加一行：`ToolsPane.layout` 给该插件一个（可选的）配置入口按钮
4. 附 `XxxPluginTest`（状态文案/CRUD 落盘/gate 联动；工具本身照 §新增工具 全测）

## 7. 关键写死常量

| 常量 | 值 | 位置 |
|---|---|---|
| 主循环工具轮数上限 DEFAULT_ROUND_LIMIT | 1000 | AgentLoop.java |
| Bash 默认超时（timeoutSeconds 可覆盖） | 120s | BashTool.DEFAULT_TIMEOUT |
| Bash 输出截断（内存保留上限 TOTAL_MAX，头 18k+尾 12k） | 30k 字符 | BashTool.HEAD_MAX/TAIL_MAX/TOTAL_MAX |
| Bash/Grep 超限落盘目录 | `<jarDir>/.session/tmp/<sessionId>/`（返回绝对路径；含子代理报告 `subagent-report-*.txt`） | OutputDump |
| 会话 tmp 孤儿清理 | 启动时删除无对应 session/\*/\*.json 的 tmp 目录（mtime 超 1 小时） | SessionTempCleaner |
| Grep 单行截断 LINE_MAX | 1000 字符 | GrepTool |
| Grep 结果条数 MAX_RESULTS / 显示层 DISPLAY_CHARS | 250 条 / 30k 字符 | GrepTool |
| Grep 单文件上限 MAX_FILE_BYTES / 二进制探测 BINARY_PROBE_BYTES | 5MB（超限跳过）/ 前 8KB 含 NUL 跳过 | GrepTool |
| Grep/Glob 遍历预算 MAX_MILLIS / MAX_ENTRIES / MAX_DEPTH | 30s / 200000 项 / 64 层 | WalkBudget |
| HTTP 连接超时 CONNECT_TIMEOUT | 30s | DeepSeekClient.java |
| HTTP 读取超时 READ_TIMEOUT | 300s | DeepSeekClient.java |
| 首增量超时 firstTokenTimeoutMs | 240s（硬编码，单测可覆写） | DeepSeekClient.java |
| 数据库连接超时 LOGIN_TIMEOUT_SECONDS | 10s | DbExecutor |
| 数据库查询超时 QUERY_TIMEOUT_SECONDS | 300s | DbExecutor |
| 数据库结果行数上限 MAX_ROWS（探测截断 101） | 100 行 | DbExecutor |
| 数据库结果字符预算 DB_CHARS_BUDGET / 单格截断 CELL_MAX | 30000 / 120 | DbExecutor |
| Excel 读取默认/上限行列、单元格截断、文件大小 | 200×50 / 1000×200 / 200（full 5000）字符 / 30MB | ExcelReadTool、ExcelSupport |
| Excel 写入上限（工作表/行/列/单元格） / 编辑文件上限 | 20 / 20000 / 200 / 200000；50MB | ExcelSupport、ExcelWriteTool |
| Word 读取/写入/编辑文件上限、输出上限 | 30MB / 50MB（编辑）/ 30000 字符 | DocxReadTool、DocxSupport |
| Word 写入 Markdown/块数/表格/替换命中上限 | 200000 字符 / 20000 块 / 200×50 / 5000 处 | DocxSupport、DocxMarkdownWriter、DocxEditTool |
| 工具结果入历史闸门 MAX_CHARS（读取类只截断不落盘） | 30000 | ToolOutputGate |
| Read 单次输出上限 / 单行上限 | 30000 / 2000 | ReadTool |
| 大字段原样导出阈值 EXPORT_MIN_CHARS / 清单折叠条数 | 20000 / 5 | DbExport |
| Read full 单次输出上限 | 100000 | ReadTool |
| 入历史闸门 Read 放宽上限 | 100000 | ToolOutputGate |
| DB 工具结果超限落盘 tmpDir | `<jarDir>/.session/tmp/<sessionId>/db-*.md` | OutputDump |
| 压缩保留区预算（=max×0.69×0.29）/ 保底组数 / 收益门槛 / 危险区 / 发送前硬闸 | 0.2001×max ≈ 0.20×max（配比 0.29）/ 常态 4 组（危险区 1 组）/ 5%×max / 85%×max / 95%×max | ContextManager |
| token 估算校准系数区间 / 可信度闸门 | 0.8~1.5（EMA 0.5）/ 真实 ≥200 token 且比值 0.5~3.0 | ContextManager |
| 流式合并窗口（按累计字符） / 事件缓冲上限 / 视图缓存上限 | 80 / 150 / 250ms（2 万 / 5 万字符起） / 5000 条 / 4 个 | ChatView.StreamFlushPolicy / EventList / ViewCache |
| 文件补全单次遍历上限 / 目录缓存 TTL | 20000 条 / 5 分钟 | FileSuggester |

> 改动以上常量须在设计阶段说明理由，不随手改。
