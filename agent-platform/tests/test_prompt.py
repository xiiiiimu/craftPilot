"""The research prompt comes from the business side (Java AgentSpecResolver) at startup; a hash mismatch or an
unreachable business side refuses the start."""

import httpx
import pytest

from craftpilot_platform.business.client import BusinessClient
from craftpilot_platform.prompt import PromptRefused, load_research_prompt
from support import WORKER_SECRET

SPEC = {"specId": "research-agent-r3", "version": "5", "contentHash": "sha256:research-agent-r3-v5",
        "instructions": "You are CraftPilot research agent."}


def business(handler):
    return BusinessClient("http://business", WORKER_SECRET, transport=httpx.MockTransport(handler))


def serving(body=SPEC, status=200, seen=None):
    def handler(request: httpx.Request) -> httpx.Response:
        if seen is not None:
            seen.append((request.method, request.url.path, request.headers.get("authorization")))
        return httpx.Response(status, json=body)
    return handler


async def cached(pool):
    async with pool.acquire() as conn:
        return [tuple(r) for r in await conn.fetch(
            "SELECT spec_id, version, content_hash, instructions FROM agent_spec_cache ORDER BY fetched_at")]


@pytest.mark.parametrize("expected", ["", SPEC["contentHash"]])
async def test_the_resolved_spec_is_accepted_and_stored(pool, expected):
    seen = []
    client = business(serving(seen=seen))
    try:
        spec = await load_research_prompt(client, pool, expected)
    finally:
        await client.aclose()
    assert (spec.spec_id, spec.version, spec.content_hash, spec.instructions) == tuple(SPEC.values())
    assert seen == [("GET", "/internal/v1/agent-specs/research", f"Bearer {WORKER_SECRET}")]
    assert await cached(pool) == [tuple(SPEC.values())]


async def test_a_hash_mismatch_refuses_the_start(pool):
    client = business(serving())
    try:
        with pytest.raises(PromptRefused, match="differs from CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH"):
            await load_research_prompt(client, pool, "sha256:research-agent-r3-v4")
    finally:
        await client.aclose()
    assert await cached(pool) == []


@pytest.mark.parametrize("handler", [
    serving({"code": "INTERNAL"}, 503),
    serving({"code": "UNAUTHENTICATED"}, 401),
    serving({"specId": "research-agent-r3", "version": "5"}),
    serving({**SPEC, "instructions": "  "}),
])
async def test_no_usable_spec_refuses_the_start(pool, handler):
    client = business(handler)
    try:
        with pytest.raises(PromptRefused):
            await load_research_prompt(client, pool, "")
    finally:
        await client.aclose()
    assert await cached(pool) == []


async def test_an_unreachable_business_side_refuses_the_start(pool):
    def down(request):
        raise httpx.ConnectError("refused", request=request)

    client = business(down)
    try:
        with pytest.raises(PromptRefused, match="UNAVAILABLE"):
            await load_research_prompt(client, pool, SPEC["contentHash"])
    finally:
        await client.aclose()
