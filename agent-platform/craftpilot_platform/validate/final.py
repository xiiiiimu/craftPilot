"""The checks a research final answer must pass, in Java ``FinalAnswerValidator`` order: parse, recommendation,
consistency (only with a check configured; off by default, as in Java), evidence (``verifyEvidenceBatch`` in the
ticket scope). Failure reasons are the Java ``terminal_reason`` codes."""

from __future__ import annotations

import json
import re
import uuid
from dataclasses import dataclass
from typing import Any, Awaitable, Callable

from .repair import RECOMMENDATIONS

UUID_RE = re.compile(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")


@dataclass(frozen=True)
class Accepted:
    final_output: dict


@dataclass(frozen=True)
class Retry:
    correction: str


@dataclass(frozen=True)
class Rejected:
    reason: str


Outcome = Accepted | Retry | Rejected
# (final output, turn id) -> a correction for one corrective turn, or None when consistent
ConsistencyCheck = Callable[[dict, str], Awaitable[str | None]]
VerifyEvidence = Callable[[list[str]], Awaitable[dict]]


def parse_final(content: str | None) -> dict | None:
    """The answer as Java parses it, or None (FINAL_PARSE_FAILED). Non-UUID evidence ids are flagged so they fail
    evidence validation, not parsing."""
    node = None
    if content is not None:
        start, end = content.find("{"), content.rfind("}")
        if start >= 0 and end > start:
            try:
                node = json.loads(content[start:end + 1])
            except ValueError:
                node = None
    if not isinstance(node, dict) or not isinstance(node.get("recommendation"), str):
        return None
    summary = node.get("summary")
    out: dict[str, Any] = {"recommendation": node["recommendation"],
                           "summary": _as_text(summary) if summary is not None else content}
    ids: list[str] = []
    malformed = False
    if isinstance(node.get("evidenceIds"), list):
        for item in node["evidenceIds"]:
            try:
                ids.append(str(uuid.UUID(_as_text(item))))
            except ValueError:
                malformed = True
    out["evidenceIds"] = ids
    for key in ("pollReadings", "concerns"):
        if isinstance(node.get(key), list):
            out[key] = node[key]
    if malformed:
        out["malformedEvidenceIds"] = True
    return out


def _as_text(value: Any) -> str:
    """Jackson ``asText()`` for scalars; containers read as empty text."""
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return "true" if value else "false"
    if value is None or isinstance(value, (dict, list)):
        return ""
    return str(value)


def claimed_evidence(final_output: dict, content: str | None) -> list[str]:
    ids = list(final_output.get("evidenceIds") or [])
    if not ids and content is not None:
        ids = [str(uuid.UUID(m)) for m in UUID_RE.findall(content)]
    return list(dict.fromkeys(ids))


async def evidence_failure_details(content: str | None, verify: VerifyEvidence) -> dict[str, Any]:
    """Payload for ``EVIDENCE_VALIDATION_FAILED`` runtime events (Java ``FinalAnswerValidator`` parity)."""
    final_output = parse_final(content)
    if final_output is None:
        return {"claimed": [], "invalidIds": [], "malformed": False, "finalAnswer": content}
    claimed = claimed_evidence(final_output, content)
    malformed = bool(final_output.pop("malformedEvidenceIds", False))
    verified = await verify(claimed)
    return {"claimed": claimed,
            "invalidIds": [str(i) for i in (verified.get("invalidIds") or [])],
            "malformed": malformed,
            "finalAnswer": content}


async def validate(content: str | None, turn_id: str, verify: VerifyEvidence,
                   consistency: ConsistencyCheck | None = None) -> Outcome:
    final_output = parse_final(content)
    if final_output is None:
        return Rejected("FINAL_PARSE_FAILED")
    if final_output["recommendation"] not in RECOMMENDATIONS:
        return Rejected("INVALID_RECOMMENDATION")
    if consistency is not None:
        correction = await consistency(final_output, turn_id)
        if correction is not None:
            return Retry(correction)
    claimed = claimed_evidence(final_output, content)
    malformed = bool(final_output.pop("malformedEvidenceIds", False))
    verified = await verify(claimed)
    if malformed or verified.get("invalidIds") or not claimed:
        return Rejected("EVIDENCE_VALIDATION_FAILED")
    final_output["evidenceIds"] = [str(v) for v in verified.get("validIds") or []]
    return Accepted(final_output)
