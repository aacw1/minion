# 移除 FinishTurn、修复畸形回复误判设计

日期：2026-12-31

状态：已确认并实施（2026-12-31）。

分析基线：minion `1ca0ee4`；已安装公版 DeepSeek Harness `@deepseek-ai/dsh` `0.3.0-rc.5`。目标部署环境中的 DSH 是基于公版修改的版本，接入部署环境自有模型；本文实际只读过公版源码，部署版本的差异需实施前核对。

## 1. 结论

**先修畸形回复被当成正常正文的问题。** 当前代码在收到部分正文后，坏流可能被降级成 `finish_reason=stop` 的普通 assistant 消息，随后被 `TurnEngine` 当作正常回复；启用 `FinishTurn` 时表现为几次 nudge 后警告并结束，删掉 `FinishTurn` 后则会直接自然停轮。所以必须先让畸形回复失去“正常正文”的身份。

**再删除 `FinishTurn` 和 nudge。** 合法、正常结束、没有工具调用的 assistant 正文就是自然停轮；不要求模型调用结束工具证明完成，也不再用额外消息催它继续。

**提示词只删，不加。** 只删除结束协议相关文字；不添加“必须一直做”“不要把计划当完成”等替代话术，模型自由发挥。

**旧会话不兼容。** 不做旧 nudge 清洗、迁移、回放兼容或相应兼容分支；旧版含 nudge 的会话不要继续使用，需要时清空旧会话目录后从新会话开始。

## 2. 当前错误路径

1. `DeepSeekClient.java:310-320`：畸形 SSE data 帧被跳过并计数，不立即使本次回复失败。
2. `DeepSeekClient.java:369-377`：连续 5 个畸形帧且已有正文/思考、无工具调用时，`escalateMalformedFrame` 返回 true；调用方设 `sawDone=true` 后结束，取默认 `finish` 值 `"stop"`，最终按正常回复 `onFinish`（`314-318,344-366`）。
3. `DeepSeekClient.java:310-320` 的另一个出口是：不足 5 个畸形帧时坏帧被吞掉，之后若收到 `[DONE]`，同样按正常 `stop` 完成，正文可能已经缺块。
4. `ModelTurnRunner` 只按“有没有输出”决定是否重试（`215,219,305`）。一旦已经向界面吐出正文或思考，后续超时/断流即使属于可恢复失败也不会重试。
5. `ModelTurnRunner.java:154-164` 对空回复重试时在请求副本末尾追加 `user("继续")`，这是模型可见的额外催促词。

`finish_reason=length` 目前在 `DeepSeekClient.java:348-351` 被当作通用畸形异常，流式内容已经显示，但本轮不会提交有效结果；它应单独作为“输出截断”状态，不得当正常完成，也不能和网络坏帧混为一类。

`FinishTurn` 本身还有独立的提前结束问题：`TurnEngine.java:163-176` 只要看到该工具就立即 `DONE`，即使模型是做完计划后误调；本轮没有正文时静默返回空串，工具调用前的旁白也可能因 `lastAssistantText` 未清零而被当成最终答复，子代理随后按成功报告。因此不能继续修补它，只能删除。

## 3. 目标方案

### 3.1 先校验，再提交

一次模型请求先产生临时响应，只有通过完整性校验后才能成为会话中的 assistant 消息：

- 流必须有合法终止：正常 `[DONE]`/`finish_reason`，没有提前 EOF、未闭合的工具调用。
- 每个被消费的 SSE data 帧都必须是合法 JSON，`choices/delta/tool_calls` 结构、索引、类型合法；工具调用必须有完整 id/name 和合法的 JSON 对象参数。
- 明确允许的 SSE 注释、空心跳和无关顶层元数据照常跳过，不算畸形；未知的协议数据按异常处理。
- **任意一个畸形帧就使本次响应无效**，不按连续次数阈值判断，也不跳过坏帧后继续接收后面的 `[DONE]`。整次尝试丢弃，不能从坏流里挑一段文字当最终回复。

只检查协议和数据完整性，不检查文字“像不像计划、像不像承诺、是不是写完”。合法 `stop` 的普通正文即使很短、看起来像中途说明，也照常自然结束，不做关键词或语义猜测。

### 3.2 无效尝试不写历史，重试原请求

- 临时响应的正文、思考、工具调用和 finish 状态不进入会话；校验失败不执行工具。
- 超时、断流、畸形、空回复等可恢复失败直接重试同一请求：**messages、tools、模型参数完全不变，不追加 `user("继续")`、nudge 或任何提醒文字。**
- 重试从空累积器重新生成，不拼接上一次的半截内容。重试必须有上限并继续响应停止/取消；耗尽后显示明确错误，不写假 assistant，不伪装完成。
- 重试是请求层行为，不启动新用户回合；失败的流式尝试不能成为最终答复或历史消息。界面可提示本次尝试失败/正在重试，但最终历史只有成功提交的响应。

### 3.3 异常结果与自然结束分开

- 合法完整响应有工具调用：照旧执行工具并继续。
- 合法完整响应没有工具调用：提交 assistant 正文并自然结束，不需 `FinishTurn`。
- `length`：独立标为输出截断，不能当自然完成；保留完整生成的正文，丢弃可能被截断的工具调用，不执行它们。子代理不得按成功报告。后续可结合实际目标网关在模型/网关侧配置合理的输出上限以减少发生；不通过追加提示词来续写。
- `content_filter`/refusal：标为内容拒绝，不当普通正文，不靠重试绕过。
- 畸形、坏流、空回复：无效尝试，按 3.2 处理；最终失败不产生正常 assistant 消息。

### 3.4 删除结束协议和提示词

- 删除 `FinishTurnTool` 及 `SessionManager.newRegistry` 的注册；工具表和描述预算去掉它。
- `TurnEngine` 删除 `finishEnabled`、结束标记识别、nudge 计数、`lastAssistantText`、`nudgeText`、`afterNudge` 及所有为续跑追加消息的分支；无工具调用直接自然完成。
- `SystemPromptBuilder` 只删除 `FINISH_RULE`，不改写、不新增执行纪律；`SubAgentLoop` 只删除要求调用 `FinishTurn` 的后缀，不加替代催促语。
- 删除 `ModelTurnRunner` 空回复重试中的 `user("继续")`。
- 删除 `AgentUi.onNudge`、相关 UI 事件/流边界逻辑以及主、子代理的 nudge 分发。
- 旧会话不兼容：不转换、不清洗旧 nudge，不保留旧回放分支，不为旧数据增加测试或兼容参数。需要时清空旧会话目录后从新会话开始。

## 4. DSH 参考与核对

公版 DSH 的代码表明，普通对话循环不需要结束工具也能收口：

- `dsh-agent-loop/src/agent.ts:568-569`：没有工具调用的 assistant 回复直接 `completed`。
- `dsh-agent-loop/src/agent.ts:481-565`：失败的流先结算为 attempt，不作为最终 assistant 消息；完整有效响应才提交，`max-tokens` 与自然完成分开。
- `dsh-llm-deepseek/src/translate.ts:91-104,179-192`：没有结束事件、未闭合块、非法 delta 等是响应错误，不进入正常消息；`dsh-llm/src/assembler.ts:130-149` 在 `max-tokens` 时丢弃工具调用块。

目标部署环境中的 DSH 同样接入部署环境模型，因此它是 harness 行为的直接参照，不能把差异归结成“DSH 用的是另一套模型”。实施前应核对部署版 DSH 的对应适配器和重试配置，确认是否同样具备“响应完整性校验、失败尝试不提交、完整响应才自然结束”。部署版本可能改过代码，不能直接套用公版行号或假定公版默认重试策略就是部署配置；设计里的有界重试是 minion 自身要保证的行为。公版 256000 输出上限也不照搬给目标网关。

## 5. 实施与验证

实施顺序：

1. 修改 `DeepSeekClient` 的流校验：去掉 5 帧降级和跳过坏帧后继续正常收尾的路径，任何畸形使整个响应无效。
2. 修改 `ModelTurnRunner`：重试依据是本次尝试无效/未提交，不是 `noOutput()`；重试原请求，不追加任何消息；`length`、拒绝、畸形分开处理。
3. 删除 `FinishTurn`、nudge、相关提示词和 UI 分支；删除旧会话兼容分支，不增加迁移设计。
4. 更新测试并运行 `mvn -o clean test -q`、`mvn -o package -DskipTests`。

重点回归：

- 第 1–4 个畸形帧后 `[DONE]`，以及有正文后连续 5+ 畸形帧：都不能正常完成，重试请求的消息列表完全一样。
- EOF 缺终止标记、部分输出后超时/断流：无效尝试不写历史；重试耗尽是错误，历史没有半截最终答复。
- 空回复/仅思考：重试不追加“继续”；耗尽不伪造正常回复。
- 合法纯文字（包括看起来像计划或带代码示例的内容）：一次请求、一条 assistant、自然结束，没有 nudge。
- `length` 正文保留但不正常完成，截断工具调用不执行；子代理不报成功。
- 提示词和工具定义中不再出现 `FinishTurn`，也没有新增的完成纪律；旧会话不做测试或兼容。

## 6. 实施记录（2026-12-31）

- `DeepSeekClient`：删除畸形帧跳过/5 帧降级；任一畸形帧、非法字段类型、未知 `finish_reason`、缺 id/name 或不完整 JSON 参数的完整工具声明都使整次响应无效并抛可重试 `MALFORMED_RESPONSE`。`length`/`content_filter` 保留正文、清空全部工具调用并作为明确 finish 原因交上层；`completeChat` 对截断/拒绝仍报错。
- `ModelTurnRunner`：瞬时错误与空回复重试不再要求零输出；已显示的失败尝试通过 `ATTEMPT_INVALIDATED` 切断流式段并清空累积器，重试始终发送完全相同的请求，不追加 `user("继续")` 或提醒。`length` 返回 `truncated`；`content_filter` 作拒绝错误。
- `TurnEngine` 删除 FinishTurn/nudge/`lastAssistantText`，新增 `TRUNCATED` 状态：正文保留入历史，但主代理提示输出上限、子代理按失败返回；工具调用永不执行。
- 删除 `FinishTurnTool` 及注册、系统提示中的结束协议段、子代理结束工具要求、`Message.nudge`、`AgentUi.onNudge`、`EventList.NUDGE` 与旧 nudge 回放；不增加替代提示词或旧会话兼容/迁移代码。
- 验证：`mvn -o clean test -q` → 129 suites / 1431 tests，0 failures / 0 errors / 0 skipped；`mvn -o package -DskipTests` 成功。未做目标部署环境的真实模型联网集成/冒烟，真实网关的 `finish_reason` 映射与输出上限仍需在实际部署环境验证。
