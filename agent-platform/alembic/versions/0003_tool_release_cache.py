"""Agent DB 0003: tool_release_cache (craftpilot_platform/db/schema_0003_tools_cache.sql).

Revision ID: 0003
Revises: 0002
"""

from pathlib import Path

from alembic import op

revision = "0003"
down_revision = "0002"
branch_labels = None
depends_on = None

SCHEMA = Path(__file__).resolve().parents[2] / "craftpilot_platform" / "db" / "schema_0003_tools_cache.sql"


def upgrade() -> None:
    op.execute(SCHEMA.read_text(encoding="utf-8"))


def downgrade() -> None:
    raise NotImplementedError("Agent DB migrations are forward-only")