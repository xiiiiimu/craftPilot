# U5 汇报

分支 `feat/u5-workflow`（[PR #36](https://github.com/xiiiiimu/craftPilot/pull/36)）。设计见 [`docs/architecture/u5-workflow.md`](../../architecture/u5-workflow.md)。

## 验收总览

| 项 | 结果 |
|---|---|
| 平台 pytest | 通过（含 `test_u5_workflow.py`） |
| Java `clean verify` | **347 / 0** `BUILD SUCCESS`（含 `ClosingTriggerPlatformRetryTest` ×3） |
| §8 回归 12×3 | **33 / 36** 正确，相对 U4-5 基线 **35**，Δ=**2** ≤ 3；花费 **$0.0538** ≤ $0.3 → **PASS** |
| §8.1 委派评测 | 只记录，无门槛；见下 |

## 回归（delegation=off, followup=off）

- 产物：`backend/target/eval/u5-regression/`
- 案例：`C01,C02,C06,C07,C11,C12,C16,C17,C21,C22,C26,C27` ×3
- 全部 36 Run `SUCCEEDED`
- 错 3：`C11-r3`、`C12-r1`、`C12-r2`（均预测 HOLD，期望 TRIAL）
- U4-5 同子集基线：35/36（[`baseline-u4-5-12subset.md`](baseline-u4-5-12subset.md)）

## 委派评测（人工案例 D01–D05）

dev v3 中 fixture 声明「≥2 版带图 / 连接器」为 **0**，故用人工集 `delegation-cases-u5.json`（`research-cases-v5.json`）。

### 开关关闭（对照）

| 指标 | 值 |
|---|---|
| 正确 | **14 / 15** |
| SUCCEEDED | 15 / 15 |
| 花费 | **$0.0169** |
| 平均 e2e | 10.8 s |
| 委派触发 | 0（工具列表无 `delegate_*`） |

产物：`backend/target/eval/u5-delegation-off/`

### 开关打开（修 harness 后）

Harness 修正：D* 工单授权全部 revision；种子 `vision_comparison`；objective 注入合法 UUID；串行路径 `ToolRefused` 写回 `FAILED_FINAL`。

| 指标 | 值 |
|---|---|
| 正确 | **6 / 15** |
| SUCCEEDED | 8 / 15（失败多为 `FINAL_PARSE_FAILED`） |
| 花费 | **$0.0248** |
| 平均 e2e | 14.8 s |
| 委派触发率 | **14 / 15**（93%） |
| `delegate_vision` 工具成功 | **14 / 14** |
| 子 Agent（`HANDOFF_SUCCEEDED`） | **14 / 14** |
| 单 Run 花费均 | $0.00165（关：$0.00113） |

产物：`backend/target/eval/u5-delegation/`

说明：评测资产非真实图片；`vision_get_comparison` 对种子 comparison 可读，子循环仍计父 Run 账本。正确率下降主要来自委派打开后最终答案解析 / 证据校验变差，**不设通过线**。

## 实现要点

- U5-1～6：平台图 `snapshot → research → join → review → validate/publish`；子 Agent 独立模型循环；`delegation-enabled` / `followup-enabled` 默认关
- 关闭触发：`DEFERRED` + 仅「曾通过订阅检查后平台不可达」可在撤销订阅后重试；无有效订阅 → `NO_ACTIVE_SUBSCRIPTION`（`ClosingTriggerPlatformRetryTest`）
- 迁移：业务 `V22`；平台 alembic `0004`

## D2xx 标签复核（D201 / D203，不改标签）

人工集说明与标注表见 [`d2-labels.md`](d2-labels.md)。对开组常出 HOLD 的 D201、D203 做了复核：

- **文字 + 正确视觉**下，`PRODUCE` 与 `TRIAL` **都说得通**（视觉关闭主缺陷；购买 6:5 / 6:6 与残留顾虑支持试产）。
- **不改标签**：期望仍为 `PRODUCE`，acceptable 仍为 `PRODUCE|TRIAL`。HOLD 计错、TRIAL 计对；开组 HOLD 记为模型偏保守，非标注错误。

## 本地产物

根目录 `u5-*.txt` 与 `backend/target/eval/u5-*` 为本地评测产物，未入库。
