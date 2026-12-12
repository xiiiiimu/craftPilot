"""U4-2: the platform builds the model messages exactly as the Java loop does.

* ``fixtures/context_golden.json`` holds transcripts and the messages for the next call; Java
  ``ContextGoldenFixtureTest`` checks ``ContextBuilder.legacyMessages`` against the same file, this module checks
  :func:`legacy_messages`. Cases: multi-turn with parallel calls, a failed tool, a corrected long answer replayed in
  full, a call left without a result, an unreadable batch, a duplicate result, the six-turn window, blank texts.
* A scripted run through the graph and the gateways: every request the stub model receives equals the messages
  written out here from the Java rules, and equals what the context snapshot recorded.
* The pieces that only meet a database: ``result_json::text`` (:func:`jsonb_text`) and UTF-16 truncation.
"""

import json
import pathlib
import sys
import uuid

import pytest

from craftpilot_platform.business.client import BusinessError
from craftpilot_platform.gateway.tools import research_tool_schemas
from craftpilot_platform.graph.context import (ToolResultRecord, TurnRecord, jsonb_text, legacy_messages,
                                               truncate_utf16)
from craftpilot_platform.worker.loop import Worker
from support import (EV_1, INSTRUCTIONS, MERCHANT, REV_A, REV_B, SURVEY, FakeBusiness, StubModel, new_run, reply,
                     run_row, settings, tokens)

GOLDEN = json.loads((pathlib.Path(__file__).parent / "fixtures" / "context_golden.json").read_text("utf-8"))


def records(case: dict) -> list[TurnRecord]:
    return [TurnRecord(uuid.uuid4(), t["turnNo"], t["summary"], t["content"], t["toolsJson"], t["feedback"],
                       [ToolResultRecord(r["ordinal"], r["toolName"], r["status"], r["args"], r["body"])
                        for r in t["results"]])
            for t in case["turns"]]


@pytest.mark.parametrize("case", GOLDEN["cases"], ids=[c["name"] for c in GOLDEN["cases"]])
def test_golden_transcripts_render_like_java(case):
    assert legacy_messages(GOLDEN["instructions"], GOLDEN["task"], records(case)) == case["expected"]


def test_the_golden_cases_cover_the_rules_that_matter():
    multi = next(c for c in GOLDEN["cases"] if c["name"] == "multi-turn-transcript")["expected"]
    corrected = [m for m in multi if m["role"] == "assistant" and "tool_calls" not in m]
    assert len(corrected[0]["content"]) > 900  # replayed whole, not the 900-unit summary
    assert multi[-1] == {"role": "tool", "tool_call_id": "call_d", "content": multi[-1]["content"]}
    assert [c["id"] for c in multi[-2]["tool_calls"]] == ["call_d"]  # call_e never ran: left out
    window = next(c for c in GOLDEN["cases"] if c["name"] == "window-keeps-last-six")["expected"]
    assert [m["tool_call_id"] for m in window if m["role"] == "tool"] == ["c4", "c5", "c6", "c7", "c8", "c9"]


def test_where_the_seed_renderer_agrees_it_renders_the_same():
    """agent-py (S3 seed) predates round4-todo 8 and S4-1; on transcripts without unanswered calls or long corrected
    answers both must agree."""
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2] / "agent-py"))
    try:
        from craftpilot_agent.context import render_messages
    finally:
        sys.path.pop(0)
    for name in ("first-turn", "window-keeps-last-six", "blank-texts-left-out"):
        case = next(c for c in GOLDEN["cases"] if c["name"] == name)
        seed_turns = []
        for t in case["turns"]:
            calls = json.loads(t["toolsJson"]) if t["toolsJson"] else []
            seed_turns.append({"assistant": {"content": t["content"], "toolCalls": calls},
                               "toolResults": [{"callId": calls[r["ordinal"]]["id"], "status": r["status"],
                                                "result": json.loads(r["body"])} for r in t["results"]],
                               "consistencyFeedback": t["feedback"]})
        assert render_messages(GOLDEN["instructions"], GOLDEN["task"], seed_turns) == case["expected"]


async def test_jsonb_text_is_what_postgres_prints(pool):
    values = [{"polls": [{"kind": "PREFERENCE", "options": [{"label": "喜欢", "votes": 4}]}], "openIssues": 1},
              {"ok": False, "error": "NOT_FOUND", "tool": "vision_get_comparison"},
              {"b": None, "aa": [1, 2.5, "x\"y", True], "é": {}, "\u00e9a": "\u4e2d\U0001F600"}, [], "text", 7]
    async with pool.acquire() as conn:
        for value in values:
            printed = await conn.fetchval("SELECT ($1::text)::jsonb::text", json.dumps(value))
            assert jsonb_text(value) == printed


def test_truncation_counts_utf16_units_like_java_substring():
    assert truncate_utf16("a" * 901) == "a" * 900
    assert truncate_utf16("中" * 900) == "中" * 900
    emoji = "\U0001F600" * 500  # two UTF-16 units each
    assert truncate_utf16(emoji) == "\U0001F600" * 450
    assert truncate_utf16("a" + emoji) == "a" + "\U0001F600" * 449  # a split surrogate pair is dropped
    assert truncate_utf16(None) is None


async def test_a_scripted_run_sends_exactly_the_java_messages(pool):
    await new_run(pool)
    business = FakeBusiness()
    business.fail_next("vision_comparison", BusinessError("NOT_FOUND", 404))
    comparison = str(uuid.uuid4())
    stats_args = json.dumps({"revisionId": str(REV_A)})
    search_args = json.dumps({"revisionId": str(REV_A), "query": "做工"}, ensure_ascii=False)
    vision_args = json.dumps({"comparisonId": comparison})
    long_answer = json.dumps({"recommendation": "REVISE", "summary": "针脚" * 500, "evidenceIds": [EV_1]},
                             ensure_ascii=False)
    accepted = json.dumps({"recommendation": "PRODUCE", "summary": "喜欢的人多", "evidenceIds": [EV_1]},
                          ensure_ascii=False)
    chat = StubModel(reply("先看统计和证据", [("call_a", "survey_get_stats", stats_args),
                                       ("call_b", "evidence_search", search_args)]),
                     reply(None, [("call_c", "vision_get_comparison", vision_args)]),
                     reply(long_answer),
                     reply(accepted))
    correction = "The poll favours the sample; check REVISE against it and answer again."

    async def consistency(output, turn_id):
        return correction if output["recommendation"] == "REVISE" else None

    worker = Worker(pool, settings(), tokens(), chat, business, INSTRUCTIONS, consistency=consistency)
    lease = await worker.claim()
    assert await worker.drive(lease) == "SUCCEEDED"

    stats = await business.survey_stats(lease.token, str(REV_A))
    hits = await business.search_evidence(lease.token, str(REV_A), "做工")
    task = (f"Survey {SURVEY} objective: Decide whether to produce\nBackground and preferences (not evidence; do not "
            f"cite these memory IDs): none.. Authorized revisions: [{REV_A}, {REV_B}]. Active evidence count: 3. "
            "Open feedback issues: 1. Use tools to inspect evidence before concluding. Cite only verified evidence IDs.")
    turn1 = [{"role": "assistant", "content": "先看统计和证据", "tool_calls": [
                 {"id": "call_a", "type": "function", "function": {"name": "survey_get_stats", "arguments": stats_args}},
                 {"id": "call_b", "type": "function", "function": {"name": "evidence_search", "arguments": search_args}}]},
             {"role": "tool", "tool_call_id": "call_a", "content": jsonb_text(stats)},
             {"role": "tool", "tool_call_id": "call_b", "content": jsonb_text(hits)}]
    turn2 = [{"role": "assistant", "tool_calls": [
                 {"id": "call_c", "type": "function", "function": {"name": "vision_get_comparison",
                                                                   "arguments": vision_args}}]},
             {"role": "tool", "tool_call_id": "call_c",
              "content": '{"ok": false, "tool": "vision_get_comparison", "error": "NOT_FOUND"}'}]
    turn3 = [{"role": "assistant", "content": long_answer}, {"role": "user", "content": correction}]
    head = [{"role": "system", "content": INSTRUCTIONS}, {"role": "user", "content": task}]
    expected = [head, head + turn1, head + turn1 + turn2, head + turn1 + turn2 + turn3]

    assert [r["messages"] for r in chat.requests] == expected
    for request in chat.requests:
        assert (request["tools"], request["tool_choice"], request["response_format"], request["max_tokens"]) == \
            (research_tool_schemas(), "auto", None, 800)
    async with pool.acquire() as conn:
        snapshots = await conn.fetch("""
            SELECT s.messages_json FROM context_snapshot s
            JOIN agent_turn t ON t.merchant_id = s.merchant_id AND t.id = s.turn_id
            WHERE s.merchant_id = $1 AND s.run_id = $2 ORDER BY t.turn_no
            """, MERCHANT, lease.run_id)
    assert [s["messages_json"] for s in snapshots] == expected
    row = await run_row(pool, lease.run_id)
    assert row["status"] == "SUCCEEDED" and row["final_output"]["recommendation"] == "PRODUCE"
