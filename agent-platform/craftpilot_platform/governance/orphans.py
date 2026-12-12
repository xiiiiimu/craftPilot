"""Clean-up after an owner that died mid model call (Java ``OrphanRecovery``).

Run inside the transaction that claimed the run as RECOVERING (or that finishes a cancellation): REQUESTED turns
become ABANDONED, HELD reservations become UNKNOWN and their reserved tokens and cost go back to the run. UNKNOWN
rather than RELEASED because the call may have reached the provider: a late settle still charges and ledgers it.
"""

from __future__ import annotations

from decimal import Decimal
from uuid import UUID

from .events import append_event


async def recover(conn, merchant: UUID, survey: UUID, run: UUID, new_epoch: int) -> dict:
    turns = await conn.fetchval("""
        WITH abandoned AS (
            UPDATE agent_turn SET status = 'ABANDONED', completed_at = clock_timestamp()
            WHERE merchant_id = $1 AND run_id = $2 AND status = 'REQUESTED'
            RETURNING 1
        )
        SELECT COUNT(*) FROM abandoned
        """, merchant, run)
    await conn.execute("""
        UPDATE model_call SET status = 'FAILED', error_code = 'ABANDONED', completed_at = clock_timestamp()
        WHERE merchant_id = $1 AND run_id = $2 AND status = 'REQUESTED'
        """, merchant, run)
    row = await conn.fetchrow("""
        WITH orphan AS (
            UPDATE budget_reservation SET status = 'UNKNOWN'
            WHERE merchant_id = $1 AND run_id = $2 AND status = 'HELD'
            RETURNING tokens_reserved, cost_reserved_usd
        )
        SELECT COUNT(*) AS n, COALESCE(SUM(tokens_reserved), 0) AS tokens,
               COALESCE(SUM(cost_reserved_usd), 0) AS cost
        FROM orphan
        """, merchant, run)
    reservations, tokens, cost = int(row["n"]), int(row["tokens"]), Decimal(row["cost"])
    if reservations:
        await conn.execute("""
            UPDATE agent_run SET tokens_used = GREATEST(0, tokens_used - $3),
                   cost_used_usd = GREATEST(0, cost_used_usd - $4), updated_at = clock_timestamp()
            WHERE merchant_id = $1 AND id = $2
            """, merchant, run, tokens, cost)
    out = {"turns": int(turns), "reservations": reservations, "tokens": tokens, "costUsd": cost,
           "leaseEpoch": new_epoch}
    if turns or reservations:
        await append_event(conn, merchant, survey, run, "ORPHANS_RECOVERED", out)
    return out
