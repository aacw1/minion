# Excel 可插拔工具 设计文档

- 日期：2026-11-05
- 状态：已实施（`mvn test` 全量通过；fat jar 内 POI 写入/读取冒烟通过）
- 范围：设置 → 工具新增 `excel` 插件（页面第一行）；提供 `ExcelRead` / `ExcelWrite` / `ExcelEdit` 三个工具
- 关联：可插拔工具体系（`ToolPlugin` / `ToolPluginManager` / `ToolStore` / `ToolRegistry` gate / `ToolsPane`）

## 1. 背景与目标

minion 已支持文件读写，但模型无法直接理解或生成 Excel 工作簿：`.xlsx` 是 ZIP + XML 的二进制容器，用 Read 读取只会得到乱码，用 Bash 调用外部脚本又依赖环境（Python/openpyxl 等）。本功能把 Excel 能力做成与 mysql/ssh 同级的**可插拔工具**：

1. 设置窗「工具」页新增 `Excel` 一行，且**排在第一位**（在 mysql/postgresql/oracle/ssh 之前）。
2. 提供启用开关；**开关即“工具描述/使用提示词是否注入”的开关**：不启用时 `ToolRegistry` gate 把三个工具的 name/description/parameters 全部过滤掉，模型完全看不到、也无法调用（返回“工具不存在或已停用”）；启用后下一轮请求立即注入，已运行会话无需重启。
3. 工具覆盖读取、生成、修改三类真实场景：
   - 读取 `.xlsx` / `.xls` / `.xlsm`（含多工作表、公式缓存值、日期、数字格式）。
   - 新建/覆盖 `.xlsx`（支持多工作表、表头样式、列宽、公式、日期单元格）。
   - 就地修改已有 `.xlsx` / `.xls`（改单元格、追加行、按需建工作表），保留未修改内容。
4. 配置落在 `tools.json` 的 `excel` 段（与既有可插拔工具一致），不进入 `config.properties`。

## 2. 非目标

- 不生成图表、图片、数据透视表、宏；不写 `.xlsm`（避免覆盖时丢失 VBA 宏）。
- 不做复杂公式引擎：写入时用 POI 计算缓存值，读取时优先读缓存值；Excel 自身重算后的结果以 Excel 为准。
- 不在 GUI 内嵌表格编辑器；工具只面向模型/文件。
- 不支持 CSV 双向转换（可由模型用 Read/Write + 本工具组合完成）。
- 不引入外部进程（Python/LibreOffice）作为运行时依赖。

## 3. 依赖选择

新增 `org.apache.poi:poi-ooxml:5.2.5`：

- 5.2.5 是 JDK8 兼容线（POI 5.x 字节码 52；实测 poi/poi-ooxml/xmlbeans/commons-* 主类 major=52），符合项目 JDK8 + Maven 单模块约束。
- 同时支持 HSSF（`.xls`）与 XSSF（`.xlsx`），`WorkbookFactory` 可按文件内容自动识别，不必自己解析 OOXML；日期、数字格式、合并单元格、公式缓存值等细节由 POI 处理。
- 代价：fat jar 约增加 17–20MB（poi + poi-ooxml + poi-ooxml-lite + xmlbeans + commons-compress/io/collections4/math3 + curvesapi 等）。项目当前 fat jar 约 20–22MB；Excel 属于重功能，体积可接受。若后续严格控体积，可改为按需下载/外置，但不属于本轮范围。
- 日志：POI 5.x 用 log4j-api。排除 `log4j-api` 后引入 `log4j-to-slf4j:2.21.1`，路由到项目已有的 `slf4j-simple`，避免首次使用时 stderr 出现“缺少 log4j-core”告警；`log4j-to-slf4j` 主类同为 Java 8 字节码。

## 4. 插件与配置

### 4.1 tools.json

```json
{
  "excel": { "enabled": false },
  "mysql": { "enabled": false, "current": "", "dataSources": [] },
  "postgresql": { "...": "..." },
  "oracle": { "...": "..." },
  "ssh": { "enabled": false, "current": "", "connections": [] }
}
```

- `ToolStore.Root` 新增 `ExcelConfig excel`，字段声明在 `Root` 首位 → 生成文件与阅读顺序都是 excel 第一。
- `ToolStore.excelConfig()` 返回同一配置实例；`normalize()` 处理 `"excel": null`。
- `ExcelConfig` 只有 `boolean enabled`，默认 false。

### 4.2 插件装配

- 新增 `core/tools/excel/ExcelPlugin implements ToolPlugin`：
  - `id() = "excel"`、`displayName() = "Excel"`、`statusText() = "读取 .xlsx/.xls/.xlsm，写入 .xlsx"`。
  - `canEnable()` 恒 true（无需额外配置）；`enabled()` / `setEnabled(on)` 读写 `ExcelConfig` 并经注入 saver 落盘。
  - `createTools(ctx)` 返回 `ExcelReadTool`、`ExcelWriteTool`、`ExcelEditTool`（每会话一次）。
- `ToolPluginManager` 构造时先装配 `ExcelPlugin`，`plugins()` 顺序改为 `[excel, mysql, postgresql, oracle, ssh]`，并暴露 `excelPlugin()`。
- `SessionManager.newRegistry` 继续走既有循环：无条件注册 + 打 `excel` 插件标签 + `registry.setGate(manager)`。开关生效完全复用拉模式，不改会话主干。
- 设置页 `ToolsPane` 无需专属配置入口：Excel 行只有“启用 + 显示名 + 状态文案”，不显示下拉框/管理按钮；置灰提示只对 db/ssh 行生效。

### 4.3 提示词注入口径

- 启用 = `ToolRegistry.schemas()` 注入三个工具的 function（name/description/parameters）；`get()` 可执行。
- 停用 = 三个工具在 schemas/get/all 中全部消失；模型调用旧名字得到“工具不存在或已停用”。
- 每个工具的 `description()` 写清用途、参数语义、限制和典型调用方式（即“工具使用提示词”），不新增独立的系统提示词段落，保持与 db/ssh 插件同一机制。

## 5. 工具设计

### 5.1 公共行为

- 路径：相对路径按会话 cwd 解析；读取走 `PathsGuard.errorIfOutsideRead` + `ConfirmGate.checkReadOutside`（与 Read 一致）；写入/修改走 `PathsGuard.errorIfOutside` + `ConfirmGate.checkEscapeWrite`（与 Write 一致，受“允许工作区外写”配置控制）。
- 原子写：先写目标同目录临时文件，再 `Files.move(tmp, target, REPLACE_EXISTING)`；失败时删除临时文件，避免留下半个 xlsx。写/编辑类工具与内置 Write/Edit 共用 `PathLocks` 条带锁，覆盖「打开→修改→保存」全过程（确认弹窗之后加锁，避免持锁等待用户），防止同批并行工具调用对同一工作簿丢更新。
- 文件格式：
  - 读取允许 `.xlsx` / `.xls` / `.xlsm`（POI 按内容识别，扩展名只做友好提示）。
  - 写入只允许 `.xlsx`；`.xls` / `.xlsm` 返回明确错误。
  - 编辑允许 `.xlsx` / `.xls`；`.xlsm` 拒绝（宏会丢失）。
- 大小/数量上限（防 OOM/上下文爆炸）：
  - 读取文件 ≤ 30MB；工作簿工作表不限，读取默认最多 200 行 × 50 列，上限 1000 行 × 200 列。
  - 写入 ≤ 20 个工作表、单表 ≤ 20000 行、≤ 200 列、总单元格 ≤ 200000；单元格文本 ≤ 32767 字符（Excel 硬限制）。
  - 读取输出 ≤ 30000 字符（与项目其他工具同口径），超限提示用 `range`/`maxRows`/`maxCols` 分页。
- 公式安全：写入公式拒绝 `|`（DDE）与 `[`/`]`（外部工作簿引用），公式长度 ≤ 8192；普通字符串以 `=` 开头按公式处理，需字面量时用 `{"text":"=..."}`。
- 控制字符：拒绝 XML 1.0 不允许的控制字符（`0x00-0x08`、`0x0B`、`0x0C`、`0x0E-0x1F`），避免写出损坏文件。

### 5.2 ExcelRead

参数：

| 参数 | 必填 | 说明 |
|---|---|---|
| `path` | 是 | 文件路径（相对 cwd 或工作区内绝对路径） |
| `sheet` | 否 | 工作表名或 1-based 序号；缺省第一个。同名优先按名称匹配 |
| `range` | 否 | A1 范围（如 `A1:F20`、`B2`）；缺省为工作表已用区域 |
| `maxRows` | 否 | 最多显示行数，默认 200，上限 1000 |
| `maxCols` | 否 | 最多显示列数，默认 50，上限 200 |
| `formulas` | 否 | true 时公式单元格显示 `=公式文本`；默认显示缓存值 |
| `full` | 否 | 单元格截断上限从 200 放宽到 5000 字符 |

输出：

- 文件元信息（文件名、格式、工作表清单）。
- 当前工作表、数据范围/显示范围、行列数。
- Markdown 表格：首列为 Excel 行号，其余列头为 A/B/C…，便于模型构造公式或定位单元格。
- 空单元格输出空串；换行转 `<br>`、`|` 转义；超长单元格标 `…[完整 N 字符]`。
- 截断/分页提示（行、列、字符预算任一触发）。

实现：`WorkbookFactory.create(file, null, true)` 只读模式；`DataFormatter(Locale.ROOT)` 处理数字格式/日期；公式单元格按 `getCachedFormulaResultType()` 分类型读取缓存值，General 格式的数字用 `BigDecimal` 输出，避免 `1.0`、科学计数法丢精度。

### 5.3 ExcelWrite

参数：

| 参数 | 必填 | 说明 |
|---|---|---|
| `path` | 是 | 目标 `.xlsx`；已存在则覆盖（高危确认） |
| `sheets` | 是 | 工作表数组，1–20 个；每项 `{name, rows, header, autoWidth}` |
| `sheets[].rows` | 是 | 二维数组；单元格值见下 |
| `sheets[].header` | 否 | 默认 true：首行加粗、浅灰底、冻结首行 |
| `sheets[].autoWidth` | 否 | 默认 true：按内容估算列宽（8–60 字符） |

单元格值：

- 字符串 / 数字 / 布尔 / `null` 直接写入；空字符串写空单元格。
- 以 `=` 开头的字符串按公式写入（如 `"=SUM(B2:B10)"`）。
- 对象形式：
  - `{"formula":"SUM(B2:B10)"}`（可带 `=`）
  - `{"text":"=字面量"}`（强制文本）
  - `{"date":"2026-01-02"}`（`yyyy-MM-dd` / `yyyy/M/d` / `yyyyMMdd`）
  - `{"dateTime":"2026-01-02 13:30:00"}`（ISO/空格分隔）
- 写入后用 POI `FormulaEvaluator.evaluateAll()` 计算并缓存公式结果，保证紧接着用 ExcelRead 能读到值。

高危：目标文件已存在时 `isHighRisk=true`（覆盖确认）。

### 5.4 ExcelEdit

参数：

| 参数 | 必填 | 说明 |
|---|---|---|
| `path` | 是 | 已存在的 `.xlsx` / `.xls`；必须存在 |
| `sheet` | 是 | 工作表名或 1-based 序号 |
| `updates` | 否 | `[{cell:"B2", value:...}]`，按顺序改单元格；`value` 必须显式给出（`null` 表示清空） |
| `append` | 否 | 二维数组，追加到当前数据末行之后 |
| `createSheet` | 否 | 默认 false；true 且 sheet 不存在时按名称新建 |
| `autoWidth` | 否 | 默认 false（保留原列宽）；true 时按修改区域估算列宽 |

行为：

- 未修改的单元格、样式、公式、其它工作表原样保留。
- 保存前对工作簿执行一次 `FormulaEvaluator.evaluateAll()` 重算公式缓存：否则依赖被改单元格的旧公式会保持过期值，紧接着用 ExcelRead 会读到旧结果；不支持的函数/失败时保留原缓存，不阻断保存。
- 至少提供 `updates` / `append` / 新建工作表之一，否则返回“没有可执行的修改”。
- 修改现有文件恒为高危操作（`isHighRisk=true`）。

## 6. 错误处理

- 所有工具返回 `ToolResult.error(可读中文原因)`，由模型自行决定下一步；不向模型抛堆栈。
- 常见错误：文件不存在、不是 Excel、已加密、工作表不存在、范围非法、单元格地址非法、超出上限、路径越界、写入目标被 Excel 占用。
- 保存失败会清理临时文件并保留原文件（原子替换前失败不会破坏原文件）。

## 7. GUI

- `ToolsPane.layout()` 仍按 `plugins.plugins()` 顺序渲染，Excel 自动第一行。
- Excel 行：`[启用] Excel  读写 .xlsx / .xls（本地文件）`，无配置控件。
- `refresh()` 仅对 db/ssh 行处理下拉框；Excel 行 `canEnable=true`，不会置灰。
- “启用”开关即注入开关；切换后落盘 `tools.json`，下一轮请求生效。

## 8. 测试

- `ExcelToolTest`：写入→读取→编辑往返；多工作表；数字/布尔/日期/公式；范围读取；`formulas=true`；追加行；覆盖保留；路径越界；`.xls` 写入拒绝；公式安全；错误地址/重名工作表。
- `ExcelPluginTest`：id/displayName/默认关闭/可启用/落盘/createTools 三个工具。
- `ToolPluginManagerTest`：顺序 `[excel, mysql, postgresql, oracle, ssh]`；gate 默认隐藏 Excel 工具，启用后 3 个工具出现，停用后消失。
- `ToolStoreTest`：默认 `excel.enabled=false`；往返保存；`excel:null` 归一化；旧文件缺 excel 段兼容。
- 构建后额外用 fat jar 做一次 POI 冒烟（确认 shade 后 xmlbeans/POI 资源可用）。

## 9. 文档同步

- `README.md`：配置表 `tools.json` 行加 excel；可插拔工具小节新增 Excel 说明；工具列表/依赖说明。
- `docs/ARCHITECTURE.md`：包结构加 `core/tools/excel/`；可插拔工具装配列表与顺序；扩展点说明。
- `CLAUDE.md`：包结构、依赖列表、插件数量与顺序、四件套说明。
- 本文档补“实施期修正记录”。

## 10. 实施期修正记录

- 编辑模式打开工作簿改为**先整读进内存再解析**：实测 Windows 下 HSSF 直接持有 `.xls` 文件句柄，`ExcelEdit` 在保存阶段用临时文件覆盖目标会报“另一个程序正在使用此文件”；改为 `Files.readAllBytes` + `ByteArrayInputStream` 后文件句柄在解析完成即释放，`.xls` 编辑测试通过。编辑文件上限补 50MB。
- 原子保存的 `ATOMIC_MOVE + REPLACE_EXISTING` 在 Windows 覆盖已存在文件时会抛 `AccessDenied/FileSystemException`（并非 `AtomicMoveNotSupportedException`），改为捕获任意 `IOException` 后退化为 `REPLACE_EXISTING` 覆盖。
- `.xlsx` 内容损坏时 POI 抛 `IOException("Can't open workbook - unsupported file type: UNKNOWN")`，`ExcelSupport.open` 将其归类为“不是有效的 Excel 文件（或格式已损坏）”，与运行时异常口径一致。
- `ExcelEdit.updates` 同时接受 `cell` 与 `address`，schema 不强制 `cell`（避免模型用 address 时与 required 冲突）。
- 写入公式非法时补充单元格定位（如“工作表 x 第 1 行 A 列（A1）”），便于模型自纠；公式对象/`=` 字符串都会走同一 `normalizeFormula` 安全校验。
- 读取 `.xls` 也走 `WorkbookFactory.create(file, null, true)`，实测 HSSF read-only 不锁文件；`.xlsx` 大文件走 XSSF read-only 降内存。
- 测试新增 `legacyXlsReadAndEdit`（HSSF 读+改）、`xlsmEditRejected`、`invalidFormulaReportsCellContext`；全量 `mvn test` 通过，fat jar（约 36.7MB）内 POI 写入/读取冒烟通过。
- 编辑保存前改为 `evaluateAll()` 全量重算公式缓存（原设计只算新公式）：实测只算新公式会让依赖被改单元格的旧公式保持过期缓存，ExcelRead 读到旧值；全量重算后 `ExcelEdit` 改 B2 时 C2=`B2*2` 立即读到新结果。测试 `editRecalculatesExistingFormula` 覆盖。
- 写/编辑工具补 `PathLocks` 路径锁（见 5.1）：AgentLoop 同批 tool_call 并行执行，两个 `ExcelEdit` 对同一文件的“读-改-写”会互相覆盖；锁覆盖打开到保存，且与 WriteTool/EditTool 共用同一批条带锁。`PathLocks` 增加 `waitSeconds()` 供跨包子包读取等待时长（测试注入仍生效）。
- 编辑前校验内容格式与扩展名一致（HSSF 内容 + `.xlsx` / XSSF 内容 + `.xls` 拒绝），避免按错误扩展名写回；测试 `editRejectsExtensionContentMismatch` 覆盖。
