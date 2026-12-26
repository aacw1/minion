# Edit 必填 path 与全局读写权限提示词优化

> 日期：2026-12-26
> 状态：已实施
> 关联代码：`core/tools/EditTool`、`core/tools/ReadTool`、`core/tools/WriteTool`、`core/tools/GlobTool`、`core/tools/GrepTool`、`core/tools/excel/*`、`core/tools/docx/*`、`core/agent/SystemPromptBuilder`、`gui/session/SessionManager`

## 1. 问题

1. **Edit 经常漏传 `path`**：`Edit` 的顶层描述只讲“字面量替换 / 唯一匹配 / replaceAll”，没有提必填参数清单；`path` 字段说明只写“已有文件路径（相对会话当前目录）”，没写“必填”，也没写可用绝对路径。模型（尤其带 Claude Code 的 `file_path` 先验时）容易只传 `oldString/newString` 或把路径参数当成可省略。
2. **权限提示与实际配置相反**：实际运行配置可开启 `paths.read.allowOutside=true`、`paths.write.allowOutside=true`（本机 `run/config.properties` 即全开）。此时工作区外读写都放行，但系统提示固定写着“工作目录之外：读取需经系统授权确认；修改/新建将被拒绝”；`Glob.path` 还写着“目录外可能需确认”。模型会误以为外部路径不可访问，或改用 Bash 绕过文件工具。
3. **路径措辞不统一**：各工具 `path` 字段只提“相对会话当前目录”，插件工具混用 `cwd` 缩写；文件工具的实际基准是**会话当前目录**（初始为工作目录，Bash 纯 `cd` 后可变化），不是固定不变的 `workDir`。系统提示又写“以工作目录为基准”，与 `cd` 语义不一致。

## 2. 目标与非目标

**目标**

- Edit 的顶层描述、schema 描述、字段说明、系统提示规则五处同时明确 `path、oldString、newString` 三者必填；缺参时返回可自纠的错误（指出具体缺失字段 + 给参数示例）。
- 系统提示的“工作目录之外”权限说明按当前 `paths.read.allowOutside` / `paths.write.allowOutside` **每轮实时生成**，与权限开关一致：全开时明确“工作目录之外同样可读写，直接使用绝对路径即可”；单开/全关时如实说明读取可能需确认、写入是否被拒。
- 所有路径型工具的 `path` 字段统一写清：必填/可选、相对路径以**会话当前目录**为基准、也可用绝对路径；去掉过时的“目录外可能需确认”等限制文案。
- 不增加模型上下文负担：内置工具顶层描述仍受 `ToolDescriptionBudgetTest` 的 939 字符上限约束。

**非目标**

- 不改任何路径守卫、确认闸门、`Workspace.cd` 或默认配置值（提示词只如实反映当前配置与行为）。
- 不改 SSH/SFTP 的本地路径器：`SftpPut/SftpGet` 的 `localPath` 仍由 `SshTool.guardLocal` 硬限制在工作区内，不受 `paths.*` 开关影响，其现有“工作区内/越界会被拒绝”文案与行为一致，本次不动。
- 不做参数别名容错（`file_path` → `path` 等），先通过提示词与错误信息把参数名说准。

## 3. 方案

### 3.1 Edit：把必填参数说到最显眼处 + 缺参可自纠

- 顶层 `description()` 开头改为“编辑已有文本文件；必须同时提供 path（文件路径）、oldString、newString 三个参数”，保留原有非正则、唯一匹配、replaceAll、空串删除语义（仍在 939 预算内）。
- `schema()` 描述写“path、oldString、newString 均为必填”；`path` 写“必填：要编辑的已有文件路径（相对路径以会话当前目录为基准；也可用绝对路径）”；`oldString/newString` 也写“必填”，`newString` 说明空串表示删除但仍需传该参数。
- `execute()` 先校验参数再解析路径：`path`/`oldString`/`newString` 缺失、`null`、非字符串，或 `path` 为空白 → 返回「缺少必填参数: <缺失字段列表>。Edit 必须同时提供 path（文件路径）、oldString（原文片段）、newString（替换文本，可为空串）三个参数。例如 {...}；请补全后重试。」；`oldString` 为空串保留「oldString 不能为空」。不再在缺参时抛 `NullPointerException`/`UnsupportedOperationException`。
- 系统提示规则 5 同步加参数清单与精确匹配要求（含空白/缩进），因为规则段比 JSON schema 更容易被模型优先读到。

### 3.2 系统提示：权限说明随配置实时生成

`SystemPromptBuilder` 新增构造重载，注入两个 `BooleanSupplier`（`readAllowOutside`、`writeAllowOutside`）；旧构造默认两者为 false（不传配置的测试/旧调用保持原口径）。`build()` 每轮读取当前值生成对应一行：

| read | write | 系统提示的工作目录之外说明 |
|------|-------|------------------------------|
| true | true | 工作目录之外同样可读写（已配置允许）：直接使用绝对路径即可（文件工具 path、Grep/Glob 的 path）；无需先 cd，也不要用 Bash 绕过文件工具。若系统弹出确认，等待结果即可。 |
| true | false | 工作目录之外可读取（已配置允许）：Read/Grep/Glob 等直接使用绝对路径；工作目录之外的写入/新建会被拒绝，不要尝试绕过。 |
| false | true | 工作目录之外可写入/新建（已配置允许，可能弹出确认）；读取工作目录之外的文件可能需确认，等待结果即可。 |
| false | false | 工作目录之外：读取可能需经系统确认，写入/新建会被拒绝；确需访问外部路径时说明用途，按系统确认结果处理。 |

- `SessionManager` 建/恢复会话及上下文估算的 4 处 `SystemPromptBuilder` 构造改为传入 `config::readAllowOutside`、`config::writeAllowOutside`（方法每轮读取 Config，设置窗改开关下一轮即生效）。
- 工作目录段措辞修正：相对路径以**会话当前目录**为基准（初始为工作目录，Bash 纯 cd 后可改变）；文件工具 `path` 支持绝对/相对路径；规则 4 的 Bash 执行目录同步改为“会话当前目录”。

### 3.3 文件工具路径说明统一

- `Read` / `Write`：`path` 字段改为“必填：…（相对路径以会话当前目录为基准；也可用绝对路径）”，`Write.content` 补“必填：”。
- `Glob`：`path` 改为“搜索起点目录（相对路径以会话当前目录为基准；也可用绝对路径；默认当前目录）”，删除“目录外可能需确认”；无匹配提示里的“相对工作空间”改为“相对于会话当前目录”。
- `Grep`：`path` 改为“搜索起点（相对路径以会话当前目录为基准；也可用绝对路径；默认当前目录）”。
- `ExcelRead/Write/Edit`、`DocxRead/Write/Edit`：`path` 字段补“必填：”与绝对路径支持；顶层描述和字段描述里的 `cwd`/“相对会话 cwd”统一改为“会话当前目录”。（这些工具的读写守卫本就遵循 `paths.read/write.allowOutside`，开启全局开关后可直接访问工作区外路径。）
- 不改 `Bash` 的 `cd` 语义（纯 `cd` 仍只允许工作区内目录，访问外部目录直接用绝对路径即可）；不改数据库、任务、技能、待办、提问等工具的提示词（不涉及工作区外路径权限）。

### 3.4 审计到的其他提示词（本次不动，留档）

- `BashTool` 的 `cd` 失败文案仍说明“cd 仅限工作区内”，与实现一致（`Workspace.cd` 守卫）；系统提示已说明文件工具直接用绝对路径，不依赖 `cd`。
- `SftpPut/SftpGet` 的 `localPath` 由 `SshTool.guardLocal` 硬限制，不受 `paths.*` 开关影响；其文案与行为一致，若未来要放开需另改权限逻辑。
- `ReadTool/ExcelTool/DocxTool.fileNotFound` 的条件式“访问将被拒绝”文案在 `readAllowOutside=true` 或本会话已放行时不出现，开关关时仍准确，保留。

## 4. 验证

- `SystemPromptBuilderTest`：四种权限组合（全开/只读/只写/全关）对应文案；同一个 builder 的 supplier 动态变化后 rebuild 立即反映；规则 5 含三个必填参数名；工作目录段含“会话当前目录”。
- `EditToolsTest`：Edit 顶层描述/schema 必填说明含 `path/oldString/newString` 与绝对路径；缺少 `path`、`path:null`、`path:""`、缺少 `newString` 时返回明确缺失字段与示例，不抛异常、不改文件；`oldString` 空串原有报错保留。
- `FileToolsTest`：Read/Grep/Glob 的 `path` 字段含“绝对路径”，Glob 不再出现“目录外可能需确认”。
- `ToolDescriptionBudgetTest`：内置工具顶层描述总长仍 ≤939 字符。
- `mvn compile` 与相关测试通过，最终跑全量 `mvn test` 回归。

## 5. 变更文件

| 文件 | 变更 |
|------|------|
| `src/main/java/com/minion/core/tools/EditTool.java` | 顶层/字段必填说明；缺参精确校验与自纠错误 |
| `src/main/java/com/minion/core/tools/ReadTool.java`、`WriteTool.java`、`GlobTool.java`、`GrepTool.java` | 路径字段绝对路径/必填说明，清理过时限制文案 |
| `src/main/java/com/minion/core/tools/excel/Excel*Tool.java`、`docx/Docx*Tool.java` | 路径字段补“必填”、绝对路径支持、统一“会话当前目录”措辞 |
| `src/main/java/com/minion/core/agent/SystemPromptBuilder.java` | 注入权限 supplier、四态提示、规则 4/5 与目录段措辞 |
| `src/main/java/com/minion/gui/session/SessionManager.java` | 4 处传入实时权限 supplier |
| `src/test/java/.../SystemPromptBuilderTest.java`、`EditToolsTest.java`、`FileToolsTest.java` | 新增/调整断言锁定提示词与缺参行为 |
| `README.md`、`docs/ARCHITECTURE.md` | 同步提示词行为与字符数 |
