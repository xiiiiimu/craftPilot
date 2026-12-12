"""FINISHING and the business write-back (design section 7; contract 11.3).

An accepted answer is stored on the run and the run moves to FINISHING (not yet SUCCEEDED). The write-back then
heartbeats for a fresh run token, publishes the report and requests the merchant decision through the BusinessPort
(both idempotent on their natural keys), and only then CASes FINISHING -> SUCCEEDED. A failed attempt stays in
FINISHING and is retried with exponential backoff; after ``writeback_max_attempts`` the run is FAILED with
WRITEBACK_FAILED and whatever the business side already accepted is kept. A worker that dies here leaves a FINISHING
run whose lease lapses; the next claim takes it over and repeats the write-back with the same keys.
"""

from __future__ import annotations

import asyncio
import logging
from typing import Awaitable, Callable
from uuid import UUID

from ..business.client import BusinessError
from ..config import Settings
from ..errors import LeaseLost
from ..governance.events import append_event
from ..governance.lease import Lease, close_attempt, fence

LOG = logging.getLogger("craftpilot_platform")

Heartbeat = Callable[[Lease], Awaitable[str]]


class Finisher:
    def __init__(self, pool, business, heartbeat: Heartbeat, settings: Settings,
                 sleep: Callable[[float], Awaitable[None]] = asyncio.sleep):
        self.pool = pool
        self.business = business
        self.heartbeat = heartbeat
        self.settings = settings
        self.sleep = sleep

    async def enter_finishing(self, lease: Lease, final_output: dict) -> None:
        m = lease.merchant_id
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, lease, lock=True)
            target = "FINISHING" if self.settings.publish_research_report else "SUCCEEDED"
            await conn.execute("""
                UPDATE agent_run SET status = $4, final_output = $5, writeback_attempt = 0,
                       updated_at = clock_timestamp(), version = version + 1
                WHERE merchant_id = $1 AND id = $2 AND lease_epoch = $3 AND status IN ('RUNNING', 'RECOVERING')
                """, m, lease.run_id, lease.epoch, target, final_output)
            await append_event(conn, m, lease.survey_id, lease.run_id, "FINAL_ANSWER",
                               {"recommendation": final_output.get("recommendation")})
            if target == "SUCCEEDED":
                await close_attempt(conn, lease, "SUCCEEDED")
                await append_event(conn, m, lease.survey_id, lease.run_id, "RUN_SUCCEEDED", {})

    async def write_back(self, lease: Lease) -> str:
        """Drives a FINISHING run to SUCCEEDED or FAILED/WRITEBACK_FAILED; returns the status it left the run in
        (``STOPPED`` when the lease was lost)."""
        m, run = lease.merchant_id, lease.run_id
        while True:
            async with self.pool.acquire() as conn:
                row = await conn.fetchrow("""
                    SELECT status, lease_epoch, final_output, report_id, decision_id, writeback_attempt
                    FROM agent_run WHERE merchant_id = $1 AND id = $2
                    """, m, run)
            if row is None or row["status"] != "FINISHING":
                return row["status"] if row else "NOT_FOUND"
            if row["lease_epoch"] != lease.epoch:
                return "STOPPED"
            output = row["final_output"] or {}
            try:
                token = await self.heartbeat(lease)
                report_id = row["report_id"]
                if report_id is None:
                    report = await self.business.publish_report(token, self._report(output),
                                                                 output.get("evidenceIds") or [])
                    report_id = UUID(str(report["reportId"]))
                    await self._store(lease, "report_id", report_id)
                if row["decision_id"] is None:
                    decision = await self.business.request_decision(token, str(report_id), str(await self._revision(lease)),
                                                                    str(output.get("recommendation")))
                    await self._store(lease, "decision_id", UUID(str(decision["decisionId"])))
                return await self._succeed(lease)
            except LeaseLost:
                return "STOPPED"
            except BusinessError as ex:
                attempt = await self._count_failure(lease, ex)
                if attempt is None:
                    return "STOPPED"
                if attempt >= self.settings.writeback_max_attempts:
                    return await self._give_up(lease, ex.code)
                await self.sleep(min(self.settings.writeback_backoff_cap,
                                     self.settings.writeback_backoff_base * (2 ** (attempt - 1))))

    def _report(self, output: dict) -> dict:
        return {"recommendation": output.get("recommendation"), "summary": output.get("summary"),
                "evidenceIds": output.get("evidenceIds") or [], "promptVersion": self.settings.prompt_version}

    async def _revision(self, lease: Lease) -> UUID:
        async with self.pool.acquire() as conn:
            return await conn.fetchval("""
                SELECT revision_id FROM ticket_revision WHERE merchant_id = $1 AND ticket_id = $2
                ORDER BY revision_id LIMIT 1
                """, lease.merchant_id, lease.ticket_id)

    async def _store(self, lease: Lease, column: str, value: UUID) -> None:
        assert column in ("report_id", "decision_id")
        async with self.pool.acquire() as conn:
            updated = await conn.execute(f"""
                UPDATE agent_run SET {column} = $4, updated_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2 AND lease_epoch = $3 AND status = 'FINISHING'
                """, lease.merchant_id, lease.run_id, lease.epoch, value)
        if updated.endswith(" 0"):
            raise LeaseLost("LEASE_FENCE")

    async def _succeed(self, lease: Lease) -> str:
        async with self.pool.acquire() as conn, conn.transaction():
            done = await conn.fetchval("""
                WITH ok AS (
                    UPDATE agent_run SET status = 'SUCCEEDED', lease_until = NULL, updated_at = clock_timestamp(),
                           version = version + 1
                    WHERE merchant_id = $1 AND id = $2 AND lease_epoch = $3 AND status = 'FINISHING'
                    RETURNING 1
                )
                SELECT COUNT(*) FROM ok
                """, lease.merchant_id, lease.run_id, lease.epoch)
            if not done:
                return "STOPPED"
            await close_attempt(conn, lease, "SUCCEEDED")
            await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "RUN_SUCCEEDED", {})
        return "SUCCEEDED"

    async def _count_failure(self, lease: Lease, ex: BusinessError) -> int | None:
        # a refusal that no retry can fix (bad evidence, bad request) uses up the remaining attempts at once
        jump = 1 if ex.retryable or ex.status in (0, 401, 409) or ex.status >= 500 else \
            self.settings.writeback_max_attempts
        async with self.pool.acquire() as conn, conn.transaction():
            attempt = await conn.fetchval("""
                UPDATE agent_run SET writeback_attempt = LEAST($5, writeback_attempt + $4),
                       updated_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2 AND lease_epoch = $3 AND status = 'FINISHING'
                RETURNING writeback_attempt
                """, lease.merchant_id, lease.run_id, lease.epoch, jump, self.settings.writeback_max_attempts)
            if attempt is not None:
                await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "WRITEBACK_RETRY",
                                   {"attempt": attempt, "code": ex.code})
        LOG.info("writeback_failed run=%s attempt=%s code=%s", lease.run_id, attempt, ex.code)
        return attempt

    async def _give_up(self, lease: Lease, code: str) -> str:
        async with self.pool.acquire() as conn, conn.transaction():
            done = await conn.fetchval("""
                WITH failed AS (
                    UPDATE agent_run SET status = 'FAILED', terminal_reason = 'WRITEBACK_FAILED',
                           lease_until = NULL, updated_at = clock_timestamp(), version = version + 1
                    WHERE merchant_id = $1 AND id = $2 AND lease_epoch = $3 AND status = 'FINISHING'
                    RETURNING 1
                )
                SELECT COUNT(*) FROM failed
                """, lease.merchant_id, lease.run_id, lease.epoch)
            if done:
                await close_attempt(conn, lease, "FAILED")
                await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "RUN_FAILED",
                                   {"reason": "WRITEBACK_FAILED", "lastCode": code})
        return "FAILED" if done else "STOPPED"
