"""U6-1: citation support self-check before final validation."""

from __future__ import annotations

import json
import re
from typing import Any

from ..validate.final import parse_final

SUPPORTING = frozenset({"SUPPORTS", "PARTIAL"})
GRADES = frozenset({"SUPPORTS", "PARTIAL", "CONTRADICTS", "IRRELEVANT"})
GRADE_RE = re.compile(r"\b(SUPPORTS|PARTIAL|CONTRADICTS|IRRELEVANT)\b", re.I)

JUDGE_SYSTEM = (
    "You are a citation judge for CraftPilot. For each evidence id, output one line: "
    "<evidenceId> <SUPPORTS|PARTIAL|CONTRADICTS|IRRELEVANT>. "
    "SUPPORTS/PARTIAL = supports the recommendation direction; "
    "CONTRADICTS/IRRELEVANT = does not. Use only the provided texts. No tools."
)


def support_rate(grades: dict[str, str]) -> float:
    if not grades:
        return 0.0
    ok = sum(1 for g in grades.values() if g in SUPPORTING)
    return ok / len(grades)


def insufficient(grades: dict[str, str], *, threshold: float = 0.5) -> bool:
    if not grades:
        return True
    if any(g not in SUPPORTING for g in grades.values()):
        # any non-supporting id counts as insufficient (strict)
        if any(g in {"CONTRADICTS", "IRRELEVANT"} for g in grades.values()):
            return True
    return support_rate(grades) < threshold


def parse_judge_response(content: str | None, evidence_ids: list[str]) -> dict[str, str]:
    out: dict[str, str] = {}
    text = content or ""
    for eid in evidence_ids:
        out[eid] = "IRRELEVANT"
        for line in text.splitlines():
            if eid in line:
                m = GRADE_RE.search(line)
                if m:
                    out[eid] = m.group(1).upper()
                break
    # fallback: scan global grades in order
    if all(v == "IRRELEVANT" for v in out.values()) and evidence_ids:
        found = [m.group(1).upper() for m in GRADE_RE.finditer(text)]
        for i, eid in enumerate(evidence_ids):
            if i < len(found):
                out[eid] = found[i]
    return out


def fallback_hold_content(previous: str | None) -> str:
    parsed = parse_final(previous) or {}
    ids = list(parsed.get("evidenceIds") or [])
    return json.dumps({
        "recommendation": "HOLD",
        "summary": "引用不足以支撑原结论，降级观望。"
                   + ((" 原建议 " + str(parsed.get("recommendation")) + "。") if parsed.get("recommendation") else ""),
        "evidenceIds": ids,
    }, ensure_ascii=False)


def recheck_nudge(grades: dict[str, str]) -> str:
    weak = [f"{i}={g}" for i, g in grades.items() if g not in SUPPORTING]
    return (
        "引用支撑自检未通过。请再检索一轮并只引用能支撑结论的证据，然后给出最终 JSON。"
        f" 不支撑或不足的引用: {', '.join(weak) or '(无有效引用)'}。"
    )


def extract_evidence_blurbs(history_messages: list[dict], evidence_ids: list[str]) -> dict[str, str]:
    """Best-effort: pull snippets mentioning evidence ids from tool/assistant messages."""
    blurbs = {eid: "" for eid in evidence_ids}
    for msg in history_messages:
        content = str(msg.get("content") or "")
        for eid in evidence_ids:
            if eid in content and len(blurbs[eid]) < 400:
                idx = content.find(eid)
                blurbs[eid] = (blurbs[eid] + " " + content[max(0, idx - 40):idx + 200]).strip()[:400]
    return blurbs


def judge_user_payload(recommendation: str, summary: str, blurbs: dict[str, str]) -> str:
    lines = [f"recommendation={recommendation}", f"summary={summary}", "evidence:"]
    for eid, text in blurbs.items():
        lines.append(f"- {eid}: {text or '(no snippet)'}")
    return "\n".join(lines)


def build_judge_messages(recommendation: str, summary: str, blurbs: dict[str, str]) -> list[dict[str, Any]]:
    return [
        {"role": "system", "content": JUDGE_SYSTEM},
        {"role": "user", "content": judge_user_payload(recommendation, summary, blurbs)},
    ]
