"""Model messages for a turn, built the way the Java loop builds them (``ContextBuilder.buildMessages``).

First version of the lg path: same prompt, same task message, same window of the last six committed turns and the
same rendering of each turn, so that the S3 comparison measures the orchestration and not a different context. The
Java rules mirrored here, quirks included (both paths change together in S4):

* the assistant text of a turn is its reply cut to 900 UTF-16 code units (``response_summary``), left out when blank;
* a turn with tool calls becomes an assistant message with ``tool_calls`` (plus its text), followed by one ``tool``
  message per recorded result in ordinal order; a turn without tool calls adds nothing by itself;
* a turn with a consistency correction is followed by its text again as an assistant message and the correction as
  a user message;
* a tool result is the text PostgreSQL prints for the stored jsonb value (see :func:`jsonb_text`).

Turns are transcript records (contract 3.4): ``{"turnId", "turnNo", "assistant": {"content", "toolCalls"},
"toolResults": [{"callId", "status", "result"}], "consistencyFeedback"}``. The worker keeps its in-memory state in
the same shape, so a rebuilt worker and an uninterrupted one build the same messages.
"""

from __future__ import annotations

import json
from typing import Any

WINDOW = 6
SUMMARY_LIMIT = 900


def truncate_utf16(text: str, limit: int = SUMMARY_LIMIT) -> str:
    """Java ``String.substring(0, limit)``: the limit counts UTF-16 code units."""
    encoded = text.encode("utf-16-le", errors="surrogatepass")
    if len(encoded) <= 2 * limit:
        return text
    return encoded[: 2 * limit].decode("utf-16-le", errors="ignore")


def jsonb_text(value: Any) -> str:
    """The text PostgreSQL prints for a jsonb value (``result_json::text``), which is what the Java loop sends.

    jsonb keeps object keys shorter-first, then bytewise, and prints ``", "`` / ``": "`` separators with non-ASCII
    characters unescaped. Numbers are printed as JSON parsing gave them; jsonb keeps the scale of a decimal
    (``0.50``), which a float cannot, so such a value can differ in its trailing zeros.
    """
    if isinstance(value, dict):
        keys = sorted(value, key=lambda k: (len(k.encode("utf-8")), k.encode("utf-8")))
        return "{" + ", ".join(json.dumps(k, ensure_ascii=False) + ": " + jsonb_text(value[k]) for k in keys) + "}"
    if isinstance(value, list):
        return "[" + ", ".join(jsonb_text(v) for v in value) + "]"
    return json.dumps(value, ensure_ascii=False)


def _has_text(text: str | None) -> bool:
    return text is not None and text.strip() != "" and text != "null"


def render_messages(instructions: str, task_message: str, turns: list[dict]) -> list[dict]:
    """Messages for the next model call; ``turns`` are the committed turns, oldest first."""
    messages: list[dict] = [
        {"role": "system", "content": instructions},
        {"role": "user", "content": task_message},
    ]
    for turn in turns[-WINDOW:]:
        assistant_part = turn.get("assistant") or {}
        content = assistant_part.get("content")
        response = truncate_utf16(content) if content is not None else None
        calls = assistant_part.get("toolCalls") or []
        if calls:
            assistant: dict[str, Any] = {"role": "assistant"}
            if _has_text(response):
                assistant["content"] = response
            assistant["tool_calls"] = [
                {"id": c["id"], "type": "function", "function": {"name": c["name"], "arguments": c["arguments"]}}
                for c in calls
            ]
            messages.append(assistant)
        ordinals = {c["id"]: i for i, c in enumerate(calls)}
        results = sorted(turn.get("toolResults") or [], key=lambda r: ordinals.get(r["callId"], len(ordinals)))
        for result in results:
            messages.append({"role": "tool", "tool_call_id": result["callId"], "content": jsonb_text(result["result"])})
        feedback = turn.get("consistencyFeedback")
        if feedback is not None:
            if _has_text(response):
                messages.append({"role": "assistant", "content": response})
            messages.append({"role": "user", "content": feedback})
    return messages


def pending_calls(turn: dict) -> list[dict]:
    """Tool calls of ``turn`` that have no recorded result yet, in ordinal order."""
    done = {r["callId"] for r in turn.get("toolResults") or []}
    return [c for c in (turn.get("assistant") or {}).get("toolCalls") or [] if c["id"] not in done]
