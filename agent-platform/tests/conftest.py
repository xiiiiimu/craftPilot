"""One PostgreSQL container per session (Testcontainers; Docker must be running); each test gets a fresh pool and
empty tables."""

from __future__ import annotations

import asyncio

import asyncpg
import pytest
from testcontainers.community.postgres import PostgresContainer

from craftpilot_platform.db import apply_schema, create_pool

# the image the Java tests already use (pgvector on PostgreSQL 16)
IMAGE = ("pgvector/pgvector:0.8.7-pg16-trixie"
         "@sha256:9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a")

TABLES = ("task_join_member", "task_join", "handoff", "followup_request", "resume_command", "research_scope",
          "mcp_invocation", "connector_catalog", "connector_config", "agent_spec_cache", "tool_release_cache",
          "research_command", "runtime_event", "tool_invocation", "usage_ledger", "model_call", "budget_reservation",
          "context_snapshot", "agent_turn", "agent_task", "agent_run", "agent_run_attempt", "assignment",
          "ticket_revision", "ticket")


@pytest.fixture(scope="session")
def postgres_url():
    with PostgresContainer(IMAGE, driver=None) as pg:
        url = pg.get_connection_url()

        async def init():
            conn = await asyncpg.connect(url)
            try:
                await apply_schema(conn)
            finally:
                await conn.close()

        asyncio.run(init())
        yield url


@pytest.fixture
async def pool(postgres_url):
    pool = await create_pool(postgres_url, min_size=1, max_size=10)
    async with pool.acquire() as conn:
        await conn.execute("TRUNCATE " + ", ".join(TABLES))
    try:
        yield pool
    finally:
        await pool.close()
