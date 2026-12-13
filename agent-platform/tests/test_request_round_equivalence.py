"""U4-5 item 4: stub whole-round request bodies — turn 1 and post-tool turn 2 — match Java body shape.

Messages come from the golden context renderer; non-message fields must match ChatModelGateway
(temperature, tools always present, tool_choice, max_tokens; no top_p/seed/parallel_tool_calls).
"""

from __future__ import annotations

import copy
import json

import httpx

from craftpilot_platform.gateway.model import build_chat_request_body, dumps_chat_request_body
from craftpilot_platform.gateway.tools import research_tool_schemas
from craftpilot_platform.graph.context import jsonb_text, legacy_messages
from support import INSTRUCTIONS


def _java_like_body(messages, tools, tool_choice="auto", max_tokens=800, response_format=None):
    return build_chat_request_body(model="gpt-4o-mini", messages=messages, tools=tools,
                                   tool_choice=tool_choice, max_tokens=max_tokens,
                                   response_format=response_format)


async def test_turn1_and_post_tool_turn2_request_bodies_are_byte_stable():
    tools = research_tool_schemas()
    task = ("Survey 00000000-0000-4000-8000-0000000000bb objective: 春季新款收纳包. "
            "Authorized revisions: [10000000-0000-4000-8000-000000000001]. Active evidence count: 3. "
            "Open feedback issues: 1. Use tools to inspect evidence before concluding. Cite only verified "
            "evidence IDs.")
    turn1_messages = legacy_messages(INSTRUCTIONS, task, [])
    body1 = _java_like_body(turn1_messages, tools)
    payload1 = dumps_chat_request_body(body1)

    hits = {"retrievalMode": "HYBRID", "hits": [{"evidenceId": "e0000000-0000-4000-8000-000000000001",
                                                 "summary": "针脚整齐"}]}
    history = [{
        "id": "call_a", "name": "evidence_search",
        "arguments": "{\"revisionId\":\"10000000-0000-4000-8000-000000000001\",\"query\":\"做工\"}",
        "ordinal": 0,
    }]
    # Simulate committed turn + tool result the way context rebuild would see them
    from craftpilot_platform.graph.context import ToolResultRecord, TurnRecord
    import uuid
    turn = TurnRecord(uuid.uuid4(), 1, "先搜证据", "先搜证据",
                      json.dumps(history, ensure_ascii=False), None,
                      [ToolResultRecord(0, "evidence_search", "SUCCEEDED", history[0]["arguments"],
                                        jsonb_text(hits))])
    turn2_messages = legacy_messages(INSTRUCTIONS, task, [turn])
    body2 = _java_like_body(turn2_messages, tools)
    payload2 = dumps_chat_request_body(body2)

    assert payload1 != payload2
    assert json.loads(payload1)["temperature"] == 0.1
    assert json.loads(payload2)["temperature"] == 0.1
    assert "tools" in json.loads(payload1) and "tools" in json.loads(payload2)
    assert json.loads(payload1)["tool_choice"] == "auto"
    # Byte-identical when rebuilt from the same inputs
    assert dumps_chat_request_body(copy.deepcopy(body1)) == payload1
    assert dumps_chat_request_body(copy.deepcopy(body2)) == payload2

    seen: list[bytes] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request.content)
        return httpx.Response(200, json={
            "id": "x", "choices": [{"message": {"role": "assistant", "content": "{}"}}],
            "usage": {"prompt_tokens": 1, "completion_tokens": 1},
        })

    from craftpilot_platform.gateway.model import OpenAICompatibleChat
    chat = OpenAICompatibleChat("http://chat", "k", "gpt-4o-mini", transport=httpx.MockTransport(handler))
    try:
        await chat.complete(messages=turn1_messages, tools=tools, tool_choice="auto",
                            response_format=None, max_tokens=800)
        await chat.complete(messages=turn2_messages, tools=tools, tool_choice="auto",
                            response_format=None, max_tokens=800)
    finally:
        await chat.aclose()
    assert seen[0] == payload1
    assert seen[1] == payload2
