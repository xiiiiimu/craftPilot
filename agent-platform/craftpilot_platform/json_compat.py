"""JSON helpers aligned with Java Jackson + PostgreSQL jsonb (U4-5 request and tool-result parity)."""

from __future__ import annotations

import json
from typing import Any

CHAT_JSON_SEPARATORS = (",", ":")


def dumps_compact(value: Any) -> str:
    """Jackson default: compact UTF-8 JSON, no ASCII escaping of non-ASCII."""
    return json.dumps(value, ensure_ascii=False, separators=CHAT_JSON_SEPARATORS, allow_nan=False)


def dumps_chat_request_body(body: dict[str, Any]) -> bytes:
    """Bytes Java ``ObjectMapper.writeValueAsString`` would produce for the chat body map."""
    return dumps_compact(body).encode("utf-8")