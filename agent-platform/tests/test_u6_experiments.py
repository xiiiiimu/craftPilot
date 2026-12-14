"""U6-1 stub coverage: citation self-check — default off."""

from __future__ import annotations

import json

from craftpilot_platform.gateway.tools import active_research_tool_schemas
from craftpilot_platform.graph import citation
from craftpilot_platform.worker.loop import Worker
from support import (EV_1, EV_2, MERCHANT, FakeBusiness, StubModel, final, new_run, reply, run_row,
                     settings, tokens)


async def drive(pool, chat, business=None, cfg=None, **kwargs):
    await new_run(pool, cfg)
    worker = Worker(pool, cfg or settings(), tokens(), chat, business or FakeBusiness(),
                    "You are CraftPilot research agent. Use only provided tools.", **kwargs)
    lease = await worker.claim()
    outcome = await worker.drive(lease)
    return lease, outcome, await run_row(pool, lease.run_id)


def test_u6_citation_switch_default_off():
    cfg = settings()
    assert cfg.citation_self_check_enabled is False
    names = [t["function"]["name"] for t in active_research_tool_schemas(cfg)]
    assert "delegate_vision" not in names


def test_citation_insufficient_and_fallback_hold():
    grades = {EV_1: "CONTRADICTS", EV_2: "SUPPORTS"}
    assert citation.insufficient(grades, threshold=0.5)
    hold = json.loads(citation.fallback_hold_content(final("PRODUCE", (EV_1, EV_2))))
    assert hold["recommendation"] == "HOLD"
    assert EV_1 in hold["evidenceIds"]


async def test_citation_recheck_then_fallback_hold(pool):
    chat = StubModel(
        reply(final("PRODUCE", (EV_1,))),
        reply(f"{EV_1} CONTRADICTS"),
        reply(final("PRODUCE", (EV_1,))),
        reply(f"{EV_1} CONTRADICTS"),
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
