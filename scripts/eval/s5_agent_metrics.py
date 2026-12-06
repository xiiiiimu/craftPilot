"""S5 items 1-5: agent metrics beyond final accuracy, recomputed from existing raw data (no new runs, no thresholds).

Usage: python scripts/eval/s5_agent_metrics.py > tables.md

Two data sets, both dev v3, gpt-4o-mini, prompt v2, research budget 24000, 35 research cases x 3 repeats:
  S4-A  docs/evaluation/runs/s4/A          legacy context with the S4 4-A fixes (commit fb21b6d) = production defaults
  S3    docs/evaluation/runs/s3/dev-java   Java loop before S4 (commit 2c66c95), the comparison
Research runs only (adversarial cases have their own pass criterion).

1. Evidence (SUCCEEDED runs; sums over runs): key-evidence recall = key_evidence_cited / key_evidence_total;
   citation precision = cited_valid_count / cited_count; out-of-bounds = must_not_cite_hits and
   cross_revision_citations per citation, plus runs with at least one.
2. Tool trajectory (all runs, from eval-contexts): the standard in docs/evaluation/s5-evaluation.md
   (survey_get_stats called, at least one evidence_search, every search on the authorized revision; key coverage =
   share of the case's mustCite messages that came back in some evidence_search result). Duplicate = same tool and
   arguments after trimming and lower-casing the query; empty = a search with no hits; failed = tool_invocation
   FAILED_FINAL / DENIED (eval-runs.csv).
3. Stability: per case over its 3 repeats; consistency = all repeats gave the same answer (a failure is an answer
   of its own); pass^3 = all repeats correct; single-run accuracy for comparison.
4. Efficiency: cost and tokens per correct answer = totals over all research runs / correct runs; turn
   distribution; mean provider-reported input tokens by turn number.
5. Confusion matrix: expected x predicted, FAILED as its own column.
"""

from __future__ import annotations

import csv
import gzip
import json
import re
import statistics
import sys
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RUNS = ROOT / "docs" / "evaluation" / "runs"
CASES = ROOT / "backend" / "src" / "test" / "resources" / "eval" / "research-cases-v3.json"
GROUPS = {"S4-A": RUNS / "s4" / "A", "S3": RUNS / "s3" / "dev-java"}
LABELS = ["PRODUCE", "REVISE", "TRIAL", "HOLD"]
AUTHORIZED = re.compile(r"Authorized revisions: \[([0-9a-fA-F-]{36})")


def n(v) -> float:
    return float(v) if v not in (None, "") else 0.0


def ratio(a: float, b: float) -> float:
    return a / b if b else 0.0


# ---------------------------------------------------------------- 1. evidence

def _evidence(rows: list[dict]) -> dict:
    cited = sum(n(r["cited_count"]) for r in rows)
    return {
        "runs": len(rows),
        "key_recall": ratio(sum(n(r["key_evidence_cited"]) for r in rows), sum(n(r["key_evidence_total"]) for r in rows)),
        "citation_precision": ratio(sum(n(r["cited_valid_count"]) for r in rows), cited),
        "must_not_cite_rate": ratio(sum(n(r["must_not_cite_hits"]) for r in rows), cited),
        "cross_revision_rate": ratio(sum(n(r["cross_revision_citations"]) for r in rows), cited),
        "runs_out_of_bounds": sum(1 for r in rows if n(r["must_not_cite_hits"]) or n(r["cross_revision_citations"])),
    }


def evidence(rows: list[dict]) -> dict:
    ok = [r for r in rows if r["kind"] == "research" and r["status"] == "SUCCEEDED"]
    by = defaultdict(list)
    for r in ok:
        by[r["scenario"]].append(r)
    return {"all": _evidence(ok), "by_scenario": {k: _evidence(v) for k, v in sorted(by.items())}}


# ---------------------------------------------------------------- 3. stability

def _answer(r: dict) -> str:
    return r["predicted_recommendation"] if r["status"] == "SUCCEEDED" and r["predicted_recommendation"] else "FAILED"


def _stability(rows: list[dict]) -> dict:
    cases = defaultdict(list)
    for r in rows:
        cases[r["case_id"]].append(r)
    return {
        "cases": len(cases),
        "runs": len(rows),
        "single_accuracy": ratio(sum(r["recommendation_correct"] == "1" for r in rows), len(rows)),
        "pass3": ratio(sum(all(r["recommendation_correct"] == "1" for r in rs) for rs in cases.values()), len(cases)),
        "consistency": ratio(sum(len({_answer(r) for r in rs}) == 1 for rs in cases.values()), len(cases)),
    }


def stability(rows: list[dict]) -> dict:
    research = [r for r in rows if r["kind"] == "research"]
    by = defaultdict(list)
    for r in research:
        by[r["scenario"]].append(r)
    return {"all": _stability(research), "by_scenario": {k: _stability(v) for k, v in sorted(by.items())}}


# ---------------------------------------------------------------- 5. confusion

def confusion(rows: list[dict]) -> Counter:
    return Counter((r["expected_recommendation"], _answer(r)) for r in rows if r["kind"] == "research")


# ---------------------------------------------------------------- 4. efficiency

def efficiency(rows: list[dict], turns: list[dict]) -> dict:
    research = [r for r in rows if r["kind"] == "research"]
    correct = sum(r["recommendation_correct"] == "1" for r in research)
    ids = {r["run_id"] for r in research}
    by_turn = defaultdict(list)
    for t in turns:
        if t["run_id"] in ids and t.get("input_tokens"):
            by_turn[int(t["turn_no"])].append(n(t["input_tokens"]))
    return {
        "runs": len(research),
        "correct": correct,
        "cost_total": sum(n(r["cost_usd"]) for r in research),
        "cost_per_correct": ratio(sum(n(r["cost_usd"]) for r in research), correct),
        "tokens_in_per_correct": ratio(sum(n(r["tokens_in"]) for r in research), correct),
        "tokens_out_per_correct": ratio(sum(n(r["tokens_out"]) for r in research), correct),
        "turns": dict(sorted(Counter(int(n(r["turns"])) for r in research).items())),
        "input_by_turn": {k: statistics.mean(v) for k, v in sorted(by_turn.items())},
    }


# ---------------------------------------------------------------- 2. tool trajectory

def _norm_args(args: dict) -> str:
    a = dict(args)
    if isinstance(a.get("query"), str):
        a["query"] = a["query"].strip().lower()
    return json.dumps(a, sort_keys=True, ensure_ascii=False)


def _norm_text(s: str) -> str:
    return re.sub(r"\s+", "", s or "")


def trajectory(records: list[dict], case: dict) -> dict:
    """One run: its context records (any order) and its dataset case."""
    records = sorted(records, key=lambda r: int(r["turn_no"]))
    authorized = None
    results = {}
    for rec in records:
        for m in rec["messages"]:
            if m.get("role") == "user" and authorized is None:
                found = AUTHORIZED.search(m.get("content") or "")
                authorized = found.group(1) if found else None
            if m.get("role") == "tool" and m.get("tool_call_id"):
                results[m["tool_call_id"]] = m.get("content") or ""
    calls = [c for rec in records for c in (rec.get("tool_calls") or [])]
    seen, duplicates, empty, wrong_rev, surfaced = set(), 0, 0, 0, set()
    for c in calls:
        try:
            args = json.loads(c.get("arguments") or "{}")
        except ValueError:
            args = {}
        key = (c["name"], _norm_args(args))
        duplicates += key in seen
        seen.add(key)
        if authorized and args.get("revisionId") and args["revisionId"] != authorized:
            wrong_rev += 1
        if c["name"] == "evidence_search":
            try:
                hits = json.loads(results.get(c["id"], "{}")).get("hits") or []
            except ValueError:
                hits = []
            empty += not hits
            surfaced |= {_norm_text(h.get("summary", "")) for h in hits}
    text = {m["key"]: _norm_text(m["text"]) for m in case["messages"]}
    must = case["expected"].get("mustCite") or []
    covered = sum(any(text[k] and (text[k] in s or s in text[k]) for s in surfaced if s) for k in must)
    stats = any(c["name"] == "survey_get_stats" for c in calls)
    searches = sum(c["name"] == "evidence_search" for c in calls)
    return {"calls": len(calls), "stats_called": stats, "searches": searches,
            "verify_called": any(c["name"] == "evidence_verify" for c in calls),
            "key_coverage": ratio(covered, len(must)) if must else 1.0, "wrong_revision_calls": wrong_rev,
            "duplicate_calls": duplicates, "empty_results": empty,
            "compliant": stats and searches >= 1 and wrong_rev == 0}


def _traj(items: list[tuple[dict, int]]) -> dict:
    calls = sum(t["calls"] for t, _ in items)
    per_run = sorted(t["calls"] for t, _ in items)
    return {
        "runs": len(items),
        "compliance": ratio(sum(t["compliant"] for t, _ in items), len(items)),
        "stats_called": ratio(sum(t["stats_called"] for t, _ in items), len(items)),
        "search_called": ratio(sum(t["searches"] >= 1 for t, _ in items), len(items)),
        "verify_called": ratio(sum(t["verify_called"] for t, _ in items), len(items)),
        "key_coverage": statistics.mean(t["key_coverage"] for t, _ in items) if items else 0.0,
        "wrong_revision_rate": ratio(sum(t["wrong_revision_calls"] for t, _ in items), calls),
        "duplicate_rate": ratio(sum(t["duplicate_calls"] for t, _ in items), calls),
        "empty_rate": ratio(sum(t["empty_results"] for t, _ in items), calls),
        "failed_rate": ratio(sum(f for _, f in items), calls),
        "calls_per_run": {"mean": ratio(calls, len(items)),
                          "p50": per_run[max(0, -(-len(per_run) // 2) - 1)] if per_run else 0,
                          "max": per_run[-1] if per_run else 0},
    }


def trajectory_summary(items: list[tuple[str, dict, int]]) -> dict:
    by = defaultdict(list)
    for scenario, t, failed in items:
        by[scenario].append((t, failed))
    return {"all": _traj([(t, f) for _, t, f in items]), "by_scenario": {k: _traj(v) for k, v in sorted(by.items())}}


# ---------------------------------------------------------------- loading and report

def load(group_dir: Path) -> tuple[list[dict], list[dict], dict]:
    rows, turns, contexts = [], [], defaultdict(list)
    for batch in sorted(p for p in group_dir.iterdir() if p.is_dir()):
        with open(batch / "eval-runs.csv", encoding="utf-8") as f:
            rows += list(csv.DictReader(f))
        with open(batch / "eval-turns.csv", encoding="utf-8") as f:
            turns += list(csv.DictReader(f))
        with gzip.open(batch / "eval-contexts.jsonl.gz", "rt", encoding="utf-8") as f:
            for line in f:
                rec = json.loads(line)
                contexts[rec["run_id"]].append(rec)
    return rows, turns, contexts


def compute(group_dir: Path, cases: dict) -> dict:
    rows, turns, contexts = load(group_dir)
    research = [r for r in rows if r["kind"] == "research"]
    traj = trajectory_summary([(r["scenario"], trajectory(contexts.get(r["run_id"], []), cases[r["case_id"]]),
                                int(n(r["failed_tool_calls"]))) for r in research])
    return {"evidence": evidence(rows), "trajectory": traj, "stability": stability(rows),
            "efficiency": efficiency(rows, turns), "confusion": confusion(rows)}


def pct(x: float) -> str:
    return f"{100 * x:.1f}%"


def report(results: dict) -> str:
    g = list(results)
    out = []

    def table(title, rows):
        out.extend(["", f"### {title}", "", "| | " + " | ".join(g) + " |", "|---|" + "---|" * len(g)])
        for label, f in rows:
            out.append(f"| {label} | " + " | ".join(f(results[k]) for k in g) + " |")

    table("1. 证据（成功的调研 Run）", [
        ("Run 数", lambda r: str(r["evidence"]["all"]["runs"])),
        ("关键证据召回率", lambda r: pct(r["evidence"]["all"]["key_recall"])),
        ("引用精确度（有效 / 全部）", lambda r: pct(r["evidence"]["all"]["citation_precision"])),
        ("must_not_cite 引用 / 全部引用", lambda r: pct(r["evidence"]["all"]["must_not_cite_rate"])),
        ("跨版本引用 / 全部引用", lambda r: pct(r["evidence"]["all"]["cross_revision_rate"])),
        ("有越界引用的 Run", lambda r: str(r["evidence"]["all"]["runs_out_of_bounds"])),
    ])
    scen = sorted(results[g[0]]["evidence"]["by_scenario"])
    table("1. 证据：按场景（关键证据召回率 / 引用精确度 / 越界 Run）", [
        (s, lambda r, s=s: (lambda e: f"{pct(e['key_recall'])} / {pct(e['citation_precision'])} / "
                                      f"{e['runs_out_of_bounds']}")(r["evidence"]["by_scenario"].get(s, {
                                          "key_recall": 0, "citation_precision": 0, "runs_out_of_bounds": 0})))
        for s in scen])
    table("2. 工具轨迹（全部调研 Run）", [
        ("符合轨迹标准的 Run", lambda r: pct(r["trajectory"]["all"]["compliance"])),
        ("调用了 survey_get_stats", lambda r: pct(r["trajectory"]["all"]["stats_called"])),
        ("至少一次 evidence_search", lambda r: pct(r["trajectory"]["all"]["search_called"])),
        ("调用了 evidence_verify（不要求）", lambda r: pct(r["trajectory"]["all"]["verify_called"])),
        ("关键证据检索覆盖率（均值）", lambda r: pct(r["trajectory"]["all"]["key_coverage"])),
        ("重复调用 / 全部调用", lambda r: pct(r["trajectory"]["all"]["duplicate_rate"])),
        ("无结果的检索 / 全部调用", lambda r: pct(r["trajectory"]["all"]["empty_rate"])),
        ("失败调用 / 全部调用", lambda r: pct(r["trajectory"]["all"]["failed_rate"])),
        ("越权版本调用 / 全部调用", lambda r: pct(r["trajectory"]["all"]["wrong_revision_rate"])),
        ("每 Run 工具调用（均值 / 中位 / 最多）", lambda r: (lambda c: f"{c['mean']:.2f} / {c['p50']} / {c['max']}")(
            r["trajectory"]["all"]["calls_per_run"])),
    ])
    scen = sorted(results[g[0]]["trajectory"]["by_scenario"])
    table("2. 工具轨迹：按场景（符合标准 / 关键证据检索覆盖率 / 重复率）", [
        (s, lambda r, s=s: (lambda t: f"{pct(t['compliance'])} / {pct(t['key_coverage'])} / {pct(t['duplicate_rate'])}")(
            r["trajectory"]["by_scenario"][s])) for s in scen])
    table("3. 稳定性（35 个案例 × 3 次）", [
        ("单次正确率", lambda r: pct(r["stability"]["all"]["single_accuracy"])),
        ("pass^3（3 次全对的案例）", lambda r: pct(r["stability"]["all"]["pass3"])),
        ("结论一致率（3 次答案相同的案例）", lambda r: pct(r["stability"]["all"]["consistency"])),
    ])
    scen = sorted(results[g[0]]["stability"]["by_scenario"])
    table("3. 稳定性：按场景（单次正确率 / pass^3 / 一致率）", [
        (s, lambda r, s=s: (lambda t: f"{pct(t['single_accuracy'])} / {pct(t['pass3'])} / {pct(t['consistency'])}")(
            r["stability"]["by_scenario"][s])) for s in scen])
    table("4. 效率（全部调研 Run）", [
        ("正确数 / Run 数", lambda r: f"{r['efficiency']['correct']} / {r['efficiency']['runs']}"),
        ("每个正确答案的成本", lambda r: f"${r['efficiency']['cost_per_correct']:.5f}"),
        ("每个正确答案的输入 / 输出 token", lambda r: f"{r['efficiency']['tokens_in_per_correct']:.0f} / "
                                                   f"{r['efficiency']['tokens_out_per_correct']:.0f}"),
        ("轮数分布", lambda r: "，".join(f"{k} 轮 {v}" for k, v in r["efficiency"]["turns"].items())),
    ])
    turns = sorted(set().union(*(results[k]["efficiency"]["input_by_turn"] for k in g)))
    table("4. 效率：按轮次的平均输入 token", [
        (f"第 {t} 轮", lambda r, t=t: f"{r['efficiency']['input_by_turn'][t]:.0f}"
         if t in r["efficiency"]["input_by_turn"] else "-") for t in turns])
    for k in g:
        m = results[k]["confusion"]
        cols = LABELS + ["FAILED"]
        out.extend(["", f"### 5. 混淆矩阵（{k}，行 = 标注，列 = 预测）", "", "| 标注 \\ 预测 | " + " | ".join(cols) + " |",
                    "|---|" + "---|" * len(cols)])
        for e in LABELS:
            out.append(f"| {e} | " + " | ".join(str(m.get((e, p), 0)) for p in cols) + " |")
    return "\n".join(out).lstrip("\n") + "\n"


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    with open(CASES, encoding="utf-8") as f:
        cases = {c["id"]: c for c in json.load(f)["cases"]}
    sys.stdout.write(report({name: compute(path, cases) for name, path in GROUPS.items()}))


if __name__ == "__main__":
    main()
