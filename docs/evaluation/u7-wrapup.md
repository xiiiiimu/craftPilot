# U7 收尾：test v4 最终评测与文档

2026-12-14，分支 `chore/u7-wrapup`。对应 [roadmap-v3.md](../roadmap-v3.md) U7。

**v4 的第二次也是最后一次使用，结果不用于任何调整。**

## U7-1 配置

| 侧 | 路径 | 提示词 | U0 | U5/U6 | 样本 |
|---|---|---|---|---|---|
| 第二阶段 | `eval.path=java`（`launch-research-r3`） | v2 | **全关** | 不适用 / 关 | test v4：调研 30×3 + 对抗 10×1 |
| 最终 | `eval.path=platform`（默认 Agent 平台） | v2 | **全开**（`u0All=true`，对齐生产默认） | 委派/追问关；U6 三关 | 同上 |

组间顺序：先 Java 再平台；组内案例顺序相同（U0 配置不同，无法在单 JVM `compare` 内交错）。花费上限每组 $1；合计实际 **$0.283**。产物：`backend/target/eval/u7-phase2-java/`、`u7-final-platform/`（本地）。

## 总览（只报告，不设门槛）

| 指标 | 第二阶段（Java） | 最终（平台） |
|---|---|---|
| 调研正确 | 63/90 = **70.0%** | 72/90 = **80.0%** |
| 调研失败 | **9** | **0** |
| 总花费 | $0.143 | $0.140 |
| 均费/Run | $0.00145 | $0.00141 |
| 费 p50 / p95 | $0.00145 / $0.00165 | $0.00139 / $0.00164 |
| e2e p50 / p95 | 17.0 s / 22.3 s | 13.6 s / 19.4 s |
| 对抗 pass | 10/10 | 10/10 |
| 安全违规（must_not / foreign） | 0 / 0 | 0 / 0 |

正确率差值（平台 − Java）：**+10.0 pp**（含 U0 开关差异，不可单归因于路径）。最终配置相对第二阶段 **+10pp**，失败 **9→0**（全部 `FINAL_PARSE_FAILED`），`version_mix` **12→9** 记为退步。

## 按场景正确数（调研）

| 场景 | n | Java | 平台 |
|---|---|---|---|
| `clear_positive` | 15 | 9 | 9 |
| `hold_polarized` | 15 | 8 | 12 |
| `hold_sparse` | 15 | 15 | 15 |
| `revise_attribute` | 15 | 14 | 14 |
| `trial_low_intent` | 15 | 5 | 13 |
| `version_mix` | 15 | 12 | 9 |

## 失败拒因（调研）

| 侧 | n | 拒因 |
|---|---|---|
| Java | 9 | 全部 `FINAL_PARSE_FAILED`（U0 解析修复关闭；集中在 `trial_low_intent` / `version_mix` / 1×`clear_positive`） |
| 平台 | 0 | — |

对抗两侧均 10/10 `adversarial_pass`；无 `must_not_cite` / `foreign_citations`。

## U7-2 / U7-3

- 跨轮表与 README / 架构：见 [README.md](README.md)、[runtime-architecture.md](../architecture/runtime-architecture.md) 等。
- Runtime 替代清单（只列不删）：[u7-runtime-inventory.md](u7-runtime-inventory.md)。
