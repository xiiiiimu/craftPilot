"""U4-4: crashes, takeovers and cancellation, each closed with a reconciliation of the run's books.

Reconciliation (:func:`reconcile`), checked on a quiescent run:

* no budget reservation is left HELD;
* every SUCCEEDED model call has exactly one usage_ledger row, no ledger row belongs to anything else, and the
  number of SETTLED reservations equals the number of ledger rows;
* the run's ``tokens_used`` / ``cost_used_usd`` equal the ledger sums (nothing reserved and never settled is
  still counted, nothing settled is counted twice);
* no operation key has more than one SUCCEEDED tool invocation.
"""

import asyncio
import json
import uuid
from decimal import Decimal

import pytest

from craftpilot_platform.errors import FENCE_CODES, LeaseLost, PlatformError
from craftpilot_platform.gateway.model import ModelGateway
from craftpilot_platform.gateway.tools import ToolGateway
from craftpilot_platform.governance import lease as leases
from craftpilot_platform.governance.research import cancel_research_request
from craftpilot_platform.worker.loop import Worker
from support import (INSTRUCTIONS, MERCHANT, REV_A, Crash, FakeBusiness, RecordingExecutor, StubModel, expire_lease,
                     final, new_run, reply, run_row, settings, tokens)

CFG = settings()


async def reconcile(pool, run_id) -> dict:
    run = uuid.UUID(str(run_id))
    async with pool.acquire() as conn:
        held = await conn.fetchval("SELECT COUNT(*) FROM budget_reservation WHERE merchant_id = $1 AND run_id = $2 "
                                   "AND status = 'HELD'", MERCHANT, run)
        succeeded = {r["id"] for r in await conn.fetch(
            "SELECT id FROM model_call WHERE merchant_id = $1 AND run_id = $2 AND status = 'SUCCEEDED'", MERCHANT, run)}
        ledger = await conn.fetch("SELECT model_call_id, tokens_in, tokens_out, cost_usd FROM usage_ledger "
                                  "WHERE merchant_id = $1 AND run_id = $2", MERCHANT, run)
        settled = await conn.fetchval("SELECT COUNT(*) FROM budget_reservation WHERE merchant_id = $1 "
                                      "AND run_id = $2 AND status = 'SETTLED'", MERCHANT, run)
        books = await conn.fetchrow("SELECT tokens_used, cost_used_usd FROM agent_run WHERE merchant_id = $1 "
                                    "AND id = $2", MERCHANT, run)
        duplicates = await conn.fetchval("""
            SELECT COUNT(*) FROM (SELECT operation_key FROM tool_invocation
                                  WHERE merchant_id = $1 AND run_id = $2 AND status = 'SUCCEEDED'
                                  GROUP BY operation_key HAVING COUNT(*) > 1) d
            """, MERCHANT, run)
    assert held == 0, "a reservation was left HELD"
    assert sorted(str(r["model_call_id"]) for r in ledger) == sorted(str(i) for i in succeeded), \
        "ledger rows must be one per SUCCEEDED model call"
    assert settled == len(ledger)
    assert books["tokens_used"] == sum((r["tokens_in"] or 0) + (r["tokens_out"] or 0) for r in ledger)
    assert books["cost_used_usd"] == sum((r["cost_usd"] for r in ledger), Decimal(0))
    assert duplicates == 0
    return {"ledger": len(ledger), "tokens": books["tokens_used"]}


class GatedModel:
    """Holds every call until released, then answers from the script."""

    def __init__(self, *script):
        self.script = list(script)
        self.entered = asyncio.Event()
        self.release = asyncio.Event()
        self.requests = []

    async def complete(self, **request):
        self.requests.append(request)
        self.entered.set()
        await self.release.wait()
        return self.script.pop(0)


def worker(pool, chat, name, business=None, **kwargs):
    return Worker(pool, CFG, tokens(), chat, business or FakeBusiness(), INSTRUCTIONS, worker_id=name, **kwargs)


async def statuses(pool, sql, run):
    async with pool.acquire() as conn:
        return [tuple(r) for r in await conn.fetch(sql, MERCHANT, run)]


async def test_a_crash_mid_model_call_is_recovered_by_the_next_claim(pool):
    await new_run(pool)
    entered = asyncio.Event()
    first = worker(pool, StubModel(("block", entered)), "ap-a")
    lease1 = await first.claim()
    running = asyncio.create_task(first.drive(lease1))
    await entered.wait()
    running.cancel()  # the process dies with the call in flight: nothing is cleaned up
    with pytest.raises(asyncio.CancelledError):
        await running
    assert await statuses(pool, "SELECT status FROM budget_reservation WHERE merchant_id = $1 AND run_id = $2",
                          lease1.run_id) == [("HELD",)]
    assert (await run_row(pool, lease1.run_id))["tokens_used"] > 0

    await expire_lease(pool, lease1.run_id)
    chat = StubModel(reply(final()))
    second = worker(pool, chat, "ap-b")
    lease2 = await second.claim()
    assert (lease2.status, lease2.epoch) == ("RECOVERING", lease1.epoch + 1)
    assert await statuses(pool, "SELECT status FROM budget_reservation WHERE merchant_id = $1 AND run_id = $2",
                          lease1.run_id) == [("UNKNOWN",)]
    assert await second.drive(lease2) == "SUCCEEDED"
    assert len(chat.requests[0]["messages"]) == 2  # the abandoned turn is not part of the context
    assert await statuses(pool, "SELECT status, lease_epoch FROM agent_turn WHERE merchant_id = $1 AND run_id = $2 "
                          "ORDER BY turn_no", lease1.run_id) == [("ABANDONED", 1), ("RESPONSE_COMMITTED", 2)]
    assert await statuses(pool, "SELECT status, error_code FROM model_call WHERE merchant_id = $1 AND run_id = $2 "
                          "ORDER BY created_at", lease1.run_id) == [("FAILED", "ABANDONED"), ("SUCCEEDED", None)]
    assert (await reconcile(pool, lease1.run_id))["ledger"] == 1


async def test_a_reply_that_lands_after_a_takeover_is_charged_but_never_used(pool):
    await new_run(pool)
    call = ("c1", "sample_get_snapshot", json.dumps({"revisionId": str(REV_A)}))
    gated = GatedModel(reply(None, [call], usage=(300, 40)))
    executor = RecordingExecutor()
    first = worker(pool, gated, "ap-a", executor=executor)
    lease1 = await first.claim()
    running = asyncio.create_task(first.drive(lease1))
    await gated.entered.wait()

    await expire_lease(pool, lease1.run_id)
    second = worker(pool, StubModel(reply(final())), "ap-b")
    lease2 = await second.claim()
    assert await second.drive(lease2) == "SUCCEEDED"

    gated.release.set()
    assert await running in FENCE_CODES  # stopped, without touching the run
    assert executor.executed == []        # the stale reply's tool call never ran
    with pytest.raises(LeaseLost):
        await first.heartbeat(lease1)
    row = await run_row(pool, lease1.run_id)
    assert row["status"] == "SUCCEEDED" and row["lease_epoch"] == lease2.epoch
    assert await statuses(pool, "SELECT status FROM budget_reservation WHERE merchant_id = $1 AND run_id = $2 "
                          "ORDER BY created_at", lease1.run_id) == [("SETTLED",), ("SETTLED",)]
    books = await reconcile(pool, lease1.run_id)
    assert books["ledger"] == 2 and books["tokens"] == 340 + 120  # the late call is charged exactly once


async def test_stale_epochs_are_rejected_everywhere(pool):
    await new_run(pool)
    lease1 = await leases.claim(pool, "ap-a", CFG.lease_seconds, tokens())
    await expire_lease(pool, lease1.run_id)
    lease2 = await leases.claim(pool, "ap-b", CFG.lease_seconds, tokens())
    chat = StubModel(reply(final()))
    with pytest.raises(LeaseLost) as model:
        await ModelGateway(pool, chat, CFG).infer(lease1, seq=1, messages=[{"role": "user", "content": "x"}],
                                                  tools=[])
    assert model.value.code == "LEASE_FENCE" and chat.requests == []
    with pytest.raises(LeaseLost):
        await ToolGateway(pool, RecordingExecutor(), CFG).dispatch_batch(
            lease1, uuid.uuid4(), [{"id": "c", "name": "sample_get_snapshot", "ordinal": 0,
                                    "arguments": json.dumps({"revisionId": str(REV_A)})}])
    with pytest.raises(LeaseLost):
        await leases.heartbeat(pool, lease1, CFG.lease_seconds, tokens())
    assert not await leases.fail_run(pool, lease1, "SHOULD_NOT_WIN")
    assert (await run_row(pool, lease1.run_id))["status"] == "RECOVERING"
    assert lease2.epoch == lease1.epoch + 1
    await reconcile(pool, lease1.run_id)


async def test_cancel_fences_the_owner_and_the_next_claim_finishes_it(pool):
    created = await new_run(pool)
    call = ("c1", "sample_get_snapshot", json.dumps({"revisionId": str(REV_A)}))
    gated = GatedModel(reply(None, [call]))
    executor = RecordingExecutor()
    first = worker(pool, gated, "ap-a", executor=executor)
    lease1 = await first.claim()
    running = asyncio.create_task(first.drive(lease1))
    await gated.entered.wait()

    cancelled = await cancel_research_request(pool, {"merchantId": str(MERCHANT), "runId": created["runId"],
                                                     "reason": "merchant cancelled", "idempotencyKey": "c-1"})
    assert cancelled["status"] == "CANCEL_REQUESTED"
    with pytest.raises(LeaseLost) as beat:
        await first.heartbeat(lease1)
    assert beat.value.code == "RUN_CANCELLED"

    gated.release.set()
    assert await running == "RUN_CANCELLED"
    assert executor.executed == []
    assert (await run_row(pool, lease1.run_id))["status"] == "CANCEL_REQUESTED"

    await expire_lease(pool, lease1.run_id)
    assert await leases.claim(pool, "ap-b", CFG.lease_seconds, tokens()) is None  # finishes the cancel
    row = await run_row(pool, lease1.run_id)
    assert (row["status"], row["terminal_reason"], row["lease_owner"]) == ("CANCELLED", "merchant cancelled", None)
    assert await statuses(pool, "SELECT a.status, s.status FROM agent_run_attempt a JOIN assignment s "
                          "ON s.merchant_id = a.merchant_id AND s.id = a.assignment_id WHERE a.merchant_id = $1 "
                          "AND a.ticket_id = (SELECT ticket_id FROM agent_run WHERE merchant_id = $1 AND id = $2)",
                          lease1.run_id) == [("CANCELLED", "CANCELLED")]
    assert (await reconcile(pool, lease1.run_id))["ledger"] == 1


async def test_a_model_call_is_not_repeated_within_an_epoch(pool):
    await new_run(pool)
    lease = await leases.claim(pool, "ap-a", CFG.lease_seconds, tokens())
    chat = StubModel(reply("thinking", [("c1", "sample_get_snapshot", '{"revisionId":"%s"}' % REV_A)]))
    gateway = ModelGateway(pool, chat, CFG)
    messages = [{"role": "user", "content": "x"}]
    first = await gateway.infer(lease, seq=1, messages=messages, tools=[])
    again = await gateway.infer(lease, seq=1, messages=messages, tools=[])
    assert len(chat.requests) == 1 and again.replayed
    assert (again.turn_id, again.content, again.tool_calls) == (first.turn_id, first.content, first.tool_calls)

    crashing = ModelGateway(pool, StubModel(Crash()), CFG)
    with pytest.raises(Crash):
        await crashing.infer(lease, seq=2, messages=messages, tools=[])
    with pytest.raises(PlatformError) as unsettled:  # the same call in the same epoch is not sent twice
        await crashing.infer(lease, seq=2, messages=messages, tools=[])
    assert unsettled.value.code == "MODEL_CALL_UNSETTLED"
    await expire_lease(pool, lease.run_id)
    await leases.claim(pool, "ap-b", CFG.lease_seconds, tokens())
    assert (await reconcile(pool, lease.run_id))["ledger"] == 1


async def test_a_tool_batch_retried_after_a_crash_runs_only_what_did_not_finish(pool):
    await new_run(pool)
    cfg = settings(parallel_readonly_tools=False)
    lease = await leases.claim(pool, "ap-a", cfg.lease_seconds, tokens())
    calls = [("c0", "sample_get_snapshot", '{"revisionId":"%s"}' % REV_A),
             ("c1", "survey_get_stats", '{"revisionId":"%s"}' % REV_A)]
    turn = await ModelGateway(pool, StubModel(reply(None, calls)), cfg).infer(
        lease, seq=1, messages=[{"role": "user", "content": "x"}], tools=[])

    class CrashOnce(RecordingExecutor):
        async def execute(self, lease, name, args):
            result = await super().execute(lease, name, args)
            if name == "survey_get_stats" and sum(1 for n, _ in self.executed if n == name) == 1:
                raise Crash()
            return result

    executor = CrashOnce()
    gateway = ToolGateway(pool, executor, cfg)
    with pytest.raises(Crash):
        await gateway.dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    results = await gateway.dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert len(results) == 2
    assert [n for n, _ in executor.executed] == ["sample_get_snapshot", "survey_get_stats", "survey_get_stats"]
    assert await statuses(pool, "SELECT ordinal, status, dispatch_count FROM tool_invocation WHERE merchant_id = $1 "
                          "AND run_id = $2 ORDER BY ordinal", lease.run_id) == [(0, "SUCCEEDED", 1),
                                                                                (1, "SUCCEEDED", 2)]
    await reconcile(pool, lease.run_id)


async def test_a_full_run_with_tools_reconciles(pool):
    await new_run(pool)
    calls = [(f"c{i}", "evidence_search", json.dumps({"revisionId": str(REV_A), "query": f"q{i}"}))
             for i in range(3)]
    chat = StubModel(reply(None, calls, usage=(500, 50)), reply("not json, PRODUCE"), reply(final(), usage=None))
    w = worker(pool, chat, "ap-a")
    lease = await w.claim()
    assert await w.drive(lease) == "SUCCEEDED"
    books = await reconcile(pool, lease.run_id)
    assert books["ledger"] == 3  # tool turn, unparseable answer, repair (usage missing: charged at its reservation)
