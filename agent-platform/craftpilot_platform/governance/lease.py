"""Claim, heartbeat, fence and terminal transitions of a run (design section 5; Java ``RunWorker`` semantics).

A lease is ``(lease_owner, lease_epoch, lease_until)`` on ``agent_run``. Every side effect checks it in the database
(:func:`fence`); taking a run over, cancelling it or letting the lease lapse bumps or invalidates the epoch, which
fences the old owner.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime
from uuid import UUID

from ..errors import LeaseLost
from . import orphans
from .events import append_event
from .tokens import RunTokenClaims, RunTokenService

ACTIVE = ("RUNNING", "RECOVERING")
CANCELLING = ("CANCEL_REQUESTED", "CANCELLED")

CLAIM_SQL = """
WITH candidate AS (
    SELECT merchant_id, id
    FROM agent_run
    WHERE status = 'QUEUED'
       OR (status IN ('RUNNING', 'RECOVERING', 'FINISHING') AND lease_until < clock_timestamp())
       OR (status = 'CANCEL_REQUESTED' AND (lease_until IS NULL OR lease_until < clock_timestamp()
                                           OR lease_owner IS NULL))
    ORDER BY created_at
    FOR UPDATE SKIP LOCKED
    LIMIT 1
)
UPDATE agent_run r
SET status = CASE
        WHEN r.status = 'QUEUED' THEN 'RUNNING'
        WHEN r.status IN ('CANCEL_REQUESTED', 'FINISHING') THEN r.status
        ELSE 'RECOVERING'
    END,
    lease_owner = $1,
    lease_epoch = r.lease_epoch + 1,
    lease_until = clock_timestamp() + make_interval(secs => $2),
    started_at = COALESCE(r.started_at, clock_timestamp()),
    updated_at = clock_timestamp(),
    version = r.version + 1
FROM candidate c
WHERE r.merchant_id = c.merchant_id AND r.id = c.id
RETURNING r.merchant_id, r.id, r.survey_id, r.ticket_id, r.lease_epoch, r.lease_until, r.status,
          r.execution_deadline <= clock_timestamp() AS past_deadline
"""


@dataclass
class Lease:
    merchant_id: UUID
    run_id: UUID
    survey_id: UUID
    ticket_id: UUID
    task_id: UUID
    epoch: int
    worker_id: str
    lease_until: datetime
    status: str
    revision_ids: list[UUID] = field(default_factory=list)
    token: str = ""
    stopped: str | None = None

    @property
    def resumed(self) -> bool:
        return self.status == "RECOVERING"

    def claims(self) -> RunTokenClaims:
        return RunTokenClaims(self.merchant_id, self.run_id, self.survey_id, self.ticket_id, self.task_id,
                              self.epoch, self.worker_id, int(self.lease_until.timestamp() * 1000),
                              list(self.revision_ids))


async def claim(pool, worker_id: str, lease_seconds: int, tokens: RunTokenService) -> Lease | None:
    """Claims the oldest claimable run (SKIP LOCKED). Runs past their deadline are failed (DEADLINE) and
    cancellation requests are finished on the way; the first run left to work on is returned."""
    while True:
        async with pool.acquire() as conn, conn.transaction():
            row = await conn.fetchrow(CLAIM_SQL, worker_id, float(lease_seconds))
            if row is None:
                return None
            m, run, survey, epoch = row["merchant_id"], row["id"], row["survey_id"], row["lease_epoch"]
            status = row["status"]
            if status == "CANCEL_REQUESTED":
                await orphans.recover(conn, m, survey, run, epoch)
                await _finish_cancel(conn, m, survey, run, row["ticket_id"])
                continue
            if status == "RECOVERING":
                # the previous owner died or lost its lease: clean up the model call it may have left in flight
                await orphans.recover(conn, m, survey, run, epoch)
            if row["past_deadline"] and status in ACTIVE:
                await _terminal(conn, m, survey, run, row["ticket_id"], "FAILED", "DEADLINE", "RUN_FAILED")
                continue
            task = await _research_task(conn, m, run)
            revisions = [r["revision_id"] for r in await conn.fetch("""
                SELECT revision_id FROM ticket_revision WHERE merchant_id = $1 AND ticket_id = $2
                ORDER BY revision_id
                """, m, row["ticket_id"])]
            await conn.execute("""
                UPDATE agent_run_attempt SET status = 'EXECUTING'
                WHERE merchant_id = $1 AND id = (SELECT attempt_id FROM agent_run WHERE merchant_id = $1 AND id = $2)
                  AND status = 'PENDING'
                """, m, run)
            await conn.execute("""
                UPDATE assignment SET status = 'CLAIMED'
                WHERE merchant_id = $1 AND ticket_id = $2 AND status = 'READY'
                """, m, row["ticket_id"])
            await append_event(conn, m, survey, run, "RUN_CLAIMED",
                               {"workerId": worker_id, "leaseEpoch": epoch, "status": status})
            lease = Lease(m, run, survey, row["ticket_id"], task, epoch, worker_id, row["lease_until"], status,
                          revisions)
            lease.token = tokens.issue(lease.claims())
            return lease


async def heartbeat(pool, lease: Lease, lease_seconds: int, tokens: RunTokenService) -> str:
    """Extends the lease and re-issues the run token (``exp`` = new ``lease_until``); raises :class:`LeaseLost`."""
    async with pool.acquire() as conn:
        until = await conn.fetchval("""
            UPDATE agent_run
            SET lease_until = clock_timestamp() + make_interval(secs => $5), updated_at = clock_timestamp()
            WHERE merchant_id = $1 AND id = $2 AND lease_owner = $3 AND lease_epoch = $4
              AND lease_until > clock_timestamp()
              AND status IN ('RUNNING', 'RECOVERING', 'FINISHING')
              AND (status = 'FINISHING' OR execution_deadline > clock_timestamp())
            RETURNING lease_until
            """, lease.merchant_id, lease.run_id, lease.worker_id, lease.epoch, float(lease_seconds))
        if until is None:
            await fence(conn, lease, statuses=ACTIVE + ("FINISHING",))
            raise LeaseLost("LEASE_FENCE", "Lease is no longer held by this worker")
    lease.lease_until = until
    lease.token = tokens.issue(lease.claims())
    return lease.token


async def fence(conn, lease: Lease, statuses: tuple[str, ...] = ACTIVE, lock: bool = False) -> None:
    """The run must be in ``statuses``, held by this worker and epoch with a live lease, and before its deadline.
    Otherwise :class:`LeaseLost` with RUN_CANCELLED, RUN_NOT_ACTIVE, LEASE_FENCE or DEADLINE (in that order)."""
    row = await conn.fetchrow(f"""
        SELECT status, lease_epoch, lease_owner, lease_until > clock_timestamp() AS live,
               execution_deadline > clock_timestamp() AS before_deadline
        FROM agent_run WHERE merchant_id = $1 AND id = $2 {"FOR UPDATE" if lock else ""}
        """, lease.merchant_id, lease.run_id)
    if row is None:
        raise LeaseLost("RUN_NOT_ACTIVE")
    if row["status"] in CANCELLING:
        raise LeaseLost("RUN_CANCELLED", "Run was cancelled")
    if row["status"] not in statuses:
        raise LeaseLost("RUN_NOT_ACTIVE", "Run is not active")
    if row["lease_epoch"] != lease.epoch or row["lease_owner"] != lease.worker_id or not row["live"]:
        raise LeaseLost("LEASE_FENCE", "Lease is no longer held by this worker")
    if row["status"] != "FINISHING" and not row["before_deadline"]:
        raise LeaseLost("DEADLINE", "Run is past its deadline")


async def fail_run(pool, lease: Lease, reason: str) -> bool:
    """FAILED with ``reason``, only while this epoch still holds an active run."""
    async with pool.acquire() as conn, conn.transaction():
        updated = await conn.fetchval("""
            WITH failed AS (
                UPDATE agent_run SET status = 'FAILED', terminal_reason = $4, updated_at = clock_timestamp(),
                       version = version + 1
                WHERE merchant_id = $1 AND id = $2 AND lease_epoch = $3 AND status IN ('RUNNING', 'RECOVERING')
                RETURNING 1
            )
            SELECT COUNT(*) FROM failed
            """, lease.merchant_id, lease.run_id, lease.epoch, reason[:160])
        if not updated:
            return False
        await _close(conn, lease.merchant_id, lease.run_id, lease.ticket_id, "FAILED")
        await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "RUN_FAILED", {"reason": reason})
        return True


async def _terminal(conn, m: UUID, survey: UUID, run: UUID, ticket: UUID, status: str, reason: str,
                    event: str) -> None:
    await conn.execute("""
        UPDATE agent_run SET status = $3, terminal_reason = $4, updated_at = clock_timestamp(), version = version + 1
        WHERE merchant_id = $1 AND id = $2
        """, m, run, status, reason)
    await _close(conn, m, run, ticket, status)
    await append_event(conn, m, survey, run, event, {"reason": reason})


async def _finish_cancel(conn, m: UUID, survey: UUID, run: UUID, ticket: UUID) -> None:
    await conn.execute("""
        UPDATE handoff SET status = 'CANCELLED', finished_at = clock_timestamp(),
               result_json = COALESCE(result_json, '{"gapCode":"CANCELLED"}'::jsonb)
        WHERE merchant_id = $1 AND run_id = $2 AND status IN ('SUBMITTED', 'RUNNING')
        """, m, run)
    await conn.execute("""
        UPDATE agent_task SET status = 'CANCELLED', finished_at = clock_timestamp()
        WHERE merchant_id = $1 AND run_id = $2 AND parent_task_id IS NOT NULL
          AND status IN ('READY', 'RUNNING', 'BLOCKED')
        """, m, run)
    await conn.execute("""
        UPDATE task_join_member SET status = 'CANCELLED', completed_at = clock_timestamp()
        WHERE merchant_id = $1 AND join_id IN (
            SELECT id FROM task_join WHERE merchant_id = $1 AND run_id = $2)
          AND status = 'PENDING'
        """, m, run)
    await conn.execute("""
        UPDATE task_join SET status = 'CANCELLED', completed_at = clock_timestamp()
        WHERE merchant_id = $1 AND run_id = $2 AND status = 'WAITING'
        """, m, run)
    await conn.execute("""
        UPDATE agent_run SET status = 'CANCELLED', lease_owner = NULL, lease_until = NULL,
               updated_at = clock_timestamp(), version = version + 1
        WHERE merchant_id = $1 AND id = $2 AND status = 'CANCEL_REQUESTED'
        """, m, run)
    await _close(conn, m, run, ticket, "CANCELLED")
    await append_event(conn, m, survey, run, "RUN_CANCELLED", {})


async def _close(conn, m: UUID, run: UUID, ticket: UUID, status: str) -> None:
    attempt = {"SUCCEEDED": "SUCCEEDED", "CANCELLED": "CANCELLED"}.get(status, "FAILED")
    assignment = {"SUCCEEDED": "DONE", "CANCELLED": "CANCELLED"}.get(status, "FAILED")
    await conn.execute("""
        UPDATE agent_run_attempt SET status = $3
        WHERE merchant_id = $1 AND id = (SELECT attempt_id FROM agent_run WHERE merchant_id = $1 AND id = $2)
        """, m, run, attempt)
    await conn.execute("""
        UPDATE assignment SET status = $3, finished_at = clock_timestamp()
        WHERE merchant_id = $1 AND ticket_id = $2 AND status IN ('READY', 'CLAIMED')
        """, m, ticket, assignment)


async def close_attempt(conn, lease: Lease, status: str) -> None:
    """Closes the run's attempt and assignment after a terminal ``status`` written by the caller."""
    await _close(conn, lease.merchant_id, lease.run_id, lease.ticket_id, status)


async def _research_task(conn, m: UUID, run: UUID) -> UUID:
    return await conn.fetchval("""
        SELECT id FROM agent_task WHERE merchant_id = $1 AND run_id = $2 AND logical_key = 'research-main'
        """, m, run)
