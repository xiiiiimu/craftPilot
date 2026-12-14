"""Research-memory injection caps (mirrors Java ``ResearchMemorySelectionTest``)."""

from datetime import datetime, timezone
from uuid import UUID

from craftpilot_platform.graph import memory_cap
from craftpilot_platform.governance.budget import estimate_tokens

SURVEY = UUID("11111111-1111-4111-8111-111111111111")
T1 = datetime(2026, 1, 1, tzinfo=timezone.utc)
T2 = datetime(2026, 1, 2, tzinfo=timezone.utc)
T3 = datetime(2026, 1, 3, tzinfo=timezone.utc)


def _item(mid, summary, scope_type, scope_key, published_at):
    return memory_cap.MemoryItem(str(mid), summary, scope_type, scope_key, published_at)


def test_empty_input_matches_prior_objective_format():
    selected = memory_cap.select([], SURVEY, 5, 1500)
    assert selected.selected == []
    assert selected.truncated_count == 0
    assert selected.append_to_objective("Decide") == (
        "Decide\nBackground and preferences (not evidence; do not cite these memory IDs): none.")


def test_item_cap_prefers_survey_scope_then_published_desc():
    survey_old = UUID("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    survey_new = UUID("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
    merchant_new = UUID("cccccccc-cccc-4ccc-8ccc-cccccccccccc")
    merchant_old = UUID("dddddddd-dddd-4ddd-8ddd-dddddddddddd")
    other = UUID("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
    extra = UUID("ffffffff-ffff-4fff-8fff-ffffffffffff")
    active = [
        _item(merchant_new, "m-new", "MERCHANT", "m", T3),
        _item(other, "other-survey", "SURVEY", str(UUID("99999999-9999-4999-8999-999999999999")), T3),
        _item(survey_old, "s-old", "SURVEY", str(SURVEY), T1),
        _item(survey_new, "s-new", "SURVEY", str(SURVEY), T2),
        _item(merchant_old, "m-old", "MERCHANT", "m", T1),
        _item(extra, "extra", "MERCHANT", "m", T2),
    ]
    result = memory_cap.select(active, SURVEY, 3, 1500)
    assert result.memory_ids == [str(survey_new), str(survey_old), str(merchant_new)]
    assert result.truncated_count == 3


def test_token_cap_stops_before_overflow():
    a = UUID("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    b = UUID("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
    long_summary = "价" * 40
    first = _item(a, long_summary, "MERCHANT", "m", T2)
    second = _item(b, long_summary, "MERCHANT", "m", T1)
    prefix = estimate_tokens(memory_cap.BACKGROUND_PREFIX, 0)
    one_line = estimate_tokens(first.line(), 0)
    result = memory_cap.select([first, second], SURVEY, 5, prefix + one_line + 5)
    assert result.memory_ids == [str(a)]
    assert result.truncated_count == 1
    assert str(b) not in result.append_to_objective("obj")


def test_survey_scoped_beats_newer_merchant_memory():
    survey_mem = UUID("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    merchant_mem = UUID("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
    result = memory_cap.select([
        _item(merchant_mem, "merchant", "MERCHANT", "m", T3),
        _item(survey_mem, "survey", "SURVEY", str(SURVEY), T1),
    ], SURVEY, 1, 1500)
    assert result.memory_ids == [str(survey_mem)]
    assert result.truncated_count == 1
