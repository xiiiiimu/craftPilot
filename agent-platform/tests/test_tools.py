"""Tool gateway: operation-key idempotency, bounded parallel read-only execution, failures as results, fences."""

import uuid

import pytest

from craftpilot_platform.business.client import BusinessError
from craftpilot_platform.errors import BudgetStop, LeaseLost, ToolRefused
from craftpilot_platform.gateway.model import ModelGateway
from craftpilot_platform.gateway.tools import BusinessToolExecutor, ToolGateway, operation_key, research_tool_schemas
from craftpilot_platform.governance import lease as leases
from support import (EV_1, MERCHANT, REV_A, FakeBusiness, RecordingExecutor, StubModel, expire_lease, new_run,
                     reply, run_row, settings, tokens)

CFG = settings()


async def started(pool, calls, cfg=CFG):
    await new_run(pool, cfg)
    lease = await leases.claim(pool, "ap-a", cfg.lease_seconds, tokens())
    chat = StubModel(reply(None, calls))
    turn = await ModelGateway(pool, chat, cfg).infer(lease, seq=1, messages=[{"role": "user", "content": "x"}],
                                                     tools=research_tool_schemas())
    return lease, turn


async def test_same_operation_key_runs_the_tool_once(pool):
    call = ("c1", "survey_get_stats", '{"revisionId":"%s"}' % REV_A)
    lease, turn = await started(pool, [call])
    executor = RecordingExecutor({"survey_get_stats": {"polls": [], "openIssues": 0}})
    gateway = ToolGateway(pool, executor, CFG)
    first = await gateway.dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    again = await gateway.dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert first == again == [{"polls": [], "openIssues": 0}]
    assert len(executor.executed) == 1
    assert (await run_row(pool, lease.run_id))["tool_calls_used"] == 1
    async with pool.acquire() as conn:
        rows = await conn.fetch("SELECT operation_key, status, dispatch_count FROM tool_invocation "
                                "WHERE merchant_id = $1", MERCHANT)
    assert [tuple(r) for r in rows] == [(operation_key(lease.run_id, turn.turn_id, 0, "survey_get_stats", call[2]),
                                         "SUCCEEDED", 1)]
    assert rows[0]["operation_key"].startswith(f"{lease.run_id}:{turn.turn_id}:0:survey_get_stats:")


async def test_parallel_batch_is_bounded_and_written_back_in_ordinal_order(pool):
    calls = [(f"c{i}", "evidence_search", '{"revisionId":"%s","query":"q%d"}' % (REV_A, i)) for i in range(6)]
    cfg = settings(parallel_readonly_limit=2)
    lease, turn = await started(pool, calls, cfg)
    executor = RecordingExecutor(delay=0.05)
    results = await ToolGateway(pool, executor, cfg).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert len(results) == 6 and executor.max_active == 2
    async with pool.acquire() as conn:
        ordinals = await conn.fetch("SELECT ordinal, status FROM tool_invocation WHERE merchant_id = $1 "
                                    "ORDER BY ordinal", MERCHANT)
    assert [tuple(r) for r in ordinals] == [(i, "SUCCEEDED") for i in range(6)]


async def test_a_tool_that_fails_is_a_result_for_the_model(pool):
    lease, turn = await started(pool, [("c1", "vision_get_comparison", '{"comparisonId":"%s"}' % uuid.uuid4())])
    executor = RecordingExecutor({"vision_get_comparison": BusinessError("NOT_FOUND", 404)})
    results = await ToolGateway(pool, executor, CFG).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert results == [{"ok": False, "error": "NOT_FOUND", "tool": "vision_get_comparison"}]
    async with pool.acquire() as conn:
        row = await conn.fetchrow("SELECT status, error_code FROM tool_invocation WHERE merchant_id = $1", MERCHANT)
    assert tuple(row) == ("FAILED_FINAL", "NOT_FOUND")


async def test_a_fence_code_from_the_business_side_stops_the_run(pool):
    lease, turn = await started(pool, [("c1", "sample_get_snapshot", '{"revisionId":"%s"}' % REV_A)])
    executor = RecordingExecutor({"sample_get_snapshot": BusinessError("RUN_CANCELLED", 409)})
    with pytest.raises(LeaseLost) as stopped:
        await ToolGateway(pool, executor, CFG).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert stopped.value.code == "RUN_CANCELLED"


async def test_unknown_tools_and_bad_arguments_are_refused_before_anything_runs(pool):
    lease, turn = await started(pool, [("c1", "request_followup", '{"question":"?"}')])
    executor = RecordingExecutor()
    with pytest.raises(ToolRefused) as refused:
        await ToolGateway(pool, executor, CFG).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert refused.value.code == "FORBIDDEN"
    for bad in ("not json", '{"revisionId":"x","extra":1}', "{}"):
        with pytest.raises(ToolRefused) as invalid:
            await ToolGateway(pool, executor, CFG).dispatch_batch(
                lease, turn.turn_id, [{"id": "c9", "name": "sample_get_snapshot", "arguments": bad, "ordinal": 0}])
        assert invalid.value.code == "INVALID_REQUEST"
    assert executor.executed == []


async def test_tool_slots_are_bounded(pool):
    calls = [(f"c{i}", "sample_get_snapshot", '{"revisionId":"%s"}' % REV_A) for i in range(3)]
    lease, turn = await started(pool, calls, settings(max_tool_calls=2))
    with pytest.raises(BudgetStop) as refused:
        await ToolGateway(pool, RecordingExecutor(), CFG).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert refused.value.code == "MAX_TOOL_CALLS_EXCEEDED"
    async with pool.acquire() as conn:
        statuses = [r["status"] for r in await conn.fetch(
            "SELECT status FROM tool_invocation WHERE merchant_id = $1 ORDER BY ordinal", MERCHANT)]
    assert "DISPATCHING" not in statuses


async def test_parallel_invalid_trailing_call_does_not_leave_dispatching(pool):
    """D03-r2: readonly batch + invalid last tool must not strand earlier rows as DISPATCHING."""
    good = [(f"c{i}", "evidence_search", '{"revisionId":"%s","query":"q%d"}' % (REV_A, i)) for i in range(3)]
    bad = ("bad", "sample_get_snapshot", "{}")  # missing revisionId → INVALID_REQUEST
    lease, turn = await started(pool, good + [bad])
    with pytest.raises(ToolRefused) as refused:
        await ToolGateway(pool, RecordingExecutor(), CFG).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert refused.value.code == "INVALID_REQUEST"
    async with pool.acquire() as conn:
        rows = await conn.fetch("SELECT status, error_code FROM tool_invocation WHERE merchant_id = $1", MERCHANT)
    assert rows == []  # pre-validate refuses before any DISPATCHING insert


async def test_parallel_execute_failure_finalizes_remaining_dispatching(pool):
    calls = [(f"c{i}", "sample_get_snapshot", '{"revisionId":"%s"}' % REV_A) for i in range(3)]
    lease, turn = await started(pool, calls)

    class BoomExecutor:
        def __init__(self):
            self.n = 0

        async def execute(self, lease, name, args):
            self.n += 1
            if self.n == 2:
                raise LeaseLost("RUN_CANCELLED")
            return {"ok": True}

    with pytest.raises(LeaseLost):
        await ToolGateway(pool, BoomExecutor(), CFG).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    async with pool.acquire() as conn:
        rows = await conn.fetch(
            "SELECT ordinal, status, error_code FROM tool_invocation WHERE merchant_id = $1 ORDER BY ordinal",
            MERCHANT)
    assert [r["status"] for r in rows] == ["SUCCEEDED", "FAILED_FINAL", "FAILED_FINAL"]
    assert rows[1]["error_code"] == "RUN_CANCELLED" and rows[2]["error_code"] == "RUN_CANCELLED"


async def test_serial_tool_refused_writes_failed_final(pool):
    cfg = settings(parallel_readonly_tools=False, delegation_enabled=True)
    lease, turn = await started(
        pool, [("d1", "delegate_vision",
                '{"leftRevisionId":"%s","rightRevisionId":"%s","objective":"x"}' % (REV_A, uuid.uuid4()))],
        cfg)
    from craftpilot_platform.graph.delegation import DelegationService
    executor = BusinessToolExecutor(FakeBusiness(), delegation=DelegationService(pool, cfg), settings=cfg)
    with pytest.raises(ToolRefused) as refused:
        await ToolGateway(pool, executor, cfg).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert refused.value.code == "FORBIDDEN"
    async with pool.acquire() as conn:
        row = await conn.fetchrow(
            "SELECT status, error_code FROM tool_invocation WHERE merchant_id = $1", MERCHANT)
    assert tuple(row) == ("FAILED_FINAL", "FORBIDDEN")


async def test_a_stale_epoch_cannot_record_a_tool_or_write_its_result(pool):
    lease, turn = await started(pool, [("c1", "sample_get_snapshot", '{"revisionId":"%s"}' % REV_A)])
    await expire_lease(pool, lease.run_id)
    await leases.claim(pool, "ap-b", CFG.lease_seconds, tokens())
    executor = RecordingExecutor()
    with pytest.raises(LeaseLost):
        await ToolGateway(pool, executor, CFG).dispatch_batch(lease, turn.turn_id, turn.tool_calls)
    assert executor.executed == []


async def test_business_executor_maps_research_tools_onto_the_port(pool):
    await new_run(pool)
    lease = await leases.claim(pool, "ap-a", CFG.lease_seconds, tokens())
    business = FakeBusiness()
    executor = BusinessToolExecutor(business)
    verified = await executor.execute(lease, "evidence_verify", {"evidenceId": EV_1})
    assert verified == {"evidenceId": EV_1, "valid": True, "validIds": [EV_1], "invalidIds": []}
    await executor.execute(lease, "evidence_search", {"revisionId": str(REV_A), "query": "做工"})
    with pytest.raises(BusinessError) as mcp:
        await executor.execute(lease, "mcp_material_lookup", {"materialCode": "LIN-1"})
    assert mcp.value.code == "MCP_NOT_CONFIGURED"
    assert [c[0] for c in business.calls] == ["verify_evidence", "search_evidence"]
