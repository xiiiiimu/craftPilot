"""The research graph end to end on stub model / fake business: outcomes, parse repair, refusals, checkpoint thread."""

import json

from langgraph.checkpoint.memory import InMemorySaver

from craftpilot_platform.gateway.model import FINAL_FORMAT
from craftpilot_platform.graph.research import ResearchGraph
from craftpilot_platform.validate.repair import repair_messages
from craftpilot_platform.worker.loop import Worker
from support import (EV_1, EV_2, INSTRUCTIONS, MERCHANT, REV_A, FakeBusiness, StubModel, final, new_run, reply,
                     run_row, settings, tokens)


async def drive(pool, chat, business=None, cfg=None, **kwargs):
    await new_run(pool, cfg)
    worker = Worker(pool, cfg or settings(), tokens(), chat, business or FakeBusiness(), INSTRUCTIONS, **kwargs)
    lease = await worker.claim()
    outcome = await worker.drive(lease)
    return lease, outcome, await run_row(pool, lease.run_id)


async def test_an_answer_with_verified_evidence_is_published_and_succeeds(pool):
    business = FakeBusiness()
    lease, outcome, row = await drive(pool, StubModel(reply(final("TRIAL", (EV_1, EV_2)))), business)
    assert outcome == "SUCCEEDED" and row["status"] == "SUCCEEDED"
    assert row["final_output"] == {"recommendation": "TRIAL", "summary": "Clear preference",
                                   "evidenceIds": [EV_1, EV_2]}
    assert [c[0] for c in business.calls] == ["freeze_research_scope", "list_memory", "research_counts",
                                              "verify_evidence", "publish_report", "request_decision"]


async def test_research_memory_is_background_in_the_task_message(pool):
    chat = StubModel(reply(final()))
    business = FakeBusiness(memory=[{"id": "m-1", "summary": "偏好亚麻"}, {"id": "m-2", "summary": "Avoid neon"}])
    await drive(pool, chat, business)
    task = chat.requests[0]["messages"][1]["content"]
    assert ("objective: Decide whether to produce\nBackground and preferences (not evidence; do not cite these memory "
            "IDs):\n- m-1: 偏好亚麻\n- m-2: Avoid neon. Authorized revisions:") in task


async def test_a_reply_wrapped_in_prose_is_repaired_locally(pool):
    chat = StubModel(reply("Here is my answer:\n```json\n" + final("HOLD") + "\n```"))
    _, outcome, row = await drive(pool, chat)
    assert outcome == "SUCCEEDED" and row["final_output"]["recommendation"] == "HOLD"
    assert len(chat.requests) == 1


async def test_an_unparseable_answer_with_a_conclusion_gets_one_model_repair(pool):
    original = "Overall I would PRODUCE this pouch, evidence " + EV_1
    chat = StubModel(reply(original), reply(final("PRODUCE")))
    _, outcome, row = await drive(pool, chat)
    assert outcome == "SUCCEEDED" and row["final_output"]["recommendation"] == "PRODUCE"
    repair = chat.requests[1]
    assert repair["messages"] == repair_messages(original)
    assert (repair["tools"], repair["tool_choice"], repair["response_format"]) == ([], "none", FINAL_FORMAT)
    async with pool.acquire() as conn:
        summaries = [r["request_summary"] for r in await conn.fetch(
            "SELECT request_summary FROM agent_turn WHERE merchant_id = $1 ORDER BY turn_no", MERCHANT)]
    assert summaries == ["turn-1", "parse-repair"]


async def test_no_conclusion_word_means_no_model_repair(pool):
    chat = StubModel(reply("I could not decide yet; the evidence is thin."))
    _, outcome, row = await drive(pool, chat)
    assert (outcome, row["status"], row["terminal_reason"]) == ("FINAL_PARSE_FAILED", "FAILED", "FINAL_PARSE_FAILED")
    assert len(chat.requests) == 1


async def test_a_repair_that_changes_the_conclusion_is_discarded(pool):
    chat = StubModel(reply("We should HOLD for now"), reply(final("PRODUCE")))
    _, outcome, row = await drive(pool, chat)
    assert (outcome, row["terminal_reason"]) == ("FINAL_PARSE_FAILED", "FINAL_PARSE_FAILED")


async def test_unverified_evidence_fails_the_run(pool):
    _, outcome, row = await drive(pool, StubModel(reply(final(evidence=("e0000000-0000-4000-8000-0000000000ff",)))))
    assert (outcome, row["terminal_reason"]) == ("EVIDENCE_VALIDATION_FAILED", "EVIDENCE_VALIDATION_FAILED")


async def test_a_second_inconsistent_answer_fails(pool):
    async def always(output, turn_id):
        return "Re-check the numbers."

    chat = StubModel(reply(final("REVISE")), reply(final("REVISE")))
    _, outcome, row = await drive(pool, chat, consistency=always)
    assert (outcome, row["terminal_reason"]) == ("INCONSISTENT_FINAL", "INCONSISTENT_FINAL")
    assert len(chat.requests) == 2


async def test_running_out_of_turns_fails_the_run(pool):
    call = ("c1", "sample_get_snapshot", json.dumps({"revisionId": str(REV_A)}))
    chat = StubModel(reply(None, [call]), reply(None, [call]))
    cfg = settings(max_turns=1)
    _, outcome, row = await drive(pool, chat, cfg=cfg)
    assert (outcome, row["terminal_reason"]) == ("MAX_TURNS_EXCEEDED", "MAX_TURNS_EXCEEDED")
    assert len(chat.requests) == 1


async def test_a_failing_model_fails_the_run_and_releases_its_reservation(pool):
    _, outcome, row = await drive(pool, StubModel(RuntimeError("upstream 500")))
    assert (outcome, row["terminal_reason"]) == ("MODEL_RuntimeError", "MODEL_RuntimeError")
    assert row["tokens_used"] == 0
    async with pool.acquire() as conn:
        assert await conn.fetchval("SELECT status FROM budget_reservation WHERE merchant_id = $1", MERCHANT) == \
            "RELEASED"


async def test_a_forbidden_tool_fails_the_run(pool):
    chat = StubModel(reply(None, [("c1", "request_followup", '{"question":"why?"}')]))
    _, outcome, row = await drive(pool, chat)
    assert (outcome, row["terminal_reason"]) == ("FORBIDDEN", "FORBIDDEN")


async def test_the_checkpoint_thread_is_per_epoch(pool):
    saver = InMemorySaver()
    lease, outcome, _ = await drive(pool, StubModel(reply(final())), checkpointer=saver)
    assert outcome == "SUCCEEDED"
    thread = ResearchGraph.thread_id(lease)
    assert thread == f"{MERCHANT}:{lease.run_id}:epoch:{lease.epoch}"
    assert saver.get_tuple({"configurable": {"thread_id": thread}}) is not None
