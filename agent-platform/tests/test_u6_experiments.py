"""U6 stub coverage: citation self-check, explicit plan, retrieve delegation — all default off."""

from __future__ import annotations

import json
import uuid

from craftpilot_platform.gateway.tools import active_research_tool_schemas
from craftpilot_platform.graph import citation, plan as research_plan
from craftpilot_platform.graph.delegation import handoff_key_retrieve
from craftpilot_platform.worker.loop import Worker
from support import (EV_1, EV_2, MERCHANT, REV_B, FakeBusiness, StubModel, final, new_run, reply, run_row,
                     settings, tokens)


async def drive(pool, chat, business=None, cfg=None, **kwargs):
    await new_run(pool, cfg)
    worker = Worker(pool, cfg or settings(), tokens(), chat, business or FakeBusiness(),
                    "You are CraftPilot research agent. Use only provided tools.", **kwargs)
    lease = await worker.claim()
    outcome = await worker.drive(lease)
    return lease, outcome, await run_row(pool, lease.run_id)


def test_u6_switches_default_off_tool_list_matches_u4():
    cfg = settings()
    assert cfg.citation_self_check_enabled is False
    assert cfg.explicit_plan_enabled is False
    assert cfg.multi_agent_retrieve_enabled is False
    names = [t["function"]["name"] for t in active_research_tool_schemas(cfg)]
    assert "delegate_retrieve" not in names
    assert "delegate_vision" not in names


def test_citation_insufficient_and_fallback_hold():
    grades = {EV_1: "CONTRADICTS", EV_2: "SUPPORTS"}
    assert citation.insufficient(grades, threshold=0.5)
    hold = json.loads(citation.fallback_hold_content(final("PRODUCE", (EV_1, EV_2))))
    assert hold["recommendation"] == "HOLD"
    assert EV_1 in hold["evidenceIds"]


def test_plan_parse_and_gap_marking():
    raw = json.dumps({
        "objectiveRestatement": "decide",
        "targetRevisionId": str(REV_B),
        "steps": [
            {"id": "s1", "kind": "poll", "focus": "PURCHASE_INTENT", "why": "trial", "done": False},
            {"id": "s2", "kind": "evidence_search", "focus": "fabric", "why": "attr", "done": False},
        ],
        "stopCriteria": "enough",
    })
    parsed = research_plan.parse_plan(raw)
    assert parsed and len(parsed["steps"]) == 2
    marked = research_plan.mark_steps_done(parsed, ["survey_get_stats"])
    assert marked["steps"][0]["done"] is True
    assert marked["steps"][1]["done"] is False
    assert research_plan.unfinished_required(marked)[0]["id"] == "s2"


async def test_citation_recheck_then_fallback_hold(pool):
    # final → judge fail → recheck → model final → judge fail → HOLD
    chat = StubModel(
        reply(final("PRODUCE", (EV_1,))),  # research answer
        reply(f"{EV_1} CONTRADICTS"),  # first judge
        reply(final("PRODUCE", (EV_1,))),  # after recheck nudge
        reply(f"{EV_1} CONTRADICTS"),  # second judge
    )
    cfg = settings(citation_self_check_enabled=True)
    lease, outcome, row = await drive(pool, chat, FakeBusiness(valid=(EV_1,)), cfg=cfg)
    assert outcome == "SUCCEEDED" and row["status"] == "SUCCEEDED"
    async with pool.acquire() as conn:
        events = [r["event_type"] for r in await conn.fetch(
            "SELECT event_type FROM runtime_event WHERE merchant_id = $1 AND run_id = $2 ORDER BY seq",
            MERCHANT, lease.run_id)]
        final_out = await conn.fetchval(
            "SELECT final_output FROM agent_run WHERE merchant_id = $1 AND id = $2", MERCHANT, lease.run_id)
    assert "CITATION_SELF_CHECK" in events
    assert "CITATION_RECHECK" in events
    assert "CITATION_FALLBACK_HOLD" in events
    assert (final_out or {}).get("recommendation") == "HOLD"


async def test_explicit_plan_then_succeed(pool):
    plan = json.dumps({
        "objectiveRestatement": "produce?",
        "targetRevisionId": str(REV_B),
        "steps": [{"id": "s1", "kind": "other", "focus": "n/a", "why": "skip", "done": False}],
        "stopCriteria": "done",
    })
    chat = StubModel(
        reply(plan),  # plan node
        reply(final("HOLD", (EV_1,))),  # research
    )
    cfg = settings(explicit_plan_enabled=True)
    lease, outcome, row = await drive(pool, chat, FakeBusiness(valid=(EV_1,)), cfg=cfg)
    assert outcome == "SUCCEEDED"
    async with pool.acquire() as conn:
        events = [r["event_type"] for r in await conn.fetch(
            "SELECT event_type FROM runtime_event WHERE merchant_id = $1 AND run_id = $2 ORDER BY seq",
            MERCHANT, lease.run_id)]
        payload = await conn.fetchval(
            "SELECT payload_json FROM research_scope WHERE merchant_id = $1 AND run_id = $2",
            MERCHANT, lease.run_id)
    assert "NODE_PLAN" in events
    assert isinstance((payload or {}).get("plan"), dict)


async def test_delegate_retrieve_join(pool):
    args = json.dumps({"objective": "fabric opinions", "focus": "fabric", "revisionId": str(REV_B)})
    chat = StubModel(
        reply(None, [("d1", "delegate_retrieve", args)]),
        reply("waiting"),
        reply(None, [("e1", "evidence_search",
                      json.dumps({"revisionId": str(REV_B), "query": "fabric", "topK": 3}))]),
        reply("Tool returned evidence " + EV_1 + " positive fabric."),
        reply(final("PRODUCE", (EV_1,))),
    )
    cfg = settings(multi_agent_retrieve_enabled=True)
    lease, outcome, row = await drive(pool, chat, FakeBusiness(valid=(EV_1,)), cfg=cfg)
    assert outcome == "SUCCEEDED" and row["status"] == "SUCCEEDED"
    async with pool.acquire() as conn:
        handoff = await conn.fetchrow(
            "SELECT status, target_role, handoff_key FROM handoff WHERE merchant_id = $1", MERCHANT)
    assert handoff["status"] == "SUCCEEDED"
    assert handoff["target_role"] == "RETRIEVE"
    assert handoff["handoff_key"].startswith("retrieve:")
