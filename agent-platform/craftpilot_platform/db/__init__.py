"""asyncpg pool and the hand-written schema."""

from __future__ import annotations

import json
from pathlib import Path

import asyncpg

SCHEMA_SQL = Path(__file__).with_name("schema.sql")
# applied in this order, as the Alembic revisions 0001 .. 0006 do
SCHEMA_FILES = (SCHEMA_SQL, Path(__file__).with_name("schema_0002.sql"),
                Path(__file__).with_name("schema_0003_tools_cache.sql"),
                Path(__file__).with_name("schema_0004_u5.sql"),
                Path(__file__).with_name("schema_0005_u6_retrieve.sql"),
                Path(__file__).with_name("schema_0006_memory_layers.sql"))


async def _init_connection(conn: asyncpg.Connection) -> None:
    # jsonb in and out as Python values; reading ``col::text`` gives PostgreSQL's own jsonb text where that matters
    await conn.set_type_codec("jsonb", encoder=json.dumps, decoder=json.loads, schema="pg_catalog")


async def create_pool(dsn: str, **kwargs) -> asyncpg.Pool:
    return await asyncpg.create_pool(dsn, init=_init_connection, **kwargs)


async def apply_schema(conn: asyncpg.Connection) -> None:
    for path in SCHEMA_FILES:
        await conn.execute(path.read_text(encoding="utf-8"))
