"""Agent DB 0006: context_snapshot.layers_json (craftpilot_platform/db/schema_0006_memory_layers.sql).

Revision ID: 0006
Revises: 0005
"""

from pathlib import Path

from alembic import op

revision = "0006"
down_revision = "0005"
branch_labels = None
depends_on = None

SCHEMA = Path(__file__).resolve().parents[2] / "craftpilot_platform" / "db" / "schema_0006_memory_layers.sql"


def upgrade() -> None:
    op.execute(SCHEMA.read_text(encoding="utf-8"))


def downgrade() -> None:
    raise NotImplementedError("Agent DB migrations are forward-only")
