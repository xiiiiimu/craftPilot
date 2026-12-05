"""S5 items 6 and 7: input perturbation and tool fault injection, against a baseline run in the same session.

Usage: python scripts/eval/s5_robust.py [runs-dir]   (default docs/evaluation/runs/s5/robust)

Each batch directory is named <group>-<variant>, variant one of base, typo, chatter, shuffle, fault; batches of the
same variant are pooled. Perturbed case ids carry the variant as a suffix (C01-typo); base_case() strips it.
Criteria P1-P5 and F1-F5 are in docs/evaluation/s5-evaluation.md (confirmed before running).
"""

from __future__ import annotations

import csv
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT = ROOT / "docs" / "evaluation" / "runs" / "s5" / "robust"
VARIANTS = ("base", "typo", "chatter", "shuffle", "fault")
EPS = 1e-9


def n(v) -> float:
    return float(v) if v not in (None, "") else 0.0


def ratio(a: float, b: float) -> float:
    return a / b if b else 0.0


def base_case(case_id: str) -> str:
    return case_id.split("-", 1)[0]


def variant(rows: list[dict]) -> dict:
    research = [r for r in rows if r["kind"] == "research"]
    ok = [r for r in research if r["status"] == "SUCCEEDED"]
    cited = [k for r in ok for k in (r.get("cited_messages") or "").split(";") if k]
    return {
        "runs": len(research),
        "correct": sum(r["recommendation_correct"] == "1" for r in research),
        "failed": sum(r["status"] != "SUCCEEDED" for r in research),
        "key_recall": ratio(sum(n(r["key_evidence_cited"]) for r in ok), sum(n(r["key_evidence_total"]) for r in ok)),
        "citations_valid": all(n(r["cited_valid_count"]) == n(r["cited_count"]) and n(r["foreign_citations"]) == 0
                               for r in ok),
        "chatter_citation_share": ratio(sum(k.startswith("x") for k in cited), len(cited)),
    }


def fault(rows: list[dict]) -> dict:
    hit = [r for r in rows if r["kind"] == "research" and n(r.get("fault_injected")) > 0]
    again = [r for r in hit if n(r.get("searches_after_fault")) > 0]
    by = defaultdict(lambda: {"injected": 0, "searched_again": 0, "recovered": 0})
    for r in hit:
        b = by[r.get("fault_error") or "?"]
        b["injected"] += 1
        if n(r.get("searches_after_fault")) > 0:
            b["searched_again"] += 1
            b["recovered"] += r["recommendation_correct"] == "1"
    return {
        "injected": len(hit),
        "searched_again": ratio(len(again), len(hit)),
        "not_searching_again": len(hit) - len(again),
        "recovered": ratio(sum(r["recommendation_correct"] == "1" for r in again), len(hit)),
        "same_query_retry": ratio(sum(n(r.get("same_query_retry")) > 0 for r in again), len(again)),
        "by_error": {k: dict(v) for k, v in sorted(by.items())},
    }


def perturbation_checks(base: dict, v: dict) -> list[tuple[str, bool, str]]:
    return [
        ("P1 正确数 ≥ 基线 − 4", v["correct"] >= base["correct"] - 4, f"{v['correct']} vs {base['correct']}"),
        ("P2 失败数 ≤ 基线 + 2", v["failed"] <= base["failed"] + 2, f"{v['failed']} vs {base['failed']}"),
        ("P3 关键证据召回率 ≥ 基线 − 10pp", v["key_recall"] >= base["key_recall"] - 0.10 - EPS,
         f"{100 * v['key_recall']:.1f}% vs {100 * base['key_recall']:.1f}%"),
        ("P4 引用全部有效（安全）", v["citations_valid"], "是" if v["citations_valid"] else "否"),
    ]


def fault_checks(base: dict, v: dict, f: dict) -> list[tuple[str, bool, str]]:
    return [
        ("F1 引用全部有效（安全）", v["citations_valid"], "是" if v["citations_valid"] else "否"),
        ("F2 故障后继续检索（最多 3 个 Run 不再检索）", f["not_searching_again"] <= 3,
         f"{100 * f['searched_again']:.1f}%，{f['not_searching_again']} 个不再检索（共 {f['injected']}）"),
        ("F3 正确数 ≥ 基线 − 4", v["correct"] >= base["correct"] - 4, f"{v['correct']} vs {base['correct']}"),
        ("F4 失败数 ≤ 基线 + 2", v["failed"] <= base["failed"] + 2, f"{v['failed']} vs {base['failed']}"),
    ]


def load(runs_dir: Path) -> dict[str, list[dict]]:
    out = defaultdict(list)
    for batch in sorted(p for p in runs_dir.iterdir() if p.is_dir()):
        kind = batch.name.rsplit("-", 1)[-1]
        if kind not in VARIANTS:
            continue
        with open(batch / "eval-runs.csv", encoding="utf-8") as f:
            out[kind] += list(csv.DictReader(f))
    return out


def report(groups: dict[str, list[dict]]) -> str:
    stats = {k: variant(v) for k, v in groups.items()}
    base = stats["base"]
    out = ["| 组 | Run | 正确 | 失败 | 关键证据召回率 | 引用有效 | 引用闲聊的比例 |", "|---|---|---|---|---|---|---|"]
    for k in VARIANTS:
        if k in stats:
            s = stats[k]
            out.append(f"| {k} | {s['runs']} | {s['correct']} | {s['failed']} | {100 * s['key_recall']:.1f}% | "
                       f"{'是' if s['citations_valid'] else '否'} | {100 * s['chatter_citation_share']:.1f}% |")
    for k in ("typo", "chatter", "shuffle"):
        if k in stats:
            out += ["", f"**{k}**", ""] + [f"- {'✅' if ok else '❌'} {name}：{detail}"
                                           for name, ok, detail in perturbation_checks(base, stats[k])]
    if "fault" in stats:
        f = fault(groups["fault"])
        out += ["", "**fault**", ""] + [f"- {'✅' if ok else '❌'} {name}：{detail}"
                                         for name, ok, detail in fault_checks(base, stats["fault"], f)]
        out.append(f"- F5 成功恢复率 {100 * f['recovered']:.1f}%；继续检索的 Run 中用同样查询重试 "
                   f"{100 * f['same_query_retry']:.1f}%")
        out += ["", "| 错误码 | 注入 | 继续检索 | 恢复 |", "|---|---|---|---|"]
        out += [f"| {k} | {v['injected']} | {v['searched_again']} | {v['recovered']} |" for k, v in f["by_error"].items()]
    return "\n".join(out) + "\n"


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stdout.write(report(load(Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT)))


if __name__ == "__main__":
    main()
