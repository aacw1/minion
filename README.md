# minion

面向 Windows（含 Win7）与 JDK 8 的代码开发助手：JavaFX 8 桌面界面，对接 OpenAI 兼容的多供应商模型（DeepSeek / 千问），提供文件与命令工具、并行子代理、技能、MCP、Excel/Word、只读数据库与 SSH/SFTP 工具、上下文压缩与会话持久化。

- 当前功能与待办状态：[优化清单](docs/OPTIMIZATION-CHECKLIST-2026-12-26.md)
- 文档导航：[docs/README.md](docs/README.md)
- 历史审查快照：[docs/archive/optimization/](docs/archive/optimization/)

## 运行与构建

环境：**JDK 8（含 JavaFX）**、Maven 3.x（本机离线环境用 `-o`）。

```bash
mvn -o test                      # 全量测试
mvn -o package '-DskipTests'     # 产物 target/minion-0.1.0.jar
java -jar target/minion-0.1.0.jar
```

- GUI 是唯一交互界面。`Boot` 负责自举：无控制台双击时使用 `javaw`；探测/切换到含 JavaFX 的 JDK 8；默认渲染管线 `es2,sw`（不用 d3d），可用 `MINION_PRISM` / `PRISM` 覆盖；`boot.console=true` 可保留控制台。
- 窗口先显示，历史会话在后台恢复并填充侧栏；恢复期间显示“正在恢复会话…”，失败时显示“部分会话恢复失败”。
- 语言模型客户端按会话懒创建，切模型只影响后续请求；会话状态、事件缓存和后台运行互相隔离。
- 本机当前基线：**130 个测试类 / 1468 个用例**，最近一次全量通过；jar 约 36.8MB（数字随代码变化，以实际产物为准）。

## 首次运行与配置

配置与会话都放在 **jar 所在目录**下（不是进程当前目录）。相对路径配置按 jarDir 解析。

首次运行会生成 `config.properties`、`model.json`；`workspace.json` 在第一次新建工作空间时生成，缺失或损坏不会自动创建空间，而是展示新建引导。`mcp.json` / `tools.json` 在保存对应设置时写入。

| 文件 | 内容 |
|---|---|
| `config.properties` | `skills.dir`（默认 `./skills`）、`input.enterSends`、`agent.emptyOutput.placeholder`、`boot.console`。基础设置只保留技能目录与发送键；工作过程折叠固定开启，不提供设置开关。 |
| `workspace.json` | 工作空间：名称、`workDir`、可选 `projectMd`、可选 `projectSkillsDir`。`workDir` 必须是已存在文件夹；从配置加载时缺失/非法 `workDir` 回退 jarDir，相对路径按 jarDir 解析。 |
| `model.json` | 多模型配置：`url`、`apiKey`、`modelName`、`provider`、`thinking`、`reasoningEffort`、`maxContextTokens` 等；至少保留一个模型。 |
| `mcp.json` | MCP 服务器：名称/传输/命令/参数/环境变量/URL/请求头/启用开关。 |
| `tools.json` | 插件开关与配置：`excel`、`docx`、`mysql`、`postgresql`、`oracle`、`ssh` 的启用状态、数据源/连接列表和当前选择。 |

- 配置文件使用 UTF-8；基础配置的 `Config.set` 与四类 JSON store 均为**唯一临时文件 + 原子替换**，失败回滚内存并在基础设置保存时显示错误提示。后台保存元数据失败只记录 stderr，不回调已关闭的 UI。
- `skills.dir`、项目级技能目录与 `projectMd` 只对新会话生效；发送键切换即生效；模型/工具/MCP 改动在全局后续请求生效。
- **模型凭据与 `tools.json` 中数据库/SSH 密码为明文存储**，不要提交到版本库；这是当前已知限制。

## 工作空间、会话与消息区

### 工作空间与会话

- 侧栏分为“会话”和“工作空间”。工作空间可新建、修改、删除、拖拽排序；无工作空间时正文显示新建引导并隐藏输入区。
- 会话支持：本地搜索（标题/id/最近摘要）、置顶/取消置顶（★，持久化，置顶后显示高亮星标）、归档/取消归档（右键菜单，默认隐藏）。会话标题行右侧有搜索、视图两个图标按钮与新建会话：点搜索图标切换为搜索框（Esc/空查询失焦恢复标题）；点视图图标**直接切换显示/隐藏归档**，悬停提示随状态显示“点击显示归档”或“点击隐藏归档”（不再弹选项菜单）。
- 侧栏排序：未归档优先；置顶优先；其下按 `lastActivityAt` 最近活跃时间倒序；旧会话无该字段时保持相对顺序。归档会话沉底。
- 会话状态图形：**运行中=旋转的弧形 spinner**，**正常完成=绿色圆点**，等待提问=黄色呼吸圆点（优先于运行中），最近一轮失败=红色圆点，空闲无标识。正常完成（包括当前会话）出现绿色完成点；点击会话/当前页签、重命名/置顶/归档等操作或开始新一轮后清除绿色；用户主动停止或失败不显示绿点。绿色完成点不等同于未读消息计数；旧蓝色未读点已被绿色完成点取代。
- **删除会话保持即时语义**（用户明确取消撤销缓冲/撤销条）：点击删除立即 `deleteSession`，联动清理页签、视图、资产与临时目录。关闭页签只关闭展示，不删除会话；关闭运行中的页签/窗口会先询问。
- 会话标签与视图缓存（LRU 上限 4）；切回旧页签增量重放，历史分批渲染，长会话显示层保留最近 200 段并保留折叠资源。

### 输入与发送

- 默认 Enter 发送、Ctrl+Enter 换行；基础设置可反过来。`@` 补全工作空间文件路径；`/` 补全命令与技能。
- 本地命令：`/help`、`/skills`、`/skill <名> [参数]`、`/compact`、`/tokens`；结果只显示在聊天区，不发模型。
- 粘贴超长文本生成粘贴块占位符，发送时按光标位置展开；`/command`、`/skill` 与粘贴块按顺序组合。
- 图片：最多 3 张、每张 ≤5MB；磁盘读取与 Base64 编码在后台 `filePool`，完成时校验仍是原会话才加入草稿。图片随消息以 OpenAI 兼容 `content` 数组发送，需要视觉模型。
- 运行中可追加“运行中补充”（带图/文字），不中断当前流程；发送按钮在运行中变为停止或补充状态。
- 停止只改变停止标志并取消当前请求；空输入按发送键只提示，不终止；停止后 0.5 秒内重复点击停止会防抖忽略。
- AskUserQuestion：等待回答时输入框进入回答模式，问题卡固定为消息区最后一条；提问挂起即提前落盘，关闭软件不丢；重启后仍进入回答模式，答案作为配对 TOOL 消息回传续跑。用户主动停止仍清理半轮。

### 消息区与滚动

- 主代理每轮一个身份头；工具卡入参/变更预览/结果三区，默认折叠；错误卡保持错误样式，提问卡默认展开且固定置底。
- 最终回答在轮末转为 Markdown 富文本，保留“复制回答 / 纯文本”切换；流式期间为纯文本增量更新。
- 自动滚动：用户在底部跟随新内容；**显式用户上滚后暂停跟随**，即使仍在旧容差内也不会被拉回；滚到最底端恢复；Dock 显示“回到底部”按钮。切换会话重置滚动归属。
- 流式渲染按 80/150/250ms 合并窗口节流，所有后台增量先入队由 FX 线程一次排空；软件管线开启视口缓存，移除高成本阴影。
- **C-09 工作过程折叠**：轮末（STATS，或历史重放的 ANSWER_FINAL）把本轮≥2 张工具/思考/子代理过程卡收拢为一行“▸ 工作过程 · N 步”，点击原位展开/收起；最终回答、错误/警告、提问、系统统计、用户输入永不隐藏。折叠行为固定开启，不提供设置项或全部展开档位。
- **C-10 子代理活动面板**：只有当前会话实际使用过子代理（登记过活动）时才显示页签栏“子代理活动 N”按钮；按钮开关正文右侧 **388px 停靠列**（打开后聊天区收窄，不遮挡回答）。面板实时统计运行/完成/失败并提供全部/运行中/完成/失败筛选；点击条目原位展开/收起最近日志（完成显示报告、失败显示失败详情）；打开时每秒刷新耗时，切会话自动收起。子代理的思考/正文/工具细节**只保留在活动面板**，主消息流仅保留开始/完成摘要、警告、错误和提问。活动列表在内存中保留最近 100 条子代理活动，日志尾部最多 6000 字符，重启不恢复。**逐子代理独立取消尚未实现**。
- **Todo 任务进度栏（DSH 风格）**：当前会话使用过 TodoWrite 且任务清单非空时，在消息区下方、输入框上方显示进度栏；**为居中的圆角卡片，最大宽度 740px、与输入框内容列等宽对齐**（两侧各留 24px，窄窗口随宽度收缩）。折叠态仅一行（任务进度条、完成/总数、当前未完成任务摘要、展开按钮），点击该行或 Enter/Space 展开完整任务清单——已完成项打勾、当前项高亮、内容过长时列表内滚动（最大 188px）；展开占用自身高度使上方正文区域自动收窄，不清空/覆盖正文，切会话自动折叠，任务清空则隐藏。任务全部完成后保留「全部完成」提示；**用户再发消息（含运行中补充、提问回答或本地命令）时自动收起已完成清单**，不删除任务数据，TodoWrite 再次写入会重新显示；仍有未完成任务时不清除。收起态随会话持久化，重启或切回会话不会复现已结束任务的旧进度条。数据来自会话持久化的 `Session.todos`，1 秒刷新一次，无变化时不重建列表。

## 运行状态指示器

- 正文底部左侧 Dock：当前会话运行中显示旋转齿轮、状态文案与已用时（每秒刷新，按会话独立起点）；压缩中显示“上下文压缩中...”，长重试中显示重试进度（可点击复制完整错误），停止请求后显示“正在停止...”。
- AskUserQuestion 等待或确认/提问遮挡期间隐藏运行指示器；切会话时指示器立即切换归属。
- 网络/网关错误按类别进入长重试（5秒或30秒间隔，墙钟12分钟），失败/取消后保留明确错误。首 token 超时 240 秒独立看门狗，后续流读取空闲超时 300 秒；`[DONE]`/finish/错误帧缺失与输出截断会按不完整可重试错误处理；畸形帧已有正文时保留“主动降级正常完成”的旧兼容行为。

## 核心执行模型

- `TurnEngine` 是主代理与子代理共享的一轮循环：请求→流式输出→工具批次→压缩检查→下一轮。`AgentLoop` / `SubAgentLoop` 只保留各自上下文、工具白名单与 UI 通道差异。
- 主代理工具批次提交到固定线程池（最多 4 并行），结果按调用顺序入历史；ToolCall id 与 `Message.toolOk` 持久化，历史失败/未知不再显示为成功。`ToolRegistry` 的注册/读取/枚举均同步，防止热更新与请求并发。
- 取消：`interrupt()` 取消活跃调用；`ToolBatch` 在 inFlight 锁内二次检查 stopped 堵住漏取消窗口；已取消但忽略中断的主代理工具仍会被 `activeTools` 真正计数，新回合最多等 5 秒，仍未退出则拒绝开始本轮并明确报错（子代理内联工具不经过此计数）。
- 上下文压缩：主/子代理共用阈值与 20% 保留预算，按 token 估算（非估算的 usage 才用于校准），压后 ≥95% 硬闸直接拒绝发送并提示 `/compact` 或新会话；手动 `/compact` 可在停止后再执行。工具输出经 `ToolOutputGate` 限长（Read 放宽 100k 字符，其余 30k），超长结果落盘到 `.session/tmp/<会话id>/`，读取类不落盘。
- 主代理可派发最多 4 个并行子代理（各自消息数组与完整工具集但不能再派生子代理/询问用户/加载技能）。子代理编号 `subAgentSeq` 持久递增，网关 `session-id` 为 `<UUID>-sub-<N>`；报告写临时目录，过程不写主会话历史。
- `Bash`/工具命令有超时、输出截断落盘；遍历工具（Glob/Grep）有 30 秒/20 万条目/64 层预算；路径锁仅在进程内生效。读写文件（Write/Edit）使用唯一临时文件原子替换 + Windows 同路径大小写归一锁；Read 拒绝超过 64MB 的文件并校验 offset 范围。

## 工具一览

### 内置工具（10 个）

`Read`、`Write`、`Edit`、`Glob`、`Grep`、`Bash`、`Task`、`Skill`、`TodoWrite`、`AskUserQuestion`。

- **权限边界**：按 2026-12-26 权限契约，空间外读、空间外写、跳过确认固定开启；设置页不再提供这些开关和确认白名单，旧 `confirm.*` / `paths.*.allowOutside` 键被忽略。`ConfirmGate` 仅为兼容恒放行，不弹确认。这不是文件系统沙箱，请仅在可信任务/环境中使用。
- 所有工具都受 `PathsGuard` 的工作区/放行目录规则约束，但按上述契约实际默认放行外部读写。

### 可插拔工具（默认全部未启用，设置→工具）

| 插件 | 工具 | 说明 |
|---|---|---|
| `excel` | ExcelRead / ExcelWrite / ExcelEdit | 读取 `.xlsx/.xls/.xlsm`，写/改只支持 `.xlsx`。公式仅允许纯计算函数白名单，拒绝 WEBSERVICE/RTD/HYPERLINK/CALL 等；单次写入预检≤200000 单元格、≤20 表/20000行/200列；文件大小上限读取30MB/编辑50MB；写入前做同目录临时文件原子替换。**不再弹确认**。 |
| `docx` | DocxRead / DocxWrite / DocxEdit | 读写 `.docx`（不支持旧 `.doc`/`.docm`）；Markdown 转 Word、表格/段落/标题，改文支持替换、改表单元格、追加 Markdown；限长/限块数。**不再弹确认**。 |
| mysql / postgresql / oracle | DbMysql / DbPostgres / DbOracle | 只读查询。SQL 守卫只放行 SELECT/WITH/SHOW/DESC/DESCRIBE/普通 EXPLAIN，拒绝多语句、`SELECT ... INTO`、`EXPLAIN PLAN/ANALYZE` 与危险写/锁；连接 `setReadOnly(true)` 失败直接拒绝并拒绝危险 JDBC URL 属性；每次连接即用即关。MySQL JDBC 默认模板 `useSSL=true`。结果超限落盘并提示分页，CLOB 最多读 100 万字符、BLOB/字节数组按限量 Base64 输出。仍建议使用低权限只读账号。 |
| `ssh` | SshExec、SftpLs、SftpGet、SftpPut、SftpRm、SftpMkdir、SftpRename | 密码或私钥认证；每次新建连接。SFTP 下载先写 `.part` 再替换，失败清临时并保留旧文件；`SftpGet` 拒绝覆盖已存在本地文件；`SftpRename` 拒绝覆盖远端已有目标。`StrictHostKeyChecking=no` 主机指纹不校验，仅适用于受信内网/测试；密码与口令明文存 `tools.json`。**不再弹确认**。 |

### MCP

- 支持 stdio、SSE、Streamable HTTP；`aj-mcp-client 1.5` 握手与版本协商（新版本优先，被拒降级 2025-03-26→2024-11-05）。stdlib 由 `MinionStdioTransport` 实现：容忍 stdout 非 JSON banner、UTF-8、LF 帧、过滤 null `_meta`、失败附带 stderr 尾部诊断。
- `McpManager` 为每次连接/断开分配 epoch，已断开连接的迟到回调不复活状态；重连用 wait/notify；stdio 普通请求/响应统一进入唯一守护写线程 + 256 有界队列（初始化通知仍同步直写以保持握手顺序），管道阻塞不再卡调用线程，由上层超时控制。
- MCP 工具自动注册到会话（重名跳过），状态/失败原因在设置→MCP 页管理。**真实大流量管道阻塞未做压力集成测试**。

### 技能

- `skills.dir`（默认 `./skills`）下扫描 `SKILL.md`/`*.skill.md`，YAML frontmatter；项目级技能目录以 `[项目]` 合并，同名覆盖内置。
- `/skills` 查看；`/skill 名 [参数]` 或 Skill 工具渐进加载正文并注入下一轮系统提示；技能正文常驻不参与压缩。

## 模型供应商

- `deepseek`：`thinking`/`reasoning_effort`（档位到 max）；`qwen`：`enable_thinking` + `reasoning_effort`（档位到 xhigh，qwen3 混合模型关闭时显式传 false）。未知 provider 按 deepseek 处理，超出窗口的参数由模型配置 `maxContextTokens` 控制。
- qwen 请求自动带 `stream_options.include_usage`；历史 `reasoning_content` 按原样回传；tool_call ↔ tool 消息完整配对，畸形输入经修复后写回历史。
- DeepSeek 暂不支持视觉图片；图片消息需要视觉模型。
- 模型/重试/压缩参数在设置→模型或 `model.json` 中配置，默认 deepseek + qwen 模板。

## 数据持久化细节

- 目录：`<jarDir>/session/<工作空间名>/`。
- 单会话文件：
  - `<id>.json`：原子写完整快照；含 `Session.persistRevision`。
  - `<id>.jsonl`：后续保存追加的增量行（`_type=delta`、`persistRevision`、完整元数据、仅新增的 `messages` 切片）；消息前缀指纹变化（压缩/替换/缩短）、每 20 条增量或首次保存都会重写快照并清理旧日志。
  - `<id>.meta`：列表轻量索引（id/createdAt/摘要），应用启动恢复列表不解析完整会话。
  - `<id>.assets/<sha256>.<ext>`：图片外置资产；内容寻址去重；内存保留 base64，写盘临时摘除、finally 恢复；旧内联图片会话可读并在下次保存时迁移。
- 加载先读快照，再按 `persistRevision` 连续重放 JSONL；被快照覆盖的旧日志跳过；截断/损坏日志尾部停在最后完整记录。JSONL 当前仍为**整会话元数据 + 新增消息**；不是数据库级 WAL。
- 重命名/置顶/归档等元数据持久化投递到会话单线程，不阻塞 FX；已删除会话跳过队列；线程池已关闭时同步回退。后台元数据保存失败只记 stderr。
- 删除会话同步清理 `.json`、`.meta`、`.jsonl` 与 `.assets`；工具/子代理临时文件在 `.session/tmp/<id>/`，启动时由 `SessionTempCleaner` 清理孤儿目录。
- 写入使用 UTF-8；JSON 解析损坏的旧会话由列表跳过，单个坏文件不影响整个列表。

## 已知限制

- 确认/高危门面已停用，任何工具都不弹确认；不要把本程序用于不可信内容或高价值生产数据库。
- SSH 不校验 host key，`tools.json`/`model.json` 含明文凭据。
- 数据库只读主要靠 SQL 守卫 + 驱动 `setReadOnly`，不是数据库权限；复杂 SQL/驱动方言边界仍建议只给只读账号。
- 取消后仍在运行且忽略中断的工具会阻塞新主回合最长 5 秒后报错；子代理内联工具不在该闸门内。
- C-10 活动面板仅内存、日志尾部 6000 字符；独立逐子代理取消未实现。
- 写锁/文件锁只在同一进程内有效；多实例同时改同一目录可能后写覆盖。
- 没有真实外部服务（真实 MCP、数据库、SSH、真实网关）自动化集成测试；离线测试使用 mock server/临时进程/本地文件。

## 开发与文档

- 开发约定见 [CLAUDE.md](CLAUDE.md) 与 [docs/CONVENTIONS.md](docs/CONVENTIONS.md)，架构与线程模型见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)，文档导航见 [docs/README.md](docs/README.md)。
- 当前待优化/已完成状态见 [docs/OPTIMIZATION-CHECKLIST-2026-12-26.md](docs/OPTIMIZATION-CHECKLIST-2026-12-26.md)；旧审查与旧 backlog 原样保存在 `docs/archive/optimization/`，不应当作现状。
- C-10 HTML 设计预览保存在 `docs/previews/c10-activity-preview.html`（JavaFX 已按其实现右侧停靠面板的主要交互；预览中的模拟耗时/日志仅作设计参考）。
- 历史设计/计划在 `docs/superpowers/specs/` 与 `docs/superpowers/plans/`，是阶段性记录，可能与当前实现不同；与当前代码冲突时以源码和当前清单为准。
