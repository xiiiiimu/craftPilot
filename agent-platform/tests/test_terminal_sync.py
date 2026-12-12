"""Terminal state -> business side: reported right after the run ends, retried with backoff by the scan when the
business side is down, idempotent, and a conflicting pointer is not retried forever."""

import json
import uuid

import httpx

from craftpilot_platform.business.client import BusinessClient, BusinessError
from craftpilot_platform.governance import lease as leases
from craftpilot_platform.governance.research import cancel_research_request
from craftpilot_platform.worker.loop import Worker
from craftpilot_platform.worker.terminal_sync import TerminalSync
from support import (EV_1, INSTRUCTIONS, MERCHANT, WORKER_SECRET, FakeBusiness, StubModel, final, new_run, reply,
                     run_row, settings, tokens, unavailable)

CFG = settings()


def worker(pool, chat, business):
    return Worker(pool, CFG, tokens(), chat, business, INSTRUCTIONS)


async def make_due(pool, run_id):
    async with pool.acquire() as conn:
        await conn.execute("UPDATE agent_run SET terminal_sync_next_at = clock_timestamp() - interval '1 second' "
                           "WHERE merchant_id = $1 AND id = $2", MERCHANT, run_id)


async def test_a_finished_run_is_reported_at_once(pool):
    business = FakeBusiness()
    w = worker(pool, StubModel(reply(final("PRODUCE", (EV_1,)))), business)
    await new_run(pool)
    lease = await w.run_once()
    row = await run_row(pool, lease.run_id)
    assert row["status"] == "SUCCEEDED" and row["terminal_synced_at"] is not None
    assert row["terminal_sync_error"] is None
    assert business.terminal[str(lease.run_id)] == {
        "merchantId": str(MERCHANT), "status": "SUCCEEDED", "terminalReason": None,
        "finalOutput": {"recommendation": "PRODUCE", "summary": "Clear preference", "evidenceIds": [EV_1]}}
    assert await w.scan_terminal(force=True) == 0  # nothing left to report
    assert business.terminal_calls == [(str(lease.run_id), "SUCCEEDED")]


async def test_a_failed_report_is_retried_by_the_scan_with_backoff(pool):
    business = FakeBusiness()
    business.fail_next("report_terminal", unavailable(), unavailable())
    w = worker(pool, StubModel(reply(final())), business)
    await new_run(pool)
    lease = await w.run_once()
    row = await run_row(pool, lease.run_id)
    assert row["status"] == "SUCCEEDED" and row["terminal_synced_at"] is None
    assert (row["terminal_sync_attempt"], row["terminal_sync_error"]) == (1, "UNAVAILABLE")
    assert await w.scan_terminal(force=True) == 0  # backing off: not due yet
    assert len(business.terminal_calls) == 1

    await make_due(pool, lease.run_id)
    assert await w.scan_terminal(force=True) == 0  # second failure
    first = (await run_row(pool, lease.run_id))
    assert first["terminal_sync_attempt"] == 2
    await make_due(pool, lease.run_id)
    assert await w.scan_terminal(force=True) == 1
    row = await run_row(pool, lease.run_id)
    assert row["terminal_synced_at"] is not None and row["terminal_sync_error"] is None
    assert business.terminal[str(lease.run_id)]["status"] == "SUCCEEDED"
    assert len(business.terminal_calls) == 3


async def test_cancellations_and_failures_are_found_by_the_scan(pool):
    business = FakeBusiness()
    cancelled = await new_run(pool)
    await cancel_research_request(pool, {"merchantId": str(MERCHANT), "runId": cancelled["runId"],
                                         "reason": "merchant cancelled", "idempotencyKey": "c:1"})
    failed = await new_run(pool)
    # the claim finishes the cancellation on its way to the other run
    assert (await leases.claim(pool, "ap-a", 30, tokens())).run_id == uuid.UUID(failed["runId"])
    async with pool.acquire() as conn:
        await conn.execute("UPDATE agent_run SET status = 'FAILED', terminal_reason = 'DEADLINE' "
                           "WHERE merchant_id = $1 AND id = $2", MERCHANT, uuid.UUID(failed["runId"]))
    assert await TerminalSync(pool, business, CFG).sync_due() == 2
    assert business.terminal[cancelled["runId"]]["status"] == "CANCELLED"
    assert business.terminal[cancelled["runId"]]["terminalReason"] == "merchant cancelled"
    assert business.terminal[failed["runId"]] == {"merchantId": str(MERCHANT), "status": "FAILED",
                                                  "terminalReason": "DEADLINE", "finalOutput": None}


async def test_a_pointer_that_ended_otherwise_is_not_retried(pool):
    business = FakeBusiness()
    business.fail_next("report_terminal", BusinessError("RUN_TERMINAL_CONFLICT", 409))
    w = worker(pool, StubModel(reply(final())), business)
    await new_run(pool)
    lease = await w.run_once()
    row = await run_row(pool, lease.run_id)
    assert row["terminal_synced_at"] is not None and row["terminal_sync_error"] == "RUN_TERMINAL_CONFLICT"
    await make_due(pool, lease.run_id)
    assert await w.scan_terminal(force=True) == 0
    assert len(business.terminal_calls) == 1


async def test_the_report_goes_over_http_and_is_retried_until_the_business_side_answers(pool):
    """Real BusinessClient against a mock transport: 503 first, then the Java reply."""
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append((request.method, request.url.path, request.headers.get("authorization"),
                     request.headers.get("x-run-token"), json.loads(request.content)))
        if len(seen) == 1:
            return httpx.Response(503, json={"code": "INTERNAL", "retryable": True})
        body = seen[-1][4]
        return httpx.Response(200, json={"runId": request.url.path.split("/")[-1].split(":")[0],
                                         "status": body["status"], "ticketStatus": "CANCELLED", "applied": True})

    client = BusinessClient("http://business", WORKER_SECRET, transport=httpx.MockTransport(handler))
    created = await new_run(pool)
    await cancel_research_request(pool, {"merchantId": str(MERCHANT), "runId": created["runId"],
                                         "reason": "stop", "idempotencyKey": "c:http"})
    await leases.claim(pool, "ap-a", 30, tokens())
    sync = TerminalSync(pool, client, settings(terminal_sync_backoff_base=0.01))
    try:
        assert await sync.sync_due() == 0
        await make_due(pool, uuid.UUID(created["runId"]))
        assert await sync.sync_due() == 1
    finally:
        await client.aclose()
    assert [s[1] for s in seen] == [f"/internal/v1/runs/{created['runId']}:terminal"] * 2
    method, _, auth, run_token, body = seen[-1]
    assert method == "POST" and auth == f"Bearer {WORKER_SECRET}" and run_token is None
    assert body == {"merchantId": str(MERCHANT), "status": "CANCELLED", "terminalReason": "stop"}
    assert (await run_row(pool, created["runId"]))["terminal_synced_at"] is not None
