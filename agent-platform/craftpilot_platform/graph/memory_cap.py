"""Research-memory injection caps (mirrors Java ``ResearchMemorySelection``)."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from typing import Any
from uuid import UUID

from ..governance.budget import estimate_tokens

BACKGROUND_PREFIX = "\nBackground and preferences (not evidence; do not cite these memory IDs):"


@dataclass(frozen=True)
class MemoryItem:
    id: str
    summary: str
    scope_type: str = ""
    scope_key: str = ""
    published_at: datetime | None = None

    def line(self) -> str:
        return f"\n- {self.id}: {self.summary}"


@dataclass(frozen=True)
class Selection:
    selected: list[MemoryItem]
    truncated_count: int

    @property
    def memory_ids(self) -> list[str]:
        return [m.id for m in self.selected]

    def append_to_objective(self, objective: str) -> str:
        text = (objective or "") + BACKGROUND_PREFIX
        if not self.selected:
            return text + " none."
        for entry in self.selected:
            text += entry.line()
        return text


def _estimate_text(text: str) -> int:
    # Same formula as budget.estimate_tokens with zero per-message overhead.
    return estimate_tokens(text, 0)


def parse_item(raw: dict[str, Any]) -> MemoryItem:
    published = raw.get("publishedAt") or raw.get("published_at")
    if isinstance(published, str) and published:
        try:
            published = datetime.fromisoformat(published.replace("Z", "+00:00"))
        except ValueError:
            published = None
    elif not isinstance(published, datetime):
        published = None
    return MemoryItem(
        id=str(raw.get("id") or ""),
        summary=str(raw.get("summary") or ""),
        scope_type=str(raw.get("scopeType") or raw.get("scope_type") or ""),
        scope_key=str(raw.get("scopeKey") or raw.get("scope_key") or ""),
        published_at=published,
    )


def matches_survey(item: MemoryItem, survey_id: UUID | str | None) -> bool:
    if survey_id is None or item is None:
        return False
    return item.scope_type == "SURVEY" and item.scope_key == str(survey_id)


def select(active: list[MemoryItem] | list[dict], survey_id: UUID | str | None,
           max_items: int, max_tokens: int) -> Selection:
    items = [parse_item(x) if isinstance(x, dict) else x for x in (active or [])]
    item_cap = max(0, int(max_items))
    token_cap = max(0, int(max_tokens))
    if not items or item_cap == 0 or token_cap == 0:
        return Selection([], len(items))

    matching = [m for m in items if matches_survey(m, survey_id)]
    others = [m for m in items if not matches_survey(m, survey_id)]

    def sort_key(m: MemoryItem):
        # published_at DESC, then id; None sorts last among DESC by using a very old sentinel inverted via reverse
        ts = m.published_at.timestamp() if m.published_at is not None else float("-inf")
        return (-ts, m.id)

    matching.sort(key=sort_key)
    others.sort(key=sort_key)
    ordered = matching + others

    selected: list[MemoryItem] = []
    tokens = _estimate_text(BACKGROUND_PREFIX)
    for item in ordered:
        if len(selected) >= item_cap:
            break
        line_tokens = _estimate_text(item.line())
        if tokens + line_tokens > token_cap:
            break
        selected.append(item)
        tokens += line_tokens
    return Selection(selected, len(ordered) - len(selected))
