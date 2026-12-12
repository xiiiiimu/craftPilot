"""Agent DB 0002: terminal sync columns, agent_spec_cache, MCP connector tables (craftpilot_platform/db/schema_0002.sql).

Revision ID: 0002
Revises: 0001
"""

from pathlib import Path

from alembic import op

revision = "0002"
down_revision = "0001"
branch_labels = None
depends_on = None

SCHEMA = Path(__file__).resolve().parents[2] / "craftpilot_platform" / "db" / "schema_0002.sql"


def upgrade() -> None:
    op.execute(SCHEMA.read_text(encoding="utf-8"))


def downgrade() -> None:
    raise NotImplementedError("Agent DB migrations are forward-only")
