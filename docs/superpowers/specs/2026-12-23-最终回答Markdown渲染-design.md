# 最终回答 Markdown 渲染设计

日期：2026-12-23
状态：已实施（2026-12-23）
相关：`2026-12-21-界面优化v4-design.md` 第四节「回答正文」

## 实施记录（2026-12-23）

- 已完成：新增 `gui/chat/MarkdownAnswerView`（富文本块 + 底部「复制回答 / 纯文本」操作区），重做 `BlockNodeFactory` 并新增 theme.css 的 `md-*` 样式；`MarkdownRenderer` 列表项增加有序/无序 `listMarker`（`toPlainText` 保持原口径）。
- `ChatView`：轮末 `STATS` 时对仍活跃的主代理 `REPLY` 段调用 `renderFinalAnswer(0)`（先写精确纯文本、构建 `MarkdownAnswerView`、从 `activeStreams` 移除引用）；历史重放由 `SessionController.replayHistory` 对有正文且无 `toolCalls` 的 assistant 消息追加 `EventList.Kind.ANSWER_FINAL` 后触发同一渲染。工具调用前的中间回答仍走原 `finalizeReplies` 纯文本路径，子代理不渲染最终回答。
- 保留：原始 Markdown 存在视图内，下一轮清空流式缓冲后仍可「复制回答」；切换纯文本使用同一只读 `MessageTextArea`；下一轮 `USER_MESSAGE` 不会把已渲染的最终回答覆盖回纯文本。
- 验证：新增/更新单元测试（历史最终回答标记、带 toolCalls 不标、多轮标记、有序列表序号、最终回答标记非轮次边界）；JDK 8 下 `mvn test` 全量 1413 用例通过；临时 JavaFX 探针 18 项断言全部 PASS（富文本节点、标题/加粗/行内代码字体生效、列表标记、剪贴板为原始 Markdown、纯文本切换与精确展平、中间回答保持纯文本、再次输入不回退、历史重放渲染）。未新增依赖。
- 表格列宽补充修复（2026-12-23，用户现场截图）：「试验 / 命令 / 判读」这类含长说明文字的三列表格，在 740px 正文列内总自然宽超出后，GridPane 曾把短列压到约 13px（「渲染路径」竖排成单字）。`BlockNodeFactory` 现按单元格单行文本测自然宽（14px），为每列设置 `ColumnConstraints`：`prefWidth=自然宽`、`minWidth=min(自然宽, 72px)`、`hgrow=ALWAYS`，并让表格 `maxWidth=MAX_VALUE`。短列保底、长文本列换行变高；短表仍铺满正文列。临时 JavaFX 表格探针验证：修复前首列 cell 宽 12px，修复后「渲染路径」56px/「IME 路径」58px 正常单行，长列 502px 正常换行（整表 740px），「模块 / 职责 / 状态」短表排版正常。表格内行内代码样式、嵌套列表和任务列表仍是现有解析器的已知边界（另项处理，不在本次列宽修复范围）。

## 结论

只把**主代理每轮结束时的最终回答**在定稿后显示为 Markdown 排版；中间输出一律保持现状。

| 决策点 | 结论 |
|---|---|
| 显示范围 | 仅主代理最终回答；思考、工具卡、子代理输出、工具调用前的过渡文字保持纯文本 |
| 渲染时机 | 流式期间继续用现有 `MessageTextArea` 显示纯文本；轮末定稿后一次性替换为 Markdown 节点 |
| 已渲染的旧回答 | 保持 Markdown，不回退纯文本。再次输入提示词只追加新回合；不做回退逻辑（最简单） |
| 复制 | 最终回答底部「复制回答」复制原始 Markdown；「纯文本」切回现有只读 `TextArea`，原生拖选/双击/`Ctrl+C` 保留。中间输出的复制方式不变 |
| 技术路线 | 复用 flexmark 解析 + JavaFX 结构化节点；不引入 RichTextFX/WebView，不做跨块自定义选择 |

## 1. 最终回答的认定

### 1.1 运行中

- 现有 `finalizeReplies()` 在工具调用、用户消息、`STATS` 等多种时点都会执行；**不能**把所有 `REPLY` 段都变成 Markdown。工具调用前的过渡回答（如「我先看下文件」）按边界照旧定稿为纯文本。
- 只有轮末 `STATS` 到达时、主代理（`subAgentId=0`）仍处于活跃状态的 `REPLY` 段才当作最终回答。`STATS` 前会先 `flushStreams()`，此时流式缓冲已是完整 Markdown 原文。
- `STATS` 在中断、出错、轮数上限时也会发出。中断/失败留下的残文若仍是活跃 `REPLY`，同样按最终回答渲染；不再新增「正常完成」事件或持久化状态来区分。用户明确不在意这类边界。
- 渲染完成后：保存该段的原始 Markdown（供「复制回答」长期使用），从 `activeStreams` 移除主代理 `REPLY` 引用并标记已渲染。这样下一次 `USER_MESSAGE` 触发原有 `finalizeReplies(0)` 时会直接跳过，不会把富文本覆盖回纯文本。

### 1.2 历史重放

- `SessionController.replayHistory()` 目前只重演 `CONTENT` / `TOOL_CALL` 等事件，没有 `STATS`。
- `EventList.Kind` 新增一个仅用于界面标记的事件（建议名 `ANSWER_FINAL`，`subAgentId=0`）。`replayHistory` 对**有正文且没有 `toolCalls`** 的 `ASSISTANT` 消息，在 `CONTENT` 之后追加该事件；ChatView 收到后把当前主代理 `REPLY` 段渲染为最终回答。
- 带 `toolCalls` 的 `ASSISTANT`（无论有没有正文）是中间输出，不追加标记。
- 不持久化「是否正常完成」：历史中被中断的残文也没有 `toolCalls`，会与运行中口径一致地被渲染。老会话无需迁移。
- 子代理（`subAgentId>0`）的回复不渲染 Markdown 最终回答。

## 2. 渲染与组件

- 定稿时取 `streams.of(0).content()` 的原始 Markdown：
  1. 先用一次精确的 `MarkdownRenderer.toPlainText(md)` 覆盖隐藏的纯文本 `MessageTextArea`（「纯文本」切换时是现有一致的展平文本）；
  2. 用 `MarkdownRenderer.parse(md)` 得到块列表，构建结构化节点并挂到该最终回答段。
- 复用现有块类型与 `BlockNodeFactory` 思路，但样式改成当前暗色主题的样式类：
  - 标题：按级别字号与字重；
  - 段落/列表项：`TextFlow` + `Text`，支持粗体、斜体、删除线、行内代码的 span 样式；
  - 有序/无序列表：保留行结构并正确显示序号（`MarkdownRenderer` 的列表块补序号信息）；
  - 围栏代码块：等宽字体、独立底色与内边距；语言标记可保留展示；
  - 引用、表格、分隔线：按现有块类型渲染（补齐分隔线）。
- 回答底部放一行轻量操作区（不抢正文主位）：
  - **复制回答**：把该段保存的原始 Markdown 写入系统剪贴板（代码围栏、表格语法原样保留），短暂反馈「已复制」；
  - **纯文本**：在富文本视图与隐藏的现有只读 `MessageTextArea` 之间切换。纯文本态保留全部原生选择/复制行为；再次点击回到 Markdown 视图。
- 富文本视图本身不支持拖选或局部复制；要复制某段局部文字时切到「纯文本」态用原生选择。首版不做跨块选择、不做浏览器式 `Ctrl+C` 富文本复制、不加代码块单独复制按钮。
- 两种视图都作为同一个 `Seg` 的内容，不新增消息段：截断保活、折叠/焦点治理、滚动逻辑沿用。原 `body` 字段继续作为纯文本视图，富文本节点与新状态放在 `Seg` 上。

## 3. 时序与滚动

- `STATS` 分支内先完成最终回答渲染，再触发原有的贴底请求（`scrollBottomRequest`），避免高度变化后停在旧位置。
- 渲染只在轮末发生一次，不进入流式 `flushStreams()`；`StreamingPlainText`、合并窗口与增量路径全部不动。
- 历史重放时每个最终回答同样只构建一次节点；仍走现有分批重放，不做逐帧渲染。

## 4. 影响面

| 位置 | 变化 |
|---|---|
| `gui/chat/ChatView` | 轮末 `STATS` 识别主代理最终回答并渲染；`Seg` 增加原始 Markdown/富文本视图/当前视图状态；已渲染段跳过原纯文本定稿；下一次输入不回退 |
| `gui/chat/MarkdownRenderer` | 补列表序号信息（如需），`toPlainText` 与 `parse` 的既有输出契约不变 |
| `gui/chat/BlockNodeFactory` | 按最终回答需要调整/补齐块样式与节点，接入主题 CSS |
| `gui/chat/` 新组件（可选） | 最终回答视图与底部「复制回答 / 纯文本」操作区；如规模小也可并入 `BlockNodeFactory`/`ChatView` |
| `gui/session/EventList` | 新增界面用 `ANSWER_FINAL` 事件类型 |
| `gui/session/SessionController.replayHistory` | 为「有正文且无 toolCalls」的 assistant 消息追加最终回答标记 |
| `theme.css` | 新增 Markdown 回答样式（标题、行内代码、代码块表面、表格、操作区等） |
| 测试 | 最终回答只在轮末/历史标记后渲染；新输入不回退；中间回答不渲染；复制内容为原始 Markdown；纯文本切换后原生选择可用；含历史重放的回归 |

## 5. 不做

- 不做流式 Markdown 实时排版。
- 不改思考、工具卡、子代理报告、工具调用前过渡回答的展示与复制。
- 不引入 RichTextFX、WebView 或自定义跨块选区。
- 不改 LLM 输出、提示词、消息落盘格式；不为最终回答标记新增持久化字段。
- 不把旧的最终回答在收到新提示词时还原成纯文本。
