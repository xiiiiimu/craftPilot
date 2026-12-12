"""The Alembic migration creates the same Agent DB as ``schema.sql`` (on a separate database of the test server)."""

import pathlib

import asyncpg
from alembic import command
from alembic.config import Config

ROOT = pathlib.Path(__file__).resolve().parents[1]

COLUMNS = """
SELECT table_name, column_name, data_type FROM information_schema.columns
WHERE table_schema = 'public' AND table_name <> 'alembic_version' ORDER BY table_name, column_name
"""


async def test_upgrade_head_builds_the_agent_db(postgres_url, pool):
    admin = await asyncpg.connect(postgres_url)
    try:
        await admin.execute("DROP DATABASE IF EXISTS alembic_check")
        await admin.execute("CREATE DATABASE alembic_check")
    finally:
        await admin.close()
    base, _, _ = postgres_url.rpartition("/")
    url = base + "/alembic_check"
    config = Config(str(ROOT / "alembic.ini"))
    config.set_main_option("script_location", str(ROOT / "alembic"))
    config.cmd_opts = type("Opts", (), {"x": [f"url={url}"]})()
    command.upgrade(config, "head")

    migrated = await asyncpg.connect(url)
    try:
        via_alembic = [tuple(r) for r in await migrated.fetch(COLUMNS)]
        version = await migrated.fetchval("SELECT version_num FROM alembic_version")
    finally:
        await migrated.close()
    async with pool.acquire() as conn:
        via_schema = [tuple(r) for r in await conn.fetch(COLUMNS)]
    assert version == "0002"
    assert via_alembic == via_schema and len(via_schema) > 100
