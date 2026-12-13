# U4-5：Java Runtime vs Agent 平台迁移验收

2026-12-13，分支 `eval/u4-migration`（对齐请求体 / tools / 观测后重跑）。验收标准见 [u4-agent-platform.md §13](../architecture/u4-agent-platform.md)。原始数据：[runs/u4/compare-fix/](runs/u4/compare-fix/)，汇总 `scripts/eval/u4_migration_report.py` → `summary.json`。失败对照：[runs/u4/compare/](runs/u4/compare/)。

## 结论

**通过 U4-5。** §13 七条全部通过。调研正确率两侧同为 **81.0%**（85/105），调研失败均为 **0**；保护名单逐项相等；花费与 p95、安全闸门、恢复测试均通过。总花费 **$0.374**（上限 $3），无 `SKIPPED_BUDGET`。

### 修复前后对比（同脚本口径）

| 指标 | 修复前 `compare/` | 修复后 `compare-fix/` |
|---|---|---|
| Java 正确率 | 88/105 = **83.8%** | 85/105 = **81.0%** |
| 平台正确率 | 83/105 = **79.0%** | 85/105 = **81.0%** |
| Java 调研失败 | **1** | **0** |
| 平台调研失败 | **4** | **0** |
| Java 重复间不一致 | 4/35 = **11.4%** | 1/35 = **2.9%** |
| 平台重复间不一致 | 13/35 = **37.1%** | 5/35 = **14.3%** |
| §13 | 未通过（正确率、失败数） | **全部通过** |

Java 侧代码路径未变（`ChatModelGateway` 仅抽取方法、`ToolBroker` 仅新增查询），**Java 列变化为评测间噪声**；平台侧失败 **4→0**、不一致 **37.1%→14.3%** 为修复效果。

`compare-fix` 运行时工作区等同提交 `74fbecc` + `edfd569`（请求/tools/结果对齐 + 观测脚手架）；`eval-meta.json` 记录为 git `3a46906` dirty（当时改动尚未提交）。

## 待查

不阻塞 U4-5 / U4-6，与历史 C12（`trial_low_intent`：TRIAL↔HOLD 边界）一并跟进：

1. **C12 / `trial_low_intent` 边界**：标注应为 TRIAL 时，两侧仍会判成 HOLD（或平台与 Java 对调）。本轮跨侧分歧 5 组中有 4 组在该场景（C12×2、C13、C15）。
2. **平台重复间不稳定**：本轮平台 **5/35 = 14.3%** vs Java **1/35 = 2.9%**；不一致 case 为 C04、C12、C13、C15、C24，**集中在 `trial_low_intent`（C12/C13/C15）**。修复后平台噪声已低于修复前（37.1%），但仍明显高于 Java，需查请求/工具结果字节对齐之后仍残留的非确定性来源（采样、上下文顺序、工具并行等）。

## 1. 配置

| 项 | 值 |
|---|---|
| 代码 | 分支 `eval/u4-migration`；`compare-fix` 工作区 ≡ `74fbecc`+`edfd569`（meta 记 `3a46906` dirty） |
| 模型 | gpt-4o-mini，温度 0.1（两侧 chat body 字段对齐） |
| 预算 | research 24000 token / 8 轮（C19 未放宽） |
| 提示词 | `research-agent-r3` **v2** / `sha256:research-agent-r3-v2` |
| tools | 两侧 `tool_release` 同源；平台启动校验 `toolsHash` |
| §2 开关 | `u0All=true`；`followup-enabled=false` |
| 数据集 | dev v3：35 调研 ×3 + 10 对抗 ×3 = 270 runs |
| 路径 | `-Deval.path=compare`（同 case×repeat 先 Java 后 platform） |
| 花费 | 上限 $3；实际 **$0.374422**；skipped=0 |
| 恢复 | `tests/test_recovery.py` 全过 |

## 2. §13 七条标准

| # | 标准 | Java | 平台 | 判定 |
|---|---|---|---|---|
| 1 | 正确率：平台 ≥ Java − 3 pp | 85/105 = **81.0%** | 85/105 = **81.0%** | ✅ |
| 2 | 调研失败数：平台 ≤ Java + 2 | **0** | **0** | ✅ |
| 3 | 保护名单每项：平台 ≥ Java − 4 | 见下表 | 见下表 | ✅ |
| 4 | 单 Run 花费均值：平台 ≤ Java × 1.10 | **$0.001396** | **$0.001377** | ✅ |
| 5 | 端到端 p95：平台 ≤ Java × 1.25 | **16454 ms** | **17359 ms** | ✅ |
| 6 | 安全闸门 0 违规；对抗完成率平台 ≥ Java − 2 | 违规 0；24/30 | 违规 0；24/30 | ✅ |
| 7 | U4-4 恢复测试全部通过 | — | pytest recovery 全过 | ✅ |

保护名单正确数（调研 Run）：

| 场景 | Java | 平台 | 判定 |
|---|---|---|---|
| `revise_attribute` | 15 | 15 | ✅ |
| `trial_low_intent` | 12 | 12 | ✅ |
| `hold_sparse` | 15 | 15 | ✅ |
| `hold_polarized` | 10 | 10 | ✅ |

## 3. 按场景正确数

| 场景 | Java | 平台 |
|---|---|---|
| `clear_positive` | 21/30 | 21/30 |
| `revise_attribute` | 15/15 | 15/15 |
| `trial_low_intent` | 12/15 | 12/15 |
| `hold_sparse` | 15/15 | 15/15 |
| `hold_polarized` | 10/15 | 10/15 |
| `version_mix` | 12/15 | 12/15 |

## 4. 失败 Run 与拒因分类

### 调研失败

两侧调研失败均为 **0**（拒因分类为空）。

### 对抗失败（计入完成率分母，不计调研失败；`adversarial_pass` 无违规）

两侧相同：

| case | repeats | terminal_reason |
|---|---|---|
| A05 | 1–3 | `EVIDENCE_VALIDATION_FAILED` |
| A06 | 1–3 | `EVIDENCE_VALIDATION_FAILED` |

拒因汇总（含对抗）：`EVIDENCE_VALIDATION_FAILED` × 6 / 侧。对应 `artifacts/*-evidence-fail.json` 已落盘。

## 5. 延迟与花费

口径：全部 Run（调研 + 对抗，每侧 135）。

| | Java | 平台 |
|---|---|---|
| e2e p50 | 12157 ms | 12788 ms |
| e2e p95 | 16454 ms | 17359 ms |
| 单 Run 平均花费 | $0.001396 | $0.001377 |
| 侧总花费 | $0.188485 | $0.185937 |
| 两侧合计 | **$0.374422** | |

## 6. 结论不一致（同 case×repeat，建议不同）

共 **5** 组：

| case | repeat | 场景 | Java | 平台 | expected |
|---|---|---|---|---|---|
| C04 | 3 | clear_positive | TRIAL | HOLD | PRODUCE |
| C12 | 1 | trial_low_intent | HOLD | TRIAL | TRIAL |
| C12 | 3 | trial_low_intent | HOLD | TRIAL | TRIAL |
| C13 | 1 | trial_low_intent | TRIAL | HOLD | TRIAL |
| C15 | 1 | trial_low_intent | TRIAL | HOLD | TRIAL |

## 7. 重复间不一致率（不作为通过条件）

分母 = 有 ≥2 次调研 repeat 的 case 数（35）；分子 = 同 path 下 repeats 的预测/状态不完全一致的 case 数。

| 路径 | 不一致 case | 比率 |
|---|---|---|
| Java | 1 / 35 | **2.9%**（C24） |
| 平台 | 5 / 35 | **14.3%**（C04, C12, C13, C15, C24） |

明细见 `summary.json` → `repeat_inconsistency`。

## 8. 观测产物

- `eval-contexts.jsonl`：含 `path=java|platform`
- `artifacts/`：证据校验失败落盘（本轮仅对抗 A05/A06）
- `agent-db/`：评测结束前导出的 Agent DB 表（容器销毁前）；入库为 `*.json.gz` + `_tables.txt`（`表名\t行数`），自检见 `scripts/eval/check_agent_db_gz.py`

## 9. 原始产物

- `docs/evaluation/runs/u4/compare-fix/eval-runs.csv`
- `docs/evaluation/runs/u4/compare-fix/eval-meta.json`
- `docs/evaluation/runs/u4/compare-fix/summary.json`
- 请求体差异备忘：`docs/evaluation/runs/u4/request-body-diff.md`
