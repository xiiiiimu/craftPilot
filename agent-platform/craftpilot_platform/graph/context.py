"""Model messages for a turn, built as Java ``ContextBuilder`` builds the legacy layout (the default context mode).

Ported from ``agent-py/craftpilot_agent/context.py`` and brought up to the current Java rules:

* system prompt, task message, then the last six committed turns (``WINDOW``);
* a turn's text is its ``response_summary`` (reply cut to 900 UTF-16 units, :func:`truncate_utf16`), left out when
  blank or ``"null"``;
* a turn with tool calls becomes one assistant message carrying only the calls that have a recorded result
  (SUCCEEDED / FAILED_FINAL), matched on the call ordinal, followed by one ``tool`` message per such call; a call
  without a result is left out (round4-todo 8: the provider rejects unpaired messages); a turn whose calls all lack
  results keeps only its text; a turn without calls adds nothing by itself;
* S4-1 (4-A): a turn with a consistency correction is replayed with its *whole* answer (``response_content``, not
  the 900-unit summary that would cut a long JSON answer) as an assistant message, then the correction as a user
  message;
* a tool message is the text PostgreSQL prints for the stored jsonb (``result_json::text``); :func:`jsonb_text`
  reproduces it for values that never went through the database.

History rows are read with the same filters and order as Java ``loadHistory``.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any
from uuid import UUID

WINDOW = 6
SUMMARY_LIMIT = 900

HISTORY_TURNS_SQL = """
SELECT id, turn_no, response_summary, response_content, tool_batch_json::text AS tools,
       consistency_feedback ->> 'message' AS feedback
FROM agent_turn
WHERE merchant_id = $1 AND run_id = $2 AND status = 'RESPONSE_COMMITTED'
ORDER BY turn_no
"""

HISTORY_RESULTS_SQL = """
SELECT turn_id, ordinal, tool_name, status, arguments_text AS args, result_json::text AS body
FROM tool_invocation
WHERE merchant_id = $1 AND run_id = $2 AND status IN ('SUCCEEDED', 'FAILED_FINAL')
ORDER BY ordinal
"""


def truncate_utf16(text: str | None, limit: int = SUMMARY_LIMIT) -> str | None:
    """Java ``String.substring(0, limit)``: the limit counts UTF-16 code units."""
    if text is None:
        return None
    encoded = text.encode("utf-16-le", errors="surrogatepass")
    if len(encoded) <= 2 * limit:
        return text
    return encoded[: 2 * limit].decode("utf-16-le", errors="ignore")


def jsonb_text(value: Any) -> str:
    """The text PostgreSQL prints for a jsonb value: keys shorter-first then bytewise, ``", "`` / ``": "``
    separators, non-ASCII unescaped."""
    if isinstance(value, dict):
        keys = sorted(value, key=lambda k: (len(k.encode("utf-8")), k.encode("utf-8")))
        return "{" + ", ".join(json.dumps(k, ensure_ascii=False) + ": " + jsonb_text(value[k]) for k in keys) + "}"
    if isinstance(value, list):
        return "[" + ", ".join(jsonb_text(v) for v in value) + "]"
    return json.dumps(value, ensure_ascii=False)


@dataclass(frozen=True)
class ToolResultRecord:
    ordinal: int
    tool_name: str
    status: str
    arguments: str | None
    body: str | None


@dataclass(frozen=True)
class TurnRecord:
    id: UUID
    turn_no: int
    summary: str | None
    content: str | None
    tools_json: str | None
    feedback: str | None
    results: list[ToolResultRecord] = field(default_factory=list)


async def load_history(conn, merchant: UUID, run: UUID) -> list[TurnRecord]:
    results: dict[UUID, list[ToolResultRecord]] = {}
    for r in await conn.fetch(HISTORY_RESULTS_SQL, merchant, run):
        results.setdefault(r["turn_id"], []).append(
            ToolResultRecord(r["ordinal"], r["tool_name"], r["status"], r["args"], r["body"]))
    return [TurnRecord(t["id"], t["turn_no"], t["response_summary"], t["response_content"], t["tools"],
                       t["feedback"], results.get(t["id"], []))
            for t in await conn.fetch(HISTORY_TURNS_SQL, merchant, run)]


def has_text(text: str | None) -> bool:
    return text is not None and text.strip() != "" and text != "null"


def _calls(turn: TurnRecord) -> list[tuple[str, str, str, int]] | None:
    """(id, name, arguments, ordinal) from tool_batch_json; ``[]`` when absent, ``None`` when unreadable."""
    raw = turn.tools_json
    if raw is None or not raw.startswith("["):
        return []
    try:
        batch = json.loads(raw)
        out = []
        for i, call in enumerate(batch):
            ordinal = call.get("ordinal")
            out.append((_java_string(call.get("id")), _java_string(call.get("name")),
                        _java_string(call.get("arguments")),
                        int(ordinal) if isinstance(ordinal, (int, float)) and not isinstance(ordinal, bool) else i))
        return out
    except (ValueError, AttributeError, TypeError):
        return None


def _java_string(value: Any) -> str:
    """``String.valueOf`` of a value Jackson read into a Map."""
    if value is None:
        return "null"
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return "true" if value else "false"
    return str(value)


def turn_messages(turn: TurnRecord, text: str | None) -> list[dict]:
    out: list[dict] = []
    calls = _calls(turn)
    results: dict[int, ToolResultRecord] = {}
    for result in turn.results:
        results.setdefault(result.ordinal, result)
    answered = [] if calls is None else [c for c in calls if c[3] in results]
    if not answered:
        if calls is not None and not calls:
            return out
        if has_text(text):
            out.append({"role": "assistant", "content": text})
        return out
    assistant: dict[str, Any] = {"role": "assistant"}
    if has_text(text):
        assistant["content"] = text
    assistant["tool_calls"] = [{"id": c[0], "type": "function", "function": {"name": c[1], "arguments": c[2]}}
                               for c in answered]
    out.append(assistant)
    for call in answered:
        body = results[call[3]].body
        out.append({"role": "tool", "tool_call_id": call[0], "content": "{}" if body is None else body})
    return out


def legacy_messages(instructions: str, task_message: str, history: list[TurnRecord]) -> list[dict]:
    messages: list[dict] = [{"role": "system", "content": instructions}, {"role": "user", "content": task_message}]
    for turn in history[max(0, len(history) - WINDOW):]:
        messages.extend(turn_messages(turn, turn.summary))
        if turn.feedback is not None:
            full = turn.summary if turn.content is None else turn.content
            if has_text(full):
                messages.append({"role": "assistant", "content": full})
            messages.append({"role": "user", "content": turn.feedback})
    return messages


def task_message(survey_id: UUID | str, objective: str, revisions: list[UUID], active_evidence: int,
                 open_issues: int) -> str:
    """The first user message of every turn (Java ``ContextBuilder.authorizedSummary``)."""
    return (f"Survey {survey_id} objective: {objective}. Authorized revisions: [{', '.join(str(r) for r in revisions)}]"
            f". Active evidence count: {active_evidence}. Open feedback issues: {open_issues}"
            ". Use tools to inspect evidence before concluding. Cite only verified evidence IDs.")


def objective_with_memory(objective: str, memory: list[dict]) -> str:
    """Research memory (``craftpilot.runtime.research-memory``): background appended to the objective; the memory
    ids are not evidence. Prefer :mod:`memory_cap` when caps / survey scope matter."""
    from .memory_cap import Selection, parse_item

    selected = Selection([parse_item(entry) for entry in (memory or [])], truncated_count=0)
    return selected.append_to_objective(objective)
