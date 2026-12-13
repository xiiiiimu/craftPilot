"""U5-4 follow-up pause / resume via platform table state machine (not LangGraph interrupt)."""

from __future__ import annotations

import uuid
from uuid import UUID

from ..governance.events import append_event
from ..governance.lease import Lease, fence


async def pause_for_approval(pool, lease: Lease, *, followup_id: UUID, operation_key: str,
                             question: str) -> None:
    """WAITING_APPROVAL, release lease, bump epoch so old graph fences out."""
    async with pool.acquire() as conn, conn.transaction():
        await fence(conn, lease, lock=True)
        await conn.execute("""
            INSERT INTO followup_request
            (merchant_id, id, run_id, survey_id, operation_key, question, status, business_followup_id)
            VALUES ($1, $2, $3, $4, $5, $6, 'PENDING_APPROVAL', $2)
            ON CONFLICT (merchant_id, operation_key) DO NOTHING
            """, lease.merchant_id, followup_id, lease.run_id, lease.survey_id, operation_key, question)
        updated = await conn.fetchval("""
            WITH paused AS (
                UPDATE agent_run
                SET status = 'WAITING_APPROVAL', followup_id = $4, graph_entry = 'REVIEW_RESUME',
                    lease_owner = NULL, lease_until = NULL, lease_epoch = lease_epoch + 1,
                    updated_at = clock_timestamp(), version = version + 1
                WHERE merchant_id = $1 AND id = $2 AND lease_epoch = $3
                  AND status IN ('RUNNING', 'RECOVERING')
                RETURNING 1
            )
            SELECT COUNT(*) FROM paused
            """, lease.merchant_id, lease.run_id, lease.epoch, followup_id)
        if not updated:
            return
        await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "FOLLOWUP_WAITING_APPROVAL",
                           {"followupId": str(followup_id), "operationKey": operation_key})


async def approve_and_wait_feedback(pool, merchant: UUID, run: UUID) -> bool:
    async with pool.acquire() as conn, conn.transaction():
        updated = await conn.fetchval("""
            WITH moved AS (
                UPDATE agent_run
                SET status = 'WAITING_FOLLOWUP', updated_at = clock_timestamp(), version = version + 1
                WHERE merchant_id = $1 AND id = $2 AND status = 'WAITING_APPROVAL'
                RETURNING 1
            )
            SELECT COUNT(*) FROM moved
            """, merchant, run)
        if updated:
            await conn.execute("""
                UPDATE followup_request SET status = 'APPROVED'
                WHERE merchant_id = $1 AND run_id = $2 AND status = 'PENDING_APPROVAL'
                """, merchant, run)
        return bool(updated)


async def resume_run(pool, merchant: UUID, run: UUID, command_key: str, *,
                     intent: str = "FOLLOWUP_DONE") -> dict:
    """Idempotent resume: unique (merchant, run, command_key); first insert wins → QUEUED."""
    async with pool.acquire() as conn, conn.transaction():
        existing = await conn.fetchrow("""
            SELECT intent FROM resume_command
            WHERE merchant_id = $1 AND run_id = $2 AND command_key = $3
            """, merchant, run, command_key)
        if existing is not None:
            return {"applied": False, "status": "QUEUED", "commandKey": command_key,
                    "intent": existing["intent"]}
        await conn.execute("""
            INSERT INTO resume_command (merchant_id, run_id, command_key, intent, applied_at)
            VALUES ($1, $2, $3, $4, clock_timestamp())
            """, merchant, run, command_key, intent)
        updated = await conn.fetchval("""
            WITH resumed AS (
                UPDATE agent_run
                SET status = 'QUEUED', graph_entry = 'REVIEW_RESUME',
                    lease_owner = NULL, lease_until = NULL, lease_epoch = lease_epoch + 1,
                    updated_at = clock_timestamp(), version = version + 1
                WHERE merchant_id = $1 AND id = $2
                  AND status IN ('WAITING_APPROVAL', 'WAITING_FOLLOWUP')
                RETURNING survey_id
            )
            SELECT survey_id FROM resumed
            """, merchant, run)
        if updated is None:
            return {"applied": False, "status": "NOT_WAITING", "commandKey": command_key}
        await append_event(conn, merchant, updated, run, "FOLLOWUP_RESUMED",
                           {"commandKey": command_key, "intent": intent})
        return {"applied": True, "status": "QUEUED", "commandKey": command_key}


def followup_operation_key(run_id: UUID, ordinal: int = 1) -> str:
    return f"followup:{run_id}:{ordinal}"


def new_followup_id() -> UUID:
    return uuid.uuid4()
