"""The messages must be the ones the Java ContextBuilder builds for the same committed turns."""

from craftpilot_agent.context import jsonb_text, pending_calls, render_messages, truncate_utf16


def turn(no, content=None, calls=(), results=(), feedback=None):
    return {"turnNo": no, "turnId": f"t{no}",
            "assistant": {"content": content, "toolCalls": [{"id": i, "name": n, "arguments": a} for i, n, a in calls]},
            "toolResults": [{"callId": c, "status": "SUCCEEDED", "result": r} for c, r in results],
            "consistencyFeedback": feedback}


def test_first_turn_is_system_prompt_and_task_message():
    assert render_messages("SYS", "TASK", []) == [
        {"role": "system", "content": "SYS"}, {"role": "user", "content": "TASK"}]


def test_tool_turn_renders_calls_then_results_in_ordinal_order():
    t = turn(1, content="checking", calls=[("a", "survey_get_stats", '{"x":1}'), ("b", "evidence_search", "{}")],
             results=[("b", {"hits": []}), ("a", {"ok": True})])
    messages = render_messages("SYS", "TASK", [t])
    assert messages[2] == {"role": "assistant", "content": "checking", "tool_calls": [
        {"id": "a", "type": "function", "function": {"name": "survey_get_stats", "arguments": '{"x":1}'}},
        {"id": "b", "type": "function", "function": {"name": "evidence_search", "arguments": "{}"}}]}
    assert [m["tool_call_id"] for m in messages[3:]] == ["a", "b"]


def test_blank_or_missing_text_is_left_out_of_a_tool_turn():
    for content in (None, "", "   ", "null"):
        messages = render_messages("SYS", "TASK", [turn(1, content=content, calls=[("a", "t", "{}")])])
        assert "content" not in messages[2]


def test_turn_without_tool_calls_adds_nothing_unless_corrected():
    plain = turn(1, content='{"recommendation":"PRODUCE"}')
    assert len(render_messages("SYS", "TASK", [plain])) == 2
    corrected = turn(1, content='{"recommendation":"PRODUCE"}', feedback="Fix: cite evidence")
    assert render_messages("SYS", "TASK", [corrected])[2:] == [
        {"role": "assistant", "content": '{"recommendation":"PRODUCE"}'},
        {"role": "user", "content": "Fix: cite evidence"}]


def test_only_the_last_six_turns_are_kept():
    turns = [turn(i, calls=[(f"c{i}", "t", "{}")], results=[(f"c{i}", {"i": i})]) for i in range(1, 10)]
    ids = [m["tool_call_id"] for m in render_messages("SYS", "TASK", turns) if m["role"] == "tool"]
    assert ids == ["c4", "c5", "c6", "c7", "c8", "c9"]


def test_text_is_cut_to_900_utf16_units_like_java_substring():
    assert truncate_utf16("a" * 1000) == "a" * 900
    assert truncate_utf16("中" * 900) == "中" * 900
    # an astral character counts as two units in Java
    assert truncate_utf16("😀" * 500) == "😀" * 450
    t = turn(1, content="x" * 2000, calls=[("a", "t", "{}")])
    assert len(render_messages("SYS", "TASK", [t])[2]["content"]) == 900


def test_tool_result_text_matches_postgres_jsonb_output():
    # jsonb: shorter keys first, then bytewise; ", " and ": " separators; non-ASCII unescaped
    value = {"revisionId": "r", "ok": True, "items": [{"b": 1, "aa": None}], "名称": "棉麻", "n": 2.5}
    assert jsonb_text(value) == '{"n": 2.5, "ok": true, "items": [{"b": 1, "aa": null}], "名称": "棉麻", "revisionId": "r"}'


def test_pending_calls_are_those_without_results():
    t = turn(1, calls=[("a", "t", "{}"), ("b", "t", "{}"), ("c", "t", "{}")], results=[("b", {})])
    assert [c["id"] for c in pending_calls(t)] == ["a", "c"]
