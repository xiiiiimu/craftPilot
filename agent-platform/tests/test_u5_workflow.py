"""U5-6 stub coverage: snapshot, join, delegation branches, review follow-up, cancel-to-child."""

from __future__ import annotations

import json
import uuid

from craftpilot_platform.business.client import BusinessError
from craftpilot_platform.gateway.tools import active_research_tool_schemas, research_tool_schemas
from craftpilot_platform.graph import followup
from craftpilot_platform.graph.delegation import DelegationService, handoff_key_vision, join_summary_text
from craftpilot_platform.governance import lease as leases
from craftpilot_platform.worker.loop import Worker
from support import (EV_1, EV_2, MERCHANT, REV_A, REV_B, FakeBusiness, StubModel, final, new_run, reply, run_row,
                     settings, tokens)


async def drive(pool, chat, business=None, cfg=None, **kwargs):
    await new_run(pool, cfg)
    worker = Worker(pool, cfg or settings(), tokens(), chat, business or FakeBusiness(),
                    "You are CraftPilot research agent. Use only provided tools.", **kwargs)
    lease = await worker.claim()
    outcome = await worker.drive(lease)
    return lease, outcome, await run_row(pool, lease.run_id)


async def test_default_tool_list_matches_u4_without_delegate_tools():
    cfg = settings()
    assert cfg.delegation_enabled is False and cfg.followup_enabled is False
    assert active_research_tool_schemas(cfg) == research_tool_schemas()
    names = [t["function"]["name"] for t in active_research_tool_schemas(cfg)]
    assert "delegate_vision" not in names and "delegate_material" not in names


async def test_snapshot_freezes_watermark_once_and_is_idempotent(pool):
    business = FakeBusiness(watermark=None)
    chat = StubModel(reply(final()))
    lease, outcome, row = await drive(pool, chat, business)
    assert outcome == "SUCCEEDED" and row["status"] == "SUCCEEDED"
    freezes = [c for c in business.calls if c[0] == "freeze_research_scope"]
    assert len(freezes) == 1 and business.watermark == 7
    async with pool.acquire() as conn:
        scope = await conn.fetchrow(
            "SELECT evidence_watermark FROM research_scope WHERE merchant_id = $1 AND run_id = $2",
            MERCHANT, lease.run_id)
        events = [r["event_type"] for r in await conn.fetch(
            "SELECT event_type FROM runtime_event WHERE merchant_id = $1 AND run_id = $2 ORDER BY seq",
            MERCHANT, lease.run_id)]
    assert scope["evidence_watermark"] == 7
    assert "NODE_SNAPSHOT" in events and "NODE_JOIN" in events and "NODE_REVIEW" in events

    business2 = FakeBusiness(watermark=7)
    await new_run(pool, key="snap-2")
    worker = Worker(pool, settings(), tokens(), StubModel(reply(final())), business2,
                    "You are CraftPilot research agent. Use only provided tools.")
    lease2 = await worker.claim()
    await worker.drive(lease2)
    assert business2.calls[0][0] == "freeze_research_scope"
    assert business2.watermark == 7


async def test_join_passthrough_without_children(pool):
    lease, outcome, row = await drive(pool, StubModel(reply(final())))
    assert outcome == "SUCCEEDED"
    async with pool.acquire() as conn:
        handoffs = await conn.fetchval("SELECT COUNT(*) FROM handoff WHERE merchant_id = $1", MERCHANT)
        joins = await conn.fetchval("SELECT COUNT(*) FROM task_join WHERE merchant_id = $1", MERCHANT)
    assert handoffs == 0 and joins == 0


async def test_review_passthrough_when_followup_disabled(pool):
    cfg = settings(followup_enabled=False)
    _, outcome, row = await drive(pool, StubModel(reply(final())), cfg=cfg)
    assert outcome == "SUCCEEDED" and row["status"] == "SUCCEEDED"


def test_join_summary_marks_citeable_evidence_and_non_citeable_ids():
    text = join_summary_text({
        "members": [{"handoffKey": "vision:a:b", "status": "SUCCEEDED", "evidenceId": "e-vis",
                     "summary": "cuff mismatch"}],
        "gaps": [],
    })
    assert "可引用证据 ID=e-vis" in text
    assert "可引用证据 ID: e-vis" in text
    assert "不可引用" in text
    assert "pollId" in text and "comparisonId" in text


async def test_delegate_vision_success_join_without_gaps(pool):
    comparison = str(uuid.uuid4())
    args = json.dumps({"leftRevisionId": str(REV_A), "rightRevisionId": str(REV_B),
                       "objective": "compare pouches", "comparisonId": comparison})
    chat = StubModel(
        reply(None, [("d1", "delegate_vision", args)]),
        reply("waiting for vision"),  # research exits to join
        # vision sub-agent
        reply(None, [("v1", "vision_get_comparison", json.dumps({"comparisonId": comparison}))]),
        reply("Tool status SUCCEEDED. visibleDifferences: left thicker strap; right lighter."),
        # post-join parent reason — cite vision evidence (EV_2) returned by FakeBusiness
        reply(final("TRIAL", (EV_2,))),
    )
    cfg = settings(delegation_enabled=True)
    business = FakeBusiness()
    lease, outcome, row = await drive(pool, chat, business, cfg=cfg)
    assert outcome == "SUCCEEDED" and row["status"] == "SUCCEEDED"
    async with pool.acquire() as conn:
        handoff = await conn.fetchrow(
            "SELECT status, handoff_key, result_json FROM handoff WHERE merchant_id = $1", MERCHANT)
        join = await conn.fetchrow(
            "SELECT status, result_json FROM task_join WHERE merchant_id = $1", MERCHANT)
        inject = await conn.fetchval("""
            SELECT response_content FROM agent_turn
            WHERE merchant_id = $1 AND run_id = $2 AND request_summary = 'join-summary'
            """, MERCHANT, lease.run_id)
        events = [r["event_type"] for r in await conn.fetch(
            "SELECT event_type FROM runtime_event WHERE merchant_id = $1 AND run_id = $2 ORDER BY seq",
            MERCHANT, lease.run_id)]
    assert handoff["status"] == "SUCCEEDED"
    assert handoff["handoff_key"] == handoff_key_vision(REV_A, REV_B)
    assert (handoff["result_json"] or {}).get("evidenceId") == EV_2
    assert join["status"] == "COMPLETED"
    assert (join["result_json"] or {}).get("gaps") == []
    members = (join["result_json"] or {}).get("members") or []
    assert members and members[0].get("evidenceId") == EV_2
    assert EV_2 in (inject or "")
    assert "不可引用" in (inject or "")
    assert any(e == "NODE_REVIEW" for e in events)


async def test_delegate_vision_availability_failure_continues_with_gap(pool):
    comparison = str(uuid.uuid4())
    args = json.dumps({"leftRevisionId": str(REV_A), "rightRevisionId": str(REV_B),
                       "objective": "compare", "comparisonId": comparison})
    chat = StubModel(
        reply(None, [("d1", "delegate_vision", args)]),
        reply("waiting"),
        RuntimeError("vision 503"),  # sub-agent model fails at join → availability gap
        reply(final("HOLD", (EV_1,))),  # post-join reason sees gap
    )
    cfg = settings(delegation_enabled=True)
    lease, outcome, row = await drive(pool, chat, FakeBusiness(), cfg=cfg)
    assert outcome == "SUCCEEDED" and row["status"] == "SUCCEEDED"
    async with pool.acquire() as conn:
        join = await conn.fetchrow("SELECT result_json FROM task_join WHERE merchant_id = $1", MERCHANT)
        handoff = await conn.fetchrow("SELECT status, result_json FROM handoff WHERE merchant_id = $1", MERCHANT)
    gaps = (join["result_json"] or {}).get("gaps") or []
    assert "VISION_UNAVAILABLE" in gaps
    assert handoff["status"] == "FAILED"
    assert (handoff["result_json"] or {}).get("gapCode") == "VISION_UNAVAILABLE"


async def test_delegate_vision_tool_not_found_marks_failed_not_succeeded(pool):
    comparison = str(uuid.uuid4())
    args = json.dumps({"leftRevisionId": str(REV_A), "rightRevisionId": str(REV_B),
                       "objective": "compare", "comparisonId": comparison})
    business = FakeBusiness()
    business.missing_comparisons.add(comparison)
    chat = StubModel(
        reply(None, [("d1", "delegate_vision", args)]),
        reply("waiting"),
        reply(None, [("v1", "vision_get_comparison", json.dumps({"comparisonId": comparison}))]),
        # no summary turn — tool failure must fail handoff before inventing differences
        reply(final("HOLD", (EV_1,))),
    )
    cfg = settings(delegation_enabled=True)
    _, outcome, row = await drive(pool, chat, business, cfg=cfg)
    assert outcome == "SUCCEEDED" and row["status"] == "SUCCEEDED"
    async with pool.acquire() as conn:
        handoff = await conn.fetchrow("SELECT status, result_json FROM handoff WHERE merchant_id = $1", MERCHANT)
        join = await conn.fetchrow("SELECT result_json FROM task_join WHERE merchant_id = $1", MERCHANT)
    assert handoff["status"] == "FAILED"
    assert (handoff["result_json"] or {}).get("gapCode") == "VISION_UNAVAILABLE"
    assert "VISION_UNAVAILABLE" in ((join["result_json"] or {}).get("gaps") or [])


async def test_delegate_vision_missing_comparison_id_fails_with_gap(pool):
    args = json.dumps({"leftRevisionId": str(REV_A), "rightRevisionId": str(REV_B),
                       "objective": "compare"})  # no comparisonId; find also misses
    chat = StubModel(
        reply(None, [("d1", "delegate_vision", args)]),
        reply("waiting"),
        reply(final("HOLD", (EV_1,))),
    )
    cfg = settings(delegation_enabled=True)
    _, outcome, row = await drive(pool, chat, FakeBusiness(), cfg=cfg)
    assert outcome == "SUCCEEDED"
    async with pool.acquire() as conn:
        handoff = await conn.fetchrow("SELECT status, result_json FROM handoff WHERE merchant_id = $1", MERCHANT)
    assert handoff["status"] == "FAILED"
    assert (handoff["result_json"] or {}).get("gapCode") == "VISION_UNAVAILABLE"


async def test_vision_subagent_does_not_speculate_when_tool_empty(pool):
    """Prompt/contract: summarizing without a successful vision tool must not succeed the handoff."""
    comparison = str(uuid.uuid4())
    args = json.dumps({"leftRevisionId": str(REV_A), "rightRevisionId": str(REV_B),
                       "objective": "compare", "comparisonId": comparison})
    chat = StubModel(
        reply(None, [("d1", "delegate_vision", args)]),
        reply("waiting"),
        reply("Shoulders look fixed now."),  # invents differences without calling the tool
        reply(final("HOLD", (EV_1,))),
    )
    cfg = settings(delegation_enabled=True)
    _, outcome, _ = await drive(pool, chat, FakeBusiness(), cfg=cfg)
    assert outcome == "SUCCEEDED"
    async with pool.acquire() as conn:
        handoff = await conn.fetchrow("SELECT status, result_json FROM handoff WHERE merchant_id = $1", MERCHANT)
    assert handoff["status"] == "FAILED"
    assert (handoff["result_json"] or {}).get("gapCode") == "VISION_UNAVAILABLE"


async def test_delegate_auth_error_fails_parent(pool):
    foreign = str(uuid.uuid4())
    args = json.dumps({"leftRevisionId": str(REV_A), "rightRevisionId": foreign,
                       "objective": "sneak", "comparisonId": str(uuid.uuid4())})
    chat = StubModel(reply(None, [("d1", "delegate_vision", args)]))
    cfg = settings(delegation_enabled=True)
    _, outcome, row = await drive(pool, chat, FakeBusiness(), cfg=cfg)
    assert (outcome, row["terminal_reason"]) == ("FORBIDDEN", "FORBIDDEN")


async def test_followup_pause_and_resume_without_double_write(pool):
    cfg = settings(followup_enabled=True)
    business = FakeBusiness()
    chat = StubModel(
        reply(final("HOLD", (EV_1,))),
        reply(None, [("f1", "request_followup", '{"question":"prefer linen?"}')]),
    )
    await new_run(pool, cfg)
    worker = Worker(pool, cfg, tokens(), chat, business,
                    "You are CraftPilot research agent. Use only provided tools.")
    lease = await worker.claim()
    outcome = await worker.drive(lease)
    assert outcome == "WAITING_APPROVAL"
    row = await run_row(pool, lease.run_id)
    assert row["status"] == "WAITING_APPROVAL" and row["graph_entry"] == "REVIEW_RESUME"

    first = await followup.resume_run(pool, MERCHANT, lease.run_id, "resume:1")
    second = await followup.resume_run(pool, MERCHANT, lease.run_id, "resume:1")
    assert first["applied"] is True and second["applied"] is False
    row = await run_row(pool, lease.run_id)
    assert row["status"] == "QUEUED"

    chat2 = StubModel(reply(final("HOLD", (EV_1,))))
    worker2 = Worker(pool, cfg, tokens(), chat2, business,
                     "You are CraftPilot research agent. Use only provided tools.")
    lease2 = await worker2.claim()
    assert lease2.run_id == lease.run_id
    outcome2 = await worker2.drive(lease2)
    assert outcome2 == "SUCCEEDED"
    assert chat2.requests and chat2.requests[0]["tools"] == []


async def test_cancel_propagates_to_child_handoff(pool):
    cfg = settings(delegation_enabled=True)
    await new_run(pool, cfg)
    lease = await leases.claim(pool, "ap-a", cfg.lease_seconds, tokens())
    delegation = DelegationService(pool, cfg)
    result = await delegation.submit_vision(lease, {
        "leftRevisionId": str(REV_A), "rightRevisionId": str(REV_B),
        "objective": "compare", "comparisonId": str(uuid.uuid4())})
    assert result["created"] is True
    async with pool.acquire() as conn:
        await conn.execute("""
            UPDATE agent_run SET status = 'CANCEL_REQUESTED', lease_epoch = lease_epoch + 1,
                   lease_owner = NULL, lease_until = NULL
            WHERE merchant_id = $1 AND id = $2
            """, MERCHANT, lease.run_id)
    claimed = await leases.claim(pool, "ap-b", cfg.lease_seconds, tokens())
    assert claimed is None
    async with pool.acquire() as conn:
        status = await conn.fetchval(
            "SELECT status FROM handoff WHERE merchant_id = $1 AND run_id = $2", MERCHANT, lease.run_id)
        child = await conn.fetchval("""
            SELECT status FROM agent_task WHERE merchant_id = $1 AND run_id = $2
              AND logical_key LIKE 'handoff:%'
            """, MERCHANT, lease.run_id)
        run_status = await conn.fetchval(
            "SELECT status FROM agent_run WHERE merchant_id = $1 AND id = $2", MERCHANT, lease.run_id)
    assert status == "CANCELLED" and child == "CANCELLED" and run_status == "CANCELLED"
