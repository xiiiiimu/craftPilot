"""Agent DB 0004: U5 handoff/join, research_scope, follow-up HITL (craftpilot_platform/db/schema_0004_u5.sql).

Revision ID: 0004
Revises: 0003
"""

from pathlib import Path

from alembic import op

revision = "0004"
down_revision = "0003"
branch_labels = None
depends_on = None

SCHEMA = Path(__file__).resolve().parents[2] / "craftpilot_platform" / "db" / "schema_0004_u5.sql"


def upgrade() -> None:
    op.execute(SCHEMA.read_text(encoding="utf-8"))


def downgrade() -> None:
    raise NotImplementedError("Agent DB migrations are forward-only")
