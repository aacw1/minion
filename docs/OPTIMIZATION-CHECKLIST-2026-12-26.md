# minion 优化状态与待办（2026-12-26 当前版）

> 本文是**当前状态清单**。原 2026-12-26 长篇审查底稿（含逐条证据、已过时的未勾选状态、历史测试数）已原样移到 [archive/optimization/2026-12-26-full-audit.md](archive/optimization/2026-12-26-full-audit.md)，仅供追溯，不再作为待办。当前实现说明见 [README](../README.md)、[ARCHITECTURE](ARCHITECTURE.md)、[CONVENTIONS](CONVENTIONS.md)。

## 1. 当前基线

- 源码：182 个主源码 Java 文件；测试：129 个测试套件 / **1442 个用例**。
- 验证（2027-01-02 最新）：`mvn -o test` → **129 suites / 1442 tests，0 failures、0 errors、0 skipped**；`mvn -o package -DskipTests` 成功。
- 未做真实外网/数据库/MCP/SSH 集成、低端机 soak、完整读屏/色盲实测；下文已注明具体未覆盖点。

### 运行现场修复（2026-12-26）

- **快速连续切会话导致永久交替切换**（用户现场反馈）：`onSessionActivated` 的 `Platform.runLater` 延迟任务原先不校验自己是否仍对应当前会话。快速点 A、B 后，过期的 A 任务执行 `selectTab(A)` → Tab 选中监听器把 currentSession 切回 A 并再次排队；随后 B 的过期任务同理把状态切回 B，两个任务互相重新排队形成不停止的 ping-pong，同时 FX 线程不断重建视图/侧栏导致 CPU 持续升高。修复：`MainWindow` 在延迟任务开头用 `requiresAbortStaleActivation(manager.currentSession(), h)` 丢弃过期激活（当前会话不是任务对应句柄就直接 return，不绑视图、不 selectTab、不刷新侧栏）；新增 `MainWindowActivationGuardTest` 覆盖 stale=abort/current=continue。现场 `jstack` 证实 FX 线程循环执行 `onSessionActivated→chatScroll.setContent` 与侧栏 `refresh→setAll`；修复后全量 **129 suites / 1454 tests** 通过，修复版已打包并替换 `run/minion-0.1.0.jar`，旧的失控进程已停止；未自动重启 GUI，等待用户重新打开验证。
- **右上角设置按钮无端变色**（用户现场反馈，点击活动筛选/待办栏等局部重建控件后尤为明显）：根因是内容区按钮点击会获得焦点，局部刷新替换该按钮后焦点回退/残留到标题栏窗口按钮；而标题栏按钮此前既可聚焦又被加入全局 `:focused` 橙色描边，因此任何焦点异常都会显示在设置按钮上。修复：`TitleBar` 设置/最小化/最大化/关闭统一 `focusTraversable=false`（仍可鼠标点击，保留 tooltip/accessibleText），从 CSS 移除 `.icon-btn:focused` 橙色描边；内容区键盘焦点样式保留。该修复避免局部按钮重建把关注点带到标题栏，属于整体性根因修复。

## 2. 已完成并验证

状态口径：**完成**=代码已落地且有对应回归/构建验证；**部分**=主要风险已解决但仍有明确后续项；**取消/不适用**=用户决定或随重构失效，不再排期。

### A. 权限、安全、工具边界

| 项 | 状态 | 当前实现摘要 |
|---|---|---|
| A-01/A-02/A-03/C-01 确认/权限 UI | 已完成清理（不适用） | 2026-12-31 起确认弹层、危险命令判定与工作区路径守卫全部删除；`Tool.isHighRisk`、`ConfirmGate/ConfirmUi`、`GuiConfirmUi/ConfirmSheet`、`DangerousCommands`、`PathsGuard` 均不存在。设置仅保留技能目录、发送键；文件/插件/SSH 本地路径与 Bash 纯 cd 可访问任意路径。非权限类安全限制保留。 |
| A-04 数据库边界 | 完成 | SqlGuard 拒绝多语句、`SELECT ... INTO`、`EXPLAIN PLAN/ANALYZE` 等；setReadOnly 失败拒绝；DataSourceValidator 拒绝危险 JDBC URL 属性；MySQL 默认模板 `useSSL=true`；CLOB 1,000,000 字符上限、Blob/byte[] 限量 Base64；结果超限落盘。 |
| A-05 SSH host key/凭据 | 用户排除 | 不改：host key 不校验、密码/口令明文限制已在 README 声明。 |
| A-06 原子文件写 | 完成 | AtomicFiles 唯一短临时名；仅路径过长原地兜底且旧字节快照/失败回滚；其他 IO 错不覆盖旧目标。 |
| A-07 Excel 公式与上限 | 完成 | 纯计算函数白名单 + 写前 `updates+append` 总单元格≤MAX_WRITE_CELLS；WEBSERVICE/RTD/HYPERLINK/CALL 等拒绝。 |
| A-08 SFTP/SSH 文件安全 | 完成 | 远程下载写 `.part` 再替换，失败清临时保留旧文件；本地目标已存在拒绝下载；远端 rename 目标已存在拒绝。真实 SFTP 未做集成测试。 |

### B. 状态、并发、取消与数据流

| 项 | 状态 | 当前实现摘要 |
|---|---|---|
| B-01 SSE 完整性 | 完成 | 任一畸形/非法字段帧使整次尝试无效；EOF 无终止信号、半截工具参数不得当正常完成；HTTP 200 error 帧（包括已收到正文/工具调用后）一律不提交、不执行工具：四关键词长重试，灵豆限额与其他 error 帧数据异常 2 次；`completeChat` 同样拒绝部分摘要；`length`/`content_filter` 单独处理；无工具调用自然停轮。 |
| B-02 会话改名落盘 | 完成 | renameWorkspace 同步更新所有既有 loop.store，避免自动保存回旧目录；跨进程并发不在范围。 |
| B-03 TodoList.replace 入参拷贝 | 完成 | 新增 TodoListTest。 |
| B-04 会话草稿 | 部分 | InputView 按 sessionId 保存内存 Draft（文本/光标/chips/paste/placeholder），切换保存恢复、发送同步异常回滚；异步拒绝/提交中状态和重启持久化未做。 |
| B-05 工具事件身份与状态 | 完成 | AgentUi 带 callId；Message.toolOk 持久化；EventList/Controller/ChatView 运行与重放都携带；同名并行结果按 callId 配对；历史未知状态灰/未知，不再伪装成功。 |
| B-06 ToolRegistry 并发 | 完成 | register/get/all/schemas/contains 全 synchronized；并发读写测试。 |
| B-07 MCP 生命周期/写线程 | 完成 | epoch 作废迟到连接；断开递增 epoch；重连 wait/notify；stdio 普通帧唯一 `mcp-stdio-writer` + 256 有界队列，初始化通知保留同步直写；close 回收 writer。真实管道阻塞压测未做。 |
| B-08 取消竞态/draining | 完成（主代理范围） | cancelNow/inFlight 锁内登记后二次检查 stopped；ToolBatch callable finally 计数 activeTools；新用户回合最多等 5 秒，仍运行则报错拒绝本轮不追加消息；停止后再 `/compact` 清除旧停止位。子代理内联工具不在此计数内。 |
| B-09 子代理结构化结果 | 完成 | SubAgentLoop.Result/runDetailed；AgentLoop.SubAgentOutcome/runSubAgentOutcome；TaskTool 仅 ok 才 success；旧 Function runner 兼容。 |
| B-10 压缩输入/硬闸 | 完成 | 拼入历史工具调用带 name(args) 且单参截断；压后用 effective 评估，仍≥95% 停止并提示未发送。 |
| B-11 工作空间切换/改名 UI | 完成 | 改名先取消旧会话激活；onWorkspaceChanged 清空页签选中，修复空白后高亮无法再点开。 |
| B-12 大文件与路径锁 | 部分 | Read 64MB 上限/offset 越界报错；Windows 路径锁小写归一。仍非逐行流式读取，完整短名别名身份未处理。 |
| B-13 workspace/CWD 校验 | 完成 | load 跳过空名坏项，缺失/非法/相对 workDir 按 jarDir 解析兜底；Main/SessionManager skills.dir 也按 jarDir 解析，抗 CWD 漂移。 |
| B-14 恢复占位/错误提示 | 完成 | SessionManager.isRestoreCompleted；恢复中显示“正在恢复会话…”，错误显示“部分会话恢复失败”，完成后真实空态。 |
| B-15 估算 usage 不校准 | 完成 | Usage.estimated 标记；仅非估算 usage 参与上下文系数校准。 |
| B-16 Markdown 硬换行 | 完成 | flexmark HardLineBreak、spans/appendText 保留换行；流式纯文本行尾双空格/反斜杠转 \n；渲染测试。 |

### C. 体验与界面

| 项 | 状态 | 当前实现摘要 |
|---|---|---|
| C-02 独立 Stop/队列/互补发送 | 用户排除 | 不实施。 |
| C-03 键盘/焦点/无障碍 | 部分 | 会话/工作空间列表 Enter/Space 激活；主题为按钮/icon/input 补焦点描边；标题栏/上传/发送/会话操作等 accessibleText。行悬停操作的完整键盘直达/全量读屏名称仍可继续。 |
| C-04 滚动所有权 | 完成 | 用户上滚进入显式暂停，不再被容差拉回；滚到底/发送/切会话恢复；Dock 增加“回到底部”按钮；回归 AutoScrollPolicyTest。 |
| C-05 会话列表/状态 | 完成（删除撤销取消） | 本地搜索（标题/id/摘要，空态提示；标题行右侧搜索图标点击变搜索框）、置顶（悬停操作；置顶后显示高亮星标且常显）、视图按钮**直接切换**显示/隐藏归档且悬停文案随状态变化（取代原复选框/弹出选项菜单）、右键菜单；排序未归档→置顶→最近活跃；状态图形：运行中旋转 spinner、正常完成绿色圆点、提问黄色/失败红色；点击会话/当前页签或重命名/置顶/归档后去绿，停止/失败不出绿点。删除撤销缓冲由用户明确取消，已回退为立即删除，不再做。 |
| C-06 设置信息架构 | 部分 | 基础设置精简为技能目录、发送键两行及对应提示；已去掉“输入与技能”分组标题、“显示”折叠开关（折叠固定开启、代码写死）和“访问策略”说明。保存失败弹窗提示保留；设置仍 5 导航（基础/模型/MCP/工具/关于），未进一步合并。 |
| C-07/C-08/C-11～C-14 | 用户排除 | 不实施。 |
| C-09 工作过程折叠 | 完成 | 轮末（STATS/历史 ANSWER_FINAL）默认保留最终答复和主代理最近 6 个工具调用卡；更早的工具/思考/子代理卡和所有中间回复正文折叠为“工作过程 · N 步”，点击展开/收起全部；最终回答/错误/警告/提问/统计/输入不隐藏。2026-12-31：中间回复也纳入折叠，修复仅剩正文的视觉问题。 |
| C-10 子代理活动面板 | 完成（独立取消后置） | HTML 预览确认并实现 JavaFX 右侧 388px 停靠 ActivityPane：顶栏活动数、运行/完成/失败统计与筛选、每秒耗时刷新、切会话收起。运行中条目点击展开完整初始任务与最近过程日志；完成/失败终态默认展开，只显示完整初始任务与最终报告/失败信息，不回退过程日志、不截断报告（完整报告独立于回传主代理的截断摘要，终态由 Done/Failed 显式回调确定，重试提示不提前判失败）。副代理思考/正文/普通工具结果不再进主线（只留开始/结束摘要、警告/错误/提问）；Activity 仅内存最多100条、日志尾6000字符。**逐子代理独立取消未实现**（需 TaskTool/Future 注册表，未设计）。**2026-12-28 修正**：子代理 THINKING/CONTENT/普通 TOOL_CALL/TOOL_RESULT 不再写入主消息 EventList（仍写 Activity 日志），避免流式 chunk 占满 5000 条上限、挤掉主会话事件导致切回重建视图正文空白；同时子代理禁用 TodoWrite，防覆盖主会话共享的 TodoList。**2026-12-30 修正**：活动面板改为独占右侧整列（页签栏下方到底部，仍 388px），正文/运行指示器/任务进度条/输入框同处左侧聊天列并保持 740px 内容列对齐；卡片按编号升序默认全部收起，顶栏呼吸点/筛选计数着色、卡片状态胶囊/箭头、底部彩色图例按 HTML 预览对齐；展开区只保留“最近日志/实时更新”（时间戳+类别着色，连续流式片段合并，日志区限高约198px 内部滚动）、“最终报告/已结束”、“失败详情/已结束”错误框，不再显示“初始任务”段（完整任务说明挂卡片 Tooltip）；`Activity` 增加不可变 `LogEntry`（时间/类别/文本，旧 `logText()` 保留），总尾部仍限 6000 字符。 |
| C-10 入口可见性 + Todo 进度栏 | 完成（2026-12-26 追加，2026-12-28 修正） | “子代理活动 N”按钮仅在当前会话有 Activity 时显示；新增 `TodoProgressPane`：使用 TodoWrite 且有任务时在正文下方显示 DSH 风格进度栏，与输入框内容列同宽（最大 740px 居中圆角卡片、两侧 24px，对齐 HTML 预览确认效果），折叠一行（进度条/完成比/当前任务），点击或 Enter/Space 展开完整清单且正文区自动收窄，长列表内部滚动，切会话折叠，任务清空隐藏；`TodoList` 读写改为同步并提供快照，避免 FX/工具线程并发遍历。**后续修正**：任务全部完成后用户再发消息（含运行中补充、提问回答、本地斜杠命令）自动收起旧进度栏（保留任务数据，`dismissed` 随会话持久化；TodoWrite 再写入重新显示，未完成清单不受影响）；已完成清单忽略模型同一轮的空 items 替换，不会未发用户消息就消失；子代理禁用 TodoWrite。**2026-12-30 修正**：`TodoProgressPane` 与 `InputView` 一起归入左侧聊天列（位于 `chatHost` 与输入框之间），活动面板打开时仍与正文、输入框保持同列对齐；设置窗按钮改为“关闭/保存”，基础页 `skills.dir` 点击保存成功后关闭，失败弹错不关。 |

### D. 性能、持久化、文档

| 项 | 状态 | 当前实现摘要 |
|---|---|---|
| D-01 会话持久化 | 完成 | `<id>.json` 原子快照 + `<id>.jsonl` 增量日志（完整元数据+新增消息切片），每20条或前缀变化回退全量快照并清理旧日志；加载按 persistRevision 连续重放、坏尾行忽略；`Session.persistRevision`；`.meta` 轻量索引；图片 `.assets` 内容寻址外置/旧内联兼容；重命名/置顶/归档后台元数据落盘（已删除跳过、失败仅 stderr）；删除清理全部文件。新增 7 个 SessionStore 测试。 |
| D-02 FX 热路径 | 部分 | 选图读取/Base64 移至 filePool 并校验当前会话/数量；会话侧栏摘要按消息数+末条长度指纹缓存；仍有流式全文测量、列表 cell 大重建等深度优化空间。 |
| D-03 缓存/共享资源 | 部分 | AgentLoop 缓存稳定 system prompt（setAllSkills 失效）；工具 schema 缓存与共享 OkHttp/看门狗未做。 |
| D-04 配置原子写/反馈 | 完成 | Config.set 与 workspace/model/mcp/tools JSON store 统一 AtomicFiles 唯一临时文件+原子替换+失败清理；Config.set 返回布尔、设置页错误弹窗保留旧配置；后台元数据失败不迟到回调 UI。 |
| D-05～D-08 | 用户排除 | 日志/诊断、重试退避、自举健壮性、测试/CI 治理不做。 |
| D-09 文档清理 | 完成（本次） | 重写 README/CLAUDE/ARCHITECTURE/CONVENTIONS/文档导航，按当前实现修正权限、工具、JSONL、ActivityPane、测试数等过期叙述；旧审查/旧 backlog 移入 `docs/archive/optimization/`，当前待办收敛到本文；历史 specs/plans 保持原样并标示历史。 |

## 3. 真正剩余待优化项（未排期）

以下不是已承诺的截止版本；按优先级/风险列，实施前建议先补设计或确认范围：

1. **C-10 逐子代理独立取消**（中高）：需要 TaskTool/Future 注册表、取消信号与工具结果/消息配对一致、子代理 UI 状态回收；当前只能随主轮停止/中断。HTML 预览没有覆盖此交互。
2. **B-08 子代理内联工具 draining**（中）：当前 activeTools 只计主代理 ToolBatch pool；子代理在自身线程内联工具，若其忽略中断仍可能跨回合残留。可在 SubAgentLoop 加同类计数/闸门。
3. **B-04 剩余草稿语义**（中）：异步发送被拒绝/提交中状态的草稿恢复、草稿重启持久化未做；当前仅 sessionId 内存隔离。
4. **B-12 真正的流式读取**（中低）：Read 目前有64MB上限后整文件读入+GBK重读；可改为按行流式/超大文件分页，减少峰值内存。Windows 短名/真实路径别名锁也未完全覆盖。
5. **C-03 可访问性完整性**（低中）：部分行内 hover 操作、工作空间操作、状态点说明仍依赖鼠标；补齐完整键盘导航与读屏可读名称。
6. **C-06 设置信息架构深化**（低中，需产品决定）：现仍是五个导航（基础/模型/MCP/工具/关于）；可进一步按 General/Model/Agent/Integrations 分组，避免重复入口。
7. **D-02/D-03 深度性能项**（低，需基准先行）：流式全文测量、列表大重建、工具 schema 缓存、共享 OkHttp/看门狗/压缩资源；先做性能基准再动手。
8. **测试补强**（低中）：真实 MCP 管道背压/阻塞集成、真实数据库/SSH/SFTP 兼容矩阵、GUI 自动化三档窗口与键盘/读屏用例、低端机 soak。当前仅离线单测/mock。

## 4. 明确不做/已取消（勿再施工）

- 用户长期排除：**A-05、C-02、C-07、C-08、C-11、C-12、C-13、C-14、D-05、D-06、D-07、D-08**。
- 已随设置页重写不适用：**A-01、A-02、A-03、C-01**。
- 用户明确取消：**C-05 删除撤销缓冲/撤销条**（保持点击立即删除；回退提交 `8d72139`）。
- 旧 `docs/ui-redesign/` 的 v3 设计稿/预览由用户手动删除并确认提交（`1dec014`）；不要恢复。
- 不要把归档的审查文稿/历史设计当作现状，也不要恢复已删除的旧确认 UI/旧权限开关。

## 5. 维护约定

- 新完成项在本文件对应表更新状态并写测试/提交，不再把已修条目留在“待办”；未完成项必须写清限制和下一动作。
- 代码行为改变时同步 README（用户可见行为/限制）、ARCHITECTURE（结构/线程/存储）、CONVENTIONS（长期规则）；文档导航保持当前入口清晰。
- 每次验证记录日期、命令与真实结果；本文基线最后更新：2027-01-02（HTTP 200 error 帧不再误提交正文，上下文压缩 completeChat 同步识别；移除工具轮数 1000 上限；不改重试封顶、压缩单点失败与自然停轮）。
