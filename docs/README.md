# minion 文档导航

当前有效文档（按 2026-12-26 源码整理）：

| 需要了解 | 文档 |
|---|---|
| 安装启动、配置、界面操作、工具与已知限制 | [README.md](../README.md) |
| 开发入口、包结构和必须保持的规则 | [CLAUDE.md](../CLAUDE.md) |
| 架构、线程模型、事件/存储/插件数据流 | [ARCHITECTURE.md](ARCHITECTURE.md) |
| 代码风格、并发/API/持久化契约、验证规约 | [CONVENTIONS.md](CONVENTIONS.md) |
| 当前已完成与剩余待优化项 | [OPTIMIZATION-CHECKLIST-2026-12-26.md](OPTIMIZATION-CHECKLIST-2026-12-26.md) |
| C-10 活动面板 HTML 交互预览（历史设计输入） | [previews/c10-activity-preview.html](previews/c10-activity-preview.html) |
| TodoWrite 任务进度栏 HTML 交互预览（折叠/展开 + 正文区收窄） | [previews/todo-progress-preview.html](previews/todo-progress-preview.html) |
| 旧审查完整底稿（已归档，不应作为待办） | [archive/optimization/2026-12-26-full-audit.md](archive/optimization/2026-12-26-full-audit.md) |
| 2026-10-30 旧 backlog（历史快照） | [archive/optimization/2026-10-30-backlog.md](archive/optimization/2026-10-30-backlog.md) |
| 历史设计 specs | [superpowers/specs/](superpowers/specs/) |
| 历史实施 plans | [superpowers/plans/](superpowers/plans/) |

## 阅读规则

1. **当前行为以源码、README、ARCHITECTURE、CONVENTIONS 和当前清单为准**；`docs/archive/` 与 `docs/superpowers/` 中的旧审查、旧设计、旧计划可能仍在描述已删除的确认流程、旧目录/旧类名、旧测试数或旧构建尺寸，不要按它们施工。
2. 当前权限语义：空间外读、空间外写、跳过确认固定开启；设置页不再有旧开关/白名单，工具不弹确认。旧文档里的“弹确认/高危确认卡片”均视为历史。
3. 当前会话存储：`<id>.json` 原子快照 + `<id>.jsonl` 增量追加 + `<id>.meta` 列表索引 + `<id>.assets/` 图片资产；旧版纯 JSON 会话仍兼容读取。
4. C-10 活动面板已在 JavaFX 右侧停靠实现主要交互；HTML 预览里的模拟耗时、日志仅作设计参照；逐子代理独立取消仍是未来项。
5. 清理/归档文档时应同步更新本导航、README 和 CLAUDE.md 的链接；新增历史文档放 `docs/archive/` 而不是堆到 docs 根目录。
