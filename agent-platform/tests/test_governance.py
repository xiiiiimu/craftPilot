"""U4-1 governance against PostgreSQL: claim (SKIP LOCKED), lease fence, heartbeat with token renewal, orphan
recovery and budget reservation / settlement (scenarios from RunWorker, ExternalWorkerClaimTest,
OrphanReservationRecoveryTest)."""

import asyncio
import uuid
from decimal import Decimal

import pytest

from craftpilot_platform.errors import BudgetStop, LeaseLost
from craftpilot_platform.gateway.model import ModelFailed, ModelGateway
from craftpilot_platform.governance import lease as leases
from support import (MERCHANT, Crash, StubModel, expire_lease, new_run, reply, run_row, settings, tokens)

CFG = settings()


async def claim(pool, worker="ap-a"):
    return await leases.claim(pool, worker, CFG.lease_seconds, tokens())


async def test_claim_moves_queued_to_running_bumps_epoch_and_issues_a_token(pool):
    created = await new_run(pool)
    lease = await claim(pool)
    assert str(lease.run_id) == created["runId"] and lease.status == "RUNNING" and lease.epoch == 1
    assert [str(r) for r in lease.revision_ids] == sorted(str(r) for r in lease.revision_ids)
    issued = tokens().verify(lease.token)
    assert (issued.run_id, issued.lease_epoch, issued.worker_id) == (lease.run_id, 1, "ap-a")
    assert issued.exp == int(lease.lease_until.timestamp() * 1000)
    assert await claim(pool, "ap-b") is None  # live lease: nothing else to claim


async def test_concurrent_claims_skip_locked_rows_and_never_share_a_run(pool):
    for _ in range(4):
        await new_run(pool)
    claimed = await asyncio.gather(*(claim(pool, f"ap-{i}") for i in range(6)))
    runs = [c.run_id for c in claimed if c is not None]
    assert len(runs) == 4 and len(set(runs)) == 4


async def test_takeover_fences_the_old_owner(pool):
    await new_run(pool)
    old = await claim(pool, "ap-old")
    await expire_lease(pool, old.run_id)
    new = await claim(pool, "ap-new")
    assert new.status == "RECOVERING" and new.epoch == old.epoch + 1
    async with pool.acquire() as conn:
        with pytest.raises(LeaseLost) as fenced:
            await leases.fence(conn, old)
        assert fenced.value.code == "LEASE_FENCE"
        await leases.fence(conn, new)
    with pytest.raises(LeaseLost):
        await leases.heartbeat(pool, old, CFG.lease_seconds, tokens())
    assert not await leases.fail_run(pool, old, "SHOULD_NOT_APPLY")
    assert (await run_row(pool, new.run_id))["status"] == "RECOVERING"


async def test_heartbeat_extends_the_lease_and_reissues_the_token(pool):
    await new_run(pool)
    lease = await claim(pool)
    first_token, first_until = lease.token, lease.lease_until
    await asyncio.sleep(0.05)
    renewed = await leases.heartbeat(pool, lease, CFG.lease_seconds, tokens())
    assert renewed == lease.token and renewed != first_token
    assert lease.lease_until > first_until
    assert tokens().verify(renewed).exp == int(lease.lease_until.timestamp() * 1000)
    assert (await run_row(pool, lease.run_id))["lease_until"] == lease.lease_until


async def test_heartbeat_reports_why_the_run_is_gone(pool):
    created = await new_run(pool)
    lease = await claim(pool)
    async with pool.acquire() as conn:
        await conn.execute("UPDATE agent_run SET status = 'CANCEL_REQUESTED', lease_epoch = lease_epoch + 1 "
                           "WHERE merchant_id = $1 AND id = $2", MERCHANT, uuid.UUID(created["runId"]))
    with pytest.raises(LeaseLost) as lost:
        await leases.heartbeat(pool, lease, CFG.lease_seconds, tokens())
    assert lost.value.code == "RUN_CANCELLED"


async def test_runs_past_their_deadline_fail_on_claim(pool):
    created = await new_run(pool)
    async with pool.acquire() as conn:
        await conn.execute("UPDATE agent_run SET execution_deadline = clock_timestamp() - interval '1 second' "
                           "WHERE merchant_id = $1 AND id = $2", MERCHANT, uuid.UUID(created["runId"]))
    assert await claim(pool) is None
    row = await run_row(pool, created["runId"])
    assert (row["status"], row["terminal_reason"]) == ("FAILED", "DEADLINE")


async def test_settle_charges_actual_usage_and_never_leaks_the_reservation(pool):
    await new_run(pool)
    lease = await claim(pool)
    chat = StubModel(reply("thinking", usage=(1234, 56)))
    turn = await ModelGateway(pool, chat, CFG).infer(lease, seq=1, messages=[{"role": "user", "content": "hi"}],
                                                     tools=[])
    row = await run_row(pool, lease.run_id)
    assert row["tokens_used"] == 1234 + 56 and row["turns_used"] == 1
    expected_cost = (Decimal(1234) * CFG.input_usd_per_mtok + Decimal(56) * CFG.output_usd_per_mtok) / 1_000_000
    assert row["cost_used_usd"] == expected_cost.quantize(Decimal("0.000001"))
    async with pool.acquire() as conn:
        reservations = await conn.fetch("SELECT status FROM budget_reservation WHERE merchant_id = $1", MERCHANT)
        ledger = await conn.fetch("SELECT tokens_in, tokens_out, accuracy FROM usage_ledger WHERE merchant_id = $1",
                                  MERCHANT)
        status = await conn.fetchval("SELECT status FROM agent_turn WHERE merchant_id = $1 AND id = $2",
                                     MERCHANT, turn.turn_id)
    assert [r["status"] for r in reservations] == ["SETTLED"]
    assert [tuple(r) for r in ledger] == [(1234, 56, "EXACT")]
    assert status == "RESPONSE_COMMITTED"


async def test_a_failed_model_call_releases_its_reservation(pool):
    await new_run(pool)
    lease = await claim(pool)
    with pytest.raises(ModelFailed) as failed:
        await ModelGateway(pool, StubModel(RuntimeError("boom")), CFG).infer(
            lease, seq=1, messages=[{"role": "user", "content": "hi"}], tools=[])
    assert failed.value.code == "MODEL_RuntimeError"
    row = await run_row(pool, lease.run_id)
    assert (row["tokens_used"], row["cost_used_usd"]) == (0, Decimal("0"))
    async with pool.acquire() as conn:
        assert await conn.fetchval("SELECT status FROM budget_reservation WHERE merchant_id = $1", MERCHANT) == \
            "RELEASED"
        assert await conn.fetchval("SELECT status FROM agent_turn WHERE merchant_id = $1", MERCHANT) == "FAILED"
        assert await conn.fetchval("SELECT COUNT(*) FROM usage_ledger WHERE merchant_id = $1", MERCHANT) == 0


async def test_budget_refusals_do_not_count_the_turn(pool):
    await new_run(pool, settings(max_turns=1))
    lease = await claim(pool)
    gateway = ModelGateway(pool, StubModel(reply("one"), reply("two")), CFG)
    await gateway.infer(lease, seq=1, messages=[{"role": "user", "content": "hi"}], tools=[])
    with pytest.raises(BudgetStop) as refused:
        await gateway.infer(lease, seq=2, messages=[{"role": "user", "content": "hi"}], tools=[])
    assert refused.value.code == "MAX_TURNS_EXCEEDED"
    async with pool.acquire() as conn:
        await conn.execute("UPDATE agent_run SET max_turns = 5, token_budget = 10 WHERE merchant_id = $1", MERCHANT)
    with pytest.raises(BudgetStop) as tokens_refused:
        await gateway.infer(lease, seq=2, messages=[{"role": "user", "content": "hi"}], tools=[])
    assert tokens_refused.value.code == "TOKEN_BUDGET_EXCEEDED"
    assert (await run_row(pool, lease.run_id))["turns_used"] == 1


async def test_orphans_of_a_dead_owner_are_recovered_on_the_recovering_claim(pool):
    await new_run(pool)
    dead = await claim(pool, "ap-dead")
    with pytest.raises(Crash):
        await ModelGateway(pool, StubModel(Crash()), CFG).infer(
            dead, seq=1, messages=[{"role": "user", "content": "hi"}], tools=[])
    held = await run_row(pool, dead.run_id)
    assert held["tokens_used"] > 0 and held["turns_used"] == 1
    await expire_lease(pool, dead.run_id)
    alive = await claim(pool, "ap-alive")
    assert alive.status == "RECOVERING"
    row = await run_row(pool, dead.run_id)
    assert (row["tokens_used"], row["cost_used_usd"]) == (0, Decimal("0"))
    async with pool.acquire() as conn:
        assert await conn.fetchval("SELECT status FROM budget_reservation WHERE merchant_id = $1", MERCHANT) == \
            "UNKNOWN"
        assert await conn.fetchval("SELECT status FROM agent_turn WHERE merchant_id = $1", MERCHANT) == "ABANDONED"
        event = await conn.fetchrow("SELECT payload_json FROM runtime_event WHERE merchant_id = $1 "
                                    "AND event_type = 'ORPHANS_RECOVERED'", MERCHANT)
    assert event["payload_json"]["turns"] == 1 and event["payload_json"]["reservations"] == 1
    assert event["payload_json"]["leaseEpoch"] == alive.epoch


async def test_a_late_settle_against_an_unknown_reservation_is_charged_in_full(pool):
    await new_run(pool)
    dead = await claim(pool, "ap-dead")
    entered = asyncio.Event()
    chat = StubModel(("block", entered))
    task = asyncio.create_task(ModelGateway(pool, chat, CFG).infer(
        dead, seq=1, messages=[{"role": "user", "content": "hi"}], tools=[]))
    await entered.wait()
    await expire_lease(pool, dead.run_id)
    await claim(pool, "ap-alive")  # recovers the HELD reservation to UNKNOWN
    task.cancel()
    from craftpilot_platform.governance import budget
    async with pool.acquire() as conn, conn.transaction():
        reservation = await conn.fetchval("SELECT id FROM budget_reservation WHERE merchant_id = $1", MERCHANT)
        assert await budget.settle_model(conn, MERCHANT, reservation, dead.run_id, uuid.uuid4(), 300, 30,
                                         Decimal("0.000063"), "EXACT", "late-1")
        assert not await budget.settle_model(conn, MERCHANT, reservation, dead.run_id, uuid.uuid4(), 300, 30,
                                             Decimal("0.000063"), "EXACT", "late-1")
    row = await run_row(pool, dead.run_id)
    assert (row["tokens_used"], row["cost_used_usd"]) == (330, Decimal("0.000063"))
