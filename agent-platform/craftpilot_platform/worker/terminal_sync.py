"""Terminal state -> business side (``POST /internal/v1/runs/{runId}:terminal``).

A run that ends SUCCEEDED, FAILED or CANCELLED keeps ``terminal_synced_at IS NULL`` until the business side has
applied the same status to its pointer (ticket, attempt, assignment). The worker reports a run right after driving it;
a scan in the worker loop reports every other unsynced run (cancellations and deadlines finished while claiming, a
failed report, a worker that died in between). A failed report is retried with exponential backoff
(``terminal_sync_next_at``); the claim moves ``terminal_sync_next_at`` forward first, so concurrent workers do not
report the same run at the same time (a duplicate would still be harmless: the business route is idempotent).

The scan is cross-tenant, like the run claim; every other statement is scoped by ``merchant_id``.
"""

from __future__ import annotations

import logging
from uuid import UUID

from ..business.client import BusinessError
from ..config import Settings

LOG = logging.getLogger("craftpilot_platform")

TERMINAL = ("SUCCEEDED", "FAILED", "CANCELLED")
CLAIM_SECONDS = 30.0

_CLAIM_SQL = """
WITH due AS (
    SELECT merchant_id, id FROM agent_run
    WHERE status IN ('SUCCEEDED', 'FAILED', 'CANCELLED') AND terminal_synced_at IS NULL
      AND (terminal_sync_next_at IS NULL OR terminal_sync_next_at <= clock_timestamp())
      AND ($2::uuid IS NULL OR (merchant_id = $2 AND id = $3))
    ORDER BY updated_at
    FOR UPDATE SKIP LOCKED
    LIMIT $1
)
UPDATE agent_run r SET terminal_sync_next_at = clock_timestamp() + make_interval(secs => $4)
FROM due WHERE r.merchant_id = due.merchant_id AND r.id = due.id
RETURNING r.merchant_id, r.id, r.status, r.terminal_reason, r.final_output, r.terminal_sync_attempt
"""


class TerminalSync:
    def __init__(self, pool, business, settings: Settings):
        self.pool = pool
        self.business = business
        self.settings = settings

    async def sync_run(self, merchant: UUID, run: UUID) -> int:
        """Reports one run if it is terminal, unsynced and due; returns how many runs were synced (0 or 1)."""
        return await self._sync(1, merchant, run)

    async def sync_due(self, limit: int = 20) -> int:
        """The compensating scan: reports up to ``limit`` due runs; returns how many were synced."""
        return await self._sync(limit, None, None)

    async def _sync(self, limit: int, merchant: UUID | None, run: UUID | None) -> int:
        async with self.pool.acquire() as conn:
            rows = await conn.fetch(_CLAIM_SQL, limit, merchant, run, CLAIM_SECONDS)
        synced = 0
        for row in rows:
            if await self._report(row):
                synced += 1
        return synced

    async def _report(self, row) -> bool:
        m, run, status = row["merchant_id"], row["id"], row["status"]
        output = row["final_output"] if status == "SUCCEEDED" else None
        try:
            await self.business.report_terminal(m, run, status, row["terminal_reason"], output)
        except BusinessError as ex:
            if ex.retryable or ex.status == 0 or ex.status >= 500 or ex.status in (401, 429):
                await self._retry_later(m, run, row["terminal_sync_attempt"] + 1, ex.code)
                return False
            # refused for good (the pointer ended differently, or is unknown): nothing a retry can change
            LOG.warning("terminal_sync_refused run=%s status=%s code=%s", run, status, ex.code)
            await self._mark_synced(m, run, ex.code)
            return True
        await self._mark_synced(m, run, None)
        return True

    async def _mark_synced(self, merchant: UUID, run: UUID, error: str | None) -> None:
        async with self.pool.acquire() as conn:
            await conn.execute("""
                UPDATE agent_run SET terminal_synced_at = clock_timestamp(), terminal_sync_next_at = NULL,
                       terminal_sync_error = $3
                WHERE merchant_id = $1 AND id = $2
                """, merchant, run, error[:80] if error else None)

    async def _retry_later(self, merchant: UUID, run: UUID, attempt: int, code: str) -> None:
        delay = min(self.settings.terminal_sync_backoff_cap,
                    self.settings.terminal_sync_backoff_base * (2 ** min(attempt - 1, 20)))
        async with self.pool.acquire() as conn:
            await conn.execute("""
                UPDATE agent_run SET terminal_sync_attempt = $3, terminal_sync_error = $4,
                       terminal_sync_next_at = clock_timestamp() + make_interval(secs => $5)
                WHERE merchant_id = $1 AND id = $2 AND terminal_synced_at IS NULL
                """, merchant, run, attempt, code[:80], float(delay))
        LOG.info("terminal_sync_failed run=%s attempt=%d code=%s retry_in=%.1fs", run, attempt, code, delay)
