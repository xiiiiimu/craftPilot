"""Research ``tool_release`` rows from the business side, used as chat tool definitions.

Fetches ``GET /internal/v1/tool-release`` (Java ``ToolBroker#researchOpenAiToolSchemas``) at startup and refuses
to start when ``CRAFTPILOT_AGENT_EXPECTED_TOOLS_HASH`` is set and differs from the reply ``contentHash``.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

from .business.client import BusinessError


class ToolsRefused(Exception):
    """The platform must not start: tool release could not be fetched or is not the expected one."""


@dataclass(frozen=True)
class ResearchTools:
    content_hash: str
    openai_tools: list[dict[str, Any]]
    input_schemas: dict[str, dict]


def open_ai_tools(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Same shape as Java ``ToolBroker#toolSchemas`` / ``researchOpenAiToolSchemas``."""
    out: list[dict[str, Any]] = []
    for row in rows:
        out.append({
            "type": "function",
            "function": {
                "name": row["toolName"],
                "description": "CraftPilot authorized read-only tool",
                "parameters": row["inputSchema"],
            },
        })
    return out


async def load_research_tools(business, pool, expected_hash: str = "") -> ResearchTools:
    del pool  # reserved for a future Agent-DB cache, like agent_spec_cache
    try:
        body = await business.tool_release()
    except BusinessError as ex:
        raise ToolsRefused(f"tool release unavailable from the business side ({ex.code})") from None
    try:
        content_hash = str(body["contentHash"])
        rows = body["tools"]
        if not isinstance(rows, list):
            raise TypeError("tools")
    except (KeyError, TypeError):
        raise ToolsRefused("tool release reply is missing contentHash or tools") from None
    if not content_hash or not rows:
        raise ToolsRefused("tool release reply has an empty content hash or tools list")
    if expected_hash and expected_hash != content_hash:
        raise ToolsRefused(f"tool release hash {content_hash} differs from "
                           f"CRAFTPILOT_AGENT_EXPECTED_TOOLS_HASH {expected_hash}")
    tools = open_ai_tools(rows)
    schemas = {row["toolName"]: row["inputSchema"] for row in rows}
    return ResearchTools(content_hash, tools, schemas)
