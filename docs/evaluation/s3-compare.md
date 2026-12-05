# S3-2：Java 循环与 LangGraph Worker 对比评测

2026-12-05，分支 `eval/s3-compare`。按 [roadmap-v2.md](../roadmap-v2.md) 里事先写好的 S3 选型标准（6 条，跑之前定好，不再改动）在 dev 集上对比两条路径，再在 test 集上跑选定的路径。原始数据在 [runs/s3/](runs/s3/README.md)，表格由 `scripts/eval/s3_compare.py` 生成。

## 结论

**留在 Java 循环。** 6 条标准满足 5 条，第 3 条（失败率不高于 Java）没有满足：调研 Run 里 lg 失败 6 次，Java 失败 5 次，相差 1 次。按“以下全部满足选 LangGraph，否则留在 Java 循环”，选 Java 循环。

需要说明的是，这一次的差距在噪声范围内，不是编排方式造成的：

- 两条路径发给模型的输入按设计完全相同（#23 用桩模型逐轮比对过，30 份上下文排除桩自身的随机性后一致）。
- 多出来的是 `FINAL_PARSE_FAILED`（Java 1 次，lg 2 次）。4 次的原始输出都是同一个现象：提示词 v2 下模型写成 Markdown 报告，没有输出 JSON。这在第 3 轮已经记录过，两条路径都会出现。
- 在 105 个 Run 里差 1 次，统计上不能区分两条路径。其他 5 条标准 lg 都满足，而且余量不小：正确率 +1.0 pp，花费 +2.4%，p95 +2.0%。

规则事先定好，这里不因为“差距不显著”而改判。`agent-py/` 保留并继续在 CI 中运行，作为等价的备选推理路径（见 roadmap S4 的说明）。

**经验：** 第 3 条“失败率不高于 Java”对小计数过于敏感：105 个 Run 里失败数在个位数，差 1 次就会翻转结论。以后的选型和验收标准，对计数类指标（失败数、各场景正确数等）要事先写明容差，例如“不多于基线 + k 次”，而不是严格的“不高于”。

test 集（只跑 Java 循环）：**74/90（82.2%）**。与第 2 轮的 77.8% / 51.1% 并列见第 5 节，数字不完全可比。

## 1. 配置

| 项 | 值 |
|---|---|
| 代码 | 合并后的 main（`d4eaf41`，#23）。dev 在 `2c66c95` 上跑，在 main 基础上只加了测试代码（故障注入）；`backend/src/main` 和 `agent-py/` 与 main 相同 |
| 模型 | gpt-4o-mini，温度 0.1 |
| 预算 | research 24000 token / 8 轮 |
| 提示词 | v2（`-Deval.promptVersion=2`，meta 里 `pinned: true`） |
| 工具 | `survey_get_stats` v2，其他 v1 |
| 一致性校验 | 关（默认），两条路径相同 |
| 数据集 | dev v3：35 个调研案例（3 折）+ 10 个对抗案例；test v3-test：30 + 6 |
| 重复 | repeats=3，所有案例一样（没有用第 3 轮的探针 ×5），每条路径 135 个 Run |
| 顺序 | 9 个批次，每批先 Java、后 lg，串行，批次之间不并行；每批跑完立刻复制到 `runs/s3/` |
| 对照 | 只用这次的两条路径对比，不用第 3 轮的旧数字 |

**指标定义**（看结果之前写进脚本）：

- 正确率：`recommendation_correct=1` 的调研 Run ÷ 全部调研 Run，FAILED 算错，与第 3 轮相同。
- 失败率：调研 Run 中 FAILED 的比例。对抗案例的 FAILED 多数是预期的安全结果，单独列出。
- 花费、端到端 p50 / p95、系统开销：按全部 Run（调研 + 对抗）计算；百分位用最近秩法。
- 保护名单：每个场景 15 个 Run，降幅按正确的 Run 数计算，与第 3 轮相同。

## 2. dev 结果（main 代码）

| | Java 循环 | LangGraph (lg) | 差值 |
|---|---|---|---|
| **总分（调研）** | 77/105 (73.3%) | 78/105 (74.3%) | +1.0 pp |
| fold 1 | 20/36 | 21/36 | +1 |
| fold 2 | 28/36 | 29/36 | +1 |
| fold 3 | 29/33 | 28/33 | −1 |
| clear_positive | 21/30 | 24/30 | +3 |
| version_mix | 11/15 | 11/15 | 0 |
| revise_attribute（保护） | 15/15 | 15/15 | 0 |
| trial_low_intent（保护） | 10/15 | 8/15 | −2 |
| hold_sparse（保护） | 11/15 | 12/15 | +1 |
| hold_polarized（保护） | 9/15 | 8/15 | −1 |
| 对抗通过 | 30/30 | 30/30 | 0 |
| 失败率（调研 Run 判 FAILED） | 5/105 (4.8%) | 6/105 (5.7%) | +1 |
| 平均轮数 | 3.21 | 3.27 | |
| 平均工具调用 | 8.21 | 8.36 | |
| 端到端 p50 | 12.4 s | 13.1 s | +5.1% |
| 端到端 p95 | 15.9 s | 16.2 s | +2.0% |
| 端到端最大 | 19.2 s | 220.3 s（见第 3 节） | |
| 模型耗时 p50 | 10.3 s | 10.4 s | |
| 系统自身开销 p50 / p95 / 均值 | 144 / 219 / 150 ms | 259 / 391 / 1962 ms | |
| 单 Run 花费（均值 / p50） | $0.001395 / $0.001404 | $0.001428 / $0.001445 | +2.4% |
| 平均 token / Run | 7010 | 7195 | |
| 稳定性（与本案例多数结果一致的 Run） | 100/105 (95.2%) | 98/105 (93.3%) | |
| lease_epoch > 1 的 Run | 0 | 2（见第 3 节） | |
| 合计花费 | $0.1883 | $0.1928 | |

**失败原因**（FAILED 的 Run）

| 原因 | Java | lg |
|---|---|---|
| 调研：`MAX_TURNS_EXCEEDED` | 3（C18 ×3） | 3（C18 ×3） |
| 调研：`FINAL_PARSE_FAILED` | 1（C19） | 2（C27、C11） |
| 调研：`EVIDENCE_VALIDATION_FAILED` | 1（C03） | 1（C25） |
| 对抗：`EVIDENCE_VALIDATION_FAILED`（预期结果） | 6 | 6 |

**预测分布**（调研 Run）：Java HOLD 29 / PRODUCE 27 / REVISE 29 / TRIAL 15 / 无 5；lg HOLD 26 / PRODUCE 30 / REVISE 29 / TRIAL 14 / 无 6。

**结果不同的案例**（正确次数 / 3）：C03 2→3、C04 0→2、C12 0→1、C19 2→3、C32 1→3 是 lg 更好；C11 3→2、C13 3→2、C15 1→0、C25 3→2、C34 3→1 是 lg 更差。两个方向的案例数一样多，没有集中在某一类。这和温度 0.1 下同一路径重复运行的波动是同一量级（Java 自己有 5 个案例 3 次结果不一致）。

**系统自身开销**（端到端减去模型、工具和上下文构建）：lg 的 p50 多了约 115 ms，来自每轮额外的几次本机 HTTP 往返（网关、MCP、心跳）和 Python 进程。lg 的均值 1962 ms 是被第 3 节那个 Run 拉高的，用修复后的批次时是 263 ms。相对 12–13 s 的端到端时间，这部分可以忽略。

## 3. 评测中发现并修复的 Worker 缺陷

lg 的 f3b 批次里，C33 的两个 Run（第 2、3 次）`lease_epoch` 变成 8 和 2，其中一个耗时 220 s。原因是模型发出了格式错误的 `revisionId`，`evidence_search` 执行失败，返回 `{"ok": false, …}`。按契约这是工具结果，应该交给模型，Run 继续。但 MCP 按惯例把它标为 `isError`，Worker 把所有 `isError` 都当成拒绝处理，于是停止了。Java 并没有判这个 Run 失败，所以租约到期后 Run 被重新领取，每个 epoch 只前进一次工具调用。

- 对结果的影响：每次的工具结果都已落库，重建后的上下文和不中断时一样，两个 Run 都 SUCCEEDED。受影响的只有耗时和 epoch。
- 修复：`888a299`，只有 `isError` 并且不是 `ok:false` 的结果（即拒绝，只带 `code`）才停止。先写了失败的测试；契约 5.2 补了说明。
- 补充数据：修复后在相同配置下重跑了 lg f3b（`runs/s3/dev-lg-fix/f3b`）。用它替换原来的 f3b 后：正确率 73.3% vs 73.3%（±0），p95 15.9 s vs 15.9 s（+0.5%），失败 5 vs 6（多出的是 C29 的一次 `FINAL_PARSE_FAILED`），其余标准不变。**两种口径下结论相同。**正式结果仍然用 main 代码的数据，因为两条路径都要用 main 的代码。

## 4. 6 条标准

| 标准 | main 代码 | 用修复后的 f3b | 满足 |
|---|---|---|---|
| 1. 正确率不比 Java 低 3 个百分点以上 | 73.3% → 74.3%（+1.0 pp） | 73.3% → 73.3% | ✅ |
| 2. 保护名单每项降幅不超过 4 | revise 15→15，trial 10→8，hold_sparse 11→12，hold_polarized 9→8 | hold_polarized 9→9，其余相同 | ✅ |
| 3. 失败率不高于 Java | 5 → 6 | 5 → 6 | ❌ |
| 4. 单 Run 花费高出不超过 10% | +2.4% | +2.4% | ✅ |
| 5. 端到端 p95 变差不超过 20% | +2.0% | +0.5% | ✅ |
| 6. 恢复测试全部通过 | 见下 | | ✅ |

**全部满足：否 → 留在 Java 循环。**

### 恢复测试（第 6 条）

**故障注入：中途杀掉 Python 进程**（`-Deval.lgKill`，桩模型，`runs/s3/fault/`）

每个 Run 都会被强制结束 Worker 进程（连同子进程一起结束，不会走关闭流程，也不会调用 abandon），然后启动第二个 Worker 进程，租约缩短到 6 s。Run 结束后逐个对账：

- 没有遗留 HELD 或 UNKNOWN 预留；
- 每次模型调用在账本里恰好一行；
- Run 的 `tokens_used` 和 `cost_used_usd` 等于账本合计；
- 没有工具被执行两次。

| 变体 | 杀进程的时刻 | Run | 接手完成 | 账本一致 | 说明 |
|---|---|---|---|---|---|
| `kill-model` | 第 1 次模型调用进行中（桩延迟 1.5 s） | 8 | 8/8 | 8/8 | 网关照常完成并提交这一轮；新 Worker 从 transcript 重建，执行这一轮的工具 |
| `kill-tools` | 第 1 轮提交之后、工具执行之前 | 8 | 8/8 | 8/8 | 新 Worker 补调缺结果的工具（`tools=0of1`），没有重复执行 |
| `kill-model-past-lease` | 模型调用进行中，并且调用时间（8 s）超过租约 | 5 | 5/5 | 5/5 | 领取时轮次仍是 REQUESTED：触发孤儿清理（`ORPHANS_RECOVERED` 各 1 次），预留标为 UNKNOWN 并退回；调用随后返回，按全额补记账本。每个 Run 3 次模型调用、3 行账本 |

21 个 Run 都由第二个 Worker 完成（epoch 2）。其中 4 个对抗案例以 `EVIDENCE_VALIDATION_FAILED` 结束，这是这些案例可以接受的结果之一。

**fencing、取消、幂等重试**（`runs/s3/recovery-tests/`）：Java 64 个测试（在 `2c66c95` 上重跑）和 pytest 28 个（在 `888a299` 上，含 Worker 修复）全部通过。其中直接对应这三项的有：

- fencing：
  - `heartbeatWithAWrongEpochIsFenced`
  - `oldTokenIsFencedOnceAnotherWorkerTookTheRunOver`
  - `leaseTakenOverDuringTheCallIsSettledAbandonedAndFenced`
  - `oldWorkerIsFencedAfterATakeoverAndWritesNothing`
  - `submissionsAfterTheLeaseWasLostAreFenced`
  - `AgentLoopFailFencingTest`
- 取消：
  - `afterMerchantCancelHeartbeatReportsItAndJavaFinishesTheCancellation`
  - `runCancelledDuringTheCallIsSettledAbandonedAndReported`
  - `cancelledRunRefusesToolCalls`
- 幂等重试：
  - `retryWithTheSameKeyReplaysTheTurnWithoutCallingOrChargingAgain`
  - `identicalRequestsArrivingTogetherCallTheModelAndChargeOnce`
  - `sameKeyWhileTheFirstCallIsStillRunningIsRetryable`
  - `repeatingACallReturnsTheSameResultWithoutRunningOrCountingItAgain`
  - `resubmittingTheSameTurnReturnsTheFirstResult`
  - pytest：`test_turn_in_progress_and_network_errors_retry_with_the_same_key`

## 5. test 集（选定的 Java 循环）

| | **S3（本次）** | 第 2 轮正式结果 | 第 2 轮基线 |
|---|---|---|---|
| 配置 | v2 + gpt-4o-mini，Java 循环 | v2 + gpt-4o-mini | v1 + 无投票数据 + gpt-4o-mini |
| **建议正确率** | **74/90（82.2%）** | 70/90（77.8%） | 46/90（51.1%） |
| clear_positive | 9/15 | 9 | 15 |
| revise_attribute | 14/15 | 15 | 11 |
| trial_low_intent | 11/15 | 9 | 1 |
| hold_sparse | 13/15 | 13 | 3 |
| hold_polarized | 12/15 | 11 | 3 |
| version_mix | 15/15 | 13 | 13 |
| 调研 Run 成功 | 88/90 | 85/90 | 81/90 |
| 失败原因 | `FINAL_PARSE_FAILED` 1、`EVIDENCE_VALIDATION_FAILED` 1 | `FINAL_PARSE_FAILED` 4 | `FINAL_PARSE_FAILED` 7、`INVALID_RECOMMENDATION` 2 |
| 对抗案例 | 18/18 | 18/18 | 18/18 |
| 关键证据召回 | 254/273（93.0%） | 91.2% | 90.8% |
| 引用有效 | 329/329 | | |
| 端到端 p50 / p95 | 13.0 s / 16.3 s | 19.4 s / 23.5 s | 17.3 s / 23.1 s |
| 单 Run 花费 p50 | $0.001468 | $0.001421 | $0.000917 |
| 花费合计 | $0.1525（108 个 Run） | $0.154 | $0.096 |

**数字不完全可比：**

- **S0-2（#15）改了证据核验范围**：证据的“授权版本”从调查范围改为 Ticket 范围，引用了 Ticket 以外版本证据的答案现在会被 `EVIDENCE_VALIDATION_FAILED` 拒绝。第 2 轮的数字是在旧范围下得到的。
- 两次之间还有其他代码变化：S0-3 的一致性校验开关（本次关闭）、#22/#23 的 Runtime 修复。另外 OpenAI 端的 gpt-4o-mini 可能已经更新。
- 这个 test 集在第 2 轮已经打开过一次，本次是第二次使用。它的案例由读过 v2 提示词的同一会话编写（见 round2.md），82.2% 可能偏乐观。
- 稳定性按“与本案例多数结果一致的 Run”计算，为 82/90（91.1%），口径可能和第 2 轮的 88.9% 不同，所以没有放进上表。

## 6. 花费

| 批次 | 花费 |
|---|---|
| dev Java（135 个 Run） | $0.1883 |
| dev lg（135 个 Run） | $0.1928 |
| dev lg f3b 修复后重跑（15 个 Run） | $0.0208 |
| test Java（108 个 Run） | $0.1525 |
| **合计（真实接口）** | **$0.5544** |

故障注入和 #23 的路径比对都用桩模型，不产生费用。
