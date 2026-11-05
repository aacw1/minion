# Word（docx）可插拔工具 设计文档

- 日期：2026-11-05
- 状态：已实施（`mvn test` 全量 1377 用例通过；docx 工具测试 15 例 + 插件测试 2 例）
- 范围：设置 → 工具新增 `docx` 插件（页面第二行，excel 之后）；提供 `DocxRead` / `DocxWrite` / `DocxEdit` 三个工具
- 关联：可插拔工具体系（`ToolPlugin` / `ToolPluginManager` / `ToolStore` / `ToolRegistry` gate / `ToolsPane`）、既有 Excel 插件（第一行）

## 1. 背景与目标

Excel 已作为第一个可插拔工具接入。Word 文档同样是模型无法用 Read/Write 直接处理的二进制格式：`.docx` 是 ZIP + OOXML，直接读写只会得到乱码或损坏文件；用 Bash 调 Python/LibreOffice 又引入环境依赖。本功能把 Word 能力做成与 Excel 同级的可插拔工具：

1. 设置窗「工具」页新增 `Word` 一行，排在 **excel 之后第二位**（在 mysql/postgresql/oracle/ssh 之前）。
2. 提供启用开关；**开关即“工具描述/使用提示词是否注入”的开关**：不启用时 `ToolRegistry` gate 把三个工具的 name/description/parameters 全部过滤掉，模型完全看不到、也无法调用（返回“工具不存在或已停用”）；启用后下一轮请求立即注入，已运行会话无需重启。
3. 工具覆盖读取、生成、修改：
   - `DocxRead`：读取 `.docx` 正文段落、标题、列表、表格，转成 Markdown 结构返回；可选页眉/页脚。
   - `DocxWrite`：用 Markdown 生成/覆盖 `.docx`（标题、段落、列表、表格、粗斜体、行内代码、代码块、引用、分隔线），自动做 A4/宋体/1.5 倍行距排版。
   - `DocxEdit`：就地修改已有 `.docx`（文本查找替换、追加 Markdown、按 1-based 表格行列改单元格），未修改内容尽量保留。
4. 配置落在 `tools.json` 的 `docx` 段（与既有可插拔工具一致），不进入 `config.properties`。

## 2. 非目标

- 不读写旧版 `.doc`（二进制格式，需 POI HWPF/scratchpad，体积与兼容成本高）；不写 `.docm`（避免丢 VBA 宏）。
- 不生成复杂图表、SmartArt、目录、脚注、批注、修订、数学公式、页眉页脚字段/页码；不内嵌图片（读取时以 `[图片：alt]` 占位）。
- 不做所见即所得的 Word 编辑器；工具只面向模型/文件。
- 不追求 Markdown 100% 语义保真：支持常用块/行内语法，HTML、脚注、定义列表等忽略。
- 不引入新的第三方依赖：复用已有 `poi-ooxml 5.2.5` 的 XWPF（Word）能力。

## 3. 依赖

无需新增依赖。`org.apache.poi:poi-ooxml:5.2.5` 已包含 XWPF（`org.apache.poi.xwpf.usermodel`）与 OOXML schemas，JDK8 兼容；fat jar 体积不变。Markdown 解析复用已有 `flexmark 0.62.2` + `flexmark-ext-tables` + `flexmark-ext-gfm-strikethrough`。

## 4. 插件与配置

### 4.1 tools.json

```json
{
  "excel": { "enabled": false },
  "docx": { "enabled": false },
  "mysql": { "enabled": false, "current": "", "dataSources": [] },
  "postgresql": { "...": "..." },
  "oracle": { "...": "..." },
  "ssh": { "enabled": false, "current": "", "connections": [] }
}
```

- `ToolStore.Root` 在 `excel` 之后新增 `DocxConfig docx`，生成文件顺序即 excel → docx → mysql → …
- `ToolStore.docxConfig()` 返回同一配置实例；`normalize()` 处理 `"docx": null` 与旧文件缺段。
- `DocxConfig` 只有 `boolean enabled`，默认 false。

### 4.2 插件装配

- 新增 `core/tools/docx/DocxPlugin implements ToolPlugin`：
  - `id() = "docx"`、`displayName() = "Word"`、`statusText() = "读取/生成/修改 .docx 文档"`。
  - `canEnable()` 恒 true（无需额外配置）；`enabled()` / `setEnabled(on)` 读写 `DocxConfig` 并经注入 saver 落盘。
  - `createTools(ctx)` 返回 `DocxReadTool`、`DocxWriteTool`、`DocxEditTool`。
- `ToolPluginManager` 构造时在 `ExcelPlugin` 之后装配 `DocxPlugin`，`plugins()` 顺序为 `[excel, docx, mysql, postgresql, oracle, ssh]`，并暴露 `docxPlugin()`。
- `SessionManager.newRegistry` 继续走既有循环：无条件注册 + 打 `docx` 插件标签 + `registry.setGate(manager)`。开关生效完全复用拉模式，不改会话主干。
- `ToolsPane` 无需专属配置入口：Word 行只有“启用 + 显示名 + 状态文案”，不显示下拉框/管理按钮。

### 4.3 提示词注入口径

- 启用 = `ToolRegistry.schemas()` 注入三个工具的 function（name/description/parameters），`get()` 可执行。
- 停用 = 三个工具在 schemas/get/all 中全部消失；模型调用旧名字得到“工具不存在或已停用”。
- 每个工具的 `description()` 写清用途、参数语义、限制和典型调用方式（即“工具使用提示词”），不新增独立的系统提示词段落，保持与 excel/db/ssh 插件同一机制。

## 5. 工具设计

### 5.1 公共行为

- 路径：相对路径按会话 cwd 解析；读取走 `PathsGuard.errorIfOutsideRead` + `ConfirmGate.checkReadOutside`；写入/修改走 `PathsGuard.errorIfOutside` + `ConfirmGate.checkEscapeWrite`（与 Write/Excel 一致）。
- 原子写：先写目标同目录临时文件，再 `Files.move(tmp, target, REPLACE_EXISTING)`；失败清理临时文件，原文件不受影响。编辑前把 `.docx` 整读进内存（`ByteArrayInputStream`），避免 Windows 下 POI 持有目标文件句柄导致无法原子覆盖。
- 路径锁：写/编辑与内置 Write/Edit、Excel 写/编辑共用 `PathLocks` 条带锁，覆盖「打开→修改→保存」全过程；确认弹窗之后再获取锁。
- 格式：仅 `.docx`；`.doc`/`.docm` 返回明确错误（旧格式/宏风险）。
- 大小/数量上限：
  - 读取文件 ≤ 30MB；编辑文件 ≤ 50MB。
  - 读取输出 ≤ 30000 字符（同时受 `ToolOutputGate` 约束，默认不超过闸门）；正文段落最多 5000、表格最多 200 行 × 50 列、单元格截断 300 字符。
  - 写入 Markdown ≤ 200000 字符、块数 ≤ 20000、表格 ≤ 200 行 × 50 列、单元格文本 ≤ 32767 字符。
  - 替换操作 ≤ 1000 条、单次替换命中 ≤ 5000 处。
- 文本安全：拒绝 XML 1.0 不允许的控制字符（`0x00-0x08`、`0x0B`、`0x0C`、`0x0E-0x1F`），孤立代理项替换为 `?`；换行统一为 `\n`。

### 5.2 DocxRead

参数：

| 参数 | 必填 | 说明 |
|---|---|---|
| `path` | 是 | `.docx` 文件路径（相对 cwd） |
| `includeHeaderFooter` | 否 | 是否附页眉/页脚文本，默认 false |
| `maxChars` | 否 | 输出字符上限，默认 30000，范围 1000–50000 |

输出：

- 文件元信息（绝对路径、段落数、表格数）。
- 正文按 `getBodyElements()` 顺序输出 Markdown：
  - 标题：优先读段落 `outlineLvl`，其次读样式 ID（Heading N / 标题 N / Title），输出 `#`…`######`。
  - 列表：读 `numID`/`numFmt`/`ilvl`，项目符号输出 `- `，编号输出 `1. `，按级别缩进。
  - 普通段落：原文；换行转 Markdown 硬换行，制表符转空格。
  - 表格：`**表 N**（R 行 × C 列）` + GFM 表格；`|` 转义、换行转 `<br>`、超长单元格截断。
  - 内容控件（SDT）输出其文本。
- 页眉/页脚按 `=== 页眉 ===` / `=== 页脚 ===` 分段（可选）。
- 超字符预算时截断并附提示，建议用 `maxChars` 调整或分段读取（当前版本不做段落 offset 分页）。

### 5.3 DocxWrite

参数：

| 参数 | 必填 | 说明 |
|---|---|---|
| `path` | 是 | 目标 `.docx`；已存在则覆盖（高危确认） |
| `markdown` | 是 | Markdown 正文 |
| `title` | 否 | 文档标题（居中、22pt 黑体）；不填则只用 Markdown 首个标题 |
| `fontSize` | 否 | 正文字号（pt），默认 11，范围 9–16 |
| `lineSpacing` | 否 | 行距倍数，默认 1.5，范围 1.0–3.0 |
| `firstLineIndent` | 否 | 正文段落是否首行缩进 2 字符，默认 true |

Markdown 支持：

- ATX 标题 `#`–`######`（映射 Word outline level，H1 22pt、H2 16pt、H3 14pt、H4-H6 12pt）。
- 段落、粗体、斜体、删除线、行内代码、链接（下划线蓝色文本）、图片（`[图片：alt]` 占位）。
- 无序/有序列表（真实 Word 编号，支持嵌套缩进；有序列表每段从 1 开始）。
- GFM 表格（首行表头加粗 + 浅蓝底、边框、百分比宽度）。
- 围栏代码块/缩进代码块（Consolas、浅灰底）。
- 引用块（左缩进、斜体灰色）。
- 分隔线（段落下边框）。
- `<!-- pagebreak -->` 单独一行 → 分页。
- HTML 块忽略（pagebreak 标记除外）。

排版：

- A4（11906×16838 twips），上下/左右页边距 2.54cm（1440 twips）。
- 正文：宋体/Times New Roman 11pt、两端对齐、1.5 倍行距、首行缩进 440 twips（可关）。
- 标题：黑体/Arial、加粗、段前段后间距、与下段同页；写入 `outlineLvl` 使 Word 导航窗格可识别。
- 表格：100% 宽度、单线边框、表头重复。
- 保存前不依赖 Word 打开；生成后可直接用 `DocxRead` 回读。

### 5.4 DocxEdit

参数：

| 参数 | 必填 | 说明 |
|---|---|---|
| `path` | 是 | 已存在的 `.docx` |
| `replace` | 否 | `[{find, replace, all, matchCase}]`；`find` 必填；`all` 默认 true，`matchCase` 默认 true；支持正文段落与表格单元格；跨 run 匹配会合并到起始 run，尽量保留其余 run 格式 |
| `tableCells` | 否 | `[{table, row, col, text}]`，均为 1-based；只支持正文顶层表格 |
| `appendMarkdown` | 否 | 追加到文末的 Markdown（语法同 DocxWrite，排版用默认值） |

行为：

- 至少提供 `replace` / `tableCells` / `appendMarkdown` 之一，否则返回“没有可执行的修改”。
- 替换按文档顺序处理；`all=false` 时每个段落只替换第一个匹配。
- 修改现有文件恒为高危操作（`isHighRisk=true`）。
- 保存前不重算域/目录；Word 打开时按自身规则更新域。
- XWPF 会保留常规段落、表格、图片、页眉页脚、样式与编号；极少数 POI 不识别的扩展元素可能不被保留（设计已知限制）。

## 6. 错误处理

- 所有工具返回 `ToolResult.error(可读中文原因)`，由模型自行决定下一步；不向模型抛堆栈。
- 常见错误：文件不存在、不是 `.docx`、旧版 `.doc`、`.docm`、加密、损坏、路径越界、工作表/表格索引越界、行列表格超限、Markdown 过大、替换参数非法、保存失败（Word 占用）。
- 保存失败清理临时文件并保留原文件（原子替换前失败不破坏原文件）。

## 7. GUI

- `ToolsPane.layout()` 仍按 `plugins.plugins()` 顺序渲染：Excel 第一行、Word 第二行。
- Word 行：`[启用] Word  读取/生成/修改 .docx 文档`，无配置控件。
- “启用”开关即注入开关；切换后落盘 `tools.json`，下一轮请求生效。

## 8. 测试

- `DocxPluginTest`：id/displayName/默认关闭/可启用/落盘/createTools 三个工具。
- `DocxToolTest`：
  - Markdown 写入 → 读取往返（标题/段落/列表/表格/粗体/代码块/引用/分隔线）。
  - 覆盖写入 + 高危判定；`.doc`/`.docm` 拒绝。
  - 编辑：文本替换（含跨 run）、追加 Markdown、表格单元格、保留原内容。
  - 读取外部构造的 docx（outlineLvl 标题、表格）与页眉/页脚开关。
  - 路径守卫（工作区外拒绝）、文件不存在、空操作拒绝、超限参数。
- `ToolPluginManagerTest`：顺序 `[excel, docx, mysql, postgresql, oracle, ssh]`；gate 默认隐藏三个 Word 工具，启用后出现，停用后消失。
- `ToolStoreTest`：默认 `docx.enabled=false`；往返保存；`docx:null` 归一化；旧文件缺 docx 段兼容；JSON 顺序 excel → docx → mysql。
- `mvn test` 全量通过。

## 9. 文档同步

- `README.md`：配置表 `tools.json` 行加 docx；可插拔工具小节新增 Word 说明；顶部功能概览。
- `docs/ARCHITECTURE.md`：包结构加 `core/tools/docx/`；可插拔工具装配列表与顺序；关键常量表。
- `CLAUDE.md`：包结构、依赖列表、插件数量与顺序、四件套说明。
- 本文档补“实施期修正记录”。

## 10. 实施期修正记录

- flexmark 0.62.2 的 `FencedCodeBlock` 不继承 `CodeBlock`（直接继承 `Block`），代码块内容统一经 `ContentNode.getContentChars()` 读取；否则运行期 ClassCastException。
- POI `new XWPFDocument()` 默认没有 styles.xml（`getStyles()==null`），`pStyle` 引用不存在的 Heading 样式不会生效。生成文档改用 `w:outlineLvl` + 直接格式化（黑体/字号/间距）实现标题；`DocxRead` 优先读 outlineLvl，其次读样式 ID/名称，兼容外部 Word 文档。
- 嵌套列表用段落缩进表达层级（numbering level 仍为 0）；`DocxRead` 在 `numIlvl=0` 时按 `indentationLeft` 回推层级，避免读回时丢失嵌套缩进。
- 连续列表项在读取输出中不再插入空行：用 `ReadState.listOpen` 在列表结束（遇到非列表块）时补一个空行。
- 表格读取上限按 `MAX_TABLE_ROWS=200` 截断并提示；单元格文本沿用 300 字符截断。
- 表格单元格文本写入前校验 32767 字符上限；`DocxEdit.tableCells` 的 table/row/col 缺省或非整数会返回明确参数错误，而不是被误报为越界。
- `DocxWrite` 的 `title` 参数单独生成居中 22pt 黑体标题并写入 outlineLvl 0；Markdown 首个标题仍按正文标题处理（可能同时出现两个一级标题，属预期）。
- XWPF 保存会保留常规段落/表格/图片/页眉页脚/样式/编号；复杂扩展元素（图表、SmartArt、部分域）不在保证范围内，已在工具描述与本文档非目标中标注。
