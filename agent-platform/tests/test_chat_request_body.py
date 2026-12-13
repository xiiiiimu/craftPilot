"""U4-5: platform chat request bodies match Java ChatModelGateway field-for-field."""

from __future__ import annotations

import json

import httpx
import pytest

from craftpilot_platform.gateway.model import (CHAT_TEMPERATURE, FINAL_FORMAT, OpenAICompatibleChat,
                                              build_chat_request_body, dumps_chat_request_body)
from craftpilot_platform.gateway.tools import research_tool_schemas


def test_build_chat_request_body_matches_java_field_set_and_order():
    tools = research_tool_schemas()
    body = build_chat_request_body(model="gpt-4o-mini", messages=[{"role": "user", "content": "hi"}],
                                   tools=tools, tool_choice="auto", max_tokens=800, response_format=None)
    assert list(body.keys()) == ["model", "messages", "tools", "tool_choice", "temperature", "max_tokens"]
    assert body["temperature"] == CHAT_TEMPERATURE == 0.1
    assert body["tool_choice"] == "auto"
    assert body["tools"] is tools
    assert "top_p" not in body and "seed" not in body and "parallel_tool_calls" not in body


def test_parse_repair_body_always_includes_empty_tools_and_none_choice():
    body = build_chat_request_body(model="gpt-4o-mini", messages=[{"role": "user", "content": "x"}],
                                   tools=[], tool_choice="none", max_tokens=800, response_format=FINAL_FORMAT)
    assert body["tools"] == []
    assert body["tool_choice"] == "none"
    assert body["temperature"] == 0.1
    assert body["response_format"] == FINAL_FORMAT
    assert list(body.keys())[-1] == "response_format"


async def test_openai_compatible_chat_posts_java_shaped_json_bytes():
    seen: list[bytes] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request.content)
        return httpx.Response(200, json={
            "id": "chatcmpl_test",
            "choices": [{"message": {"role": "assistant", "content": "{}"}}],
            "usage": {"prompt_tokens": 1, "completion_tokens": 1},
        })

    chat = OpenAICompatibleChat("http://chat", "key", "gpt-4o-mini", transport=httpx.MockTransport(handler))
    try:
        tools = research_tool_schemas()
        await chat.complete(messages=[{"role": "user", "content": "hi"}], tools=tools, tool_choice="auto",
                            response_format=None, max_tokens=800)
        await chat.complete(messages=[{"role": "user", "content": "fix"}], tools=[], tool_choice="none",
                            response_format=FINAL_FORMAT, max_tokens=800)
    finally:
        await chat.aclose()

    assert len(seen) == 2
    first = json.loads(seen[0])
    second = json.loads(seen[1])
    assert first["temperature"] == 0.1 and first["tools"] and first["tool_choice"] == "auto"
    assert second["tools"] == [] and second["tool_choice"] == "none" and "response_format" in second
    assert seen[0] == dumps_chat_request_body(first)
    assert seen[1] == dumps_chat_request_body(second)


@pytest.mark.parametrize("tools,choice,fmt", [
    (research_tool_schemas(), "auto", None),
    ([], "none", FINAL_FORMAT),
])
def test_compact_payload_is_stable(tools, choice, fmt):
    body = build_chat_request_body(model="gpt-4o-mini", messages=[{"role": "system", "content": "s"}],
                                   tools=tools, tool_choice=choice, max_tokens=800, response_format=fmt)
    assert dumps_chat_request_body(body) == dumps_chat_request_body(body)
