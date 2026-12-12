"""``runtime_event``: the run's ordered event log (``seq`` per run), the source for an SSE stream."""

from __future__ import annotations

import uuid
from typing import Any
from uuid import UUID


async def append_event(conn, merchant: UUID, survey: UUID, run: UUID, event_type: str,
                       payload: dict[str, Any] | None = None) -> int:
    # serialize appends per run so seq stays gap-free without locking the agent_run row
    await conn.execute("SELECT pg_advisory_xact_lock(hashtextextended($1::text, 0))", f"event:{merchant}:{run}")
    return await conn.fetchval("""
        INSERT INTO runtime_event (merchant_id, id, survey_id, run_id, seq, event_type, payload_json)
        SELECT $1, $2, $3, $4, COALESCE(MAX(seq), 0) + 1, $5, $6
        FROM runtime_event WHERE merchant_id = $1 AND run_id = $4
        RETURNING seq
        """, merchant, uuid.uuid4(), survey, run, event_type, _jsonable(payload or {}))


def _jsonable(value: Any) -> Any:
    if isinstance(value, dict):
        return {str(k): _jsonable(v) for k, v in value.items()}
    if isinstance(value, (list, tuple, set)):
        return [_jsonable(v) for v in value]
    if isinstance(value, UUID):
        return str(value)
    if hasattr(value, "as_tuple"):  # Decimal
        return str(value)
    return value
