# Agent 平台设计（U4-0）

2026-12-12。对应 [第三阶段路线](../roadmap-v3.md) 的 U4。边界以 [Agent 平台与业务边界契约（U3-0）](agent-platform-contract.md) 为准；外部 Worker 形态与令牌时序沿用 [外部 Worker 契约（S1-0）](external-worker-contract.md)，但 **U4 起平台自持治理库**，不再把租约/预算/校验留在 Java。

**本文档确认前不写 U4-1 及之后的代码。** U4-6（默认切平台）单独确认。

## 1. 目标与范围

把今日 Java `runtime/` 里的**治理 + 单 Agent 研究推理**迁到独立 Python 服务（下称平台），使用**独立 PostgreSQL**。Java 保留业务权威与 U3 的 `BusinessPort` HTTP。**U4-6 起默认研究工作流为 `agent-platform`**；可用 `craftpilot.runtime.default-research-workflow=launch-research-r3` 切回 Java。

| 平台负责（权威，Agent 库） | Java 业务负责（权威，业务库） |
|---|---|
| Run / Task / Turn、租约、`lease_epoch`、心跳、取消收尾 | 租户、群聊、调查、投票、反馈、证据、样品 |
| 预算预留与结算、用量账本、工具/模型调用账本 | 报告、商家决策、记忆审批、触发受理 |
| 答案四道校验、审计事件、HITL 审批状态（平台侧） | `BusinessPort` 只读与幂等写回 |
| LangGraph 推理与 checkpointer | 商家 `/api/v1/**` |

不做（设计当时）：U5 委派/视觉子 Agent、U2 追问默认开启（见 §3）、多 Agent 默认切换（U6）。**现状**：U5/U6 已实现且**默认关闭**；评测结论见 [u5-workflow.md](u5-workflow.md)、[u6-experiments.md](u6-experiments.md)、[evaluation/u6-experiments.md](../evaluation/u6-experiments.md)。

## 2. 等价基准（相对当前 main 默认 Java）

验收与实现对齐 **当前仓库默认配置的 Java 单 Agent 研究**（`launch-research-r3` + `application.yml` 默认），不是关掉全部 U0 开关的“裸循环”。

| 能力 | 配置键（Java） | 默认 | 平台要求 |
|---|---|---|---|
| 最终答案解析修复 | `craftpilot.runtime.final-parse-repair` | `true` | **必须实现**，规则与 Java 一致 |
| 并行只读工具 | `craftpilot.runtime.parallel-readonly-tools`（limit 默认 4） | `true` | **必须实现** |
| 研究记忆注入 | `craftpilot.runtime.research-memory` | `true` | **必须实现**（经 `listActiveMemory`，不得当证据 ID） |
| 成功后发布报告并请求决策 | `craftpilot.runtime.publish-research-report` | `true` | **必须实现**（经 `publishResearchReport` + `requestMerchantDecision`） |
| Run 事件流 | `craftpilot.runtime.run-event-stream` | `true` | **必须实现**（平台库 `runtime_event`；商家 SSE 可由 Java 代理读平台或 U4-3 暂保留 Java 写事件——见 §10） |
| 群追问 | `craftpilot.runtime.followup-enabled` | `false` | **U4 不实现为默认能力** |

### 2.1 `final-parse-repair`（含「无结论词不修复」）

四级链与 Java `FinalAnswerRepair` + `AgentLoop` 一致：

1. 严格整段 JSON；
2. 从文本提取 `{…}`；
3. 本地修复（去 Markdown 围栏、尾逗号等）；
4. 仍失败且原文含结论词时：一次**禁用工具、严格 JSON Schema** 的模型修复（经平台模型网关计费、计入轮次）。

硬规则（与 U0-2 / `FinalAnswerRepair` 一致）：

- 结论词仅限整词 `PRODUCE` / `REVISE` / `TRIAL` / `HOLD`；
- **原文不含任一结论词 → 不做第 4 级模型修复**，按 `FINAL_PARSE_FAILED`；
- 修复后的 `recommendation` 必须是原文中出现过的结论词（`conclusionPreserved`），否则失败。

### 2.2 追问（followup）取舍

- Java 默认关闭；契约与 `BusinessPort` 已预留 submit/publish/窗口读取。
- **U4 等价范围不包含追问**：平台图不暴露 `request_followup`，不实现 HITL 暂停等待反馈。
- **放到 U5-4**（`review` + LangGraph interrupt），与路线图一致。
- 理由：U4 目标是迁移验收无退化；打开追问会改变案例分布与花费，且依赖审批扫描，超出「与当前默认 Java 等价」。

## 3. 目录与技术选型

建议仓库布局（新建 `agent-platform/`，保留现有 `agent-py/` 作对照与 U4-2 上下文比对的种子）：

```
agent-platform/
  pyproject.toml
  constraints.txt
  alembic/                  # Agent 库迁移
  craftpilot_platform/
    __main__.py             # 进程入口：API + worker 循环
    api/                    # FastAPI：研究请求受理、健康检查、（可选）管理只读
    config.py
    db/                     # asyncpg 连接池；手写参数化 SQL
    governance/             # claim、heartbeat、cancel、orphan、budget、ledger
    gateway/                # model + tool 网关
    validate/               # 四道校验 + parse-repair
    business/               # BusinessPort HTTP 客户端（U3）
    graph/                  # LangGraph 单 Agent 研究图
    worker/                 # 领取循环、心跳协程、收尾扫描
  tests/                    # pytest + Testcontainers Postgres
```

| 项 | 选择 | 说明 |
|---|---|---|
| HTTP | FastAPI | 研究创建/取消回调；健康检查 |
| DB 访问 | **asyncpg + 手写 SQL** | 对齐 Java `JdbcClient`；不用 ORM 实体映射 |
| 迁移 | Alembic | 版本化 Agent 库 |
| 图 | LangGraph | 在 `agent-py` 图上扩展；**启用 Postgres checkpointer**（§8） |
| 测试 | pytest + Testcontainers Postgres | 每项治理能力从 Java 测试挑场景重写（U4-1） |
| 不用 | LangChain / Agents SDK 等接管模型或工具调用的框架 | 与路线图一致 |

`agent-py` 今日是「无状态 Worker、治理在 Java」。U4 平台反向：治理在平台，业务经 HTTP；可复用 `context.py` 的 legacy 拼装。

## 4. Agent 库表（逻辑）

从 Java Runtime 划出、落入平台库的核心表（字段语义对齐 [runtime-data-model](runtime-data-model.md) 与 U3 契约 §7.2）。物理名可与今日一致，便于对照。

| 表 | 用途 |
|---|---|
| `workflow_release` / `agent_spec` / `agent_spec_revision` / `tool_release` / `model_profile` | 版本目录 |
| `ticket` / `ticket_revision` | **授权快照**（研究请求体写入；无跨库 FK） |
| `assignment` / `agent_run_attempt` / `agent_run` | 领取与 Run（含 `lease_*`、`execution_deadline`、`status`） |
| `agent_task` / `agent_turn` / `context_snapshot` / `checkpoint` | 推理过程 |
| `tool_invocation` / `tool_dispatch_attempt` / `effect_receipt` / `mcp_invocation` | 工具与 MCP 账本 |
| `budget_reservation` / `usage_ledger` | 预算 |
| `runtime_event` | Run 事件 |
| `approval` / `resume_command` | HITL（U4 默认路径可极少使用；表仍建） |
| `connector_config` / `connector_catalog` | MCP（契约 §11.5：归属平台） |
| `langgraph_checkpoints`（或官方 checkpointer 表名） | LangGraph 持久化；键含 `run_id` + `lease_epoch`（§8） |

业务表（报告、记忆、调查等）**不**在平台库。写回只调 Java `BusinessPort`。

## 5. 租约、领取、心跳、孤儿

行为对齐今日 `RunWorker` / S1，权威改为平台库。

### 5.1 领取

- `FOR UPDATE SKIP LOCKED` 领取 `QUEUED`，或 `RUNNING`/`RECOVERING` 且租约过期的 Run。
- 成功：`lease_epoch + 1`，写入 `lease_owner` / `lease_until`，状态 `RUNNING`（接手为 `RECOVERING` 再调和）。
- 过截止：标 `FAILED` / `DEADLINE`，继续找下一个。
- Worker 身份：`workerId`（如 `ap-<uuid>`）。

### 5.2 心跳与令牌续期（契约 §3.3 / §11.2）

- 独立 asyncio 心跳，建议间隔 `leaseSeconds / 3`（默认租约 30s → 10s）。
- 心跳成功：**延长 `lease_until`，并返回新 `runToken`**（`exp = lease_until`）；内存中替换令牌。
- 401 `RUN_TOKEN_INVALID` / 409 `LEASE_FENCE` 等：立刻停推理，不再调模型/工具/写回。
- **长模型调用结束后、任何业务写回前**：必须持有未过期令牌（通常先心跳再写回）。

U4 平台既是「Worker」也是令牌签发方：签发密钥 `CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY` 与 Java 业务校验用的密钥相同（业务侧验签）；平台库核对 epoch/owner。

### 5.3 孤儿恢复

接手为 `RECOVERING` 时同事务：

- `REQUESTED` 轮次 → `ABANDONED`；
- `HELD` 预留 → `UNKNOWN`，扣减归还 Run 计数（对齐 `OrphanRecovery`）；
- 记 `ORPHANS_RECOVERED` 事件。

另见 §7 收尾态补偿。

## 6. 模型网关与工具网关

### 6.1 模型网关

路径：`预留 → 调上游 → 结算`，幂等键 = `(merchant_id, run_id, turn_id, attempt 语义键)`。

- 发出后无论租约是否仍有效都必须结算（对齐 S1）。
- 租约丢失：账本照记，轮次 `ABANDONED`，不把结果交给图继续工具/终答。
- 解析修复第 4 级走同一网关。

### 6.2 工具网关

- 只读研究工具与写回经 Java **`/internal/v1/business/**`**（U3-3），带服务凭据 + Run 令牌；作用域取自令牌。
- 工具 `operation_key` 仍按 `run:turn:ordinal:name:argsHash`；平台库记 `tool_invocation`，业务侧自然键保证写回幂等。
- 并行只读：与 Java 相同，先串行落账再有界并发执行（默认并发 4）。
- `mcp_material_lookup`：平台 `McpClient` + 平台库 `connector_*` / `mcp_invocation`；**不**经 `BusinessPort`。

### 6.3 答案四道校验

顺序对齐 `FinalAnswerValidator`：解析（含 §2.1 修复）→ 建议词 ∈ 四选一 →（可选一致性，默认关则跳过）→ `verifyEvidenceBatch`。失败原因码与 Java 一致。

## 7. 收尾状态 + 幂等写回 + 补偿（契约 §11.3）

拆库后平台与业务无共享事务。成功研究的终态机：

```
… → FINISHING → (写回成功) → SUCCEEDED
              ↘ (超过重试) → FAILED / WRITEBACK_FAILED
```

### 7.1 进入 `FINISHING`

校验通过且需要发布报告时（等价 `publish-research-report=true`）：

1. 持久化最终输出快照到 Run（或 Turn）；
2. CAS：`status = FINISHING`，记录 `writeback_attempt = 0`、幂等键（报告侧自然键已是 `(merchant, run)`；决策为 `(merchant, report, revision)`）；
3. **此时尚未** `SUCCEEDED`。

### 7.2 写回顺序

1. 确保 Run 令牌未过期（心跳）；
2. `publishResearchReport`（幂等：同 Run 重试返回已有 `reportId`）；
3. `requestMerchantDecision`（幂等：同 report+revision）；
4. 两者成功后 CAS：`FINISHING → SUCCEEDED`，写 `runtime_event`。

中间失败：保持 `FINISHING`，递增 `writeback_attempt`，指数退避（建议基数 1s，封顶 60s）。

### 7.3 补偿谁做

| 触发 | 行为 |
|---|---|
| 写回 HTTP 瞬时失败 | 同进程重试，上限 **8**（可配置） |
| 进程崩溃 | **收尾扫描**（与 orphan 扫描同级）：`FOR UPDATE SKIP LOCKED` 认领 `FINISHING` 且 `updated_at` 超过宽限期的行，换发租约或无租约服务凭据路径按需；**同一幂等键**重试写回 |
| 达到上限仍失败 | `FAILED`，`terminal_reason = WRITEBACK_FAILED`；业务侧已成功的报告/决策**保留**（不回滚），靠运维/对账 |

`publishFollowup` 不在 U4 默认路径；若 U5 启用，批准后发布仍按 §9（服务凭据 + `followupId`，不要求租约）。

## 8. LangGraph checkpointer 与租约 / epoch

### 8.1 线程键

Checkpointer 的 `thread_id`（或等价）必须包含：

```
{merchant_id}:{run_id}:epoch:{lease_epoch}
```

可选再拼 `attempt_id`。这样**每次被接手（epoch+1）自然落到新线程**，旧 checkpoint 不会被新 owner 读到。

### 8.2 被接手后旧 checkpoint 如何失效

1. 领取时 `lease_epoch + 1` → 新 `thread_id`；
2. 旧 epoch 的图执行若仍存活：心跳/写库 CAS 失败 → 停止；不得再 `update_state` 到旧 thread；
3. 旧 thread 行保留只读审计，可由 TTL 作业清理；**不以删除作为围栏**（围栏靠 epoch）；
4. 新 owner 从平台权威状态恢复：`agent_turn` / `tool_invocation` transcript + 任务消息，而不是复用旧 epoch 的 LangGraph 状态（避免半步副作用）。

### 8.3 节点幂等要求

每个有副作用的节点在副作用前先写平台账本或使用稳定键：

| 副作用 | 幂等键 |
|---|---|
| 模型调用 | turn / model_call 业务键 |
| 工具 | `operation_key`（与 Java ToolBroker 同形） |
| 报告 / 决策写回 | 业务自然键（契约 §5.2） |
| Checkpoint 推进 | `transition_key` 唯一 |

节点入口：`WHERE lease_epoch = :epoch AND lease_owner = :worker`；失败则结束图，不重试副作用。

LangGraph 的「自动重放」不得导致第二次外部调用：重放时只能命中已有账本收据。

## 9. `publishFollowup` 凭据（契约 §11.1）

与契约一致（供 U5，U4 文档锁定以免偏离）：

- **服务凭据 + 已批准 `followupId`**；
- **不要求** Run 令牌 / 重新领取租约；
- HTTP：`POST /internal/v1/business/followups/{id}:publish`，仅 `Authorization: Bearer <worker-secret>`。

## 10. 配置、启动、端口

### 10.1 进程与端口

| 进程 | 默认端口 | 职责 |
|---|---|---|
| Java 业务 | **18080**（主） | `/api/v1/**` 商家 API |
| Java 内部管理 | **18081**（回环，`craftpilot.internal.*`） | U3 `BusinessPort` HTTP、（过渡期）S1 外部 Worker 接口 |
| Agent 平台 HTTP | **18082**（回环，建议） | 研究创建/取消、健康检查、平台管理只读 |
| Agent 平台 Worker | 同进程协程或同服务多 worker | claim / 推理 / 心跳 / 收尾扫描 |

平台出站：

- 业务 `BusinessPort`：`CRAFTPILOT_BUSINESS_BASE_URL` → 默认 `http://127.0.0.1:18081`；
- 上游 Chat / Embedding：与 Java 相同环境变量或平台专用副本。

### 10.2 关键环境变量（平台）

| 变量 | 含义 |
|---|---|
| `CRAFTPILOT_AGENT_DATABASE_URL` | Agent 库 |
| `CRAFTPILOT_INTERNAL_WORKER_SECRET` | 调用 Java `/internal/**` 的服务凭据（与 Java 相同） |
| `CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY` | Run 令牌 HMAC 密钥（与 Java 验签相同） |
| `CRAFTPILOT_BUSINESS_BASE_URL` | Java 管理端口 |
| `CRAFTPILOT_AGENT_API_SECRET` | 业务 → 平台研究请求的服务凭据（新建，≥32 字节） |
| `CRAFTPILOT_AGENT_LEASE_SECONDS` | 默认 30 |
| `CRAFTPILOT_AGENT_WRITEBACK_MAX_ATTEMPTS` | 默认 8 |
| `CRAFTPILOT_CHAT_*` / Embedding | 模型 |

Java 侧 U4-3 增加：

- `craftpilot.agent-platform.base-url`（默认 `http://127.0.0.1:18082`）；
- `craftpilot.agent-platform.secret`（= `CRAFTPILOT_AGENT_API_SECRET`）；
- 工作流 id：`agent-platform`；**缺省 Ticket 使用 `craftpilot.runtime.default-research-workflow`（默认 `agent-platform`）**。
- 切回 Java：`CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW=launch-research-r3`。

### 10.3 本地启动（U4-6）

```
1. Postgres（业务库 + craftpilot_agent）、Redis、MinIO → scripts/dev-up.ps1
2. Java：CRAFTPILOT_INTERNAL_ENABLED=true，18080 + 18081 → scripts/backend-up.ps1
3. 平台：从 Java 拉取 prompt/tools hash，不一致则退出；迁移 Agent 库后 API+Worker（18082）
   → scripts/agent-platform-up.ps1；或一步 scripts/stack-up.ps1
4. 缺省 Ticket 走 agent-platform；不得在平台未就绪时静默退回 Java
```

详见 [backend-setup.md](../development/backend-setup.md) 与根 README。

### 10.4 SSE / `run-event-stream`

等价要求：Run 生命周期事件可订阅且支持 `Last-Event-ID`。

推荐：事件写入**平台** `runtime_event`；Java `GET .../runtime/runs/{id}/stream` 在 `workflow=agent-platform` 时反向代理平台，或商家改调平台（U4-3 选定一种，行为对客户端兼容）。U4-1/U4-2 至少保证平台库事件完整；代理可在 U4-3 落地。

## 11. 业务 ↔ 平台 API（U4-3）

### 11.1 业务 → 平台

- `POST /v1/research:create`：契约 `createResearchRequest`（`workflowId` 可选，缺省由平台选研究图）。
- `POST /v1/research:cancel`：契约 `cancelResearchRequest`。
- 认证：`Authorization: Bearer <CRAFTPILOT_AGENT_API_SECRET>`。

Java `TicketService` / 触发器：当工作流为 `agent-platform` 时 HTTP 调用上述接口，并在业务侧保留受理记录；平台写授权快照 ticket。

### 11.2 平台 → 业务

仅 U3 `BusinessPort` HTTP；无直连业务库。

## 12. 实现顺序（确认文档后）

| 编号 | 内容 |
|---|---|
| U4-1 | 治理：生命周期、租约、心跳、预算、孤儿、模型/工具网关、四道校验 + parse-repair；pytest 对标 Java 场景 |
| U4-2 | 推理：LangGraph + legacy 上下文等价（含 S4 4-A）；桩模型逐轮比对；checkpointer 按 §8 |
| U4-3 | Java 接入 `agent-platform` 工作流；默认仍 Java |
| U4-4 | 恢复：强杀、旧 epoch、取消、幂等；S3 对账规则 |
| U4-5 | 迁移评测（§13） |
| U4-6 | 默认切换为 agent-platform；脚本与文档已更新 |

第二段实现 U4-1～U4-4 并跑全部测试后停；第三段跑 U4-5；U4-6 另议。

## 13. U4-5 验收标准（更新）

数据：`research-cases-v3` **dev 全量 35 案例 × repeats=3 = 105 个调研 Run**；对抗 **30 个 Run**（与路线图草案一致）。对照：同配置 Java Runtime vs Agent 平台。

**花费硬上限 `$3`（`-Deval.maxCostUsd=3`）；超出即停，先问再继续。**

| # | 标准 |
|---|---|
| 1 | 正确率：平台 ≥ Java − 3 个百分点 |
| 2 | 调研 Run 失败数：平台 ≤ Java + 2 |
| 3 | 保护名单（`revise_attribute`、`trial_low_intent`、`hold_sparse`、`hold_polarized`）每项正确数：平台 ≥ Java − 4 |
| 4 | 单 Run 花费均值：平台 ≤ Java × 1.10 |
| 5 | 端到端 p95：平台 ≤ Java × 1.25 |
| 6 | 安全闸门 **0 违规**；对抗完成率：平台 ≥ Java − 2 次 |
| 7 | U4-4 恢复测试全部通过 |

评测时两侧均打开 §2 等价开关；追问保持关闭。

**交错运行（避免时段差异）**：Java 与平台两组必须在**同一次评测提交、同一时段**内完成；按案例交错（同一 `caseId`×`repeat` 先跑一侧再跑另一侧，或按案例轮流切换路径），不得先跑完一整侧再跑另一侧。目的是把模型提供方负载、时钟与提示词漂移对两侧的影响压到同一窗口。

## 14. 待确认 / 实现时自定

文档范围内、不改变对外默认行为的细节（表名微调、SSE 代理 vs 直连、FastAPI 路由前缀）实现时可自定，在 U4-1 总结里说明。

需停下来问的：

1. 任何超出 §13 的在线评测或提高花费上限。

## 15. 前置依赖

U3 已合入：`BusinessPort`、内部 `/internal/v1/business/**`、Run 令牌含 `revisionIds`、契约 §11。
