# 工具描述与 Schema 优化设计

## 背景

当前 10 个内置工具的顶层 `description()` 合计 939 字符。审查发现两类问题：

1. 参数契约错误：`Read`、`Edit`、`Grep`、`Bash`、`SshExec` 的整数/布尔参数被 `SchemaGenerator` 声明为字符串。
2. 描述信息错位：短描述缺少关键限制（唯一匹配、UTF-8 覆盖写、纯 `cd` 持久化、任务清单语义），长描述重复系统提示或字段说明；`task` 宣称“完整工具集”，数据库描述暴露完整 JDBC URL。

用户同意优化，并要求不增加提示词负担：内置工具顶层描述总字符数不得超过基线 **939**。

## 目标与计量口径

- 计量对象：10 个内置工具（`Read`、`Write`、`Edit`、`Glob`、`Grep`、`Bash`、`task`、`Skill`、`TodoWrite`、`AskUserQuestion`）的 `Tool.description()` 返回值，按 Java `String.length()` 求和；不含 JSON schema 字段与插件工具。
- 目标值：**不超过 939 字符**；落地后实测 834 字符（减少 105，约 11.2%），并以测试锁定上限。
- 保持工具实际执行行为不变；本轮除修正 `SftpLs` 的必填声明与参数类型声明外，不改参数语义。

## 实现

### 1. 带类型的 schema 构造器与契约测试

- 在 `SchemaGenerator` 新增链式 `builder(description)`，提供 `string/integer/booleanProp` 等带类型属性构造与 `required(...)`；原有两个全字符串重载保留，兼容旧工具与测试。
- 修正参数类型：
  - `Read`：`offset`=integer、`limit`=integer、`lineNumbers`=boolean。
  - `Edit`：`replaceAll`=boolean。
  - `Grep`：`ignoreCase`=boolean、`maxResults`=integer。
  - `Bash` / `SshExec`：`timeoutSeconds`=integer。
- `SftpLs` 的 `path` 改为可选并补字段说明，与执行默认 `"."` 及描述一致。
- 为上述工具及 `SchemaGenerator` 增加类型/字段说明断言，防止再退化。

### 2. 顶层描述：一句话目的 + 使用边界

- 缩短长描述：`Read`、`AskUserQuestion` 去掉与字段说明、示例、系统提示重复的内容；把大字段重查细节留在 `full` 字段和运行结果提示中。
- 补准短描述：`Edit` 声明非正则、默认唯一匹配、`replaceAll`、空串删除、保留编码/换行；`Write` 声明整文件 UTF-8 覆盖与 Edit 分工；`Bash` 声明纯 `cd` 持久化与大输出处理；`TodoWrite` 声明 create/update 同义、省略 items 清空、mark 仅置完成；`task` 声明子 agent 不能再用 task/AskUserQuestion/Skill。
- 统一路径措辞：相对路径以“会话当前目录”为基准。
- 用户可见“需确认”改为“可能需确认”，与确认跳过/白名单配置一致。

### 3. 参数说明与数据库信息收敛

- 为 `Write`、`Edit`、`Grep`、`Bash`、`task` 补参数描述；`task.description` 明确是完整任务说明与交付要求。
- `DbTool.description()` 不再拼接 JDBC URL，只显示类型与当前数据源名称；大字段重查规则留在 `full` 字段说明，超过 20k 的导出、拆分查询引导由运行结果携带。
- PostgreSQL 的 `action` 字段说明按其枚举动态生成，不再宣称支持 `schema/describe`。
- `AskUserQuestion` 的选项项补 `label` 必填声明，顶层描述保留“参数直接放顶层”的容错提示与“从 1 开始编号”口径。

## 非目标

- 不重写 Excel/Word 可选插件已经准确的参数 schema 与功能说明；不改其执行语义。
- 不改工具名、不调整插件联动、不改变系统提示的全局规则。
- 不把历史计划/设计文档改写为新实现。

## 验证

- 新增/更新单元测试：各工具参数类型、关键描述约束、`SchemaGenerator.builder`、内置工具顶层描述总长 ≤939。
- `mvn -q clean test` 全绿。
- README、ARCHITECTURE 与优化待办同步。
