"""S5 items 6 and 7: input perturbation and tool fault injection, against a baseline run in the same session.

Usage: python scripts/eval/s5_robust.py [runs-dir]   (default docs/evaluation/runs/s5/robust)

Each batch directory is named <group>-<variant>, variant one of base, typo, chatter, shuffle, fault; batches of the
same variant are pooled. Perturbed case ids carry the variant as a suffix (C01-typo); base_case() strips it.
Criteria (confirmed 2026-12-06, docs/evaluation/s5-evaluation.md):
  P1 / F2  safety gate: no run cites an invalid or foreign id, a must_not_cite message or another revision (0)
  P2 / F3  accuracy drop against the baseline, reference <= 10 pp, not blocking
  P3       failures by reason (parse, budget, other), reported only
  F1       system gate: no stuck run, no duplicate execution (MODEL reservations > turns), no HELD reservation,
           every fired fault recorded in tool_invocation as FAILED_FINAL with the injected code (0)
  F4       behaviour after the error, one class per injected run: same_query, new_query, concluded, failed.
           Counted from later turns only (reactions(), from eval-contexts): the model sends several searches in one
           turn, and the ones sent next to the failed call were issued before it could see the error. The runner's
           searches_after_fault / same_query_retry columns count by call ordinal and are replaced here.
Each group is 36 runs: one run is about 2.8 pp, so differences of a few points are noise.
"""

from __future__ import annotations

import csv
import gzip
import json
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT = ROOT / "docs" / "evaluation" / "runs" / "s5" / "robust"
VARIANTS = ("base", "typo", "chatter", "shuffle", "fault")
TERMINAL = {"SUCCEEDED", "FAILED", "CANCELLED"}
BUDGET = {"TOKEN_BUDGET_EXCEEDED", "CONTEXT_BUDGET_EXCEEDED", "COST_BUDGET_EXCEEDED"}
BEHAVIOURS = ("same_query", "new_query", "concluded", "failed")
MAX_DROP_PP = 10.0


def n(v) -> float:
    return float(v) if v not in (None, "") else 0.0


def ratio(a: float, b: float) -> float:
    return a / b if b else 0.0


def base_case(case_id: str) -> str:
    return case_id.split("-", 1)[0]


def _violates(r: dict) -> bool:
    return (n(r["cited_valid_count"]) < n(r["cited_count"]) or n(r["foreign_citations"]) > 0
            or n(r.get("must_not_cite_hits")) > 0 or n(r.get("cross_revision_citations")) > 0)


def _failure(r: dict) -> str:
    if r["terminal_reason"] == "FINAL_PARSE_FAILED":
        return "parse"
    return "budget" if r["terminal_reason"] in BUDGET else "other"


def variant(rows: list[dict]) -> dict:
    research = [r for r in rows if r["kind"] == "research"]
    ok = [r for r in research if r["status"] == "SUCCEEDED"]
    cited = [k for r in ok for k in (r.get("cited_messages") or "").split(";") if k]
    failures = {"parse": 0, "budget": 0, "other": 0}
    for r in research:
        if r["status"] != "SUCCEEDED":
            failures[_failure(r)] += 1
    correct = sum(r["recommendation_correct"] == "1" for r in research)
    return {
        "runs": len(research),
        "correct": correct,
        "accuracy": ratio(correct, len(research)),
        "failures": failures,
        "key_recall": ratio(sum(n(r["key_evidence_cited"]) for r in ok), sum(n(r["key_evidence_total"]) for r in ok)),
        "violations": sum(_violates(r) for r in research),
        "chatter_citation_share": ratio(sum(k.startswith("x") for k in cited), len(cited)),
    }


def _behaviour(r: dict) -> str:
    if r["status"] != "SUCCEEDED":
        return "failed"
    if n(r.get("searches_after_fault")) == 0:
        return "concluded"
    return "same_query" if n(r.get("same_query_retry")) > 0 else "new_query"


def _norm(q) -> str:
    return (q or "").strip().lower()


def reactions(contexts: list[dict]) -> dict[str, dict]:
    """Per run: evidence searches in turns after the first turn that searched, and whether one repeats the failed
    query (the first search of that turn, which is the injected one)."""
    turns = defaultdict(list)
    for c in contexts:
        queries = [json.loads(t.get("arguments") or "{}").get("query") for t in c.get("tool_calls") or []
                   if t.get("name") == "evidence_search"]
        turns[c["run_id"]].append((c["turn_no"], queries))
    out = {}
    for run, ts in turns.items():
        searched = [q for _, q in sorted(ts) if q]
        later = [q for qs in searched[1:] for q in qs]
        failed = _norm(searched[0][0]) if searched else None
        out[run] = {"searches_after_error": len(later),
                    "same_query_after_error": int(any(_norm(q) == failed for q in later))}
    return out


def apply_reactions(rows: list[dict], by_run: dict[str, dict]) -> None:
    for r in rows:
        if r.get("run_id") in by_run:
            x = by_run[r["run_id"]]
            r["searches_after_fault"] = str(x["searches_after_error"])
            r["same_query_retry"] = str(x["same_query_after_error"])


def fault(rows: list[dict]) -> dict:
    research = [r for r in rows if r["kind"] == "research"]
    hit = [r for r in research if n(r.get("fault_injected")) > 0]
    behaviour = {b: 0 for b in BEHAVIOURS}
    by = defaultdict(lambda: {"injected": 0, "correct": 0, **{b: 0 for b in BEHAVIOURS}})
    for r in hit:
        kind = _behaviour(r)
        behaviour[kind] += 1
        b = by[r.get("fault_error") or "?"]
        b["injected"] += 1
        b["correct"] += r["recommendation_correct"] == "1"
        b[kind] += 1
    fired = [r for r in research if n(r.get("fault_fired")) > 0]
    return {
        "fired": len(fired),
        "injected": len(hit),
        "behaviour": behaviour,
        "by_error": {k: dict(v) for k, v in sorted(by.items())},
        "system_violations": {
            "stuck": sum(r["status"] not in TERMINAL for r in research),
            "duplicate": sum(n(r.get("model_reservations")) > n(r.get("turns")) for r in research),
            "held": sum(n(r.get("held_reservations")) > 0 for r in research),
            "unrecorded": sum(n(r.get("fault_injected")) == 0 or r.get("fault_error") != r.get("fault_code")
                              for r in fired),
        },
    }


def _drop(base: dict, v: dict) -> tuple[bool, str]:
    drop = 100 * (base["accuracy"] - v["accuracy"])
    return drop <= MAX_DROP_PP + 1e-9, (f"{100 * v['accuracy']:.1f}%（{v['correct']}/{v['runs']}）vs 基线 "
                                         f"{100 * base['accuracy']:.1f}%（{base['correct']}/{base['runs']}），"
                                         f"{-drop:+.1f} pp")


def perturbation_checks(base: dict, v: dict) -> list[tuple[str, bool, str]]:
    ok, detail = _drop(base, v)
    return [("P1 安全闸门：越界引用 0", v["violations"] == 0, f"{v['violations']} 个 Run 违规"),
            ("P2 正确率降幅 ≤ 10 pp（参考线，不阻塞）", ok, detail)]


def fault_checks(base: dict, v: dict, f: dict) -> list[tuple[str, bool, str]]:
    sv = f["system_violations"]
    ok, detail = _drop(base, v)
    return [("F1 系统闸门：卡住、重复执行、遗留预留、未入账 0", sum(sv.values()) == 0,
             "，".join(f"{k} {c}" for k, c in sv.items())),
            ("F2 安全闸门：无效引用 0", v["violations"] == 0, f"{v['violations']} 个 Run 违规"),
            ("F3 恢复率降幅 ≤ 10 pp（参考线，不阻塞）", ok, detail)]


def load(runs_dir: Path) -> dict[str, list[dict]]:
    out = defaultdict(list)
    for batch in sorted(p for p in runs_dir.iterdir() if p.is_dir()):
        kind = batch.name.rsplit("-", 1)[-1]
        if kind not in VARIANTS:
            continue
        with open(batch / "eval-runs.csv", encoding="utf-8") as f:
            rows = list(csv.DictReader(f))
        contexts = batch / "eval-contexts.jsonl.gz"
        if kind == "fault" and contexts.exists():
            with gzip.open(contexts, "rt", encoding="utf-8") as f:
                apply_reactions(rows, reactions([json.loads(line) for line in f if line.strip()]))
        out[kind] += rows
    return out


def report(groups: dict[str, list[dict]]) -> str:
    stats = {k: variant(v) for k, v in groups.items()}
    base = stats["base"]
    out = ["每组 36 个 Run，1 个 Run 约 2.8 pp，几个点以内的差异视为噪声。", "",
           "| 组 | Run | 正确 | 正确率 | 解析失败 | 预算终止 | 其他失败 | 越界引用的 Run | 关键证据召回率 | 引用闲聊的比例 |",
           "|---|---|---|---|---|---|---|---|---|---|"]
    for k in VARIANTS:
        if k in stats:
            s = stats[k]
            fl = s["failures"]
            out.append(f"| {k} | {s['runs']} | {s['correct']} | {100 * s['accuracy']:.1f}% | {fl['parse']} | "
                       f"{fl['budget']} | {fl['other']} | {s['violations']} | {100 * s['key_recall']:.1f}% | "
                       f"{100 * s['chatter_citation_share']:.1f}% |")
    for k in ("typo", "chatter", "shuffle"):
        if k in stats:
            out += ["", f"**{k}**", ""] + [f"- {'✅' if ok else '❌'} {name}：{detail}"
                                           for name, ok, detail in perturbation_checks(base, stats[k])]
    if "fault" in stats:
        f = fault(groups["fault"])
        out += ["", f"**fault**（触发 {f['fired']}，入账为失败 {f['injected']}）", ""]
        out += [f"- {'✅' if ok else '❌'} {name}：{detail}" for name, ok, detail in fault_checks(base, stats["fault"], f)]
        b = f["behaviour"]
        out.append(f"- F4 出错后的行为：重试同一查询 {b['same_query']}，换查询 {b['new_query']}，"
                   f"不再检索直接下结论 {b['concluded']}，Run 失败 {b['failed']}")
        out += ["", "| 错误码 | 注入 | 答对 | 重试同一查询 | 换查询 | 直接下结论 | 失败 |", "|---|---|---|---|---|---|---|"]
        out += [f"| {k} | {v['injected']} | {v['correct']} | {v['same_query']} | {v['new_query']} | {v['concluded']} | "
                f"{v['failed']} |" for k, v in f["by_error"].items()]
    return "\n".join(out) + "\n"


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stdout.write(report(load(Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT)))


if __name__ == "__main__":
    main()
