"""The worker against a fake Java runtime: what it sends, when it stops, and how it resumes."""

import asyncio
import logging

import httpx
import pytest

from craftpilot_agent.client import InternalApi
from craftpilot_agent.worker import WorkerConfig, run_claimed, serve

from fake_java import INSTRUCTIONS, RUN, SECRET, TASK, FakeJava, api_error, claim_body, reply

CONFIG = WorkerConfig(base_url="http://java", secret=SECRET, worker_id="lg-test", poll_seconds=0.01)
FINAL = '{"recommendation":"PRODUCE","summary":"ok","evidenceIds":[]}'


def run_once(java: FakeJava, claim: dict) -> str:
    async def go():
        async with httpx.AsyncClient(base_url=CONFIG.base_url, transport=java.transport()) as http:
            java.token = claim["runToken"]
            return await run_claimed(http, InternalApi(http, SECRET, retry_delay=0.01), CONFIG, claim)
    return asyncio.run(go())


def gateway_bodies(java):
    return [body for _, _, body in java.calls("/internal/llm/v1/chat/completions")]


def tool_calls(java):
    return [body for _, _, body in java.calls("/internal/mcp") if body.get("method") == "tools/call"]


def test_tool_turn_then_final_answer():
    java = FakeJava(replies=[reply(calls=[("call_1", "survey_get_stats", '{"revisionId": "rev-1"}')]),
                             reply(FINAL)],
                    tool_results={"survey_get_stats": {"votes": 3, "ok": True}},
                    finals=[{"outcome": "SUCCEEDED", "finalOutput": {}}])

    assert run_once(java, claim_body()) == "SUCCEEDED"

    first, second = gateway_bodies(java)
    assert first == {"messages": [{"role": "system", "content": INSTRUCTIONS}, {"role": "user", "content": TASK}]}
    assert second["messages"][2]["tool_calls"][0]["id"] == "call_1"
    assert second["messages"][3] == {"role": "tool", "tool_call_id": "call_1", "content": '{"ok": true, "votes": 3}'}
    [call] = tool_calls(java)
    # arguments go as the JSON object the model sent, bound to the model's call id
    assert call["params"] == {"name": "survey_get_stats", "arguments": {"revisionId": "rev-1"},
                              "_meta": {"craftpilot/callId": "call_1"}}
    assert [body for _, _, body in java.calls(f"/internal/v1/runs/{RUN}/final")] == [{"turnId": "turn-2"}]
    keys = [h["idempotency-key"] for _, h, _ in java.calls("/internal/llm/v1/chat/completions")]
    assert keys == [f"{RUN}:1:1", f"{RUN}:1:2"]


def test_consistency_retry_puts_the_correction_where_java_does():
    java = FakeJava(replies=[reply(FINAL), reply(FINAL)],
                    finals=[{"outcome": "RETRY", "correction": "Recommendation contradicts the stats"},
                            {"outcome": "SUCCEEDED", "finalOutput": {}}])

    assert run_once(java, claim_body()) == "SUCCEEDED"

    retry = gateway_bodies(java)[1]["messages"]
    assert retry[2:] == [{"role": "assistant", "content": FINAL},
                         {"role": "user", "content": "Recommendation contradicts the stats"}]


def test_failed_final_ends_the_run_without_another_model_call():
    java = FakeJava(replies=[reply("not json")], finals=[{"outcome": "FAILED", "reason": "FINAL_PARSE_FAILED"}])

    assert run_once(java, claim_body()) == "FAILED"
    assert len(gateway_bodies(java)) == 1


def test_resumed_run_rebuilds_from_transcript_and_only_runs_missing_tools():
    java = FakeJava(replies=[reply(FINAL)], finals=[{"outcome": "SUCCEEDED", "finalOutput": {}}])
    java.transcript_turns = [{
        "turnNo": 1, "turnId": "turn-old",
        "assistant": {"content": None, "toolCalls": [
            {"id": "a", "name": "survey_get_stats", "arguments": "{}"},
            {"id": "b", "name": "evidence_search", "arguments": '{"query": "fit"}'}]},
        "toolResults": [{"callId": "a", "status": "SUCCEEDED", "result": {"ok": True}}],
        "consistencyFeedback": None}]
    java.last_tool_calls = [{"id": "a", "function": {"name": "survey_get_stats", "arguments": "{}"}},
                            {"id": "b", "function": {"name": "evidence_search", "arguments": '{"query": "fit"}'}}]

    assert run_once(java, claim_body(resumed=True, epoch=4)) == "SUCCEEDED"

    assert [c["params"]["_meta"]["craftpilot/callId"] for c in tool_calls(java)] == ["b"]
    messages = gateway_bodies(java)[0]["messages"]
    assert [m.get("tool_call_id") for m in messages if m["role"] == "tool"] == ["a", "b"]
    keys = [h["idempotency-key"] for _, h, _ in java.calls("/internal/llm/v1/chat/completions")]
    assert keys == [f"{RUN}:4:1"]


def test_resumed_run_whose_last_turn_is_an_answer_submits_it_again():
    java = FakeJava(finals=[{"outcome": "SUCCEEDED", "finalOutput": {}}])
    java.transcript_turns = [{"turnNo": 1, "turnId": "turn-old", "assistant": {"content": FINAL, "toolCalls": []},
                              "toolResults": [], "consistencyFeedback": None}]

    assert run_once(java, claim_body(resumed=True, epoch=2)) == "SUCCEEDED"
    assert gateway_bodies(java) == []
    assert [body for _, _, body in java.calls(f"/internal/v1/runs/{RUN}/final")] == [{"turnId": "turn-old"}]


def test_resumed_run_with_a_correction_asks_the_model_again():
    java = FakeJava(replies=[reply(FINAL)], finals=[{"outcome": "SUCCEEDED", "finalOutput": {}}])
    java.transcript_turns = [{"turnNo": 1, "turnId": "turn-old", "assistant": {"content": FINAL, "toolCalls": []},
                              "toolResults": [], "consistencyFeedback": "fix it"}]

    assert run_once(java, claim_body(resumed=True, epoch=2)) == "SUCCEEDED"
    assert gateway_bodies(java)[0]["messages"][2:] == [{"role": "assistant", "content": FINAL},
                                                       {"role": "user", "content": "fix it"}]


@pytest.mark.parametrize("status,code", [(409, "LEASE_FENCE"), (409, "RUN_CANCELLED"), (409, "MAX_TURNS_EXCEEDED"),
                                         (401, "RUN_TOKEN_INVALID"), (502, "MODEL_UPSTREAM_FAILED")])
def test_gateway_refusal_stops_without_retrying(status, code):
    java = FakeJava(replies=[api_error(status, code)])

    assert run_once(java, claim_body()) == f"STOPPED:{code}"
    assert len(gateway_bodies(java)) == 1
    assert java.calls("/internal/mcp") == [] and java.calls(f"/internal/v1/runs/{RUN}/final") == []


def test_turn_in_progress_and_network_errors_retry_with_the_same_key():
    java = FakeJava(replies=[api_error(409, "TURN_IN_PROGRESS", retryable=True), httpx.ConnectError("down"),
                             reply(FINAL)],
                    finals=[{"outcome": "SUCCEEDED", "finalOutput": {}}])

    assert run_once(java, claim_body()) == "SUCCEEDED"
    keys = [h["idempotency-key"] for _, h, _ in java.calls("/internal/llm/v1/chat/completions")]
    assert keys == [f"{RUN}:1:1"] * 3


def test_tool_refusal_stops_the_run():
    java = FakeJava(replies=[reply(calls=[("a", "survey_get_stats", "{}"), ("b", "evidence_search", "{}")])],
                    tool_results={"survey_get_stats": ("error", "MAX_TOOL_CALLS_EXCEEDED")})

    assert run_once(java, claim_body()) == "STOPPED:MAX_TOOL_CALLS_EXCEEDED"
    assert len(tool_calls(java)) == 1 and len(gateway_bodies(java)) == 1


def test_a_tool_that_ran_and_failed_goes_back_to_the_model_like_in_the_java_loop():
    # ToolBroker's {"ok": false, ...} is a tool result, not a refusal: MCP flags it isError, the run goes on
    failed = {"ok": False, "error": "INVALID_ARGUMENT", "tool": "evidence_search"}
    java = FakeJava(replies=[reply(calls=[("a", "evidence_search", '{"revisionId": "bad"}'),
                                          ("b", "survey_get_stats", "{}")]), reply(FINAL)],
                    tool_results={"evidence_search": failed, "survey_get_stats": {"ok": True}},
                    finals=[{"outcome": "SUCCEEDED", "finalOutput": {}}])

    assert run_once(java, claim_body()) == "SUCCEEDED"

    assert [c["params"]["_meta"]["craftpilot/callId"] for c in tool_calls(java)] == ["a", "b"]
    tool_messages = [m for m in gateway_bodies(java)[1]["messages"] if m["role"] == "tool"]
    assert tool_messages[0] == {"role": "tool", "tool_call_id": "a",
                                "content": '{"ok": false, "tool": "evidence_search", "error": "INVALID_ARGUMENT"}'}


def test_mcp_fence_stops_the_run():
    java = FakeJava(replies=[reply(calls=[("a", "survey_get_stats", "{}")])])
    original = java.mcp

    def fenced(request, body):
        if body.get("method") == "tools/call":
            return httpx.Response(409, json={"jsonrpc": "2.0", "id": body["id"], "error": {
                "code": -32001, "message": "x", "data": {"code": "LEASE_FENCE"}}})
        return original(request, body)
    java.mcp = fenced

    assert run_once(java, claim_body()) == "STOPPED:LEASE_FENCE"
    assert len(gateway_bodies(java)) == 1


def test_heartbeat_renews_the_token_while_the_model_is_slow():
    java = FakeJava(replies=[reply(calls=[("a", "survey_get_stats", "{}")]), reply(FINAL)], model_delay=0.25,
                    finals=[{"outcome": "SUCCEEDED", "finalOutput": {}}])

    assert run_once(java, claim_body(lease_seconds=0.15)) == "SUCCEEDED"
    assert len(java.calls(f"/internal/v1/runs/{RUN}/heartbeat")) >= 2
    # every later call used a renewed token (the fake rejects stale ones with 401)
    assert java.calls(f"/internal/v1/runs/{RUN}/final")[0][1]["x-run-token"].startswith("tok-renewed-")


def test_heartbeat_refusal_stops_before_the_next_request():
    java = FakeJava(replies=[reply(calls=[("a", "survey_get_stats", "{}")]), reply(FINAL)], model_delay=0.3,
                    heartbeat_status=lambda n: api_error(409, "RUN_CANCELLED"))

    assert run_once(java, claim_body(lease_seconds=0.15)) == "STOPPED:RUN_CANCELLED"
    # the in-flight model call finishes, but no tool, no second model call and no final follow
    assert len(gateway_bodies(java)) == 1
    assert java.calls("/internal/mcp") == [] and java.calls(f"/internal/v1/runs/{RUN}/final") == []


def test_serve_claims_until_told_to_stop_and_never_logs_credentials(caplog):
    java = FakeJava(claims=[claim_body()], replies=[reply(calls=[("a", "survey_get_stats", "{}")]), reply(FINAL)],
                    finals=[{"outcome": "SUCCEEDED", "finalOutput": {}}])
    caplog.set_level(logging.DEBUG)

    assert asyncio.run(serve(CONFIG, max_runs=1, transport=java.transport())) == 1

    assert java.calls("/internal/v1/runs:claim")[0][2] == {"workerId": "lg-test"}
    text = caplog.text + repr(CONFIG)
    assert SECRET not in text and "tok-1-0" not in text and "tok-renewed" not in text
    assert "agent_done run=run-1 outcome=SUCCEEDED" in caplog.text


def test_shutdown_abandons_the_run_it_holds():
    java = FakeJava(claims=[claim_body()], replies=[reply(FINAL)], model_delay=5)

    async def go():
        task = asyncio.create_task(serve(CONFIG, transport=java.transport()))
        while not java.calls("/internal/llm/v1/chat/completions"):
            await asyncio.sleep(0.01)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    asyncio.run(go())

    assert [body for _, _, body in java.calls(f"/internal/v1/runs/{RUN}/abandon")] == [{"reason": "SHUTDOWN"}]


def test_config_refuses_a_missing_or_short_secret():
    with pytest.raises(SystemExit):
        WorkerConfig.from_env({})
    with pytest.raises(SystemExit):
        WorkerConfig.from_env({"CRAFTPILOT_INTERNAL_WORKER_SECRET": "short"})
    config = WorkerConfig.from_env({"CRAFTPILOT_INTERNAL_WORKER_SECRET": SECRET})
    assert config.base_url == "http://127.0.0.1:18081" and SECRET not in repr(config)

