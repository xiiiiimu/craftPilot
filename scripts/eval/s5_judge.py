"""S5-2: do the cited messages support the conclusion? A model judge scores every (conclusion, cited message) pair;
the merchant checks 50 of them by hand and the agreement decides whether the judge's scores are used.

Usage (from the repository root):
  python scripts/eval/s5_judge.py pairs  <runs_dir> [<runs_dir> ...] --out pairs.jsonl
  python scripts/eval/s5_judge.py sample pairs.jsonl --n 50 --seed 20261206 --out human-sheet.csv
  python scripts/eval/s5_judge.py judge  pairs.jsonl --out judgments.jsonl [--max-total-tokens N]
  python scripts/eval/s5_judge.py agree  human-sheet.csv judgments.jsonl
  python scripts/eval/s5_judge.py report judgments.jsonl pairs.jsonl

Pairs come from eval-runs.csv: every SUCCEEDED research run, one pair per cited dataset message (the conclusion is
the recommendation plus the summary). The human sheet is drawn from the pairs only, stratified by scenario, so it
cannot depend on the judge; it shows the conclusion and the evidence text but no judge label.

Judge: DeepSeek (OpenAI-compatible) first, a different model family from the gpt-4o-mini under test. Keys come from
the environment or the repository's .env (environment wins) and are never printed: CRAFTPILOT_JUDGE_API_KEY,
CRAFTPILOT_JUDGE_BASE_URL (default https://api.deepseek.com), CRAFTPILOT_JUDGE_MODEL (default deepseek-chat). If no
DeepSeek key is set or the first call fails, it falls back to gpt-4o with CRAFTPILOT_OPENAI_API_KEY and records that
judge and model under test are both OpenAI models. One judge is used for a whole run, never a mix.
"""

from __future__ import annotations

import argparse
import csv
import json
import math
import os
import random
import sys
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable

ROOT = Path(__file__).resolve().parents[2]
LABELS = ("SUPPORTS", "PARTIAL", "CONTRADICTS", "IRRELEVANT")
ALIASES = {"支持": "SUPPORTS", "部分支持": "PARTIAL", "不支持": "CONTRADICTS", "无关": "IRRELEVANT"}
SUPPORTED = {"SUPPORTS", "PARTIAL"}
RUBRIC = Path(__file__).resolve().parent / "s5_judge_rubric.md"
SHEET_COLUMNS = ["pair_id", "scenario", "objective", "conclusion", "evidence", "human_label", "note"]


# ---------------------------------------------------------------- pairs and the human sheet

def load_cases(path: Path) -> dict:
    with open(path, encoding="utf-8") as f:
        return {c["id"]: c for c in json.load(f)["cases"]}


def build_pairs(batches: list[list[dict]], cases: dict) -> tuple[list[dict], dict]:
    """One pair per cited dataset message of each SUCCEEDED research run; other citations are counted, not paired."""
    pairs, skipped = [], Counter()
    for rows in batches:
        for r in rows:
            if r.get("kind") != "research" or r.get("status") != "SUCCEEDED":
                continue
            case = cases[r["case_id"]]
            text = {m["key"]: m["text"] for m in case["messages"]}
            for key in [k for k in (r.get("cited_messages") or "").split(";") if k]:
                if key not in text:
                    skipped[key] += 1
                    continue
                pairs.append({
                    "pair_id": f"{r['run_id']}:{key}",
                    "run_id": r["run_id"],
                    "case_id": r["case_id"],
                    "scenario": r.get("scenario") or case.get("scenario", ""),
                    "repeat": r.get("repeat", ""),
                    "recommendation": r.get("predicted_recommendation", ""),
                    "recommendation_correct": r.get("recommendation_correct", ""),
                    "objective": case.get("objective", ""),
                    "conclusion": f"{r.get('predicted_recommendation', '')}：{r.get('final_summary', '')}",
                    "message_key": key,
                    "evidence": text[key],
                })
    return pairs, dict(skipped)


def stratified_sample(pairs: list[dict], n: int, seed: int) -> list[dict]:
    """n pairs, every scenario at least once (when n allows), the rest proportional; uses pair_id and scenario only."""
    groups = defaultdict(list)
    for p in sorted(pairs, key=lambda p: p["pair_id"]):
        groups[p["scenario"]].append(p)
    total = sum(len(g) for g in groups.values())
    n = min(n, total)
    quota = {s: math.floor(n * len(g) / total) for s, g in groups.items()}
    if n >= len(groups):
        for s in quota:
            quota[s] = max(quota[s], 1)
    while sum(quota.values()) > n:
        largest = max(quota, key=lambda s: (quota[s], s))
        quota[largest] -= 1
    rest = sorted(groups, key=lambda s: (-(n * len(groups[s]) / total - math.floor(n * len(groups[s]) / total)), s))
    i = 0
    while sum(quota.values()) < n:
        s = rest[i % len(rest)]
        if quota[s] < len(groups[s]):
            quota[s] += 1
        i += 1
    rng = random.Random(seed)
    out = []
    for s in sorted(groups):
        out += rng.sample(groups[s], quota[s])
    rng.shuffle(out)
    return out


def write_sheet(sample: list[dict], path: Path) -> None:
    """The merchant's sheet: no judge label or reason, UTF-8 with BOM so Excel opens it."""
    with open(path, "w", encoding="utf-8-sig", newline="") as f:
        w = csv.DictWriter(f, fieldnames=SHEET_COLUMNS, extrasaction="ignore")
        w.writeheader()
        for p in sample:
            w.writerow({**{k: p.get(k, "") for k in SHEET_COLUMNS}, "human_label": "", "note": ""})


# ---------------------------------------------------------------- agreement

def agreement(human: list[str], judge: list[str]) -> dict:
    if len(human) != len(judge):
        raise ValueError("label lists differ in length")
    for label in human + judge:
        if label not in LABELS and label != "INVALID":
            raise ValueError(f"unknown label {label!r}")
    n = len(human)
    exact = sum(h == m for h, m in zip(human, judge)) / n
    hb = ["S" if h in SUPPORTED else "N" for h in human]
    jb = ["S" if m in SUPPORTED else "N" for m in judge]
    return {"n": n, "exact": exact, "kappa": kappa(human, judge),
            "binary_exact": sum(a == b for a, b in zip(hb, jb)) / n, "binary_kappa": kappa(hb, jb),
            "confusion": {f"{h}->{m}": c for (h, m), c in sorted(Counter(zip(human, judge)).items())}}


def kappa(a: list[str], b: list[str]) -> float:
    n = len(a)
    observed = sum(x == y for x, y in zip(a, b)) / n
    ca, cb = Counter(a), Counter(b)
    expected = sum(ca[k] * cb[k] for k in set(ca) | set(cb)) / (n * n)
    return 1.0 if expected == 1 else (observed - expected) / (1 - expected)


# ---------------------------------------------------------------- the judge

class JudgeError(RuntimeError):
    """A failed judge call. The message carries the HTTP status or error type only, never headers or bodies."""


Post = Callable[[str, dict, dict], tuple[int, dict]]


def http_post(url: str, headers: dict, body: dict) -> tuple[int, dict]:
    req = urllib.request.Request(url, data=json.dumps(body).encode("utf-8"), method="POST",
                                 headers={**headers, "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as ex:
        return ex.code, {}
    except (urllib.error.URLError, TimeoutError, OSError) as ex:
        raise JudgeError(f"judge call failed: {type(ex).__name__}") from None


@dataclass
class Provider:
    family: str
    base_url: str
    model: str
    key: str = field(repr=False)

    def url(self) -> str:
        base = self.base_url.rstrip("/")
        return base + "/chat/completions" if self.family == "deepseek" or base.endswith("/v1") \
            else base + "/v1/chat/completions"

    def describe(self) -> dict:
        return {"family": self.family, "baseUrl": self.base_url, "model": self.model, "key": "CONFIGURED"}


def providers(env: dict) -> tuple[Provider | None, Provider | None]:
    ds_key = env.get("CRAFTPILOT_JUDGE_API_KEY")
    first = Provider("deepseek", env.get("CRAFTPILOT_JUDGE_BASE_URL") or "https://api.deepseek.com",
                     env.get("CRAFTPILOT_JUDGE_MODEL") or "deepseek-chat", ds_key) if ds_key else None
    oa_key = env.get("CRAFTPILOT_OPENAI_API_KEY")
    fallback = Provider("openai", env.get("CRAFTPILOT_OPENAI_BASE_URL") or "https://api.openai.com", "gpt-4o",
                        oa_key) if oa_key else None
    return first, fallback


class Judge:
    def __init__(self, base_url: str, key: str, model: str, post: Post = http_post, url: str | None = None):
        self._url = url or base_url.rstrip("/") + "/chat/completions"
        self._key = key
        self.model = model
        self._post = post

    def judge(self, pair: dict, rubric: str) -> dict:
        body = {
            "model": self.model,
            "temperature": 0,
            "response_format": {"type": "json_object"},
            "messages": [
                {"role": "system", "content": rubric + "\n\n只输出一个 JSON 对象："
                    '{"label": "SUPPORTS|PARTIAL|CONTRADICTS|IRRELEVANT", "reason": "一句话理由"}'},
                {"role": "user", "content": f"调研目标：{pair['objective']}\n\n结论：{pair['conclusion']}\n\n"
                                            f"证据：{pair['evidence']}"},
            ],
        }
        status, data = self._post(self._url, {"Authorization": f"Bearer {self._key}"}, body)
        if status != 200:
            raise JudgeError(f"judge call failed: HTTP {status}")
        content = ((data.get("choices") or [{}])[0].get("message") or {}).get("content") or ""
        try:
            parsed = json.loads(content)
            label = str(parsed.get("label", "")).strip().upper()
            reason = str(parsed.get("reason", ""))
        except (ValueError, AttributeError):
            label, reason = "", ""
        usage = data.get("usage") or {}
        return {"pair_id": pair["pair_id"], "label": label if label in LABELS else "INVALID", "reason": reason,
                "raw": content[:500] if label not in LABELS else "", "model": self.model,
                "input_tokens": usage.get("prompt_tokens", 0), "output_tokens": usage.get("completion_tokens", 0)}


def load_env() -> dict:
    env = {}
    dot = ROOT / ".env"
    if dot.is_file():
        for raw in dot.read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if line and not line.startswith("#") and "=" in line:
                k, _, v = line.removeprefix("export ").partition("=")
                env[k.strip()] = v.strip().strip('"').strip("'")
    env.update({k: v for k, v in os.environ.items() if v})
    return env


# ---------------------------------------------------------------- commands

def read_jsonl(path: Path) -> list[dict]:
    if not path.exists():
        return []
    with open(path, encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def cmd_pairs(args) -> None:
    cases = load_cases(Path(args.cases))
    batches = []
    for d in args.runs:
        for f in sorted(Path(d).rglob("eval-runs.csv")):
            with open(f, encoding="utf-8") as fh:
                batches.append(list(csv.DictReader(fh)))
    pairs, skipped = build_pairs(batches, cases)
    with open(args.out, "w", encoding="utf-8", newline="\n") as f:
        for p in pairs:
            f.write(json.dumps(p, ensure_ascii=False) + "\n")
    print(f"{len(pairs)} pairs from {len({p['run_id'] for p in pairs})} runs; skipped citations: {skipped or 'none'}")


def cmd_sample(args) -> None:
    sample = stratified_sample(read_jsonl(Path(args.pairs)), args.n, args.seed)
    write_sheet(sample, Path(args.out))
    print(f"{len(sample)} pairs: " + ", ".join(f"{k} {v}" for k, v in sorted(Counter(p['scenario'] for p in sample).items())))


def cmd_judge(args) -> None:
    pairs = read_jsonl(Path(args.pairs))
    out = Path(args.out)
    done = {j["pair_id"] for j in read_jsonl(out)}
    rubric = RUBRIC.read_text(encoding="utf-8")
    first, fallback = providers(load_env())
    chosen, note = None, ""
    for p in [x for x in (first, fallback) if x]:
        judge = Judge(p.base_url, p.key, p.model, url=p.url())
        try:
            judge.judge(pairs[0], rubric)  # preflight on a real pair; its result is judged again below
            chosen = p
            break
        except JudgeError as ex:
            note = f"{p.family} unavailable ({ex})"
            print(note, file=sys.stderr)
    if chosen is None:
        raise SystemExit("no judge available: set CRAFTPILOT_JUDGE_API_KEY (DeepSeek) or CRAFTPILOT_OPENAI_API_KEY")
    meta = {"judge": chosen.describe(), "fallbackNote": note,
            "sameFamilyAsModelUnderTest": chosen.family == "openai", "rubric": RUBRIC.name}
    Path(str(out) + ".meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")
    judge = Judge(chosen.base_url, chosen.key, chosen.model, url=chosen.url())
    tokens = sum(j.get("input_tokens", 0) + j.get("output_tokens", 0) for j in read_jsonl(out))
    with open(out, "a", encoding="utf-8", newline="\n") as f:
        for p in pairs:
            if p["pair_id"] in done:
                continue
            if tokens >= args.max_total_tokens:
                print(f"stopped: max-total-tokens {args.max_total_tokens} reached", file=sys.stderr)
                break
            result = judge.judge(p, rubric)
            tokens += result["input_tokens"] + result["output_tokens"]
            f.write(json.dumps(result, ensure_ascii=False) + "\n")
            f.flush()
    print(f"judge {chosen.family}/{chosen.model}: {len(read_jsonl(out))} judgments, {tokens} tokens")


def cmd_agree(args) -> None:
    with open(args.sheet, encoding="utf-8-sig") as f:
        sheet = [r for r in csv.DictReader(f) if r["human_label"].strip()]
    judged = {j["pair_id"]: j["label"] for j in read_jsonl(Path(args.judgments))}
    human = [ALIASES.get(r["human_label"].strip(), r["human_label"].strip().upper()) for r in sheet]
    model = [judged[r["pair_id"]] for r in sheet]
    print(json.dumps(agreement(human, model), ensure_ascii=False, indent=2))


def cmd_report(args) -> None:
    judged = read_jsonl(Path(args.judgments))
    pairs = {p["pair_id"]: p for p in read_jsonl(Path(args.pairs))}
    valid = [j for j in judged if j["label"] in LABELS]

    def rates(items):
        n = len(items)
        c = Counter(j["label"] for j in items)
        return {"n": n, **{k: c[k] for k in LABELS},
                "supports_rate": c["SUPPORTS"] / n if n else 0.0,
                "supports_or_partial_rate": (c["SUPPORTS"] + c["PARTIAL"]) / n if n else 0.0}

    by_scenario = defaultdict(list)
    by_correct = defaultdict(list)
    for j in valid:
        p = pairs[j["pair_id"]]
        by_scenario[p["scenario"]].append(j)
        by_correct[p["recommendation_correct"] or "-"].append(j)
    print(json.dumps({"judged": len(judged), "invalid": len(judged) - len(valid), "all": rates(valid),
                      "byScenario": {k: rates(v) for k, v in sorted(by_scenario.items())},
                      "byRecommendationCorrect": {k: rates(v) for k, v in sorted(by_correct.items())},
                      "tokens": {"input": sum(j.get("input_tokens", 0) for j in judged),
                                 "output": sum(j.get("output_tokens", 0) for j in judged)}},
                     ensure_ascii=False, indent=2))


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("pairs")
    p.add_argument("runs", nargs="+")
    p.add_argument("--cases", default=str(ROOT / "backend/src/test/resources/eval/research-cases-v3.json"))
    p.add_argument("--out", required=True)
    p = sub.add_parser("sample")
    p.add_argument("pairs")
    p.add_argument("--n", type=int, default=50)
    p.add_argument("--seed", type=int, default=20261206)
    p.add_argument("--out", required=True)
    p = sub.add_parser("judge")
    p.add_argument("pairs")
    p.add_argument("--out", required=True)
    p.add_argument("--max-total-tokens", type=int, default=1_000_000)
    p = sub.add_parser("agree")
    p.add_argument("sheet")
    p.add_argument("judgments")
    p = sub.add_parser("report")
    p.add_argument("judgments")
    p.add_argument("pairs")
    args = ap.parse_args()
    {"pairs": cmd_pairs, "sample": cmd_sample, "judge": cmd_judge, "agree": cmd_agree, "report": cmd_report}[args.cmd](args)


if __name__ == "__main__":
    main()
