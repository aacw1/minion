# 最终回答 Markdown 排版优化（第一轮）

日期：2026-12-26
状态：已实施（2026-12-26）
相关：`2026-12-23-最终回答Markdown渲染-design.md`

## 背景与结论

2026-12-26 对照本机 DeepSeek Harness 0.3.0-rc.5 的 Markdown 展示做了一轮只读评审，并用当前
`MarkdownAnswerView` 在 740px 内容列宽渲染合成样例。结论：现有结构、深蓝工作台与珊瑚强调色
方向不用换；主要差距是**垂直节奏、文字明度层级和强调色分工**，不是还缺 Markdown 语法或装饰。

用户确认先落地第一轮：只调整最终回答的节奏、文字色、行内代码颜色、表格/引用文字与操作区排布，
不改解析器、不新增依赖、不动流式路径和协议。

## 本轮改动

| 项目 | 现状（评审时） | 本轮结论 |
|---|---|---|
| 正文行距 | `TextFlow.lineSpacing=3`，16px 正文实际行高约 23.3px | 改为 `6.5`，实际行高约 26.8px（接近 DSH 14/24 的 1.71 倍比例） |
| 块间距 | `.md-answer-rich` 统一 9px | 提到 15px |
| 标题上下空隙 | `.md-heading` padding 5/1，标题上方合计约 14px | 去掉 heading padding；H1–H3 且非首块时额外上边距 15px（合计 30px），下方沿用 15px 块距；首块不加、末块不留额外空隙 |
| 列表项间距 | `.md-list` spacing 4px | 提到 6px；marker 宽度与嵌套列表问题留待后续 |
| 最终回答文字色 | 正文 `#C9D4E3`，标题 `#E9EEF6` | 正文/列表/段落 `#DFE7F2`，标题/表头 `#F3F6FA`（表头用 `#F0F4FA`），把主文字明度提上来 |
| 流式/纯文本回复色 | `#C9D4E3` | 与定稿后的正文统一为 `#DFE7F2`，避免流式→定稿、格式化→纯文本切换时发暗 |
| 行内代码 | Consolas 14.5px、`#79C0FF` 亮蓝 | Consolas 14px、`#E2EAF5` 近正文色；本轮不做底色（JavaFX `Text` 不能直接铺底，后续用 Label 或其它方案） |
| 围栏代码块文字色 | 继承 `.code-block` 的 `#C7D2E1` | `#DCE4EF`；头部/复制按钮/圆角与内边距调整、语法高亮留待第二轮 |
| 表格 | 14px、`#B9C6D8` | 15px、正文 `#D6E0ED`、表头 `#F0F4FA`；`BlockNodeFactory.TABLE_FONT_SIZE` 同步 14→15，保持列宽测量一致；行线、去外框、数字右对齐留待后续 |
| 引用 | 15px、`#93A1B5`、3px 左线、padding 3/12 | 16px、`#D6E0ED`、2px 左线、padding 1/14，不再像弱化/失效内容 |
| 底部操作区 | HBox 右对齐、尾部 spacer；上边距仅 1px | 去掉 spacer，左对齐；顶部 padding 16px，保持 14px 操作项间距 |

以上数值采用评审试排的候选值，目标是先建立 DSH 式的「行高约 1.7、块距约 15、标题前约 30」
节奏，再观察真机 DPI 下的效果。所有调整都在一次性定稿渲染与静态 CSS 内完成，不引入
`-fx-effect`、动画、WebView 或新依赖，符合低端机性能红线。

## 实施落点

- `src/main/java/com/minion/gui/chat/BlockNodeFactory.java`
  - 段落/列表 `TextFlow.lineSpacing` 3 → 6.5；
  - `TEXT_FILL` → `#DFE7F2`，`CODE_FILL` → `#E2EAF5`，行内代码字号在 CSS；
  - `TABLE_FONT_SIZE` 14 → 15，与 `.md-table-cell` 保持一致。
- `src/main/java/com/minion/gui/chat/MarkdownAnswerView.java`
  - 构建块时对非首块的 H1–H3 加 `VBox` 上边距 15px；
  - 底部操作区去掉右侧占位 Region，改左对齐（CSS 同步）。
- `src/resource/theme/theme.css`
  - 调整 `.md-answer-rich`、`.md-heading`、`.md-inline-code`、`.md-code-block`、`.md-quote`、
    `.md-list`、`.md-table-cell`、`.md-table-head`、`.md-answer-actions` 的静态值；
  - `.ai-body .msg-textarea` 与 `.log-body-reply` 同步正文回复色。
- `README.md`：补充 2026-12-26 最终回答排版优化说明。

## 不在本轮

- 代码块头部（语言标记、复制按钮）、更大的圆角/内边距与语法高亮；
- 表格去外框/行线/数字对齐与 4 列以上横向滚动；
- 字体入口统一（Segoe UI 拉丁 + 雅黑中文回退、自定义双语字体）与 H4–H6 收敛；
- 行内代码底色；底部操作区的图标化/悬停底色；
- 嵌套列表、多段列表项、链接与表格/标题/引用内行内样式保真；
- 流式 Markdown 实时排版。

## 验证口径

1. `mvn compile`、相关单测与全量 `mvn test` 通过；
2. JavaFX 临时探针对合成样例断言：块距 15、首块标题无额外上边距、后续 H1–H3 额外上边距 15、
   `TextFlow.lineSpacing=6.5`、正文/行内代码填充色、表格 CSS 字号 15、引用 16px/2px 左线、
   操作区左对齐且顶部留白 16px；
3. 重新渲染 740px 合成样例并目视检查：层级、行高、页脚与正文不再挤在一起；无内部滚动条、
   无文本截断；横向表格列宽不因字号变化出现短列竖排；
4. 打包后更新运行目录 jar，未提交任何真实会话数据变更。

## 实施记录（2026-12-26）

- 改完：`BlockNodeFactory`（正文行距 6.5、正文/行内代码填充色、表格测量字号 15px）；
  `MarkdownAnswerView`（H1–H3 非首块额外上边距 15px、操作区去 spacer 改左对齐）；
  `theme.css`（md-* 节奏与文字色，`.ai-body .msg-textarea` / `.log-body-reply` 同步回复正文色）；
  `README.md` 增补本轮说明。未改 MarkdownRenderer、ChatView 流式路径、事件协议与依赖。
- 新增 [MarkdownAnswerViewStyleTest.java](../../../src/test/java/com/minion/gui/chat/MarkdownAnswerViewStyleTest.java)
  （JFXPanel + 真实 theme.css）：4 个用例通过，覆盖块距/行距/标题边距/列表项间距/
  操作区对齐与 16px 上留白、正文/标题/行内代码/表格/引用/代码块文字色、引用 2px 左线、
  表格 15px，以及 15px 字号下长表短列不被压成竖排。
- 验证：`mvn -q -Dtest=MarkdownAnswerViewStyleTest test` → 4/4 通过；
  `mvn -q package` 成功，Surefire 汇总 127 个测试类文件、1458 项测试，0 failure / 0 error / 0 skipped。
  首次全量打包时 `McpManagerTest.reconnectFailure_clearsStaleTools` 曾等待 CONNECTED 超时一次，
  隔离重跑与全量重跑均通过（该测试属 MCP 异步时序，本轮未改相关代码）。
- 样张：用已打包的 `run/minion-0.1.0.jar` 重新渲染 740px 合成样例（`target/ui-review/answer-optimized.png`，
  740×723）；运行时读数 `richSpacing=15.0`、`footerTop=16.0`、`footerAlign=CENTER_LEFT`。目视确认：
  正文行间不再贴字、H2/H3 上方留白明确、行内代码不再亮蓝抢眼、表格与引用回到正文可读明度、
  底部「复制回答 / 纯文本」左对齐且与正文有独立留白。运行目录 jar 与 target 产物 SHA-256 一致。
