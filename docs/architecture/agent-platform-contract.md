# Agent 平台与业务边界契约（U3-0）

2026-12-12。对应 [第三阶段路线](../roadmap-v3.md) 的 U3。写法参照 [外部 Worker 契约（S1-0）](external-worker-contract.md)。

目标：在同一个 Java 应用里先建好边界，让 Runtime / 未来的 Agent 平台**只通过接口**访问业务数据。U4 搬到 Python 时，把进程内 `BusinessPort` 换成 HTTP 客户端即可。**行为完全不变。**

## 1. 目标和边界

| 由业务服务负责（Java，权威） | 由 Agent 平台负责（U3 仍在 Java `runtime/`，U4 迁出） |
|---|---|
| 租户、群聊、调查、投票、反馈、证据、样品与 BOM | Run、租约、`lease_epoch`、心跳、取消收尾 |
| 触发与工单受理、报告、商家决策、记忆审批 | 预算预留与结算、轮次与工具次数、模型网关 |
| 追问发布到群里（消息或投票）及新反馈归属 | 工具网关调度、答案四道校验、审计账本 |
| 按 Run 授权的只读查询与受控写回 | Checkpoint、上下文快照、HITL 审批状态机 |

由此带来的性质：

1. **Agent 平台不直接查业务表。** U3-1 起，`runtime/` 里除 `BusinessPort` 的实现类外，不得引用业务包或业务表 SQL。
2. **写回一律带幂等键。** 重试不产生第二条报告、决策、追问消息或记忆提议。
3. **拆库后不共享事务。** 业务库与 Agent 库各自提交；跨库一致性靠幂等键和对账，不靠跨库外键。

商家仍调 `/api/v1/**`。**U4-6 起研究默认走 `agent-platform`**（可用配置切回 `launch-research-r3`）。U3-3 的 HTTP 接口挂在内部管理端口上，供平台回调；本地默认打开回环管理口。

## 2. 方向总览

### 2.1 业务 → Agent 平台

商家或触发器要启动 / 停止研究时，业务调用 Agent 平台：

| 能力 | 说明 |
|---|---|
| 研究请求 | 工单、授权版本、目标、截止时间、工作流 ID |
| 取消 | 按工单或 Run 请求取消；Agent 侧把 Run 标为 `CANCEL_REQUESTED` 并收尾 |

U3 阶段这两个能力仍由现有 `TicketService` / `TriggerService` / `AssignmentService` 在同一进程内完成。契约先固定入参和幂等键，U4 再改成 HTTP。

### 2.2 Agent 平台 → 业务（`BusinessPort`）

Agent 在工具调用、答案校验、发布报告、请求决策、提交追问、读记忆时，只调用 `BusinessPort`。U3-1 提供进程内实现；U3-3 再暴露同形的内部 HTTP。

`mcp_material_lookup` 走 MCP 连接器，**不进入** `BusinessPort`。连接器配置仍属业务侧事实，调用账本属 Agent 侧。

## 3. 认证

沿用 S1 的两层凭据，并扩展 Run 令牌声明，使业务写回不依赖请求体里的商家 ID。

### 3.1 服务凭据

- 所有 `/internal/**` 请求带 `Authorization: Bearer <CRAFTPILOT_INTERNAL_WORKER_SECRET>`。
- 至少 32 字节；与商家用户体系分离；不能访问 `/api/v1/**`。
- U3 新增的业务写回 HTTP 同样要求服务凭据。主端口访问 `/internal/**` 仍返回 404。

### 3.2 按 Run 签发的令牌

形式仍为 `X-Run-Token: v1.<payload>.<sig>`，HMAC-SHA256，密钥 `CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY`，与服务凭据不同。

**payload 声明（U3 起）：**

| 字段 | 含义 |
|---|---|
| `merchantId` | 商家 |
| `runId` | 当前 Run |
| `surveyId` | 调查 |
| `ticketId` | 工单 |
| `taskId` | 当前任务（无任务时可为 Run 的研究任务） |
| `leaseEpoch` | 当前租约世代 |
| `workerId` | 持有租约的 Worker / 平台实例 |
| `revisionIds` | 工单授权版本白名单（有序 UUID 数组） |
| `exp` | 过期时间，毫秒；等于签发时的 `lease_until` |

相对 S1：新增 `revisionIds`。业务侧工具和写回用令牌里的白名单做范围校验，**忽略请求体里的 `merchantId` / `surveyId` / `revisionIds` 覆盖。**

工具执行时的 `actor` 仍取工单 `created_by`，与现有 `RunWorker.resolveActor` 一致。

### 3.3 过期与续期

- `exp` 与租约同长（默认 30 秒）。**心跳成功时响应返回新令牌**，旧令牌自然过期。
- 签名和 `exp` 只在请求进入时检查一次。进行中的模型调用不因令牌过期而中断；结算规则同 S1。
- 过期令牌返回 401 `RUN_TOKEN_INVALID`。调用方必须停止，不得重试同一令牌。
- **长模型调用结束后、写回业务之前，调用方必须持有未过期令牌**：先心跳拿到新令牌，再调用 `publishResearchReport` / `requestMerchantDecision` / `proposeMemory` / `submitFollowup` 等写回。进程内 Java 循环不经令牌，仍靠租约 epoch；本条约束外部 Worker / U4 HTTP 客户端。

### 3.4 撤销

没有单独的令牌黑名单。撤销等于让数据库权威状态失效：

| 动作 | 效果 |
|---|---|
| 取消 Run | `status = CANCEL_REQUESTED`，`lease_epoch + 1`；旧令牌在 DB 校验时得 409 `RUN_CANCELLED` |
| 租约被接手 | 新 owner、`lease_epoch + 1`；旧令牌得 409 `LEASE_FENCE` 或 401（`exp` 已过） |
| 租约过期未续 | `lease_until <= now`；得 409 `LEASE_FENCE` |
| 调查收尾截止已过 | 得 409 `DEADLINE` |

**签名只防伪造，权威在数据库。** 每个带 Run 令牌的请求按顺序：校验签名与 `exp` → 用令牌里的 `merchantId`/`runId`/`leaseEpoch`/`workerId` 核对 `agent_run` 行。

进程内 `BusinessPort` 调用不经过 HTTP，但仍传入同一组 Run 作用域（merchant、survey、ticket、run、revisionIds），实现里用这些值做 SQL 条件，不信任调用方另传的商家 ID。

## 4. 错误格式

沿用 `ApiFailure` JSON：`code`、`message`、`traceId`、`retryable`，不返回堆栈。调用方只按 `code` 分支。

常见码：

| code | 场景 |
|---|---|
| `NOT_FOUND` | 资源不存在或不在本商家 |
| `FORBIDDEN` | 版本不在工单白名单、成员无权 |
| `INVALID_REQUEST` | 参数不合法 |
| `IDEMPOTENCY_CONFLICT` | 同键不同载荷 |
| `UNAUTHENTICATED` / `RUN_TOKEN_INVALID` | 凭据或令牌无效 |
| `RUN_NOT_ACTIVE` / `RUN_CANCELLED` / `LEASE_FENCE` / `DEADLINE` | Run 状态或租约 |
| `SURVEY_WINDOW_CLOSED` | 调查不在可研究窗口 |
| `EVIDENCE_INVALID` | 证据不在授权范围或不可见 |
| `VERSION_CONFLICT` | 乐观锁版本不匹配 |
| `FOLLOWUP_NOT_AVAILABLE` / `FOLLOWUP_INVALID` | 追问不可用或参数非法 |

## 5. `BusinessPort` 方法一览

约定：

- **作用域**：凡标了“需 Run 作用域”的方法，调用时必须带 `merchantId`、`surveyId`、`ticketId`、`runId`、`revisionIds`（或由 Run 令牌解析）。
- **写操作**：必须带幂等键；冲突时同键同载荷返回原文，同键不同载荷返回 `IDEMPOTENCY_CONFLICT`。
- **出参**：逻辑字段；进程内可用 record，HTTP 用 JSON。

### 5.1 只读工具

#### `getSampleSnapshot`

| | |
|---|---|
| 入参 | `revisionId`（须 ∈ `revisionIds`） |
| 出参 | `revisionId`、`revisionNo`、`styleName`、`notes`、`bom[{lineNo, materialCode, materialName, quantity, unit}]`、`surveyId` |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `FORBIDDEN`（版本不在白名单）、`NOT_FOUND` |
| 对应现状 | `ToolBroker.sampleSnapshot` ← `sample_get_snapshot` |

#### `getSurveyStats`

| | |
|---|---|
| 入参 | `revisionId`；可选 `statsVersion`（默认发布版，现为 `"2"`） |
| 出参 | `revisionId`、`openIssues`、`activeEvidence`；v2 另含 `polls[{pollId, kind, question, totalVotes, options[{label, votes}]}]`。`FOLLOWUP` 票单独汇总，不计入偏好或购买意愿。 |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `FORBIDDEN`、`NOT_FOUND` |
| 对应现状 | `ToolBroker.surveyStats` ← `survey_get_stats` |

#### `searchEvidence`

| | |
|---|---|
| 入参 | `revisionId`、`query`、`topK`（默认 5，上限与现网一致） |
| 出参 | `retrievalMode`、`hits[{evidenceId, chunkId, score, summary}]` |
| 写操作 | 否（允许写业务侧检索审计 `retrieval_execution`，不改变证据内容） |
| 幂等键 | — |
| 错误码 | `FORBIDDEN`、`NOT_FOUND`、`INVALID_REQUEST`（空查询） |
| 对应现状 | `ToolBroker.evidenceSearch` → `RetrievalService.search` |

#### `getEvidence`（可选单条详情；U3-1 可先用批量校验覆盖验收）

| | |
|---|---|
| 入参 | `evidenceId` |
| 出参 | 证据元数据：`evidenceId`、`revisionId`、`visibility`、`summary` 等只读字段 |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `NOT_FOUND`、`FORBIDDEN`（不在本调查或未授权） |
| 对应现状 | 证据详情读取；工具面目前以 search + verify 为主 |

#### `verifyEvidenceBatch`

| | |
|---|---|
| 入参 | `evidenceIds[]`（相对当前 ticket / `revisionIds`） |
| 出参 | `validIds[]`、`invalidIds[]`、按 id 的 `valid` |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `NOT_FOUND`（调查）、`FORBIDDEN` |
| 对应现状 | `EvidenceService.verifyForTicket`；`FinalAnswerValidator` 与 `evidence_verify` 工具共用 |

#### `getVisionComparison`

| | |
|---|---|
| 入参 | `comparisonId` |
| 出参 | `comparisonId`、`status`、`leftRevisionId`、`rightRevisionId`、`evidenceId`、`gapCode`、`visibleDifferences` |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `NOT_FOUND` |
| 对应现状 | `ToolBroker.visionComparison` ← `vision_get_comparison` |

#### `listActiveMemory`

| | |
|---|---|
| 入参 | 可选 `scopeType` / `scopeKey`；默认返回该商家全部 ACTIVE |
| 出参 | `[{id, scopeType, scopeKey, summary, …}]` |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `FORBIDDEN`（非成员） |
| 对应现状 | `MemoryService.listActive` / `searchActive` |
| 说明 | 注入研究上下文时作背景，不得当作可引用证据 ID |

#### `getSurveyResearchWindow`

| | |
|---|---|
| 入参 | `surveyId`（须与 Run 作用域一致） |
| 出参 | `status`、`startsAt`、`intakeUntil`、`closingDeadlineAt`、`remainingIntakeMs`、`acceptsFollowup`（ACTIVE 且在收集窗口内，且剩余时间 ≥ 配置的追问等待时长） |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `NOT_FOUND` |
| 对应现状 | `FollowupService.offer` 对 `survey_session` 的读取；追问恢复时的截止封顶读取 |

#### `listEvidenceSince`

| | |
|---|---|
| 入参 | `surveyId`、`since`（通常为追问 `publishedAt`）；可选 `excludeMessageId` |
| 出参 | `evidenceIds[]`（按 `seq` 有序），来自该时刻之后归属本调查的反馈证据 |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `NOT_FOUND` |
| 对应现状 | `FollowupService.newEvidenceIds`；恢复上下文“以下是追问之后的新反馈” |

### 5.2 写回

#### `publishResearchReport`

| | |
|---|---|
| 入参 | `runId`、`content`（建议、摘要、证据 ID 等）、`evidenceIds[]` |
| 出参 | `reportId`、`created`（是否新建） |
| 写操作 | 是 |
| 幂等键 | 自然键：`(merchantId, runId)` 每 Run 至多一份报告；重试返回已有行 |
| 错误码 | `EVIDENCE_INVALID`、`RUN_NOT_ACTIVE`（若业务侧再校验）、`INVALID_REQUEST` |
| 对应现状 | `MerchantDecisionService.publishReport` |

#### `requestMerchantDecision`

| | |
|---|---|
| 入参 | `reportId`、`revisionId`、`recommendation` |
| 出参 | `decisionId`、`created` |
| 写操作 | 是 |
| 幂等键 | 自然键：`(merchantId, reportId, revisionId)` |
| 错误码 | `NOT_FOUND`（报告）、`FORBIDDEN`、`INVALID_REQUEST` |
| 对应现状 | `MerchantDecisionService.requestDecision` |
| 说明 | 商家随后在 `/api/v1/**` 上确认；确认本身不是 Agent→业务的 Run 令牌写回 |

#### `proposeMemory`

| | |
|---|---|
| 入参 | `summary`、`scopeType`、`scopeKey`、`evidenceIds[]`、可选 `idempotencyKey` |
| 出参 | `proposalId`、`created` |
| 写操作 | 是 |
| 幂等键 | 调用方提供的 `idempotencyKey`（无键时每次新建，与现网 `MemoryService.propose` 一致） |
| 错误码 | `EVIDENCE_INVALID`、`INVALID_REQUEST`、`FORBIDDEN` |
| 对应现状 | `MemoryService.propose`（Supervisor 等 Agent 路径） |
| 说明 | **不含 `decisionId`。** 商家确认决策后的 `proposeFromPublishedReport(decisionId, …)` 仅由业务内部（U1-2，`MerchantDecisionService.decide` → CONFIRMED）调用，**不进入 `BusinessPort`，Agent 不得调用。** |

#### `submitFollowup`

| | |
|---|---|
| 入参 | `question`、可选 `options[]`、可选 `revisionId`（默认工单排序后的第一个授权版本）、`operationKey`（由 Agent 生成，形如 `followup:{runId}:{turnId}:{ordinal}`） |
| 出参 | `followupId`、`status`（如 `PENDING_APPROVAL`）、`paused` |
| 写操作 | 是 |
| 幂等键 | `operationKey`（落在 `followup_request.operation_key`） |
| 错误码 | `FOLLOWUP_NOT_AVAILABLE`、`FOLLOWUP_INVALID`、`SURVEY_WINDOW_CLOSED`、`FORBIDDEN`、`IDEMPOTENCY_CONFLICT` |
| 对应现状 | `FollowupService.request` 中的业务校验与 `followup_request` 插入 |
| 说明 | **不**在此方法内改 `agent_run` 状态或创建 `approval`。Agent 平台在调用成功后自己登记 HITL，并把 Run 置为 `WAITING_APPROVAL`。 |

#### `publishFollowup`

| | |
|---|---|
| 入参 | `followupId`、`publisherPrincipalId`（批准人）、已登记的问题与选项 |
| 出参 | `messageId` 或 `pollId`、`publishedAt` |
| 写操作 | 是 |
| 幂等键 | 消息：`(merchantId, groupId, senderId, clientMsgId)`，其中 `clientMsgId = nameUUID("followup-message:" + followupId)`；投票：`followup_request.poll_id` 唯一 |
| 错误码 | `NOT_FOUND`、`FORBIDDEN`（批准人非群成员）、`SURVEY_WINDOW_CLOSED`、`IDEMPOTENCY_CONFLICT` |
| 对应现状 | `FollowupService` 批准后的 `GroupService.postMessage` 或插入 `survey_poll` / `survey_poll_option` |
| 说明 | 见 §11.1：批准后 Run 通常已无租约；用服务凭据 + 已批准 `followupId` 授权调用，不要求 Run 令牌。发布失败由 Agent 按 `PUBLISH_FAILED` 恢复路径处理。 |

#### `countFollowupFeedback`

| | |
|---|---|
| 入参 | `followupId` 或（`surveyId`、`publishedAt`、`excludeMessageId?`） |
| 出参 | `messageCount`、`voteCount`、`total` |
| 写操作 | 否 |
| 幂等键 | — |
| 错误码 | `NOT_FOUND` |
| 对应现状 | `FollowupService.feedbackCount` |
| 说明 | 供 Agent 判断是否达到恢复阈值；也可用业务在反馈写入后回调 Agent，但读取接口必须存在以便扫描与对账。 |

### 5.3 业务 → Agent 平台（研究请求）

U3 仍进程内调用；方法形态固定如下，供 U4 HTTP 化。

#### `createResearchRequest`（业务侧发起，Agent 平台受理）

| | |
|---|---|
| 入参 | `merchantId`、`surveyId`、`objective`、`revisionIds[]`、`deadlineAt?`、**可选 `workflowId`**、`sourceType`（`MANUAL` / `SURVEY_CLOSING` 等）、`idempotencyKey` |
| 出参 | `ticketId`、`runId`、`created` |
| 写操作 | 是（Agent 库：ticket 快照、assignment、run） |
| 幂等键 | `idempotencyKey`（现网 `api_command` / `source_event` 稳定键） |
| 错误码 | `SURVEY_WINDOW_CLOSED`、`NO_SUBSCRIPTION`、`INVALID_REQUEST`、`IDEMPOTENCY_CONFLICT`、`WORKFLOW_DISABLED` |
| 对应现状 | `TicketService.createManual`、`TriggerService.accept` / `triggerSurveyClosing` |
| 说明 | **`workflowId` 可选。** 缺省时由 **Agent 平台**选择默认工作流（今日为 `launch-research-r3`），业务不得假设自己选定了具体实现。 |

#### `cancelResearchRequest`

| | |
|---|---|
| 入参 | `merchantId`、`ticketId` 或 `runId`、`expectedVersion`、`reason`、`idempotencyKey` |
| 出参 | `status`、`version` |
| 写操作 | 是 |
| 幂等键 | `idempotencyKey` |
| 错误码 | `NOT_FOUND`、`VERSION_CONFLICT`、`IDEMPOTENCY_CONFLICT` |
| 对应现状 | `TicketService.cancel`、`RuntimeQueryService.cancelRun` |

## 6. 追问：两侧怎么拆

U2 的追问横跨 Agent 暂停与业务发群。归属如下。

| 步骤 | 侧 | 接口 / 状态 |
|---|---|---|
| 是否提供 `request_followup` | Agent 读业务 | `getSurveyResearchWindow` → `acceptsFollowup`；再结合开关、提示词版本、本 Run 是否已追问 |
| 模型调用追问工具 | Agent → 业务 | `submitFollowup`（幂等 `operationKey`） |
| 创建 HITL、Run → `WAITING_APPROVAL`、释放租约 | **仅 Agent** | `approval`、`agent_run`；不经 `BusinessPort` |
| 商家批准 / 拒绝 | Agent（现有审批 API） | 拒绝则 Agent 恢复作答，并保证工具列表不再含追问 |
| 批准后发到群里 | Agent → 业务 | `publishFollowup` |
| 群成员回复 / 投票成为证据 | **仅业务** | 现有 `GroupService` + `processMessage`；不改归属规则 |
| 是否达到反馈阈值 | Agent 读业务，或业务事件通知 | `countFollowupFeedback`；业务在消息/投票提交后可通知 Agent 扫描 |
| 超时扫描 | Agent | 扫描到期的等待中追问；读业务窗口做截止封顶 |
| 恢复后的新证据列表 | Agent 读业务 | `listEvidenceSince` |
| Run → `QUEUED`、新 Attempt、顺延 `execution_deadline` | **仅 Agent** | `resume_command` 幂等键 `followup:{id}:resume` |

结论：**追问提交与发布是 Agent→业务写回；追问恢复所需的业务读取（窗口、反馈计数、新证据 ID）放在 `BusinessPort` 只读方法；租约、审批、恢复命令留在 Agent。**

## 7. Runtime 相关表归属

图例：

- **业务**：留在 Java 业务库
- **Agent**：U4 迁到 Agent 平台库
- **同步**：逻辑上单侧权威，对侧只存副本或 ID，**拆库后取消跨库外键**

### 7.1 业务库

| 表 | 说明 |
|---|---|
| `principal`、`merchant`、`merchant_member`、`dev_credential`、… | 租户与成员 |
| `craft_group`、`group_member`、`group_message`、`message_survey_link`、`message_asset` | 群聊 |
| `launch_campaign`、`candidate_style`、`sample_revision`、`bom_item`、`asset`、`revision_asset` | 样品与资产 |
| `survey_session`、`survey_revision`、`survey_poll`、`survey_poll_option`、`survey_vote` | 调查与投票 |
| `message_attribution`、`feedback_opinion`、`feedback_issue`、`issue_opinion`、`feedback_attribution_event` | 反馈 |
| `evidence_ref`、`evidence_chunk`、`retrieval_execution`、`vision_comparison` | 证据与视觉产物 |
| `subscription`、`source_event`、`trigger_evaluation` | 触发（业务权威） |
| `research_report`、`merchant_decision` | 报告与决策（Agent 经端口写回） |
| `memory_proposal`、`memory_entry` | 记忆 |
| `api_command`、`consumer_receipt` | 业务 API 幂等与消费回执 |
| （不再含 `connector_config` / `connector_catalog`，见下） | |

### 7.2 Agent 库

| 表 | 说明 |
|---|---|
| `workflow_release`、`agent_spec`、`agent_spec_revision`、`tool_release`、`model_profile` | 版本目录 |
| `assignment`、`agent_run_attempt`、`agent_run` | 领取与 Run |
| `agent_task`、`agent_turn`、`context_snapshot`、`checkpoint` | 推理过程 |
| `tool_invocation`、`tool_dispatch_attempt`、`effect_receipt`、`mcp_invocation` | 工具与 MCP 账本 |
| `budget_reservation`、`usage_ledger` | 预算 |
| `runtime_event` | Run 事件 / SSE |
| `approval`、`resume_command` | Run 级 HITL 与恢复命令 |
| `skill_release`、`skill_snapshot`、`agent_run_skill`、`handoff`、`task_join`、`task_join_member` | 多 Agent / Skill |
| `connector_config`、`connector_catalog` | MCP 连接器配置与目录（见 §11.5） |

### 7.3 拆库时需复制或同步

| 表 / 数据 | 权威 | 同步方式 |
|---|---|---|
| `ticket`、`ticket_revision` | 业务创建意图；Agent 保存授权快照 | 研究请求 API 体带齐 `revisionIds`、目标、截止；Agent 库存副本，**不再 FK 到业务 `survey_revision`** |
| `followup_request` | Agent 管 Run 暂停状态；业务管 `message_id` / `poll_id` | Agent 行存业务侧发布 ID（软引用）；或拆成 Agent 状态行 + 业务发布行，用 `followupId` 关联 |
| `outbox` 中与 Run 排队相关的事件 | 今日同库 | U4 改为业务调用 `createResearchRequest`，或 Agent 自有队列；去掉跨库 `RUNTIME_RUN_QUEUED` 抢行 |
| `model_call_attempt` | 按用途 | 对话网关尝试归 Agent；业务域内嵌/视觉若仍由业务触发可留业务库 |
| `research_report.run_id`、`merchant_decision.run_id` | 业务行引用 Agent Run | **删除对 `agent_run` 的外键**，改为存 UUID + 校验 API；写回已成功即业务权威 |
| `memory_proposal` 上的 `run_id` / `survey_id` | 软引用 | 保持 UUID，不建跨库 FK |
| 报告 / 记忆中的 `evidenceIds` | 业务证据 ID | 继续用 UUID；校验走 `verifyEvidenceBatch` |

### 7.4 U4 拆库时外键怎么处理

今日硬跨界 FK（拆库必须改掉）包括：

1. `agent_run` → `ticket` → `survey_session`
2. `ticket_revision` → `survey_revision`
3. `research_report` → `agent_run`
4. `merchant_decision` → `agent_run`
5. `followup_request` → `agent_run`
6. `mcp_invocation` → `agent_run`（及连接器配置）

处理原则：

1. **Agent 库内 FK 保留**（Run→Task→Turn→Checkpoint 等整棵迁走）。
2. **跨库 FK 全部改为软 UUID**，在写入端口校验存在性与授权范围。
3. **`ticket` / `ticket_revision`**：业务库保留受理记录；Agent 库写入授权快照表（可同名），以研究请求幂等键对齐。
4. **报告 / 决策**：业务库删除指向 `agent_run` 的 FK；`publishResearchReport` 成功即承认该 `runId`。
5. **追问**：Agent 保存暂停与恢复状态；发布结果只存业务侧消息/投票 ID；回指用 `followupId`。
6. **迁移期**：允许双写或只读校验接口，直到 U4-5 验收通过再去掉旧 FK。

## 8. 内部 HTTP 形态（U3-3 预告，确认文档后实现）

前缀 `/internal/v1/business`（管理端口）。均需服务凭据；写回与按 Run 限域的读需要 Run 令牌。

示意（非最终路径表）：

| 方法 | HTTP |
|---|---|
| `getSampleSnapshot` | `POST .../sample:snapshot` |
| `getSurveyStats` | `POST .../survey:stats` |
| `searchEvidence` | `POST .../evidence:search` |
| `verifyEvidenceBatch` | `POST .../evidence:verify` |
| `getVisionComparison` | `POST .../vision:comparison` |
| `listActiveMemory` | `GET .../memory?…` 或 `POST .../memory:list` |
| `getSurveyResearchWindow` | `GET .../surveys/{id}/window` |
| `listEvidenceSince` | `POST .../evidence:since` |
| `publishResearchReport` | `POST .../reports` + `Idempotency-Key` 或自然键 |
| `requestMerchantDecision` | `POST .../decisions` |
| `proposeMemory` | `POST .../memory/proposals` |
| `submitFollowup` | `POST .../followups` |
| `publishFollowup` | `POST .../followups/{id}:publish` |
| `countFollowupFeedback` | `GET .../followups/{id}/feedback-count` |

研究请求反向接口可放在 `/internal/v1/research:create` 与 `/internal/v1/research:cancel`，供 U4 业务回调；U3 可先只测 `BusinessPort` HTTP，进程内仍走现有 Ticket API。

每个 HTTP 方法的验收：授权范围（令牌外商家 / 版本拒绝）、幂等、跨租户拒绝。

## 9. U3 实现顺序（确认后）

1. **U3-1**：定义 `BusinessPort`；`ToolBroker` 工具体、`FinalAnswerValidator` 证据校验、报告 / 决策写回、记忆提议与读取、追问提交 / 发布 / 窗口与新证据读取，改为只经端口。进程内适配器可暂时放在 `runtime/business` 或 `business/port` 实现包，作为架构测试白名单。
2. **U3-2**：架构测试：`runtime/**` 除白名单实现外，不得依赖 `groupchat`、`survey`、`evidence`、`feedback`、`retrieval` 等业务包，也不得出现对这些业务表的 SQL。
3. **U3-3**：管理端口暴露上表 HTTP；与进程内实现共用同一套业务代码；补授权、幂等、跨租户测试。

不跑在线评测。付费 Smoke / E2E 保持排除。

## 10. 已确认的决定

1. Run 令牌增加 `revisionIds`（相对 S1）。
2. `submitFollowup` 与 `publishFollowup` 拆开：HITL 留在 Agent，发群走业务端口。
3. `mcp_material_lookup` 不进入 `BusinessPort`。
4. `ticket` 在拆库后采用“业务受理记录 + Agent 授权快照”，取消跨库 FK。
5. U3-3 业务端口挂在现有内部管理端口；研究创建 / 取消的 HTTP 可与 `BusinessPort` 一并预留，但 U3 验收以 Agent→业务端口为主。

## 11. 补充决定（实现约束）

### 11.1 `publishFollowup`：批准后无租约时的调用方与凭据

**选择：服务凭据 + 已批准 `followupId` 授权（不要求重新领取 Run）。**

理由：批准后 Agent 会释放租约并进入 `WAITING_APPROVAL` / 随后 `WAITING_FOLLOWUP`，这是故意不占租约的等待。若要求“先重新领取再发布”，会与扫描器 / 恢复路径抢租约，并推迟消息进群。`FOLLOWUP` 审批行已经证明商家同意发布；服务凭据证明调用方是 Agent 平台；`publishFollowup` 再校验该 `followupId` 仍处于可发布状态且调查窗口未关即可。

HTTP：`POST /internal/v1/business/followups/{id}:publish` 只需 `Authorization: Bearer <worker-secret>`，**不要求** `X-Run-Token`。进程内 `FollowupService.onApproved` 在审批回调里直接调端口，同样不持有租约。

### 11.2 令牌续期与写回

心跳响应返回新 `runToken`（已有 S1 行为）。外部调用方在长模型调用结束后、任何业务写回之前，必须先确保当前令牌未过期（通常先心跳），再带新令牌调用写回接口。

### 11.3 拆库后写回与 Run 终态（U3 只文档，进程内行为不变）

拆库后不再共享事务时，约定：

1. Run 先进入收尾态（如 `FINISHING` / 等价状态），**尚未**标 `SUCCEEDED`。
2. 幂等重试 `publishResearchReport`，成功后再幂等重试 `requestMerchantDecision`，全部成功后才标 `SUCCEEDED`。
3. **崩溃补偿**：由 Agent 侧 OrphanRecovery / 收尾扫描认领卡在收尾态的 Run，按同一幂等键重试写回。
4. **重试上限**：默认 8 次（可配置），指数退避；仍失败则 Run → `FAILED`，`terminal_reason = WRITEBACK_FAILED`，业务侧保留已成功的幂等写回（不回滚），由运维 / 对账处理。
5. **U3**：进程内仍在同一事务或同一调用栈里先写报告再标成功，**不改变现网行为**；本小节只约束 U4 拆库后的目标语义。

### 11.4 `proposeMemory` 与 `decisionId`

`decisionId` 路径只由业务内部 U1-2 使用，**不在 `BusinessPort` 上暴露**。Agent 仅调用无决策版 `proposeMemory`。

### 11.5 `connector_config` 归属

**选择：拆库后归属 Agent 平台**（不经 `BusinessPort` 只读方法）。

理由：`mcp_material_lookup` 不进端口；连接器白名单、目录与 `mcp_invocation` 账本同属工具网关。今日 `McpClient` 已读写 `connector_config` / `connector_catalog`；U4 整表迁入 Agent 库，业务侧不再保存。

### 11.6 `createResearchRequest.workflowId`

可选；缺省由 Agent 平台选择默认工作流（今日 `launch-research-r3`）。

## 12. U4 待办（架构测试例外的拆库去向）

U3-2 的 `RuntimeBusinessBoundaryTest` 为业务→Agent 研究受理路径保留了下列窄例外。U4 拆库后不得继续跨库直读业务表，去向如下。

| 今日例外 | 位置 | 拆库后去向 |
|---|---|---|
| `survey_session` / `survey_revision` | `runtime/ticket`、`runtime/trigger`、`RuntimeQueryService` | 研究创建/取消改为调用 Agent 平台的 `createResearchRequest` / `cancelResearchRequest` HTTP；窗口与版本白名单在请求体或业务受理记录中带齐。商家读 Run 的成员校验：业务侧用本库 `survey_session.group_id` 做授权，或经平台只读“Run 摘要”API（不再从 Agent 进程直查业务调查表）。 |
| `subscription` / `source_event` / `trigger_evaluation` | `runtime/trigger` | **留在业务库**（触发权威）。业务在本库完成订阅与评估后，仅把结果以研究请求发给 Agent；Agent 不持有这三张表。 |
| `api_command` | `runtime/ticket` | **留在业务库**（商家 API 幂等回执）。Ticket 创建/取消的 Idempotency-Key 仍由 Java 业务 API 落 `api_command`；Agent 侧用研究请求自己的 `idempotencyKey` 去重授权快照，不复制业务 `api_command`。 |

编码 U4-3 业务接入时按上表改掉直读；不得把例外扩大进 Agent 平台进程。
