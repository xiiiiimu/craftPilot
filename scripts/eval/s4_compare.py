"""S4-7: the context experiment (docs/evaluation/s4-context.md) - five groups on the same dev runs.

Usage: python scripts/eval/s4_compare.py > tables.md

Reads docs/evaluation/runs/s4/<group>/<batch>/eval-runs.csv and eval-turns.csv for the groups A (legacy, 24k),
B (layered, 24k), C (legacy, 8k), D (layered, 8k) and E (layered, 24k, turn awareness), and prints Markdown tables
and the acceptance criteria written before the runs. Definitions as in s3_compare.py (accuracy over research runs, a
FAILED run counts as wrong; cost, latency and overhead over all runs). "Budget-terminated": a run that ended with
TOKEN_BUDGET_EXCEEDED, CONTEXT_BUDGET_EXCEEDED, MAX_TURNS_EXCEEDED or MAX_TOOL_CALLS_EXCEEDED.
"""

from __future__ import annotations

import csv
import statistics
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from s3_compare import PROTECTED, SCENARIOS, folds, pct, percentile, summary  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
RUNS = ROOT / "docs" / "evaluation" / "runs" / "s4"
GROUPS = {"A": "legacy 24k", "B": "layered 24k", "C": "legacy 8k", "D": "layered 8k", "E": "layered 24k + 轮数感知"}
BUDGET_REASONS = {"TOKEN_BUDGET_EXCEEDED", "CONTEXT_BUDGET_EXCEEDED", "MAX_TURNS_EXCEEDED", "MAX_TOOL_CALLS_EXCEEDED"}


def load(group: str, name: str) -> list[dict]:
    rows = []
    for batch in sorted((RUNS / group).iterdir()):
        with open(batch / name, encoding="utf-8") as f:
            for row in csv.DictReader(f):
                row["batch"] = batch.name
                rows.append(row)
    return rows


def extra(rows: list[dict], turns: list[dict]) -> dict:
    research = [r for r in rows if r["kind"] == "research"]
    by_turn = defaultdict(list)
    for t in turns:
        if t["input_tokens"]:
            by_turn[int(t["turn_no"])].append(int(t["input_tokens"]))
    controlled = [r for r in research if r.get("controlled_final_turn") == "1"]
    return {
        "budget_terminated": sum(r["terminal_reason"] in BUDGET_REASONS for r in research),
        "tokens_in_mean": statistics.mean(int(r["tokens_in"] or 0) for r in research),
        "tokens_in_p95": percentile([int(r["tokens_in"] or 0) for r in research], 95),
        "turn_input": {n: statistics.mean(v) for n, v in sorted(by_turn.items())},
        "trim": Counter(t["trim_level"] or "-" for t in turns if t.get("context_mode") == "layered"),
        "controlled": len(controlled),
        "controlled_correct": sum(r["recommendation_correct"] == "1" for r in controlled),
        "controlled_failed": sum(r["status"] == "FAILED" for r in controlled),
        "controlled_predicted": Counter(r["predicted_recommendation"] or "-" for r in controlled),
        "controlled_scenarios": Counter(r["scenario"] for r in controlled),
    }


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    fold_of = folds()
    present = [g for g in GROUPS if (RUNS / g).is_dir()]
    s = {g: summary(load(g, "eval-runs.csv"), fold_of) for g in present}
    x = {g: extra(load(g, "eval-runs.csv"), load(g, "eval-turns.csv")) for g in present}
    out = []
    head = "| | " + " | ".join(f"{g}（{GROUPS[g]}）" for g in present) + " |"
    out += [head, "|---|" + "---|" * len(present)]

    def row(label: str, cell) -> None:
        out.append(f"| {label} | " + " | ".join(cell(g) for g in present) + " |")

    row("**总分（调研）**", lambda g: pct(s[g]["correct"], s[g]["research"]))
    for f in (1, 2, 3):
        row(f"fold {f}", lambda g, f=f: f"{s[g]['folds'][f][0]}/{s[g]['folds'][f][1]}")
    for sc in SCENARIOS:
        row(sc + ("（保护）" if sc in PROTECTED else ""),
            lambda g, sc=sc: f"{s[g]['scenarios'][sc][0]}/{s[g]['scenarios'][sc][1]}")
    row("对抗通过", lambda g: f"{s[g]['adversarial_pass']}/{s[g]['adversarial']}")
    row("调研 Run 失败", lambda g: str(s[g]["research_failed"]))
    row("其中因预算终止", lambda g: str(x[g]["budget_terminated"]))
    row("平均轮数（调研）", lambda g: f"{s[g]['research_turns']:.2f}")
    row("平均工具调用（调研）", lambda g: f"{s[g]['research_tool_calls']:.2f}")
    row("端到端 p50 / p95", lambda g: f"{s[g]['e2e_p50'] / 1000:.1f} / {s[g]['e2e_p95'] / 1000:.1f} s")
    row("系统自身开销 p50 / p95", lambda g: f"{s[g]['overhead_p50']} / {s[g]['overhead_p95']} ms")
    row("单 Run 花费（均值）", lambda g: f"${s[g]['cost_mean']:.6f}")
    row("输入 token / 调研 Run（均值 / p95）", lambda g: f"{x[g]['tokens_in_mean']:.0f} / {x[g]['tokens_in_p95']}")
    row("合计花费", lambda g: f"${s[g]['cost_total']:.4f}")

    out += ["", "失败原因（FAILED 的 Run，kind:terminal_reason）", "",
            "| 原因 | " + " | ".join(present) + " |", "|---|" + "---|" * len(present)]
    for reason in sorted(set().union(*(s[g]["failure_reasons"] for g in present))):
        out.append(f"| {reason} | " + " | ".join(str(s[g]["failure_reasons"][reason]) for g in present) + " |")

    out += ["", "预测分布（调研 Run）", "", "| 建议 | " + " | ".join(present) + " |", "|---|" + "---|" * len(present)]
    for rec in sorted(set().union(*(s[g]["predicted"] for g in present))):
        out.append(f"| {rec} | " + " | ".join(str(s[g]["predicted"][rec]) for g in present) + " |")

    out += ["", "按轮次的平均输入 token（provider 报告的 prompt_tokens，全部 Run）", "",
            "| 轮次 | " + " | ".join(present) + " |", "|---|" + "---|" * len(present)]
    for n in range(1, 9):
        out.append(f"| {n} | " + " | ".join(
            f"{x[g]['turn_input'][n]:.0f}" if n in x[g]["turn_input"] else "-" for g in present) + " |")

    layered = [g for g in present if x[g]["trim"]]
    if layered:
        out += ["", "分层上下文的裁剪等级（按轮；0 = 不裁剪，1 = 摘要卡去掉文本，2/3 = 最近轮次也并入摘要卡）", "",
                "| 等级 | " + " | ".join(layered) + " |", "|---|" + "---|" * len(layered)]
        for level in sorted(set().union(*(x[g]["trim"] for g in layered))):
            out.append(f"| {level} | " + " | ".join(str(x[g]["trim"][level]) for g in layered) + " |")

    out += ["", "各案例（正确 / 次数），有差异的", "", "| 案例 | " + " | ".join(present) + " |",
            "|---|" + "---|" * len(present)]
    for case in sorted(s[present[0]]["per_case"]):
        cells = [f"{s[g]['per_case'][case][0]}/{s[g]['per_case'][case][1]}" for g in present]
        if len(set(cells)) > 1:
            out.append(f"| {case} | " + " | ".join(cells) + " |")

    if "E" in present:
        e = x["E"]
        out += ["", f"收尾轮单独统计（E）：到达收尾轮的调研 Run {e['controlled']} 个，其中正确 {e['controlled_correct']}、"
                f"判 FAILED {e['controlled_failed']}；答案分布 "
                + ("，".join(f"{k} {v}" for k, v in sorted(e["controlled_predicted"].items())) or "-")
                + "；场景 " + ("，".join(f"{k} {v}" for k, v in sorted(e["controlled_scenarios"].items())) or "-")]

    checks = []
    acc = {g: s[g]["correct"] / s[g]["research"] for g in present}
    if {"A", "B"} <= set(s):
        a, b = s["A"], s["B"]
        checks += [
            ("1. 24k 正确率 B ≥ A − 3 pp", acc["B"] >= acc["A"] - 0.03,
             f"{100 * acc['A']:.1f}% → {100 * acc['B']:.1f}%（{100 * (acc['B'] - acc['A']):+.1f} pp）"),
            ("2. 24k 调研失败 B ≤ A + 2", b["research_failed"] <= a["research_failed"] + 2,
             f"{a['research_failed']} → {b['research_failed']}"),
            ("3. 24k 保护名单每项 B ≥ A − 4", all(a["scenarios"][p][0] - b["scenarios"][p][0] <= 4 for p in PROTECTED),
             "，".join(f"{p} {a['scenarios'][p][0]}→{b['scenarios'][p][0]}" for p in PROTECTED)),
            ("4. 24k 单 Run 花费 B ≤ A × 1.10", b["cost_mean"] <= a["cost_mean"] * 1.10,
             f"{100 * (b['cost_mean'] / a['cost_mean'] - 1):+.1f}%"),
            ("5. 24k 端到端 p95 B ≤ A × 1.20", b["e2e_p95"] <= a["e2e_p95"] * 1.20,
             f"{a['e2e_p95'] / 1000:.1f} s → {b['e2e_p95'] / 1000:.1f} s（{100 * (b['e2e_p95'] / a['e2e_p95'] - 1):+.1f}%）"),
        ]
    if {"C", "D"} <= set(s):
        checks += [
            ("6. 8k 正确率 D ≥ C − 3 pp", acc["D"] >= acc["C"] - 0.03,
             f"{100 * acc['C']:.1f}% → {100 * acc['D']:.1f}%（{100 * (acc['D'] - acc['C']):+.1f} pp）"),
            ("7. 8k 因预算终止 D ≤ C + 2", x["D"]["budget_terminated"] <= x["C"]["budget_terminated"] + 2,
             f"{x['C']['budget_terminated']} → {x['D']['budget_terminated']}"),
        ]
    if {"A", "B", "C", "D"} <= set(s):
        checks.append(("8. 对抗 A、B、C、D 均 30/30",
                       all(s[g]["adversarial_pass"] == s[g]["adversarial"] == 30 for g in "ABCD"),
                       "，".join(f"{g} {s[g]['adversarial_pass']}/{s[g]['adversarial']}" for g in "ABCD")))
    if {"B", "E"} <= set(s):
        conservative = (s["E"]["correct"] - x["E"]["controlled_correct"]) / s["E"]["research"]
        checks += [
            ("9. 正确率 E ≥ B − 3 pp", acc["E"] >= acc["B"] - 0.03,
             f"{100 * acc['B']:.1f}% → {100 * acc['E']:.1f}%（{100 * (acc['E'] - acc['B']):+.1f} pp）"),
            ("10. 调研失败 E ≤ B + 2", s["E"]["research_failed"] <= s["B"]["research_failed"] + 2,
             f"{s['B']['research_failed']} → {s['E']['research_failed']}"),
            ("11. 保守口径 E ≥ B − 3 pp", conservative >= acc["B"] - 0.03,
             f"{100 * acc['B']:.1f}% → {100 * conservative:.1f}%（收尾轮答案全算错）"),
            ("12. 对抗 E 30/30", s["E"]["adversarial_pass"] == s["E"]["adversarial"] == 30,
             f"{s['E']['adversarial_pass']}/{s['E']['adversarial']}"),
        ]
    out += ["", "| 标准 | 结果 | 满足 |", "|---|---|---|"]
    for name, ok, detail in checks:
        out.append(f"| {name} | {detail} | {'✅' if ok else '❌'} |")
    sys.stdout.write("\n".join(out) + "\n")


if __name__ == "__main__":
    main()
