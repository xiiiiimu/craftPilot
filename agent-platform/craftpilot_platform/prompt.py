"""The research prompt, taken from the business side at startup.

Java resolves the research instructions through ``AgentSpecResolver`` (``agent_spec``, or the pinned
``agent_spec_revision``); the platform fetches the same resolution from ``GET /internal/v1/agent-specs/research`` so
both sides run the same prompt. Startup is refused when the business side cannot answer or when the content hash differs
from ``CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH`` (if set). The fetched spec is stored in ``agent_spec_cache``.
"""

from __future__ import annotations

from dataclasses import dataclass

from .business.client import BusinessError


class PromptRefused(Exception):
    """The platform must not start: the prompt could not be fetched or is not the expected one."""


@dataclass(frozen=True)
class PromptSpec:
    spec_id: str
    version: str
    content_hash: str
    instructions: str


async def load_research_prompt(business, pool, expected_hash: str = "") -> PromptSpec:
    try:
        body = await business.research_spec()
    except BusinessError as ex:
        raise PromptRefused(f"research prompt unavailable from the business side ({ex.code})") from None
    try:
        spec = PromptSpec(str(body["specId"]), str(body["version"]), str(body["contentHash"]),
                          str(body["instructions"]))
    except (KeyError, TypeError):
        raise PromptRefused("research prompt reply is missing specId, version, contentHash or instructions") from None
    if not spec.content_hash or not spec.instructions.strip():
        raise PromptRefused("research prompt reply has an empty content hash or instructions")
    if expected_hash and expected_hash != spec.content_hash:
        raise PromptRefused(f"research prompt hash {spec.content_hash} differs from "
                            f"CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH {expected_hash}")
    async with pool.acquire() as conn:
        await conn.execute("""
            INSERT INTO agent_spec_cache (spec_id, version, content_hash, instructions) VALUES ($1, $2, $3, $4)
            ON CONFLICT (spec_id, version, content_hash) DO UPDATE
            SET instructions = EXCLUDED.instructions, fetched_at = clock_timestamp()
            """, spec.spec_id, spec.version, spec.content_hash, spec.instructions)
    return spec
