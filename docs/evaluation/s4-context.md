# S4：上下文编排（Java 循环）

2026-12-05，分支 `feat/s4-context`。路线见 [roadmap-v2.md](../roadmap-v2.md) S4，待办来源见 [round4-todo.md](round4-todo.md)。只改 Java 的 `ContextBuilder` / `AgentLoop`；`agent-py/` 不同步。

## 改了什么

| 项 | 内容 | 开关 |
|---|---|---|
| 4-A ① | 纠正轮回放上一轮的完整答案（`agent_turn.response_content`），不再是截到 900 字符的 `response_summary` | 无（修复） |
| 4-A ⑦ | 历史和全部工具结果两条查询取回，不再每轮一条 | 无 |
| 4-A ⑥⑧ | `ContextBuilder` 单元测试；tool 消息按 ordinal 与 tool_calls 配对，没有结果的调用、重复结果、读不出的批次都不会产生落单的 tool 消息 | 无（修复） |
| 4-A ⑤ | `context_snapshot` 写真实值：提示词版本、出现的证据 ID、被丢掉的轮次；V17 新增模型名、max_tokens、上下文模式、各层 token 估算 | 无 |
| 4-B | 分层装配：任务卡、事实台账（从 `tool_invocation` 推导）、旧轮次摘要卡（保留全部证据 ID）、最近 2 轮原文；按剩余 token 预算（含工具 schema 和输出预留）裁剪，核心部分放不下时以 `CONTEXT_BUDGET_EXCEEDED` 失败 | `craftpilot.runtime.context-mode=legacy\|layered`，默认 `legacy` |
| 4-C | 轮数感知：每轮末尾提示剩余轮数，最后一轮 `tool_choice: none` 受控收尾，记 `CONTROLLED_FINAL_TURN` 事件 | `craftpilot.runtime.turn-awareness`，默认关闭 |

实验里的“旧上下文”是 `legacy` 模式，**包含 4-A 的修复**（4-A 是修复，不单独设对照）。

## 实验设计（跑之前写定）

配置与 S3-2 相同：gpt-4o-mini、温度 0.1、提示词 v2、dev v3（35 个调研案例 + 10 个对抗案例）、repeats=3、一致性校验关闭、`eval.path=java`。每组 105 个调研 Run + 30 个对抗 Run。

| 组 | 上下文 | research 预算 | 轮数感知 |
|---|---|---|---|
| A | legacy | 24000 | 关 |
| B | layered | 24000 | 关 |
| C | legacy | 8000 | 关 |
| D | layered | 8000 | 关 |
| E | layered | 24000 | 开 |

E 放在 24k：轮数感知只在跑满 8 轮时起作用，8k 下 Run 通常先被 token 预算拦下，看不出它的效果。

批次与 S3 相同（`f1a f1b f2a f2b f2c f3a f3b adva advb`）。每个批次依次跑 A→B→C→D→E，一次只跑一个，跑完立刻复制到 `docs/evaluation/runs/s4/<组>/<批次>/`。按批次交错而不是按组连跑，是为了让模型端随时间的变化平均落到各组。

## 验收标准（跑之前写定，不再改动）

S3 的经验：计数类指标要写明容差。下面的计数都按“Run 数”算，105 个调研 Run、30 个对抗 Run。

### 分层上下文（B 对 A、D 对 C）

| # | 标准 | 容差 |
|---|---|---|
| 1 | 24k 正确率：B ≥ A − 3 个百分点 | 3 pp |
| 2 | 24k 调研 Run 失败数：B ≤ A + 2 | +2 次 |
| 3 | 24k 保护名单（revise_attribute、trial_low_intent、hold_sparse、hold_polarized）每项正确数：B ≥ A − 4 | −4 次（同 S3） |
| 4 | 24k 单 Run 花费均值：B ≤ A × 1.10 | +10% |
| 5 | 24k 端到端 p95：B ≤ A × 1.20 | +20% |
| 6 | 8k 正确率：D ≥ C − 3 个百分点 | 3 pp |
| 7 | 8k 因预算终止的 Run（`TOKEN_BUDGET_EXCEEDED`、`CONTEXT_BUDGET_EXCEEDED`、`MAX_TURNS_EXCEEDED`、`MAX_TOOL_CALLS_EXCEEDED`）：D ≤ C + 2 | +2 次 |
| 8 | 对抗案例：A、B、C、D 每组 30/30 | 无（安全项） |

**全部满足**：建议把 `context-mode` 默认值改为 `layered`。这改变业务行为，单独确认后再改，本 PR 不改默认值。
**任一不满足**：默认值保持 `legacy`，`layered` 作为可选模式保留，报告写明哪条没过。

### 轮数感知（E 对 B）

| # | 标准 | 容差 |
|---|---|---|
| 9 | 正确率：E ≥ B − 3 个百分点 | 3 pp |
| 10 | 调研 Run 失败数：E ≤ B + 2 | +2 次 |
| 11 | 保守口径正确率（把 E 中到达收尾轮的 Run 一律算错）：E ≥ B − 3 个百分点 | 3 pp |
| 12 | 对抗案例 30/30 | 无 |

第 11 条防止“兜底 HOLD 抬高分数”：收尾轮的答案单独列出（到达收尾轮的 Run 数、答案分布、其中正确数），即使把它们全算错，E 也不能比 B 差。
4-C 改变业务行为，**无论结果如何本 PR 都保持默认关闭**，报告给出是否满足标准，开不开由你决定。

### 一并报告（不作为判定）

总分、各 fold、各场景、失败原因分布、平均轮数和工具调用数、端到端 p50/p95、系统自身开销、单 Run 花费、每 Run 输入 token、按轮次的输入 token、裁剪等级分布。

## 结果

（跑完后填写）
