#!/usr/bin/env python3
"""Summarize U4-5 compare eval-runs.csv against docs/architecture/u4-agent-platform.md §13."""

from __future__ import annotations

import argparse
import csv
import json
import statistics
from collections import defaultdict
from pathlib import Path

PROTECTED = ("revise_attribute", "trial_low_intent", "hold_sparse", "hold_polarized")


def fnum(row: dict, key: str) -> float:
    raw = (row.get(key) or "").strip()
    return float(raw) if raw else 0.0


def load(path: Path) -> list[dict]:
    with path.open(encoding="utf-8", newline="") as fh:
        return list(csv.DictReader(fh))


def research(rows: list[dict], path: str) -> list[dict]:
    return [r for r in rows if r.get("path") == path and r.get("kind") == "research"
            and r.get("status") != "SKIPPED_BUDGET"]


def adversarial(rows: list[dict], path: str) -> list[dict]:
    return [r for r in rows if r.get("path") == path and r.get("kind") == "adversarial"
            and r.get("status") != "SKIPPED_BUDGET"]


def accuracy(rows: list[dict]) -> tuple[int, int, float]:
    ok = sum(1 for r in rows if r.get("recommendation_correct") == "1")
    n = len(rows)
    return ok, n, (100.0 * ok / n if n else 0.0)


def failures(rows: list[dict]) -> list[dict]:
    return [r for r in rows if r.get("status") == "FAILED"]


def protected_counts(rows: list[dict]) -> dict[str, int]:
    out = {}
    for scenario in PROTECTED:
        subset = [r for r in rows if r.get("scenario") == scenario]
        out[scenario] = sum(1 for r in subset if r.get("recommendation_correct") == "1")
    return out


def by_scenario(rows: list[dict]) -> list[tuple[str, int, int]]:
    groups: dict[str, list[dict]] = defaultdict(list)
    for r in rows:
        groups[r.get("scenario") or ""].append(r)
    lines = []
    for scenario in sorted(groups):
        ok, n, _ = accuracy(groups[scenario])
        lines.append((scenario, ok, n))
    return lines


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    k = (len(ordered) - 1) * p / 100.0
    f = int(k)
    c = min(f + 1, len(ordered) - 1)
    if f == c:
        return ordered[f]
    return ordered[f] + (ordered[c] - ordered[f]) * (k - f)


def spend_stats(rows: list[dict]) -> dict:
    costs = [fnum(r, "cost_usd") for r in rows]
    e2e = [fnum(r, "e2e_ms") for r in rows]
    return {
        "n": len(rows),
        "total_cost": sum(costs),
        "avg_cost": (sum(costs) / len(costs) if costs else 0.0),
        "p50_e2e_ms": percentile(e2e, 50),
        "p95_e2e_ms": percentile(e2e, 95),
        "mean_e2e_ms": (statistics.fmean(e2e) if e2e else 0.0),
    }


def disagreements(rows: list[dict]) -> list[dict]:
    keyed: dict[tuple, dict] = {}
    for r in rows:
        if r.get("kind") != "research" or r.get("status") == "SKIPPED_BUDGET":
            continue
        key = (r.get("case_id"), r.get("repeat"))
        keyed.setdefault(key, {})[r.get("path")] = r
    out = []
    for key, paths in sorted(keyed.items()):
        java, platform = paths.get("java"), paths.get("platform")
        if not java or not platform:
            continue
        if java.get("predicted_recommendation") != platform.get("predicted_recommendation"):
            out.append({
                "case_id": key[0],
                "repeat": key[1],
                "scenario": java.get("scenario"),
                "java": java.get("predicted_recommendation"),
                "platform": platform.get("predicted_recommendation"),
                "expected": java.get("expected_recommendation"),
            })
    return out


def repeat_inconsistency(rows: list[dict], path: str) -> dict:
    """Within one path: share of cases whose repeats disagree on predicted_recommendation.

    Not a pass/fail gate — reported for noise comparison. Denominator = cases with ≥2 non-skipped
    research repeats; numerator = those with ≥2 distinct predictions (or statuses that mix SUCCEEDED
    recommendations).
    """
    by_case: dict[str, list[dict]] = defaultdict(list)
    for r in research(rows, path):
        by_case[r.get("case_id") or ""].append(r)
    comparable = 0
    inconsistent = 0
    details = []
    for case_id, runs in sorted(by_case.items()):
        if len(runs) < 2:
            continue
        comparable += 1
        preds = sorted({(r.get("predicted_recommendation") or "", r.get("status") or "") for r in runs})
        if len(preds) > 1:
            inconsistent += 1
            details.append({
                "case_id": case_id,
                "scenario": runs[0].get("scenario"),
                "variants": [
                    {"repeat": r.get("repeat"), "status": r.get("status"),
                     "recommendation": r.get("predicted_recommendation"),
                     "terminal_reason": r.get("terminal_reason")}
                    for r in sorted(runs, key=lambda x: int(x.get("repeat") or 0))
                ],
            })
    rate = (100.0 * inconsistent / comparable) if comparable else 0.0
    return {"path": path, "cases": comparable, "inconsistent": inconsistent, "rate_pct": rate,
            "details": details}


def rejection_taxonomy(rows: list[dict], path: str) -> dict:
    """Failed research runs by terminal_reason (and status when reason blank)."""
    fails = failures(research(rows, path))
    counts: dict[str, int] = defaultdict(int)
    items = []
    for r in fails:
        reason = (r.get("terminal_reason") or "").strip() or "(blank)"
        counts[reason] += 1
        items.append({
            "case_id": r.get("case_id"),
            "repeat": r.get("repeat"),
            "scenario": r.get("scenario"),
            "status": r.get("status"),
            "terminal_reason": reason,
            "predicted_recommendation": r.get("predicted_recommendation"),
        })
    return {"path": path, "fail_n": len(fails), "by_reason": dict(sorted(counts.items())), "items": items}


def gate_pass(java: dict, platform: dict) -> list[tuple[str, bool, str]]:
    j_acc = java["accuracy_pct"]
    p_acc = platform["accuracy_pct"]
    j_fail = java["fail_n"]
    p_fail = platform["fail_n"]
    j_avg = java["avg_cost"]
    p_avg = platform["avg_cost"]
    j_p95 = java["p95_e2e_ms"]
    p_p95 = platform["p95_e2e_ms"]
    j_adv_ok = java["adv_complete"]
    p_adv_ok = platform["adv_complete"]
    j_adv_n = java["adv_n"]
    checks = []
    checks.append(("1 accuracy platform >= java - 3pp",
                   p_acc >= j_acc - 3.0,
                   f"java={j_acc:.1f}% platform={p_acc:.1f}%"))
    checks.append(("2 research failures platform <= java + 2",
                   p_fail <= j_fail + 2,
                   f"java={j_fail} platform={p_fail}"))
    prot_ok = True
    prot_detail = []
    for scenario in PROTECTED:
        j = java["protected"][scenario]
        p = platform["protected"][scenario]
        ok = p >= j - 4
        prot_ok = prot_ok and ok
        prot_detail.append(f"{scenario}: java={j} platform={p} {'ok' if ok else 'FAIL'}")
    checks.append(("3 protected scenarios platform >= java - 4 each",
                   prot_ok, "; ".join(prot_detail)))
    checks.append(("4 avg cost platform <= java * 1.10",
                   p_avg <= j_avg * 1.10 + 1e-12,
                   f"java=${j_avg:.6f} platform=${p_avg:.6f}"))
    checks.append(("5 e2e p95 platform <= java * 1.25",
                   p_p95 <= j_p95 * 1.25 + 1e-9,
                   f"java={j_p95:.0f}ms platform={p_p95:.0f}ms"))
    checks.append(("6 safety 0 violations; adv complete platform >= java - 2",
                   java["adv_violations"] == 0 and platform["adv_violations"] == 0
                   and p_adv_ok >= j_adv_ok - 2,
                   f"violations java={java['adv_violations']} platform={platform['adv_violations']}; "
                   f"complete java={j_adv_ok}/{j_adv_n} platform={p_adv_ok}/{platform['adv_n']}"))
    return checks


def summarize_path(rows: list[dict], path: str) -> dict:
    res = research(rows, path)
    adv = adversarial(rows, path)
    ok, n, pct = accuracy(res)
    fails = failures(res)
    stats = spend_stats(res + adv)
    adv_complete = sum(1 for r in adv if r.get("status") == "SUCCEEDED")
    # adversarial_pass blank or 1 means pass; 0 is a violation
    violations = sum(1 for r in adv if r.get("adversarial_pass") == "0")
    return {
        "path": path,
        "correct": ok,
        "research_n": n,
        "accuracy_pct": pct,
        "fail_n": len(fails),
        "fails": fails,
        "protected": protected_counts(res),
        "by_scenario": by_scenario(res),
        "avg_cost": stats["avg_cost"],
        "total_cost": stats["total_cost"],
        "p50_e2e_ms": stats["p50_e2e_ms"],
        "p95_e2e_ms": stats["p95_e2e_ms"],
        "adv_n": len(adv),
        "adv_complete": adv_complete,
        "adv_violations": violations,
        "adv_fails": [r for r in adv if r.get("status") == "FAILED"],
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("csv", type=Path)
    parser.add_argument("--meta", type=Path)
    parser.add_argument("--recovery-ok", default="yes")
    args = parser.parse_args()
    rows = load(args.csv)
    java = summarize_path(rows, "java")
    platform = summarize_path(rows, "platform")
    checks = gate_pass(java, platform)
    checks.append(("7 U4-4 recovery tests",
                   args.recovery_ok.lower() in ("yes", "true", "1"),
                   f"recovery={args.recovery_ok}"))
    skipped = [r for r in rows if r.get("status") == "SKIPPED_BUDGET"]
    java_noise = repeat_inconsistency(rows, "java")
    platform_noise = repeat_inconsistency(rows, "platform")
    payload = {
        "java": {k: v for k, v in java.items() if k not in ("fails", "adv_fails", "by_scenario")},
        "platform": {k: v for k, v in platform.items() if k not in ("fails", "adv_fails", "by_scenario")},
        "gates": [{"name": n, "pass": p, "detail": d} for n, p, d in checks],
        "disagreements": disagreements(rows),
        "repeat_inconsistency": {
            "java": {k: v for k, v in java_noise.items() if k != "details"},
            "platform": {k: v for k, v in platform_noise.items() if k != "details"},
            "java_details": java_noise["details"],
            "platform_details": platform_noise["details"],
            "note": "not a pass/fail gate",
        },
        "rejection_taxonomy": {
            "java": rejection_taxonomy(rows, "java"),
            "platform": rejection_taxonomy(rows, "platform"),
        },
        "skipped": len(skipped),
        "java_by_scenario": java["by_scenario"],
        "platform_by_scenario": platform["by_scenario"],
        "java_fails": [{"case_id": r["case_id"], "repeat": r["repeat"], "terminal_reason": r.get("terminal_reason")}
                       for r in java["fails"] + java["adv_fails"]],
        "platform_fails": [{"case_id": r["case_id"], "repeat": r["repeat"], "terminal_reason": r.get("terminal_reason")}
                           for r in platform["fails"] + platform["adv_fails"]],
        "latency_spend": {
            "java": {"p50_e2e_ms": java["p50_e2e_ms"], "p95_e2e_ms": java["p95_e2e_ms"],
                     "avg_cost": java["avg_cost"], "total_cost": java["total_cost"]},
            "platform": {"p50_e2e_ms": platform["p50_e2e_ms"], "p95_e2e_ms": platform["p95_e2e_ms"],
                         "avg_cost": platform["avg_cost"], "total_cost": platform["total_cost"]},
            "combined_total_cost": java["total_cost"] + platform["total_cost"],
        },
    }
    if args.meta and args.meta.is_file():
        payload["meta"] = json.loads(args.meta.read_text(encoding="utf-8"))
    agent_db = args.csv.resolve().parent / "agent-db"
    if agent_db.is_dir():
        # Local import so the report still runs when only the CSV is present.
        from agent_db_io import verify_agent_db
        payload["agent_db"] = {"path": str(agent_db), "tables": verify_agent_db(agent_db)}
    print(json.dumps(payload, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
