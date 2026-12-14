"""U6-2: explicit structured research plan + gap detection."""

from __future__ import annotations

import json
import re
from typing import Any

from ..validate import repair as repair_mod

PLAN_KINDS = frozenset({"poll", "evidence_search", "survey_stats", "sample", "vision", "other"})
REQUIRED_KINDS = frozenset({"poll", "evidence_search", "survey_stats"})

PLAN_PROMPT = (
    "Before researching, output ONLY a JSON object with keys "
    "objectiveRestatement, targetRevisionId, steps, stopCriteria. "
    "steps is an array of {id, kind, focus, why, done} where kind is one of "
    "poll, evidence_search, survey_stats, sample, vision, other. "
    "Set done=false. No tools. No markdown."
)


def parse_plan(content: str | None) -> dict[str, Any] | None:
    local = repair_mod.repair_locally(content)
    text = local.content if local.parsed else (content or "")
    start, end = text.find("{"), text.rfind("}")
    if start < 0 or end <= start:
        return None
    try:
        node = json.loads(text[start:end + 1])
    except ValueError:
        return None
    if not isinstance(node, dict) or not isinstance(node.get("steps"), list):
        return None
    steps = []
    for i, raw in enumerate(node["steps"]):
        if not isinstance(raw, dict):
            continue
        kind = str(raw.get("kind") or "other").strip().lower()
        if kind not in PLAN_KINDS:
            kind = "other"
        steps.append({
            "id": str(raw.get("id") or f"s{i + 1}"),
            "kind": kind,
            "focus": str(raw.get("focus") or "")[:200],
            "why": str(raw.get("why") or "")[:200],
            "done": bool(raw.get("done")),
        })
    if not steps:
        return None
    return {
        "objectiveRestatement": str(node.get("objectiveRestatement") or "")[:500],
        "targetRevisionId": str(node.get("targetRevisionId") or ""),
        "steps": steps,
        "stopCriteria": str(node.get("stopCriteria") or "")[:300],
    }


_TOOL_KIND = {
    "survey_get_stats": ("survey_stats", "poll"),
    "evidence_search": ("evidence_search",),
    "sample_get_snapshot": ("sample",),
    "vision_get_comparison": ("vision",),
    "delegate_vision": ("vision",),
    "delegate_retrieve": ("evidence_search", "survey_stats"),
}


def mark_steps_done(plan: dict[str, Any], tool_names: list[str]) -> dict[str, Any]:
    used = set(tool_names)
    covered: set[str] = set()
    for name in used:
        covered.update(_TOOL_KIND.get(name, ()))
    steps = []
    for step in plan.get("steps") or []:
        row = dict(step)
        if row.get("kind") in covered:
            row["done"] = True
        steps.append(row)
    out = dict(plan)
    out["steps"] = steps
    return out


def unfinished_required(plan: dict[str, Any]) -> list[dict]:
    return [s for s in (plan.get("steps") or [])
            if not s.get("done") and s.get("kind") in REQUIRED_KINDS]


def gap_nudge(gaps: list[dict]) -> str:
    bits = [f"{g.get('id')}({g.get('kind')}:{g.get('focus')})" for g in gaps]
    return (
        "计划中尚有未完成的必做步骤，请补做或在最终 summary 中写明跳过原因后给出 JSON 最终答案："
        + ", ".join(bits)
    )
