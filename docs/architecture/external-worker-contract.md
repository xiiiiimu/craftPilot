# 外部 Worker 契约（S1-0）

2026-12-05。对应 [第二阶段路线](../roadmap-v2.md) 的 S1。本文档合并之前，不写第 1 阶段的代码。第 9 节记录了已确认的决定。

## 1. 目标和边界

新工作流 `launch-research-lg` 的推理（拼上下文、决定下一步）交给外部进程（Python + LangGraph，下称 Worker）。**凡是涉及钱、权限、状态的事情仍然只在 Java 里发生**：

| 由 Java 负责（权威） | 由 Worker 负责 |
|---|---|
| 租约、epoch、取消、截止时间 | 领取 Run 后的推理循环 |
| 预算预留与结算、轮数与工具次数上限 | 拼上下文（第一版与 Java 的 `ContextBuilder` 等价） |
| 模型名、温度、`max_tokens`、工具定义、结构化输出格式 | 决定什么时候调工具、什么时候给最终答案 |
| 工具执行（一律走 `ToolBroker`）及其幂等 | 中断后从 transcript 重建内存状态 |
| 最终答案的四道校验、Run 终态、Ticket 状态 | — |
| `agent_turn`、`tool_invocation`、`usage_ledger`、`context_snapshot` 等全部记录 | 不写数据库，不持久化任何状态 |

由此带来的一个性质：**Worker 在任何时刻崩溃都不会泄漏预算**。模型调用由 Java 网关代发，即使 Worker 断开，网关线程也会照常完成调用并结算，或者释放预留。

默认行为不变：`workflowId` 缺省时仍是 `launch-research-r3`，走 Java 循环。

## 2. 部署与认证

### 2.1 监听范围

- `/internal/**` 只在**单独的管理端口**上提供，配置为 `craftpilot.internal.port`，默认 18081。它通过额外的 Tomcat connector 实现，地址固定为回环（`craftpilot.internal.address`，默认 `127.0.0.1`）。配置成非回环地址时**拒绝启动**；容器化部署时再单独决定。
- 主端口（18080）上请求 `/internal/**` 返回 404；管理端口上请求 `/internal/**` 以外的路径也返回 404。判断依据是请求实际到达的本地端口，不看 Host 头。
- 总开关是 `craftpilot.internal.enabled`，默认 `false`。关闭时不开管理端口，并且创建 Ticket 时传 `workflowId=launch-research-lg` 返回 400 `WORKFLOW_DISABLED`。

### 2.2 两层凭据

| 凭据 | 用途 | 形式 |
|---|---|---|
| **服务凭据** | 证明调用方是受信任的 Worker 进程；所有 `/internal/**` 请求都要带 | `Authorization: Bearer <secret>`。secret 来自环境变量 `CRAFTPILOT_INTERNAL_WORKER_SECRET`，至少 32 字节随机值，用常量时间比较。开关打开但 secret 缺失或过短时拒绝启动。与商家用户体系完全分开，不能访问 `/api/v1/**` |
| **Run 令牌** | 把一次调用限定在某个 Run 的某个 epoch 上；除了领取，所有接口都要带 | `X-Run-Token: v1.<payload>.<sig>`，见 2.3 |

### 2.3 Run 令牌

- payload 是 base64url 编码的 JSON：`merchantId`、`runId`、`surveyId`、`ticketId`、`taskId`、`leaseEpoch`、`workerId`、`exp`。签名用 HMAC-SHA256，密钥来自 `CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY`，至少 32 字节，与服务凭据不同。
- `exp` 等于签发时的 `lease_until`，也就是和租约同长（默认 30 秒）。每次心跳成功都会换发新令牌，旧令牌自然过期。
- **签名只负责防伪造，权威状态在数据库里。** 每个带令牌的请求都按顺序检查：
  1. 签名和 `exp` 有效，否则返回 401 `RUN_TOKEN_INVALID`；
  2. 在同一条 SQL 里核对：`merchant_id`、`id` 匹配，`lease_epoch = 令牌 epoch`，`lease_owner = 令牌 workerId`，`lease_until > now`，`status IN ('RUNNING','RECOVERING')`，`execution_deadline > now`；
  3. 不满足时返回 409，错误码按原因区分：`RUN_CANCELLED`（状态为 `CANCEL_REQUESTED` 或 `CANCELLED`）、`DEADLINE`、`LEASE_FENCE`（epoch 或 owner 不符，或租约过期）、`RUN_NOT_ACTIVE`（其他终态）。
- `merchant_id`、`survey_id`、`ticket_id` 一律取自令牌，**请求体里出现这些字段会被忽略**。所有 SQL 照旧带 `merchant_id` 条件。
- 工具执行时的 `actor` 取 Ticket 的 `created_by`，与 Java 循环（`RunWorker.resolveActor`）一致，所以商家成员关系的校验路径不变。

### 2.4 错误格式

沿用 `ApiFailure` 的 JSON：`code`、`message`、`traceId`、`retryable`，不返回堆栈。Worker 只按 `code` 分支处理，不解析 `message`。

### 2.5 时序规则（令牌、租约与模型调用）

1. **令牌只在请求进入时校验。** 签名和 `exp` 只在请求刚到达时检查一次。模型调用进行中令牌过期，不会中断这次调用。
2. **租约状态（数据库）在三个时间点检查**：请求进入时、调用上游之前、模型返回之后。前两次不通过就不调用上游，并释放预留。
3. **模型调用一旦发出，结束后必须结算，不论租约是否仍有效**，不能漏账。模型返回后：
   - 租约仍然有效（epoch 和 owner 不变，`lease_until > now`）：轮次改为 `RESPONSE_COMMITTED`，把响应返回给 Worker；
   - 租约已丢失（被接管、被取消，或者过期）：**照常结算**，轮次改为 `ABANDONED`（回复内容仍然保存，用于审计），向 Worker 返回 409 `LEASE_FENCE` 或 `RUN_CANCELLED`，**不返回模型结果**。`ABANDONED` 的轮次不出现在 transcript 里，也不能用来提交工具调用或最终答案。它已经计入的轮数和花费保留，这和 Java 循环里被接管时的情况一样。
   - "检查租约并改轮次状态"在同一条 SQL 里完成（`UPDATE … WHERE` 带上 epoch、owner 和 `lease_until` 条件），避免检查之后、写入之前恰好被接管。
4. **租约丢失之后，后续的工具调用和最终答案提交都会被 fencing 拒绝**：在进入时的令牌和数据库校验（2.3）这一步就被拒，`ToolBroker.dispatch` 自己的 epoch 检查是第二道防线。
5. **Worker 断开连接不会取消服务端的调用。** Java 网关同步处理请求，客户端断开后照常完成上游调用并结算，只是写回响应会失败，这不影响记账。
6. **Worker 收到 401 `RUN_TOKEN_INVALID` 也必须停止**，和收到 409 一样，不能重试。令牌的 `exp` 等于签发时的 `lease_until`，令牌过期就意味着租约已经过期或即将过期。只要发生过一次接管，旧 Worker 手里的令牌一定已经过期。
7. **Python 的心跳是独立协程**（asyncio task），与推理循环并行，在等待模型返回期间照常每 `leaseSeconds / 3` 续租一次，并更新内存里的令牌。心跳收到 409 后设置停止标志：推理循环在下一个检查点（每次调用网关或 MCP 之前）看到标志就退出，不再发起新请求。正在进行的网关请求可以等它返回，也可以直接断开，按第 3、5 条，两种做法都不会漏账。心跳请求成功但响应丢失时，Worker 拿不到新令牌，旧令牌到期后就无法续租，会停下来等待被接管。这是有意的保守行为。

## 3. 生命周期接口

前缀统一为 `/internal/v1`。

### 3.1 领取：`POST /internal/v1/runs:claim`

请求体：`{"workerId": "lg-<uuid>"}`。

- 只领取 `workflow_id = 'launch-research-lg'`，并且状态为 `QUEUED`，或者状态为 `RUNNING` / `RECOVERING` 但租约已过期的 Run。SQL 与 `RunWorker.claimOne` 相同（`FOR UPDATE SKIP LOCKED`，`lease_epoch + 1`）。
- **不领取 `CANCEL_REQUESTED`**，这类 Run 交给 Java 收尾，见 4.3。
- 领取时如果已经过了截止时间，Java 直接把 Run 判为 `FAILED / DEADLINE`，然后继续找下一个。
- 没有可领的 Run 时返回 204。领到时返回 200：

```json
{
  "runId": "…", "leaseEpoch": 3, "leaseUntil": "…", "runToken": "v1.…",
  "resumed": true,
  "objective": "…", "revisionIds": ["…"],
  "taskMessage": "Survey … objective: …. Authorized revisions: [...]. Active evidence count: 12. …",
  "prompt": {"specId": "research-agent-r3", "version": "2", "contentHash": "…", "instructions": "…"},
  "limits": {"maxTurns": 8, "maxToolCalls": 16, "tokenBudget": 24000, "leaseSeconds": 30}
}
```

`resumed=true` 表示这是接手的 Run，Worker 需要先读 transcript（3.4）。提示词由 Java 下发，Worker 不自带提示词。

`taskMessage` 是 Java 循环每轮放在第一条 user 消息里的任务描述（`ContextBuilder.taskMessage`：调查 ID、目标、授权版本、有效证据数、未关闭问题数），在领取时按当时的数据算好下发，Worker 原样作为 `messages[1]`。这样两条路径给模型的任务描述相同；差别是 Java 循环每轮重算计数，外部 Worker 用领取时的值（一个 Run 运行期间这些计数通常不变）。

**Java 侧的配套改动**：`RunWorker.claimOne` 的候选条件加上 `NOT (workflow_id = 'launch-research-lg' AND status <> 'CANCEL_REQUESTED')`，避免和外部 Worker 抢同一个 Run。

### 3.2 心跳：`POST /internal/v1/runs/{runId}/heartbeat`

- 续租 SQL 与 `RunWorker.renewOutcome` 相同（只续活跃且未过截止时间的 Run）。成功时返回 `{"leaseUntil": "…", "runToken": "v1.…(新)"}`。
- 失败时返回 409，错误码同 2.3。Worker 收到后必须**立刻停止**：不再调模型、不再调工具、不提交答案。
- 建议每 `leaseSeconds / 3` 发一次，与 Java 的 `LeaseHeartbeat` 一致。

### 3.3 放弃：`POST /internal/v1/runs/{runId}/abandon`

请求体：`{"reason": "SHUTDOWN"}`。把 `lease_until` 设为当前时间，写一条 `WORKER_ABANDONED` 运行事件，**不改变 Run 状态**，下次领取时以 `RECOVERING` 被接手。用于 Worker 正常关闭。崩溃的 Worker 不会调用这个接口，等租约过期后效果相同。

### 3.4 状态重建：`GET /internal/v1/runs/{runId}/transcript`

按 `turn_no` 顺序返回本 Run 所有 `RESPONSE_COMMITTED` 的轮次，包括之前 epoch 留下的：

```json
{"turns": [{
  "turnNo": 1, "turnId": "…",
  "assistant": {"content": null, "toolCalls": [{"id": "call_x", "name": "survey_get_stats", "arguments": "{…}"}]},
  "toolResults": [{"callId": "call_x", "status": "SUCCEEDED", "result": {…}}],
  "consistencyFeedback": null
}]}
```

- `toolResults` 里缺少的 call id，说明工具还没执行（例如 Worker 在执行到一半时崩溃）。新 Worker 补调即可，`ToolBroker` 的 `operation_key` 不含 epoch，跨 epoch 也是幂等的。
- 状态为 `REQUESTED` 的轮次（模型调用进行中，或 Java 自己崩溃留下的）不返回。

## 4. 模型网关

### 4.1 `POST /internal/llm/v1/chat/completions`

请求和响应都是 OpenAI Chat Completions 格式，不支持流式（`stream=true` 返回 400）。必须带 `X-Run-Token` 和 `Idempotency-Key`。

**服务端固定的参数**：`model`、`temperature`、`max_tokens`（当前是 800）、`tools`（`ToolBroker.toolSchemas()`）、`response_format`（与 Java 循环的结构化输出开关一致）、`tool_choice`（S4-6 的收尾轮由 Java 按轮号决定）。客户端可以为了兼容 SDK 照常传这些字段，但**会被服务端覆盖**，响应头 `X-CraftPilot-Overridden` 列出被覆盖的字段。这样两条路径用的是完全相同的模型配置，评测才可比，花费也只受 Java 控制。

**提示词校验**：`messages` 里**有且只有一条** system 消息，位于 `messages[0]`，内容必须与领取时下发的 `instructions` **完全相同**（按字节比较）。否则返回 422 `PROMPT_MISMATCH`。任何额外内容（任务描述、纠正文字等）只能放在非 system 消息里。S4 如果需要放宽这条规则，要单独确认，并且把与下发提示词的差异记进 `context_snapshot`。

**每次调用的处理**，与 `AgentLoop` 一轮完全相同：

1. 校验令牌（2.3）。
2. 查幂等键（见 4.2）。
3. `turnNo = max + 1`。用 `ContextBuilder.persist` 把**收到的 messages** 原样写进 `context_snapshot`，`TokenEstimator` 估算输入。
4. 在同一事务里调用 `BudgetService.reserveTurn`（扣一轮，并预留"估算输入 + max_tokens"）。超限时 Java 把 Run 判为 `FAILED`，原因与 Java 循环相同（`MAX_TURNS_EXCEEDED`、`TOKEN_BUDGET_EXCEEDED` 等），并返回 409 和同名错误码。
5. 写 `agent_turn(REQUESTED)`，再次检查租约（2.5 第 2 条），然后调用上游。
6. 上游失败：轮次标为 `FAILED`，Run 判为 `FAILED / MODEL_<异常类>`，与 Java 循环一致，返回 502 `MODEL_UPSTREAM_FAILED`。
7. 成功：**先结算**（`settleModel`，不论租约状态），然后按 2.5 第 3 条用一条 SQL 检查租约并改轮次状态：租约有效时改为 `RESPONSE_COMMITTED`，写入 `tool_batch_json`、token 数、耗时，以及**完整的回复内容**（见 4.3）；租约已丢失时改为 `ABANDONED`，返回 409。预留在 try/finally 中释放，与 `AgentLoop` 相同。
8. 返回上游响应。`id` 替换为 `turnId`，响应头带 `X-CraftPilot-Turn-No`。

指标沿用 `craftpilot.agent.model.latency`，`loop` 标签取 `lg`。

### 4.2 幂等

- `Idempotency-Key` 由 Worker 生成，建议格式 `{runId}:{epoch}:{本地轮次序号}`，同一个键对应同一轮。
- 已有 `RESPONSE_COMMITTED` 的轮次：直接返回存储的响应，不再调上游、不再扣费。
- 同一个键的轮次还在 `REQUESTED`：返回 409 `TURN_IN_PROGRESS`（`retryable=true`），Worker 稍后重试。
- 同一个键但请求体哈希不同：返回 422 `IDEMPOTENCY_KEY_REUSED`。

### 4.3 需要的迁移（在 S1-2 / S1-3 中新建，不改旧迁移）

- `workflow_release` 新增一行 `launch-research-lg`；`AssignmentService` 的工作流白名单在开关打开时才接受它。
- `agent_turn` 新增 `idempotency_key`（在 `merchant_id, run_id, idempotency_key` 上建唯一索引，允许为空）、`request_hash`、`response_content text`（完整回复，最终答案校验读这一列，不读截到 900 字符的 `response_summary`）、`finish_reason`（上游返回的 `finish_reason`，幂等重放时原样返回，保证重放的响应与第一次完全相同）。迁移为 `V15__external_gateway_turns.sql`；S1-5 另有 `V16__external_final_outcome.sql`（`agent_turn.final_outcome`，最终答案的幂等结果）。

## 5. MCP Server

### 5.1 传输

- `POST /internal/mcp`，Streamable HTTP，协议版本 `2025-06-18`。第一版**只返回 JSON 响应，不开 SSE 流**；`GET /internal/mcp` 返回 405。
- 支持的方法：`initialize`、`notifications/initialized`、`ping`、`tools/list`、`tools/call`。
- `initialize` 要求带服务凭据和 Run 令牌，返回 `Mcp-Session-Id`。会话绑定到（runId, epoch, workerId），之后每个请求仍然重新校验令牌。除 initialize 外，请求不带 `Mcp-Session-Id` 头返回 HTTP 400（`error.data.code = SESSION_REQUIRED`）；会话不存在或 epoch 已变化返回 404（`SESSION_NOT_FOUND`），按 MCP 规范客户端需要重新 initialize。会话保存在 Java 进程内存里，Java 重启后同样返回 404。

### 5.2 工具

- `tools/list` 返回 6 个工具：`sample_get_snapshot`、`survey_get_stats`、`evidence_search`、`evidence_verify`、`vision_get_comparison`、`mcp_material_lookup`。schema 取自 `tool_release`，与模型网关下发的完全一致。
- `tools/call` 的绑定规则：必须在 `_meta` 里带 `"craftpilot/callId"`，值是**本 Run 最近一个 `RESPONSE_COMMITTED` 轮次**的 `tool_batch_json` 中的某个 call id，并且 `name` 和 `arguments` 必须与模型发出的一致。`arguments` 按 **JSON 值**比较：把模型发出的参数字符串解析成 JSON，与请求里的 `arguments` 对象做深度相等比较（键的顺序和空白不影响，值和类型必须相同）；MCP 的 `arguments` 是对象，Worker 拿不到原始字符串，所以不按字符串哈希比较。比较通过后，交给 `ToolBroker` 执行的是**模型发出的原始字符串**，因此 `operation_key` 与 Java 循环完全相同。否则返回 HTTP 200 的 JSON-RPC 错误（`error.code = -32602`，`error.data.code = TOOL_CALL_NOT_REQUESTED`），不写 `tool_invocation`。
  - 这样 Worker 不能绕过模型凭空调工具，也不能篡改参数；`turnId` 和 `ordinal` 也有了确定的来源。
- 执行一律走 `ToolBroker.dispatch(actor, merchant, survey, run, task, turnId, epoch, ordinal, name, arguments, callId)`。白名单、schema 校验、工具次数上限、epoch fencing、`tool_invocation` 记录、幂等都保持不变。
- 返回格式：`content: [{type: "text", text: <JSON>}]`，同时给 `structuredContent`。业务错误（如 `MAX_TOOL_CALLS_EXCEEDED`、`FORBIDDEN`、参数不符合 schema 的 `INVALID_REQUEST`）按 MCP 惯例返回 `isError: true`，内容只含 `code`；**同时 Java 把 Run 判为 `FAILED`，原因就是这个 code**，与 Java 循环一致（那里 `ToolBroker` 的拒绝会让 `RunWorker` 把 Run 判失败）。Worker 的下一次调用会收到 409 `RUN_NOT_ACTIVE`。模型发出的参数本身不是合法 JSON 时，Worker 无法原样复现，这种调用只按 call id 和工具名绑定，交给 `ToolBroker` 的仍是模型的原始字符串（结果同样是 `INVALID_REQUEST`、Run 失败）。工具执行本身出错（`ToolBroker` 返回 `{"ok": false, …}`）不算业务错误，结果照常返回给模型，Run 继续；按 MCP 惯例这种结果的 `isError` 也是 `true`，Worker 要按 `structuredContent.ok == false` 把它和业务错误（只有 `code`）区分开，前者交给模型，后者停止。令牌无效（2.3 第 1 步）返回 HTTP 401，`error.data.code = RUN_TOKEN_INVALID`；fencing 和取消类错误（2.3 第 2、3 步）返回 HTTP 409，body 是 JSON-RPC 错误（`error.code = -32001`，`error.data.code` 为 `LEASE_FENCE` / `RUN_CANCELLED` / `DEADLINE` / `RUN_NOT_ACTIVE`），**不会进入 `ToolBroker`，也不写 `tool_invocation`**。Worker 收到后停止。令牌校验先于 MCP 会话检查，所以 epoch 变化时 Worker 看到的是 `LEASE_FENCE`，而不是会话失效。

## 6. 最终答案：`POST /internal/v1/runs/{runId}/final`

请求体：`{"turnId": "…"}`。**只传轮次 ID，不传答案内容**：答案取自网关存下的 `response_content`，Worker 无法在提交前改写模型输出。

- `turnId` 必须是本 Run 最近一个 `RESPONSE_COMMITTED` 轮次，并且没有工具调用；否则返回 409 `NOT_A_FINAL_TURN`。
- 由 S1-1 抽出的 `FinalAnswerValidator` 依次校验，与 Java 循环同一份代码：
  1. 解析失败：`FINAL_PARSE_FAILED`；
  2. 取值非法：`INVALID_RECOMMENDATION`；
  3. 一致性（开关打开时）：第一次不一致，返回 200 `{"outcome": "RETRY", "correction": "…"}`，并把纠正文字写进该轮的 `consistency_feedback`。Worker 必须再调一次网关，上下文里带上纠正内容，位置与 Java 的 `ContextBuilder` 相同。第二次不一致：`INCONSISTENT_FINAL`；
  4. 证据（S0-2 之后按 Ticket 范围）：`EVIDENCE_VALIDATION_FAILED`。
- 结果统一用 200 返回：`{"outcome": "SUCCEEDED", "finalOutput": {…}}`、`{"outcome": "FAILED", "reason": "…"}` 或上面的 `RETRY`。Run 终态、Ticket 状态、决策请求都由 Java 写入。
- 同一个 `turnId` 重复提交，返回第一次的结果（幂等）。
- Worker 在 `maxTurns` 内没有给出最终答案时，由网关的 `reserveTurn` 把 Run 判为 `MAX_TURNS_EXCEEDED`，与 Java 循环一致。

## 7. 取消、截止时间、恢复

| 情况 | 发生了什么 | Worker 看到什么 |
|---|---|---|
| 商家取消 | 现有逻辑：`status = CANCEL_REQUESTED`，`lease_epoch + 1` | 之后任何调用都返回 409 `RUN_CANCELLED`，Worker 停止 |
| 取消收尾 | Java 的 `RunWorker` 照常领取 `CANCEL_REQUESTED`（包括 lg 的 Run）并改为 `CANCELLED`。收尾不需要模型 | — |
| 过了截止时间 | 网关或领取时检查，Run 判为 `FAILED / DEADLINE` | 409 `DEADLINE` |
| Worker 崩溃 | 租约过期后，其他 Worker 以 `RECOVERING` 领取，epoch + 1 | 新 Worker 读 transcript 重建；旧 Worker 如果还活着，所有调用返回 409 `LEASE_FENCE` |
| 崩溃时模型调用进行中 | 网关线程照常完成调用并结算。模型返回时租约还有效（Worker 刚停止心跳，租约尚未过期），该轮变为 `RESPONSE_COMMITTED`；已经被接管的话，该轮变为 `ABANDONED`（2.5 第 3 条） | 前一种情况新 Worker 在 transcript 里看到这一轮，并执行其中的工具调用；后一种情况看不到。两种情况都不会重复付费，也不会漏账 |
| 崩溃时工具执行一半 | 已完成的工具结果已经落库 | transcript 里缺结果的 call id 由新 Worker 补调（幂等） |
| 网络重试 | 网关按 `Idempotency-Key` 幂等，工具按 `operation_key` 幂等，最终答案按 `turnId` 幂等 | 重复请求得到相同结果，不重复扣费 |

### 7.1 用例：旧 Worker 在模型调用期间被接管

前提：Worker A 持有 epoch 3，令牌 `exp = T0 + 30s`。A 在 T0 时刻调用网关，之后它的心跳因为网络分区或进程卡顿全部失败。T0 + 30s 租约过期，Worker B 领取这个 Run（`RECOVERING`，epoch 4）。根据模型何时返回，分为两条时间线。

**时间线 A：B 接管之后模型才返回**（最常见）

| 步骤 | 发生了什么 | 结果 |
|---|---|---|
| A1 | A 的网关请求在 T0 进入，令牌有效，租约有效，调用上游 | — |
| A2 | T0 + 30s 之后，B 领取，epoch 变为 4 | — |
| A3 | 上游返回。网关先 `settleModel` 结算，然后执行 `UPDATE agent_turn SET status = 'RESPONSE_COMMITTED' … WHERE` 带 epoch 3、owner A、`lease_until > now` 的条件，**更新了 0 行**，于是轮次改为 `ABANDONED` | 已结算，不漏账，预留不会停在 HELD |
| A4 | 网关向 A 返回 **409 `LEASE_FENCE`**，不返回模型结果 | **A 拿不到工具调用，也就无从提交工具调用** |
| A5 | B 读 transcript，看不到这个 `ABANDONED` 轮次，从上一个已提交的轮次继续 | 被放弃的那一轮计入轮数和花费 |

**时间线 B：模型在接管之前返回，A 稍后才去执行工具**

| 步骤 | 发生了什么 | 结果 |
|---|---|---|
| B1 | 上游在 T0 + 20s 返回，此时租约仍有效（epoch 3），轮次改为 `RESPONSE_COMMITTED`，A 收到带 tool_calls 的响应 | — |
| B2 | A 卡住（例如 GC 停顿），心跳失败；T0 + 30s 之后 B 领取，epoch 变为 4 | — |
| B3 | B 读 transcript，**看到这一轮**和其中尚未执行的 call id，用自己的令牌（epoch 4）执行这些工具 | `tool_invocation` 写入一条，属于 epoch 4 |
| B4 | A 恢复后用旧令牌发出 `tools/call` | 在 **2.3 第 1 步（签名和 `exp` 校验）被拒**：旧令牌的 `exp`（不晚于 epoch 3 时的 `lease_until`）已经过去，返回 **HTTP 401，`RUN_TOKEN_INVALID`** |
| B5 | 第二道防线：即使时钟偏差让第 1 步没拦住，2.3 第 2 步的 SQL 发现 epoch 3 ≠ 4，返回 **HTTP 409，`LEASE_FENCE`**。第三道防线是 `ToolBroker.dispatch` 自己的 epoch 检查（同样是 `LEASE_FENCE`） | 三道防线都在 `ToolBroker` 写库之前，**A 不会留下任何 `tool_invocation` 记录** |
| B6 | A 按 2.5 第 6 条停止，不再提交最终答案。即使它去提交，`/final` 也会在同一个第 1 步返回 401 | — |

**时钟偏差**：令牌的 `exp` 按应用服务器的时钟判断，租约（`lease_until > now`）按数据库的时钟判断。两者有偏差时，旧令牌可能在 B4 通过第 1 步，这时由第二道防线（B5，2.3 第 2 步的 epoch 检查）返回 **409 `LEASE_FENCE`**。第 8 节第 9 条里"人为延长 `exp` 的令牌"的用例覆盖了这种情况。

如果原因不是接管而是商家取消（epoch 加 1 但租约没过期），A 的令牌仍然有效，会在第 2 步被拒，返回 **409 `RUN_CANCELLED`**。

## 8. 验收测试（S1 各 PR 的必测项）

由 Java 写的假 Worker 在 Testcontainers 上把协议走一遍（`ExternalWorkerProtocolTest`），安全部分单独成类。

1. 主端口访问 `/internal/**` 返回 404；管理端口不带服务凭据返回 401；服务凭据错误返回 401。
2. 开关关闭时，创建 lg Ticket 返回 400；Java 的 `RunWorker` 不领取 lg Run（`CANCEL_REQUESTED` 除外）。
3. 伪造或过期的 Run 令牌返回 401；旧 epoch 的令牌（取消后或被接手后）返回 409。
4. 跨商家：A 商家的令牌不能读写 B 商家的 Run，请求体里的 merchantId 被忽略。
5. 网关：服务端参数覆盖生效；`PROMPT_MISMATCH`；幂等键重放不重复扣费、不重复写 `usage_ledger`；超轮数和超预算的失败原因与 Java 循环相同。
6. MCP：伪造 call id、篡改参数、使用旧轮次的 call id 都被拒；正常调用的 `tool_invocation` 记录与 Java 循环同形；补调幂等。
7. 最终答案：四道校验结果与 Java 循环逐项一致（复用同一组用例）；一致性 `RETRY` 只给一次；重复提交幂等。
8. 恢复：Worker A 在工具执行到一半时停止心跳，Worker B 接手后补全，Run 成功，没有重复的工具副作用和重复扣费；Worker A 之后的调用全部返回 409。
9. 模型调用期间被接管（7.1 的两条时间线都要测，桩模型用可控延迟）：时间线 A，旧 Worker 收到 409 `LEASE_FENCE`，轮次为 `ABANDONED` 且已结算，预留没有停在 HELD；时间线 B，旧 Worker 的 `tools/call` 收到 HTTP 401 `RUN_TOKEN_INVALID`；再用一个人为延长 `exp` 的令牌验证第二道防线返回 409 `LEASE_FENCE`；这个 call id 在 `tool_invocation` 里只有新 Worker 写的一条。取消的情况返回 409 `RUN_CANCELLED`。
10. 取消：取消后 Worker 的下一次调用返回 409，Java 把 Run 收尾为 `CANCELLED`，预留全部释放。

## 9. 已确认的决定（2026-12-05）

1. **对外接口**：Ticket 创建接口的 `workflowId` 新增可选值 `launch-research-lg`，受 `craftpilot.internal.enabled` 控制，**默认关闭**；另外新增整套 `/internal` 接口。
2. **管理端口第一版只允许回环地址**。如果 Python 以后要跑在容器里，需要另外开放，届时再定。
3. **system 消息必须与下发的提示词完全相同**，不接受"以原文开头"。额外内容只能放在非 system 消息里。S4 如需放宽要单独确认，并把差异记进 `context_snapshot`。
4. **Run 令牌有效期 30 秒（与租约同长），每次心跳换发**。时序规则见 2.5：令牌只在请求进入时校验；模型调用结束后无论租约是否有效都必须结算；租约丢失后的工具调用和最终答案提交会被 fencing 拒绝；Python 的心跳是独立协程，等待模型返回期间照常续租。
