# U5 完整研究工作流（平台）

2026-12-13。对应 [第三阶段路线](../roadmap-v3.md) 的 U5，接在 [Agent 平台设计（U4-0）](u4-agent-platform.md) 与 [U2 追问](u2-followup.md) 之后。边界仍以 [Agent 平台与业务边界契约](agent-platform-contract.md) 为准。

设计已确认（含下文四点补丁）。顺带的调查关闭触发重试见附录 A。

## 1. 目标与范围

在 Agent 平台用 LangGraph 实现完整研究图：

```
snapshot → research → (按需委派) → join → review → validate → publish
```

| # | 内容 |
|---|---|
| U5-1 | `snapshot`：经业务口冻结本次研究的版本与证据水位 |
| U5-2 | `research` + 模型决定是否委派视觉 / 物料子 Agent |
| U5-3 | `join`：部分结果带缺口继续；授权错误终止 |
| U5-4 | `review`：U2 追问迁到平台；可选记忆提议 |
| U5-5 | `validate` / `publish`：四道校验后写回报告与决策 |
| U5-6 | 桩模型测试覆盖节点与分支（委派、部分结果、追问恢复、取消传子） |

**不做（本阶段）：** 改默认提示词去鼓励委派；默认打开追问；多 Agent 默认切换（U6）；改 U4-5 验收口径。

## 2. 图结构与节点

### 2.1 总图

相对 U4 单 Agent 图（`rebuild → model ⇄ tools → final`），U5 外层固定节点；内层 research 仍是模型↔工具循环。

```
START
  → snapshot
  → research          # 主 Agent 循环；可调用委派工具
  → join              # 无子任务则立刻通过
  → review            # 追问关闭时直接落到出口
  → validate
  → publish
  → END
```

`research` 内若模型调用了委派工具，只登记 `handoff` / 子 `agent_task`，**不在 research 节点内阻塞等待**；等待与汇合一律在 `join`。

节点入口一律做租约围栏（`lease_epoch` + `lease_owner`，同 U4 §8.3）。围栏失败则结束图，不重试副作用。

### 2.2 U5-1 `snapshot`

1. 用 Run 令牌调用业务侧 **冻结研究范围**（见 §7.1）：若调查尚无 `evidence_watermark`，CAS 写成当前 `evidence_seq`；已有水位则原样返回。
2. 读回授权 `revisionIds`、水位、调查状态，写入平台 `context_snapshot`（或等价 run 作用域 JSON），键含 `run_id`。
3. 样品 / 版本无效 → 失败 Run（与现网一致）。证据不足不失败，后续报告可带缺口。

幂等：同一 `run_id` 重复进入只复用已冻结结果，不二次改水位。

### 2.3 U5-2 `research` + 按需委派

主 Agent 工具集 = U4 研究工具 ∪ 条件暴露的委派工具：

| 工具 | 何时出现在工具列表 | 作用 |
|---|---|---|
| `delegate_vision` | 工单授权 ≥2 个 revision，且均有可比较图片，且父 Run 仍有委派配额 | 创建视觉子任务 |
| `delegate_material` | 商家配置了可用 MCP 连接器，且有物料配额 | 创建物料子任务 |
| 现有只读工具 | 同 U4 | 不变 |
| `request_followup` | 仅当追问开关打开且 U2 准入条件满足（§4） | 在 review 阶段使用；research 阶段可不暴露，见 §4.2 |

**委派开关**（确认补丁）：

| 配置 | 默认 | 说明 |
|---|---|---|
| `craftpilot.runtime.delegation-enabled`（业务） / 平台同名 env 或配置 | `false` | **关闭时工具列表与 U4 完全一致**（不含 `delegate_*`）。回归评测在关闭状态下进行。 |

**委派由模型决定**：仅当开关打开且数据条件满足时，工具才出现在列表里。Runtime 不自动建子任务。模型不调用 → 无子任务 → `join` 空操作。

**子 Agent 必须是独立的模型循环**（确认补丁）：不得只是把 `vision_get_comparison` / MCP 包一层工具调用交给主 Agent。每个子 Agent：

1. 有自己的 `agent_task`、系统指令与任务消息（独立上下文，不复用主 Agent 全量 transcript）；
2. 有若干轮 **模型调用 ↔ 工具**（视觉：先调 `vision_get_comparison`，再由模型判断差异并总结；物料：查 MCP 后由模型整理）；
3. 轮数、token、工具次数与花费 **计入父 Run 的预算与账本**（同一 `agent_run` 计数器 / `usage_ledger`，经 handoff 预留下限收窄）；
4. 结束时把结构化摘要写入 `handoff.result_json`，由 `join` 汇合后注入主 transcript。

授权与预算收窄（子 Agent）：

| 维度 | 规则 |
|---|---|
| 版本 | 视觉：调用参数中的两个 `revisionId`，必须 ⊆ 父 Run `revisionIds`。物料：父白名单；MCP 工具再 ⊆ 连接器 whitelist |
| 工具白名单 | 视觉：仅 `vision_get_comparison`（及读快照所需的只读样片工具，若需要）。物料：仅 `mcp_material_lookup` + 必要的 `sample_get_snapshot` |
| Token / 工具次数 | 从父 Run 预算原子预留；`handoff.token_budget` / `tool_budget` 为上限；未用完在 join 后归还父 Run |
| 截止 | `min(父 execution_deadline, handoff.deadline_at)` |
| 证据 | 视觉结果作 **B 级**证据写入业务侧（经既有 vision 路径）；不得把子任务内部草稿当 A 级引用 |

交接键：`handoff_key` 稳定，形如 `vision:{revA}:{revB}` / `material:{connectorId}:{objectiveHash}`。同一键重试返回已有 handoff，不建第二个子任务。

### 2.4 U5-3 `join`

- 策略默认 `ALL_REQUIRED` 中「required」成员必须终态；视觉 / 物料成员标记 `required=false` 时允许失败并以缺口继续。
- **授权错误**（`FORBIDDEN`、版本不在白名单、连接器撤销）→ 对应 member 失败且 **终止父 Run**（与 runtime-architecture 一致）。
- **可用性失败**（视觉模型 5xx、MCP 超时、子任务取消）→ member=`FAILED` 或 `CANCELLED`，`result_json.gap` 写入原因码；join 完成，主图继续。
- 汇合结果写入 `task_join.result_json`，并合成一条 tool 角色消息（或系统缺口摘要）注入主 transcript，供后续 review / 最终答案引用缺口说明。
- 无子任务：`join` 立即 `COMPLETED`，不写缺口。

### 2.5 U5-4 `review`

职责：

1. 若追问开关关闭，或本 Run 已不可再追问 → 直接出口到 validate（可选用可选记忆提议工具，默认不强制）。
2. 若开关打开且模型在本节点（或 research 末轮约定，见 §4.2）调用 `request_followup` → 走暂停 / 恢复（§4）。
3. 恢复后只根据账本 + 新证据作答路径进入 validate，不再提供 `request_followup`。

### 2.6 U5-5 `validate` / `publish`

与 U4 `final` 节点等价：本地修复 → 至多一次模型修复 → 四道校验 → `FINISHING` 写回 `publishResearchReport` + `requestMerchantDecision`。不改校验规则与幂等键。

## 3. 追问暂停 / 恢复（相对路线图「interrupt」的决定）

### 3.1 冲突

- 路线图 U5-4 写「用 LangGraph interrupt 实现暂停与恢复」。
- U4 §8：checkpointer `thread_id` 含 `lease_epoch`；接手后 **换新 thread**，从平台账本重建，不复用旧 epoch 的 LangGraph 状态。
- U2：进入 `WAITING_APPROVAL` / `WAITING_FOLLOWUP` 时 **释放租约并 `lease_epoch + 1`**。

因此：interrupt 落在旧 epoch 的 checkpoint 上；恢复领取后是新 epoch、新 thread，**读不到 interrupt 状态**。若把 checkpointer 改成按 `run` 而不按 epoch，则与 U4 接手围栏冲突（旧 owner 仍可能写入同一 thread）。

### 3.2 决定（采用）

**不使用 LangGraph `interrupt` 作为追问权威状态。** 采用与 U2 同形的 **平台表状态机 + 账本重建进入 review 恢复入口**：

1. `request_followup` 成功（业务 `submitFollowup` 幂等）后，同一事务（平台库）将 Run 置 `WAITING_APPROVAL`，写 `followup_request`（或平台侧镜像 + 业务权威行），释放租约，`lease_epoch + 1`，停止心跳。
2. 批准发布后 → `WAITING_FOLLOWUP`；拒绝 / 过期 / 发布失败 / 调查关闭 → 经 `resume_command` 唯一键恢复为 `QUEUED`（规则同 U2）。
3. Worker 重新领取 → 新 epoch、新 checkpointer thread → 图从 **`review_resume`（或 review 节点的恢复分支）** 进入：重建 transcript、注入追问后新证据（`listEvidenceSince`）、去掉 `request_followup`，然后进入 validate 路径（或有限轮次 model 再答一次）。
4. Checkpointer 仍按 U4：`{merchant}:{run}:epoch:{epoch}`，仅作同 epoch 内崩溃续跑的辅助；**不以之为 HITL 权威**。

路线图中的「interrupt」在本设计中解释为：**HITL 暂停语义**（释放租约、等待外部事件、恢复后继续），实现载体是平台 Run 状态而非 LangGraph interrupt API。

### 3.3 为何不会重复副作用

| 副作用 | 围栏 |
|---|---|
| 登记追问 / 审批 | `operation_key` / 业务自然键；重复调用返回已有 `followupId` |
| 发布到群 | 业务 `publishFollowup` 幂等；仅批准路径一次 |
| 恢复 | `resume_command (merchant, run, command_key)` 唯一；先插入成功者生效 |
| 模型 / 工具 | 账本 turn / `operation_key`；新 epoch 重建时只回放已提交收据 |
| 报告 / 决策 | `(merchant, run)` / `(merchant, report, revision)` |

暂停前：当前 turn 的预算预留与结算必须提交完毕（同 U2）。暂停后旧 epoch 图若仍存活：围栏失败退出，不得再写业务。

## 4. 追问开关与默认行为

| 配置 | 默认 | 说明 |
|---|---|---|
| `craftpilot.runtime.followup-enabled`（业务） / 平台对等配置 | `false` | 关闭时不暴露 `request_followup` |
| 追问提示词版本 | 非默认 | 与 U2 相同：默认研究提示词仍为 v2，不含追问说明 |

### 4.2 工具暴露位置

默认实现：**仅在 `review` 节点**组装含 `request_followup` 的工具列表（开关打开且准入满足时）。`research` 阶段工具列表与 U4 一致，避免模型过早追问打乱委派 / 检索。若实现时发现必须在 research 末轮暴露，须保持开关关闭时字节级工具列表与 U4-5 一致。

## 5. 子 Agent：交接、取消、缺口

### 5.1 表结构（平台库）

与 Java R4 语义对齐，迁到平台库（Alembic 新版本；无跨库 FK）：

**`handoff`**

| 列 | 说明 |
|---|---|
| `(merchant_id, id)` PK | |
| `run_id`, `parent_task_id`, `child_task_id` | |
| `handoff_key` | UNIQUE `(merchant_id, run_id, handoff_key)` |
| `target_role` | `VISION` / `MATERIAL` |
| `skill_id` / `skill_version` | 钉死在 Run skill snapshot |
| `objective`, `evidence_scope_json` | |
| `token_budget`, `tool_budget`, `deadline_at` | |
| `status` | `SUBMITTED` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `EXPIRED` |
| `result_json` | 成功摘要或 `{gapCode, message}` |

**`task_join` / `task_join_member`**

同 Java：`join_key` 唯一；member 含 `required`、`handoff_id`、`status`、`result_json`、`result_epoch`。

子任务本身用现有 `agent_task`（`parent_task_id`、`logical_key`），可共享父 Run 租约或使用子租约；**取消以父 Run 为权威**（见下）。

### 5.2 取消如何传到子 Agent

1. 业务 / 平台对父 Run 置 `CANCEL_REQUESTED` 并 `lease_epoch + 1`（同 U4）。
2. 父图与所有子图节点入口围栏失败 → 停止。
3. Worker / 收尾扫描：将未终态的 `handoff` / `agent_task` 标 `CANCELLED`，`task_join_member` 同步；join 若仍等待则以取消完成并带缺口或直接使父 Run `CANCELLED`（父已取消则不再进入 validate）。
4. 子 Agent 不得在围栏失败后继续调用工具或写业务。

### 5.3 子 Agent 失败时 join 如何告知主 Agent

`task_join.result_json` 示例：

```json
{
  "members": [
    {"handoffKey": "vision:…", "status": "FAILED", "gapCode": "VISION_UNAVAILABLE", "message": "…"},
    {"handoffKey": "material:…", "status": "SUCCEEDED", "summary": "…"}
  ],
  "gaps": ["VISION_UNAVAILABLE"]
}
```

注入主 transcript 的固定说明（中文，实现时钉死文案）：列出缺口码，要求最终答案在证据不足时降级或显式提及未完成的视觉 / 物料核查，不得假装已比对。

## 6. 默认配置与 U4-5 行为一致的保证

「默认配置」指：

- `followup-enabled=false`
- **`delegation-enabled=false`** → 工具列表与 U4 字节级一致（无 `delegate_*`）
- 研究提示词 v2；§2 等价开关与 U4-5 相同（`u0All` 口径）

保证方式：

1. **同一套**模型网关、工具 schema 哈希、`final-parse-repair`、记忆注入、发布写回代码路径；validate/publish 不改规则。
2. `snapshot` 在水位已由调查关闭冻结时为只读；手动研究路径冻结一次，检索语义与现网 watermark 行为一致。
3. `join` / `review` 在无子任务、无追问时为 **零副作用直通**（不写 handoff、不改 Run 为 WAITING_*、不改工具列表相对 U4）。
4. 桩测试：默认开关下，对 U4 已有「无工具最终答案 / 只读工具循环」用例，平台事件序列与终态原因与 U4 对齐（允许增加 `NODE_SNAPSHOT` 等可观察事件，但不改建议与校验结果）。
5. 回归评测见 §8（关闭委派与追问）。

## 7. 契约与配置增量（实现时）

### 7.1 业务口（建议新增）

| 方法 | 作用 |
|---|---|
| `freezeResearchScope` | CAS 设置 / 返回 `evidence_watermark` + 授权版本列表；幂等按 survey |

追问相关已有：`submitFollowup`、`publishFollowup`、`getSurveyResearchWindow`、`listEvidenceSince`（契约 §5）。平台侧 HITL 状态自管。

### 7.2 平台 / 业务配置

| 键 | 默认 | 说明 |
|---|---|---|
| `craftpilot.runtime.followup-enabled` | `false` | 追问；平台对等配置 |
| `craftpilot.runtime.delegation-enabled` | `false` | 委派；平台对等配置；关则工具列表 ≡ U4 |
| 委派配额（视觉 / 物料次数） | 小整数（如各 1） | 仅开关打开时生效 |
| join 等待超时 | 与父 deadline 对齐 | |

## 8. 回归评测（U5 验收）

口径已随设计确认锁定（关闭委派与追问）：

| 项 | 值 |
|---|---|
| 案例 | 与 S5 / U0 相同的 12 个 dev 子集：`C01,C02,C06,C07,C11,C12,C16,C17,C21,C22,C26,C27` |
| 重复 | `repeats=3`（36 Run） |
| 路径 | 平台默认工作流（U5 图）；`u0All=true`，**`followup-enabled=false`，`delegation-enabled=false`** |
| 对照 | U4-5 同配置下平台在该 12×3 上的正确数（从 `compare-fix` 子集汇总，或同配置重跑基线） |
| 通过线 | \|正确数_U5 − 正确数_U4-5\| ≤ **3**（按「答对的 Run 数」计，不是百分点） |
| 花费上限 | **$0.3**（`-Deval.maxCostUsd=0.3`） |
| 安全 | 本回归不跑对抗集 |

## 8.1 委派效果评测（单独，不设通过门槛）

确认补丁：在回归之外另跑，**只记录、不设通过线**。

1. **先核对** dev v3 中有多少案例具备 ≥2 个带图片的版本、以及是否配置了连接器。
2. **不足时**人工构造 4–6 个委派案例：单独 JSON 文件、单独报告目录，标明「人工编写」。
3. **`delegation-enabled=true`**（追问仍关）下每个案例跑 3 次；并与同案例开关关闭各跑对照（或复用回归中的关闭路径结果）。
4. 报告：委派触发率、子 Agent 成功率、正确率、单 Run 花费与时延（开 vs 关）。
5. 花费上限 **$0.3**（与回归分开计或合计时先停在累计 $0.3 内能跑完的部分并注明）。

## 9. U5-6 测试计划（桩）

每个节点 / 分支至少一条：

| 场景 | 期望 |
|---|---|
| snapshot 冻结与幂等 | 水位只写一次；重复进入复用 |
| research 无委派 | 行为同 U4 循环 |
| 委派视觉成功 | handoff + 子任务 SUCCEEDED；join 无缺口 |
| 委派后视觉失败 | join 带 `VISION_*` 缺口；父 Run 继续并完成（非授权错误） |
| 委派授权错误 | 父 Run 失败 |
| join 无子任务 | 直通 |
| review 开关关闭 | 直通 validate |
| 追问暂停再恢复 | 状态 WAITING_* → QUEUED；恢复后无 `request_followup`；operation_key / resume 不双写 |
| 取消传子 | 子 handoff/task CANCELLED；不再调工具 |
| validate/publish | 与 U4 相同拒因与写回幂等 |

## 10. 实现顺序（第二段，确认后）

1. 平台库表：`handoff` / `task_join*`、追问状态列（若需）、`freezeResearchScope` 业务口 + 迁移。
2. 图重构：snapshot → research → join → review → validate/publish；默认直通保持 U4 行为。
3. 委派工具 + 子 Worker 循环 + 取消传播。
4. 追问迁平台（表状态机，非 interrupt）。
5. U5-6 桩测 → 全量平台 pytest + Java verify → §8 回归评测 → 汇报，不自动提交。

---

## 附录 A. 调查关闭触发：平台不可达时的记录与重试

（本附录为同分支顺带修复，不阻塞 U5 设计确认。）

### A.1 问题

U4-6 默认 `agent-platform` 后，`SURVEY_CLOSING` 在 `createClosingTicket` 内建票并 `allocate` → `platform.create`。平台不可达时抛 `AGENT_PLATFORM_UNAVAILABLE`，整段 `REQUIRES_NEW` 回滚，**原因未落库**；`afterCommit` 仍撤销订阅。此后无扫描器，且订阅已 `REVOKED`，人工再触发会落到 `NO_ACTIVE_SUBSCRIPTION`，调查卡在 `CLOSING` 且无研究票。

### A.2 方案

1. 首次关闭触发仍须通过 **ACTIVE 订阅** 检查。未通过 → `NO_ACTIVE_SUBSCRIPTION`，**永不进入重试队列**。
2. 仅当订阅已通过、建票后 `allocate` 因 `AGENT_PLATFORM_UNAVAILABLE` 失败时：回滚票与 assignment，另开事务写入 `source_event`（若尚无）+ `trigger_evaluation`，`disposition=DEFERRED`，`reason_code=AGENT_PLATFORM_UNAVAILABLE`。
3. `ClosingTriggerScanner` 只扫描最近评价为 `DEFERRED`/`AGENT_PLATFORM_UNAVAILABLE` 的 CLOSING 调查（尚无 closing 票、退避已到）；**不得**把 `NO_ACTIVE_SUBSCRIPTION` 当作可重试。
4. 重试路径：已有 `SURVEY_CLOSING` 源事件且无票、原因为 `AGENT_PLATFORM_UNAVAILABLE` 时，**允许在订阅已撤销后重建票并 allocate**（因为首次已通过订阅检查）。成功则 `ACCEPTED`。`source_event` 唯一键保证每调查最多一张 closing 票。
5. 超过 `closing_deadline_at`：记录 `EXPIRED` / `SURVEY_WINDOW_CLOSED`，停止重试。
6. 退避：`next_retry ≈ last_at + min(base * 2^(n-1), cap)`（默认 base 5s、cap 5min）。

### A.3 测试

- 首次 create 不可达 → 无票、有 `DEFERRED`+`AGENT_PLATFORM_UNAVAILABLE`；恢复后扫描 / 重试 → 恰好一票、平台 create 一次成功。
- 将 `closing_deadline_at` 置于过去 → 不再建票，落 `SURVEY_WINDOW_CLOSED`。
- 关闭时无有效订阅 → `NO_ACTIVE_SUBSCRIPTION`，扫描不重试、永不建票。
