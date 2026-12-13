"""Tool release is fetched from Java and hash-checked like the research prompt."""

import httpx
import pytest

from craftpilot_platform.business.client import BusinessClient
from craftpilot_platform.tools_release import ToolsRefused, load_research_tools, open_ai_tools
from support import WORKER_SECRET

ROWS = [
    {"toolName": "evidence_search", "version": "1", "effectClass": "READ_ONLY",
     "contentHash": "sha256:evidence_search-v1",
     "inputSchema": {"type": "object", "required": ["revisionId", "query"],
                     "properties": {"revisionId": {"type": "string"}, "query": {"type": "string"}},
                     "additionalProperties": False}},
    {"toolName": "survey_get_stats", "version": "1", "effectClass": "READ_ONLY",
     "contentHash": "sha256:survey_get_stats-v1",
     "inputSchema": {"type": "object", "required": ["revisionId"],
                     "properties": {"revisionId": {"type": "string"}}, "additionalProperties": False}},
]
BODY = {"contentHash": "sha256:tools-aggregate", "tools": ROWS}


def business(handler):
    return BusinessClient("http://business", WORKER_SECRET, transport=httpx.MockTransport(handler))


def serving(body=BODY, status=200):
    def handler(request: httpx.Request) -> httpx.Response:
        assert request.url.path == "/internal/v1/tool-release"
        return httpx.Response(status, json=body)
    return handler


async def test_research_tools_are_accepted(pool):
    client = business(serving())
    try:
        tools = await load_research_tools(client, pool, BODY["contentHash"])
    finally:
        await client.aclose()
    assert tools.content_hash == BODY["contentHash"]
    assert tools.openai_tools == open_ai_tools(ROWS)
    assert set(tools.input_schemas) == {"evidence_search", "survey_get_stats"}


async def test_tools_hash_mismatch_refuses_start(pool):
    client = business(serving())
    try:
        with pytest.raises(ToolsRefused, match="CRAFTPILOT_AGENT_EXPECTED_TOOLS_HASH"):
            await load_research_tools(client, pool, "sha256:other")
    finally:
        await client.aclose()


async def test_missing_tools_refuse_start(pool):
    client = business(serving({"contentHash": "sha256:x"}, 200))
    try:
        with pytest.raises(ToolsRefused):
            await load_research_tools(client, pool, "")
    finally:
        await client.aclose()
