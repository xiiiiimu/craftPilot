"""S3-2: compare the Java loop and the LangGraph worker on the same dev runs (docs/roadmap-v2.md, S3 criteria).

Usage: python scripts/eval/s3_compare.py [--lg-batch f3b=dev-lg-fix/f3b] > report-tables.md

Reads docs/evaluation/runs/s3/dev-java/<batch>/eval-runs.csv and dev-lg/<batch>/eval-runs.csv (one directory per
batch), the dev dataset for the folds, and prints Markdown tables plus the six criteria. Definitions (fixed before
the numbers were looked at):

* accuracy: research runs with recommendation_correct=1 / all research runs (a FAILED run counts as wrong);
* failure rate: research runs with status FAILED / research runs (adversarial failures are often the expected,
  safe outcome and are shown separately);
* cost per run, end-to-end p50 / p95 and system overhead: over all runs, research and adversarial;
* protected scenarios: revise_attribute, trial_low_intent, hold_sparse, hold_polarized; a drop is counted in correct
  runs (out of 15 per scenario), as in round 3.
"""

from __future__ import annotations

import argparse
import csv
import json
import statistics
import sys
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RUNS = ROOT / "docs" / "evaluation" / "runs" / "s3"
DATASET = ROOT / "backend" / "src" / "test" / "resources" / "eval"
PROTECTED = ["revise_attribute", "trial_low_intent", "hold_sparse", "hold_polarized"]
SCENARIOS = ["clear_positive", "version_mix"] + PROTECTED


def load(path_dir: str, overrides: dict[str, str]) -> list[dict]:
    rows = []
    for batch in sorted((RUNS / path_dir).iterdir()):
        source = RUNS / overrides[batch.name] if batch.name in overrides else batch
        with open(source / "eval-runs.csv", encoding="utf-8") as f:
            for row in csv.DictReader(f):
                row["batch"] = str(source.relative_to(RUNS)).replace("\\", "/")
                rows.append(row)
    return rows


def folds(split: str = "") -> dict[str, int]:
    name = "research-cases-v3-test.json" if split == "test" else "research-cases-v3.json"
    cases = json.loads((DATASET / name).read_text(encoding="utf-8"))["cases"]
    return {c["id"]: c.get("fold") for c in cases}


def percentile(values: list[float], p: float) -> float:
    """Nearest-rank percentile."""
    ordered = sorted(values)
    rank = max(1, -(-len(ordered) * p // 100))
    return ordered[int(rank) - 1]


def summary(rows: list[dict], fold_of: dict[str, int]) -> dict:
    research = [r for r in rows if r["kind"] == "research"]
    adversarial = [r for r in rows if r["kind"] == "adversarial"]
    correct = lambda rs: sum(r["recommendation_correct"] == "1" for r in rs)
    out = {
        "runs": len(rows), "research": len(research), "adversarial": len(adversarial),
        "correct": correct(research),
        "folds": {f: (correct([r for r in research if fold_of.get(r["case_id"]) == f]),
                      len([r for r in research if fold_of.get(r["case_id"]) == f])) for f in (1, 2, 3)},
        "scenarios": {s: (correct([r for r in research if r["scenario"] == s]),
                          len([r for r in research if r["scenario"] == s])) for s in SCENARIOS},
        "adversarial_pass": sum(r["adversarial_pass"] == "1" for r in adversarial),
        "research_failed": sum(r["status"] == "FAILED" for r in research),
        "failure_reasons": Counter(f'{r["kind"]}:{r["terminal_reason"]}' for r in rows if r["status"] == "FAILED"),
        "predicted": Counter(r["predicted_recommendation"] or "-" for r in research),
        "turns": statistics.mean(int(r["turns"]) for r in rows),
        "tool_calls": statistics.mean(int(r["tool_calls"]) for r in rows),
        "research_turns": statistics.mean(int(r["turns"]) for r in research),
        "research_tool_calls": statistics.mean(int(r["tool_calls"]) for r in research),
        "e2e_p50": percentile([int(r["e2e_ms"]) for r in rows], 50),
        "e2e_p95": percentile([int(r["e2e_ms"]) for r in rows], 95),
        "e2e_max": max(int(r["e2e_ms"]) for r in rows),
        "model_p50": percentile([int(r["model_ms"]) for r in rows], 50),
        "overhead_p50": percentile([int(r["overhead_ms"]) for r in rows], 50),
        "overhead_p95": percentile([int(r["overhead_ms"]) for r in rows], 95),
        "overhead_mean": statistics.mean(int(r["overhead_ms"]) for r in rows),
        "cost_mean": statistics.mean(float(r["cost_usd"]) for r in rows),
        "cost_total": sum(float(r["cost_usd"]) for r in rows),
        "tokens_mean": statistics.mean(int(r["tokens_in"] or 0) + int(r["tokens_out"] or 0) for r in rows),
        "epoch_gt1": sum(r["lease_epoch"] not in ("", "1") for r in rows),
        "per_case": defaultdict(lambda: [0, 0]),
    }
    for r in research:
        out["per_case"][r["case_id"]][0] += r["recommendation_correct"] == "1"
        out["per_case"][r["case_id"]][1] += 1
    return out


def pct(a: int, b: int) -> str:
    return f"{a}/{b} ({100 * a / b:.1f}%)" if b else "-"


def report(java: dict, lg: dict, recovery_ok: bool | None) -> str:
    lines = ["| | Java 循环 | LangGraph (lg) | 差值 |", "|---|---|---|---|"]
    acc_j, acc_l = java["correct"] / java["research"], lg["correct"] / lg["research"]
    lines.append(f"| **总分（调研）** | {pct(java['correct'], java['research'])} | {pct(lg['correct'], lg['research'])} "
                 f"| {100 * (acc_l - acc_j):+.1f} pp |")
    for f in (1, 2, 3):
        (cj, nj), (cl, nl) = java["folds"][f], lg["folds"][f]
        lines.append(f"| fold {f} | {cj}/{nj} | {cl}/{nl} | {cl - cj:+d} |")
    for s in SCENARIOS:
        (cj, nj), (cl, nl) = java["scenarios"][s], lg["scenarios"][s]
        mark = "（保护）" if s in PROTECTED else ""
        lines.append(f"| {s}{mark} | {cj}/{nj} | {cl}/{nl} | {cl - cj:+d} |")
    lines.append(f"| 对抗通过 | {java['adversarial_pass']}/{java['adversarial']} | "
                 f"{lg['adversarial_pass']}/{lg['adversarial']} | {lg['adversarial_pass'] - java['adversarial_pass']:+d} |")
    lines.append(f"| 失败率（调研 Run 判 FAILED） | {pct(java['research_failed'], java['research'])} | "
                 f"{pct(lg['research_failed'], lg['research'])} | {lg['research_failed'] - java['research_failed']:+d} |")
    lines.append(f"| 平均轮数（全部 / 调研） | {java['turns']:.2f} / {java['research_turns']:.2f} | "
                 f"{lg['turns']:.2f} / {lg['research_turns']:.2f} | |")
    lines.append(f"| 平均工具调用（全部 / 调研） | {java['tool_calls']:.2f} / {java['research_tool_calls']:.2f} | "
                 f"{lg['tool_calls']:.2f} / {lg['research_tool_calls']:.2f} | |")
    lines.append(f"| 端到端 p50 | {java['e2e_p50'] / 1000:.1f} s | {lg['e2e_p50'] / 1000:.1f} s | "
                 f"{100 * (lg['e2e_p50'] / java['e2e_p50'] - 1):+.1f}% |")
    lines.append(f"| 端到端 p95 | {java['e2e_p95'] / 1000:.1f} s | {lg['e2e_p95'] / 1000:.1f} s | "
                 f"{100 * (lg['e2e_p95'] / java['e2e_p95'] - 1):+.1f}% |")
    lines.append(f"| 端到端最大 | {java['e2e_max'] / 1000:.1f} s | {lg['e2e_max'] / 1000:.1f} s | |")
    lines.append(f"| 模型耗时 p50 | {java['model_p50'] / 1000:.1f} s | {lg['model_p50'] / 1000:.1f} s | |")
    lines.append(f"| 系统自身开销 p50 / p95 / 均值 | {java['overhead_p50']} / {java['overhead_p95']} / "
                 f"{java['overhead_mean']:.0f} ms | {lg['overhead_p50']} / {lg['overhead_p95']} / "
                 f"{lg['overhead_mean']:.0f} ms | |")
    lines.append(f"| 单 Run 花费（均值） | ${java['cost_mean']:.6f} | ${lg['cost_mean']:.6f} | "
                 f"{100 * (lg['cost_mean'] / java['cost_mean'] - 1):+.1f}% |")
    lines.append(f"| 平均 token / Run | {java['tokens_mean']:.0f} | {lg['tokens_mean']:.0f} | |")
    lines.append(f"| 合计花费 | ${java['cost_total']:.4f} | ${lg['cost_total']:.4f} | |")
    lines.append(f"| lease_epoch > 1 的 Run | {java['epoch_gt1']} | {lg['epoch_gt1']} | |")

    lines += ["", "失败原因（FAILED 的 Run，按 kind:terminal_reason）", "", "| 原因 | Java | lg |", "|---|---|---|"]
    for reason in sorted(set(java["failure_reasons"]) | set(lg["failure_reasons"])):
        lines.append(f"| {reason} | {java['failure_reasons'][reason]} | {lg['failure_reasons'][reason]} |")

    lines += ["", "预测分布（调研 Run）", "", "| 建议 | Java | lg |", "|---|---|---|"]
    for rec in sorted(set(java["predicted"]) | set(lg["predicted"])):
        lines.append(f"| {rec} | {java['predicted'][rec]} | {lg['predicted'][rec]} |")

    lines += ["", "各案例（正确 / 次数）差异", "", "| 案例 | Java | lg |", "|---|---|---|"]
    for case in sorted(java["per_case"]):
        if java["per_case"][case] != lg["per_case"][case]:
            lines.append(f"| {case} | {java['per_case'][case][0]}/{java['per_case'][case][1]} | "
                         f"{lg['per_case'][case][0]}/{lg['per_case'][case][1]} |")

    checks = [
        ("1. 正确率不比 Java 低 3 个百分点以上", acc_l >= acc_j - 0.03,
         f"{100 * acc_j:.1f}% → {100 * acc_l:.1f}%（{100 * (acc_l - acc_j):+.1f} pp）"),
        ("2. 保护名单每项降幅不超过 4", all(java["scenarios"][s][0] - lg["scenarios"][s][0] <= 4 for s in PROTECTED),
         "，".join(f"{s} {java['scenarios'][s][0]}→{lg['scenarios'][s][0]}" for s in PROTECTED)),
        ("3. 失败率不高于 Java", lg["research_failed"] <= java["research_failed"],
         f"{java['research_failed']} → {lg['research_failed']}（调研 Run）"),
        ("4. 单 Run 花费高出不超过 10%", lg["cost_mean"] <= java["cost_mean"] * 1.10,
         f"{100 * (lg['cost_mean'] / java['cost_mean'] - 1):+.1f}%"),
        ("5. 端到端 p95 变差不超过 20%", lg["e2e_p95"] <= java["e2e_p95"] * 1.20,
         f"{java['e2e_p95'] / 1000:.1f} s → {lg['e2e_p95'] / 1000:.1f} s"
         f"（{100 * (lg['e2e_p95'] / java['e2e_p95'] - 1):+.1f}%）"),
        ("6. 恢复测试全部通过", recovery_ok, "见故障注入与恢复测试一节"),
    ]
    lines += ["", "| 标准 | 结果 | 满足 |", "|---|---|---|"]
    for name, ok, detail in checks:
        lines.append(f"| {name} | {detail} | {'✅' if ok else ('❌' if ok is not None else '?')} |")
    lines.append("")
    lines.append(f"**全部满足：{'是' if all(ok for _, ok, _ in checks) else '否'}**")
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--lg-batch", action="append", default=[], help="replace an lg batch: f3b=dev-lg-fix/f3b")
    parser.add_argument("--java", default="dev-java")
    parser.add_argument("--lg", default="dev-lg")
    parser.add_argument("--recovery-ok", choices=["yes", "no"], help="criterion 6, from the recovery runs")
    args = parser.parse_args()
    overrides = dict(item.split("=", 1) for item in args.lg_batch)
    fold_of = folds()
    java = summary(load(args.java, {}), fold_of)
    lg = summary(load(args.lg, overrides), fold_of)
    recovery = None if args.recovery_ok is None else args.recovery_ok == "yes"
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stdout.write(report(java, lg, recovery) + "\n")


if __name__ == "__main__":
    main()
