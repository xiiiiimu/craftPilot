"""Process entry: the HTTP API and the worker loop in one asyncio process (design 10.1)."""

from __future__ import annotations

import asyncio
import dataclasses
import logging

import uvicorn

from .api import create_app
from .business import BusinessClient
from .config import Settings
from .db import create_pool
from .gateway.mcp import McpClient
from .gateway.model import OpenAICompatibleChat
from .governance.tokens import RunTokenService
from .prompt import PromptRefused, load_research_prompt
from .graph.delegation import DELEGATE_SCHEMAS, delegation_tool_schemas
from .tools_release import ToolsRefused, load_research_tools
from .worker.loop import Worker

LOG = logging.getLogger("craftpilot_platform")


async def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    settings = Settings.from_env()
    settings.validate()
    pool = await create_pool(settings.database_url)
    business = BusinessClient(settings.business_base_url, settings.worker_secret)
    try:
        spec = await load_research_prompt(business, pool, settings.expected_prompt_hash)
        tools = await load_research_tools(business, pool, settings.expected_tools_hash)
    except (PromptRefused, ToolsRefused) as refused:
        await business.aclose()
        await pool.close()
        raise SystemExit(f"refusing to start: {refused}") from None
    LOG.info("research_prompt spec=%s version=%s hash=%s", spec.spec_id, spec.version, spec.content_hash)
    LOG.info("research_tools hash=%s count=%d", tools.content_hash, len(tools.openai_tools))
    settings = dataclasses.replace(settings, prompt_version=spec.version)
    openai_tools = list(tools.openai_tools)
    input_schemas = dict(tools.input_schemas)
    # U5: delegation tools are platform-local (not in Java tool_release). Hash still checks the U4 release.
    if settings.delegation_enabled or settings.multi_agent_retrieve_enabled:
        for schema in delegation_tool_schemas():
            name = schema["function"]["name"]
            if name == "delegate_retrieve" and not settings.multi_agent_retrieve_enabled:
                continue
            if name != "delegate_retrieve" and not settings.delegation_enabled:
                continue
            openai_tools.append(schema)
        input_schemas.update(DELEGATE_SCHEMAS)
        LOG.info("delegation tools enabled: research tools now %d", len(openai_tools))
    chat = OpenAICompatibleChat(settings.chat_base_url, settings.chat_api_key, settings.chat_model)
    mcp = McpClient(pool)
    worker = Worker(pool, settings, RunTokenService(settings.run_token_key), chat, business, spec.instructions,
                    openai_tools, input_schemas, mcp=mcp)
    server = uvicorn.Server(uvicorn.Config(create_app(settings, pool, mcp), host=settings.host, port=settings.port,
                                           log_level="info"))
    stop = asyncio.Event()
    worker_task = asyncio.create_task(worker.run_forever(stop))
    try:
        await server.serve()
    finally:
        stop.set()
        await worker_task
        await business.aclose()
        await chat.aclose()
        await mcp.aclose()
        await pool.close()


if __name__ == "__main__":
    asyncio.run(main())
