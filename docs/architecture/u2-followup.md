# U2 证据不足时的群内追问

U2-0 设计。设计已确认，并补入确认时的八点要求。默认路径不变：开关关闭，默认提示词仍是 v2。

目标：研究 Agent 判断证据不足时，不直接给出 HOLD，而是提出追问。商家审批后，系统以商家身份把问题发到群里，Run 暂停。新反馈达到阈值、等待超时、调查关闭，三者先到者恢复研究。审批被拒或过期时不发到群里，Run 继续并给出最终答案，不再追问。

## 范围

- 只作用于默认研究路径 `launch-research-r3` 的 `AgentLoop`。
- Supervisor 路径和外部 Worker（`launch-research-lg`）本阶段不发起追问。
- 不改变建议如何从证据得出。开关关闭时，工具列表、提示词和现有测试行为保持现状。
- 数据库变更只新增迁移（实现时用 `V20__...sql`），不改已有迁移。

## 开关与提示词

| 配置 | 默认 | 作用 |
|---|---|---|
| `craftpilot.runtime.followup-enabled` | `false` | 关闭时不向模型提供 `request_followup`，调度该工具时拒绝。打开后仍须使用下面的新提示词，模型才会被说明何时可以追问。 |
| `craftpilot.runtime.research-prompt-version` | 空，使用 `agent_spec` 当前版本 | 保持现状。空值继续解析为 v2。 |
| `craftpilot.runtime.followup-feedback-threshold` | `1` | 恢复所需的新反馈条数。一条新消息或一张新投票计为一条。 |
| `craftpilot.runtime.followup-wait-minutes` | `30` | 追问发布后的等待时长，也是提供 `request_followup` 时要求的最短剩余收集时间。 |

新增提示词版本 `5`，写入 `agent_spec_revision`，不改 `agent_spec` 上的默认版本。v2 仍是默认提示词。版本 5 在 v2 全文之后补充追问规则：

- 证据不足以支持 PRODUCE / REVISE / TRIAL，且收集窗口仍开放时，先调用 `request_followup`，不要直接给 HOLD。
- 问题应针对缺失的属性：面料、做工、尺寸、颜色、价格或购买意愿中，当前反馈没有回答的那一项。
- 仅当本 Run 尚未发布过追问时才调用。证据已经足够支持 PRODUCE / REVISE / TRIAL，或只是意见分裂、购买意愿不足这类现有规则已经能判定的情况，直接给最终答案。
- 证据不足时的 HOLD 规则只在 `request_followup` 不可用，或本 Run 已经追问、被拒、过期之后适用。
- 追问恢复后，根据追问之后的新反馈和原有证据给出最终答案，不再追问。
- 审批被拒、过期，或上下文明确说不要再追问时，直接给最终答案。

打开开关但未固定版本 5 时，默认仍是 v2，模型不会收到追问说明。U2 测试和冒烟在打开开关的同时固定 `research-prompt-version=5`。

## 工具 `request_followup`

参数：

| 参数 | 要求 |
|---|---|
| `question` | 必填，去掉首尾空白后 1–240 字。240 与投票问题长度一致。 |
| `options` | 可选。出现时必须是 2–6 个互不相同的短标签，每个 1–160 字。有选项时发投票，没有选项时发一条群消息。 |
| `revisionId` | 可选。投票必须落在工单授权版本上。省略时使用该工单按 `revision_id` 排序的第一个授权版本。给出的版本不在白名单内则拒绝本次调用，不创建审批。 |

调用成功只表示追问请求已登记并进入待审批，不表示已经发到群里。工具结果告诉模型：请求正在等待商家审批，本轮执行到此暂停。

下列情况不向模型提供 `request_followup`。工具列表里直接去掉它，不只是在调用时拒绝：

- 开关关闭，或当前提示词版本不是 5。
- 调查不是 `ACTIVE`，或不在收集窗口内（`clock_timestamp() >= intake_until`，或尚未到 `starts_at`）。
- 剩余收集时间小于等待时长：`intake_until - clock_timestamp()` 小于 `followup-wait-minutes`。
- 本 Run 已经发布过一次追问，或审批被拒、过期、发布失败之后。恢复执行时重新组装工具列表，此时列表中不再包含 `request_followup`。

若模型仍调用未提供的工具，调度拒绝本次调用，Run 继续执行。参数不合法时拒绝本次调用，不创建审批。

工具效果类别为 `SAME_DB_WRITE`。操作键为 `followup:{runId}:{turnId}:{ordinal}`。同一操作键重试返回已有追问记录，不创建第二条审批。

每次调用仍占用一次工具额度。模型轮次的预留和结算在暂停前完成。

## 审批

复用 `ApprovalService` 和现有审批接口。`kind` 为 `FOLLOWUP`。`operation_json` 保存问题、选项、目标版本、追问记录 ID。

有效期沿用现有规则：`min(created_at + 24h, 当前 intake_until)`，写入 `expires_at`。

现有拒绝会把 `WAITING_APPROVAL` 的 Run 标为 `FAILED` / `APPROVAL_REJECTED`。其他审批种类保持这个行为。`FOLLOWUP` 的拒绝改为继续执行，见下文。

商家调用现有接口：

- `POST /api/v1/merchants/{m}/runtime/approvals/{id}/decide`
- 查询仍用 `GET .../runtime/approvals/{id}`

`FOLLOWUP` 批准后由审批事务自己发布并进入等待，不再要求商家再调 `resume`。其他种类的批准和 `resume` 保持现状。

批准时若调查已经不是 `ACTIVE`，不发布。按调查关闭处理：追问关闭，Run 进入 `QUEUED`，恢复后根据已有证据作答。

## 发到群里

以批准该审批的商家身份发布。发布人必须是该群当前成员，否则不发布，追问关闭，Run 回到 `QUEUED`，恢复后直接作答。

### 群消息

没有选项时，调用与 `GroupService.postMessage` 相同的落库规则，发送人为批准人。正文为问题文本，并带上目标样品卡片，便于回复归属到该版本。

幂等键使用现有唯一约束 `(merchant_id, group_id, sender_id, client_msg_id)`。`client_msg_id` 由追问记录 ID 确定：

```
clientMsgId = UUID.nameUUIDFromBytes("followup-message:" + followupId)
```

同一追问重试得到同一 `client_msg_id`。已存在且内容哈希相同则返回原消息；哈希不同则视为冲突，不另发一条。

### 投票

有选项时新建投票。现有投票种类只有 `PREFERENCE` 和 `PURCHASE_INTENT`，追问票不能记入这两类，否则会改变偏好和购买意愿统计。新迁移增加种类 `FOLLOWUP`。`survey_get_stats` 把 `FOLLOWUP` 票作为单独汇总返回，不计入偏好或购买意愿。

投票没有现成的业务幂等键。新表 `followup_request` 保存 `poll_id`，并对已发布投票建立唯一约束。发布在追问行锁内进行：已有 `poll_id` 则直接返回，没有才插入投票和选项。

发布成功后记录 `published_at = clock_timestamp()`，等待截止 `wait_until = published_at + 30 minutes`。

商家自己发出的追问消息不计入新反馈。

## 追问记录

`followup_request` 主要字段：

- `merchant_id`, `id`, `survey_id`, `run_id`, `approval_id`
- `question`, `options_json`, `revision_id`
- `status`：`PENDING_APPROVAL`、`WAITING`、`RESUMED`、`REJECTED`、`EXPIRED`、`CANCELLED`、`PUBLISH_FAILED`
- `message_id`, `poll_id`, `published_at`, `wait_until`
- `resume_reason`：`FEEDBACK_THRESHOLD`、`TIMEOUT`、`SURVEY_CLOSED`、`APPROVAL_REJECTED`、`APPROVAL_EXPIRED`、`PUBLISH_FAILED`
- `deadline_remaining_ms`：进入暂停时剩余的执行时间
- `paused_at`

约束：

- 主键 `(merchant_id, id)`。
- 每个 Run 最多一条已发布追问：`(merchant_id, run_id) WHERE status IN ('WAITING', 'RESUMED')` 唯一。
- 每个 Run 最多一条未结束追问：`(merchant_id, run_id) WHERE status IN ('PENDING_APPROVAL', 'WAITING')` 唯一。
- 查询一律带 `merchant_id`。

每个 Run 最多发布 **1** 次追问。被拒绝或过期的请求没有发布，但会关闭后续追问，因此一个 Run 最多产生 1 条追问审批。参数不合法的调用不占用这次机会。

## Run 状态

新增状态 `WAITING_FOLLOWUP`，写入 `run_status`，并加入“同一工单仅一个活跃 Run”的部分唯一索引。

| 状态 | 含义 |
|---|---|
| `WAITING_APPROVAL` | 追问已提出，等待商家决定。现有状态，追问复用它。 |
| `WAITING_FOLLOWUP` | 已批准并发布，等待新反馈、超时或调查关闭。 |
| `QUEUED` | 已决定恢复，等待 Worker 按新的 Attempt 领取。 |

`PAUSED` 本流程不使用。

## 暂停期间的租约

暂停时释放租约并停止心跳。恢复时作为新的 Attempt 重新领取。

`WAITING_APPROVAL` 期间与 `WAITING_FOLLOWUP` 使用同一套规则：释放租约、停止心跳、epoch 递增方式相同。

进入 `WAITING_APPROVAL` 或 `WAITING_FOLLOWUP` 的同一事务内：

1. `lease_owner = NULL`
2. `lease_until = clock_timestamp() - interval '1 second'`
3. `lease_epoch = lease_epoch + 1`

第 3 步让暂停前的 Worker 立刻失去围栏。它内存中的 epoch 已经落后，后续写入因 epoch 不匹配且状态不再是 `RUNNING` 而被拒绝。

`AgentLoop` 在追问登记提交后结束本次执行。`RunWorker` 用 try-with-resources 关闭 `LeaseHandle`，心跳任务随之取消。心跳续租只接受 `RUNNING`、`RECOVERING`、`CANCEL_REQUESTED`，迟到的心跳不能把等待中的 Run 续上。

等待中的 Run 没有有效租约。领取条件仍只包括 `QUEUED`、租约过期的 `RUNNING` / `RECOVERING`、以及 `CANCEL_REQUESTED`，因此等待中的 Run 不会被当成孤儿重新领取。

恢复把状态改为 `QUEUED` 后，下一次领取与现在相同：`lease_epoch = lease_epoch + 1`，写入新的 `lease_owner` 和 `lease_until`。若暂停前 epoch 为 E，暂停提交后为 E+1，恢复领取后为 E+2。暂停期间若发生取消，取消自己再加 1，之后领取取消任务时再加 1。

新的 Attempt：

- 当前实现里一个 Run 对应一个 `agent_run_attempt`，且一个 Assignment 对应一次 Attempt。
- 恢复时把旧 Assignment 标为 `DONE`，使其离开 `READY` / `CLAIMED`，从而允许同一工单建立新的 Assignment。
- 插入新的 `agent_run_attempt`，`attempt_no` 为该工单已有最大值加 1，状态 `PENDING`。
- 把 `agent_run.attempt_id` 改为新 Attempt。旧 Attempt 保持 `EXECUTING`，直到 Run 到达终态时再与 Run 一起结束；若旧 Attempt 在暂停时仍表示进行中，恢复事务把它标为 `SUCCEEDED` 不合适。旧 Attempt 标为结束前的进行中状态会让“一个工单多次 Attempt”的历史可查。旧 Attempt 在恢复时改为 `LOST` 也不准确，因为暂停是预期行为。恢复事务将旧 Attempt 保持原状态，仅在 Run 终态时把当时的 Attempt 与 Run 一起收尾。新 Attempt 在领取时进入 `EXECUTING`。
- 新 Assignment 状态为 `READY`，领取后变为 `CLAIMED`。

`agent_run.attempt_id` 上的唯一约束允许改指向尚未被其他 Run 使用的新 Attempt。

## 预算

暂停期间不消耗预算：不调用模型，不增加 `turns_used`、`tokens_used`、`cost_used_usd`，不新占工具额度。

`BudgetService` 目前拒绝 `WAITING_APPROVAL` 和 `PAUSED` 上的新花费。`WAITING_FOLLOWUP` 加入同一拒绝列表。

暂停前把该 Run 仍为 `HELD` 的预算预留结算或释放。已经完成的模型调用在工具执行前结算；若暂停时仍有进行中的预留，予以释放，不留悬空的 `HELD` 预留。测试核对暂停前后账本一致：暂停期间不新增账本行，`tokens_used` 和 `cost_used_usd` 不变，且没有 `HELD` 预留。

暂停前已经发生的模型调用和 `request_followup` 这一次工具调用照常计入。恢复后的模型调用按剩余额度继续计算，不因等待而重置预算。

## 截止时间

`execution_deadline` 在创建时为当前时间加 20 分钟。审批等待和群内等待可能超过这段时间，因此暂停期间不按 `execution_deadline` 失败。

进入暂停时保存：

```
deadline_remaining_ms = max(0, execution_deadline - clock_timestamp())
paused_at = clock_timestamp()
```

恢复时把剩余执行时间还回去，并按暂停时长顺延，顺延有上限：

```
paused_ms = clock_timestamp() - paused_at
extension_ms = min(paused_ms, 30 minutes)
execution_deadline = resume_at + deadline_remaining_ms + extension_ms
```

然后再用调查边界封顶：

- 调查为 `ACTIVE` 时，不超过 `intake_until`。
- 调查为 `CLOSING` 时，不超过 `closing_deadline_at`。
- 若封顶后的截止时间已经不晚于当前时间，Run 以 `EXPIRED` 结束，不再领取执行。

30 分钟是单次暂停的顺延上限，与反馈等待时限相同。审批等待可以长于 30 分钟，但顺延仍最多 30 分钟，避免一次等待把执行窗口无限拉长。剩余执行时间始终加回，所以审批等待本身不会吃掉恢复后用于作答的时间；超出 30 分钟的等待部分不再额外顺延。

`ticket.deadline_at` 不是执行围栏，本流程不改它。

等待自身的时限：

- 审批：到 `expires_at`。到期视为过期，按拒绝后的继续方式处理。
- 反馈等待：到 `wait_until`，即发布后 30 分钟。

## 回复如何成为证据

追问消息以批准人身份写入该群，并带上目标样品卡片。消息落库时，若调查为 `ACTIVE` 且接收时间在收集窗口内，`group_message.survey_id` 记为该调查，并写入 `message_survey_link`。随后 `FeedbackService.processMessage` 处理这条消息：带卡片且版本在调查白名单内时，按 `CARD_REVISION` 归属到该版本。

群成员回复这条追问时，回复带 `replyToId` 指向追问消息。回复同样在收集窗口内归属该调查。`processMessage` 看到父消息已按卡片归属成功，按 `REPLY_CHAIN` 把回复归属到同一版本，再经观点抽取写入 `feedback_opinion`，并由 `EvidenceService.createFromOpinion` 生成 `evidence_ref` 和 `evidence_chunk`。

没有回复链、也没有卡片的消息，在只有一个调查版本时仍不能按现有规则归属；测试回复必须指向追问消息，或自带样品卡片。

恢复后的 `evidence_search` 按调查和版本检索已生成的证据，因此能检索到这条回复生成的证据。测试覆盖：回复追问消息、生成证据、恢复后检索能命中该证据。

## 何时恢复

`WAITING_FOLLOWUP` 在下面三件事中最先发生的一件上恢复：

1. 新反馈数达到阈值。
2. 等待超时，`clock_timestamp() >= wait_until`。
3. 调查关闭：进入 `CLOSING` 或已经 `CLOSED`。

新反馈的计数：

- 该调查在 `published_at` 之后收到、并已归属该调查的群消息，不含本次追问自己发出的消息。
- 该调查在 `published_at` 之后新产生的投票，包括追问投票和其他投票。同一成员改票不重复计数，按投票行的 `created_at` 判断是否为新投票。
- 阈值来自 `craftpilot.runtime.followup-feedback-threshold`，默认 **1**。达到该条数后恢复。

消息写入和投票写入在提交后检查该调查上处于 `WAITING_FOLLOWUP` 的 Run。

超时恢复由定时扫描器触发。扫描器用 `FOR UPDATE SKIP LOCKED` 选取 `wait_until <= clock_timestamp()` 且仍为 `WAITING` 的追问，对应 Run 仍为 `WAITING_FOLLOWUP`，然后按超时原因恢复。扫描器同时处理审批过期，以及阈值已满足但事件检查未完成的 Run。测试可以直接调用扫描，不依赖调度间隔。

系统扫描是 `merchant_id` 条件的例外。`RunWorker` 领取候选 Run、`ExternalRunService` 领取外部 Run、`OutboxDispatcher` 领取待发事件，都在 `FOR UPDATE SKIP LOCKED` 的候选查询里不带 `merchant_id`，因为扫描要跨商家找出到期工作。`OrphanRecovery` 不是扫描器：它只处理已经领取的那一个 Run，查询带 `merchant_id`。追问超时扫描与上述系统扫描一致，候选查询可以不带 `merchant_id`。选中之后的每一次读取和写入仍使用该行上的 `merchant_id`。

`OrphanRecovery` 不得回收处于 `WAITING_FOLLOWUP` 或 `WAITING_APPROVAL` 的 Run。这两种状态不进入领取条件；即使误调用恢复，也直接返回，不改状态、不把预留标为 `UNKNOWN`、不改预算计数。

调查关闭路径（人工关闭和到期推进）对仍在等待的 Run 发起恢复。关闭时若仍在 `WAITING_APPROVAL` 且尚未批准，不发布，按调查关闭恢复，恢复后只根据已有证据作答。

`WAITING_APPROVAL` 不因新反馈或 30 分钟等待超时而恢复。它只在批准、拒绝、审批过期、调查关闭或取消时离开。

## 恢复幂等

新反馈到达、超时、调查关闭可能同时发生，只恢复一次。

每次恢复使用固定命令键，写入 `resume_command`，该表已有唯一约束 `(merchant_id, run_id, command_key)`：

```
followup:{followupId}:resume
```

恢复事务：

1. 按 `merchant_id` 锁定 `agent_run` 行。
2. 若状态不是 `WAITING_FOLLOWUP`，且也不是“审批拒绝 / 过期 / 发布失败 / 未批准即遇调查关闭”所对应的 `WAITING_APPROVAL`，则直接返回。已有同一命令键时返回原命令。
3. 插入 `resume_command`。唯一冲突表示另一次恢复已经写入，本次返回，不再改状态。
4. 插入成功的一方记录 `resume_reason`，把追问标为 `RESUMED` 或对应的结束状态，创建新 Attempt，把 Run 设为 `QUEUED`，并按上一节改写 `execution_deadline`。
5. 后到的恢复看到状态已不是等待态，不再创建 Attempt，也不再改截止时间。

先获得行锁并成功插入命令的原因成为唯一的 `resume_reason`。原因只用于恢复后的上下文说明，不改变“只恢复一次”。

批准发布也必须幂等。批准事务锁定审批行；审批已不是 `PENDING` 时返回现状。发布使用上面的消息幂等键和投票记录，重试不会在群里出现第二条消息或第二个投票。

## 审批被拒后如何继续

拒绝不发布消息或投票，也不把 Run 标为失败。

拒绝事务：

1. 审批变为 `REJECTED`。
2. 追问变为 `REJECTED`，并关闭本 Run 的后续追问。
3. 用命令键 `followup:{followupId}:resume` 做一次恢复。状态从 `WAITING_APPROVAL` 变为 `QUEUED`，创建新 Attempt，释放后的租约保持为空，等待重新领取。
4. 重复拒绝返回当前审批状态，不再恢复第二次。

恢复后的上下文写明：商家拒绝了这次追问，必须根据已有证据直接给出最终答案，不要再次调用 `request_followup`。若模型仍调用该工具，返回工具错误，不创建新审批。之后按现有最终答案校验结束；校验失败、轮次用尽或预算用尽时，按现有失败原因结束。

审批过期与拒绝相同，`resume_reason` 为 `APPROVAL_EXPIRED`，上下文说明审批已过期，直接给出最终答案。

发布失败（发布人不是群成员，或目标版本已不可用）同样关闭追问并恢复一次，上下文说明追问没有发出，直接给出最终答案。

## 恢复后的上下文

领取后的下一轮在原有上下文之后追加一条用户消息。这条消息是运行说明，不是证据，其中的记忆式编号不可引用。新反馈只有在成为 `evidence_ref` 之后，才能通过工具返回的证据 ID 引用。

内容包括：

- 这是追问之后的继续研究。
- 恢复原因：新反馈达到阈值、等待超时、调查关闭、审批被拒、审批过期或发布失败。
- 原问题文本和发布时间。未发布时说明没有发出。
- 明确写出“以下是追问之后的新反馈”，并列出新增证据 ID。没有新增证据时，仍写出这句话，并说明当前没有新增证据 ID。
- 不要再次追问，根据现有证据和新反馈给出最终答案。

`context_snapshot` 记录追问 ID、恢复原因和这些新证据 ID。恢复后的工具列表不含 `request_followup`。

## 取消

暂停期间可以取消。现有取消把 Run 设为 `CANCEL_REQUESTED` 并令 `lease_epoch = lease_epoch + 1`。`WAITING_APPROVAL` 和 `WAITING_FOLLOWUP` 都允许这样取消。

取消同时：

- 将仍为 `PENDING` 的 `FOLLOWUP` 审批标为 `REVOKED`。
- 将未结束的追问标为 `CANCELLED`。
- 之后的批准、拒绝和恢复都看到取消状态，不再发布，也不再把 Run 改回 `QUEUED`。

没有 Worker 持有等待中的 Run。下一次领取看到 `CANCEL_REQUESTED` 后，按现有取消收尾写成 `CANCELLED`。已发布到群里的消息或投票保留，取消不撤回。

已取消的 Run 不能被迟到的审批重新启动。现有审批决定已经拒绝 `CANCEL_REQUESTED` 和 `CANCELLED`。

## 状态机

现有转移继续有效。下面只列出追问新增或因此改道的转移。

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> RUNNING: 领取，epoch 加 1
    RUNNING --> WAITING_APPROVAL: request_followup 登记，释放租约，epoch 加 1
    WAITING_APPROVAL --> WAITING_FOLLOWUP: 批准并发布成功
    WAITING_APPROVAL --> QUEUED: 拒绝、审批过期、发布失败或未批准时调查关闭；只恢复一次
    WAITING_FOLLOWUP --> QUEUED: 新反馈达到阈值、等待超时或调查关闭；只恢复一次
    QUEUED --> RUNNING: 新 Attempt 领取，epoch 再加 1
    RUNNING --> SUCCEEDED: 最终答案通过校验
    RUNNING --> FAILED: 校验、预算、轮次或截止时间失败
    RUNNING --> FAILED: 截止时间已过，原因 DEADLINE
    WAITING_APPROVAL --> CANCEL_REQUESTED: 取消，epoch 加 1
    WAITING_FOLLOWUP --> CANCEL_REQUESTED: 取消，epoch 加 1
    QUEUED --> CANCEL_REQUESTED: 取消，epoch 加 1
    RUNNING --> CANCEL_REQUESTED: 取消，epoch 加 1
    CANCEL_REQUESTED --> CANCELLED: 领取后收尾取消
    WAITING_FOLLOWUP --> EXPIRED: 恢复时已超过调查收尾上限
    WAITING_APPROVAL --> EXPIRED: 恢复时已超过调查收尾上限
    QUEUED --> EXPIRED: 领取前已超过改写后的截止且调查收尾已结束
    RUNNING --> WAITING_APPROVAL: 仅开关打开且本 Run 仍允许追问
```

转移条件补充：

| 从 | 到 | 条件 |
|---|---|---|
| `RUNNING` | `WAITING_APPROVAL` | 工具参数合法，调查 `ACTIVE` 且未到 `intake_until`，本 Run 尚未发布追问且追问未关闭 |
| `WAITING_APPROVAL` | `WAITING_FOLLOWUP` | 商家批准，调查仍允许发布，发布成功 |
| `WAITING_APPROVAL` | `QUEUED` | 拒绝、过期、发布失败，或批准前调查已关闭 |
| `WAITING_FOLLOWUP` | `QUEUED` | 新反馈数达到配置阈值，或到达 `wait_until`，或调查关闭 |
| `WAITING_APPROVAL`、`WAITING_FOLLOWUP` | `CANCEL_REQUESTED` | 取消请求通过版本检查，且 Run 尚未终态 |
| `WAITING_APPROVAL`、`WAITING_FOLLOWUP` | `EXPIRED` | 决定恢复时，按调查边界封顶后的截止时间已过 |
| `QUEUED` | `RUNNING` | Worker 领取，建立新租约 |

终态仍是 `SUCCEEDED`、`FAILED`、`CANCELLED`、`EXPIRED`。从终态不再进入追问状态。

## 实现时的测试对应

U2-2 使用桩模型，开关打开并固定提示词版本 5：

- 桩模型发出追问，商家批准，群里出现一条消息或一个投票，模拟新反馈后 Run 恢复并给出答案。
- 审批被拒后 Run 继续，不再追问，并给出最终答案。
- 等待超时后恢复。
- 调查关闭后只恢复一次。
- 新反馈、超时、调查关闭同时触发时只恢复一次，Attempt 只增加一次。
- 暂停期间取消后变为 `CANCELLED`，迟到的批准不能重新启动。
- 开关默认关闭时，工具列表不含 `request_followup`。
- 回复追问消息后生成证据，恢复后的 `evidence_search` 能检索到该证据。
- 暂停前后账本一致，且没有悬空的 `HELD` 预留。
- 调查不在收集窗口内，或剩余收集时间小于等待时长时，工具列表不含 `request_followup`。
- 审批被拒或已经追问过一次后，恢复时的工具列表不含 `request_followup`。
- `OrphanRecovery` 不改变 `WAITING_FOLLOWUP` 和 `WAITING_APPROVAL` 的 Run。
- 超时扫描把到期的 `WAITING_FOLLOWUP` 恢复一次。

迁移数量和版本列表断言在新增迁移后按现有例外更新。

## 本设计中的取舍

- 暂停时释放租约、停止心跳，并立即把 `lease_epoch` 加 1；恢复领取时再加 1。
- 每个 Run 最多发布 1 次追问。
- 新反馈阈值是配置项，默认 1。
- 反馈等待 30 分钟。单次暂停的截止时间顺延上限为 30 分钟，并加回暂停时剩下的执行时间，再以调查的 `intake_until` 或 `closing_deadline_at` 封顶。
- 追问投票使用新种类 `FOLLOWUP`，避免改动偏好和购买意愿统计。
- 批准后直接发布并等待，不要求商家再调用现有的审批 `resume` 接口。

## 已知局限

- 冒烟中追问问题偏泛化（未针对缺失属性），恢复后仍为 HOLD，追问质量待 U6 评估。
- 完整 `clean verify` 中曾偶发 `R5SecurityAcceptanceTest.crossTenantDeniedAndUnauthorizedHitl` 找不到待审批记录。单独连跑 main 与本分支各 10 次均未复现；完整套件失败时日志里有已销毁上下文的 `FollowupScanner` 仍在扫库。扫描器在开关关闭时改为直接返回，并吞掉销毁期的连接异常。
