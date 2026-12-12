"""Final-answer parse repair and the answer checks, rule for rule against Java FinalAnswerRepair /
FinalAnswerValidator (U0-2): local stages, the conclusion-word gate for the model stage, conclusionPreserved."""

import pytest

from craftpilot_platform.validate import final, repair
from support import EV_1, EV_2


def test_strict_extract_local_and_unrepaired_stages():
    assert repair.repair_locally('{"recommendation":"HOLD"}').stage == "strict"
    assert repair.repair_locally('Answer: {"recommendation":"HOLD"} done').stage == "extract"
    assert repair.repair_locally('```json\n{"recommendation":"TRIAL"}\n```').stage == "extract"
    fenced = repair.repair_locally('```json\n{"recommendation":"TRIAL","evidenceIds":["a",],}\n```')
    assert fenced.stage == "local" and fenced.content == '{"recommendation":"TRIAL","evidenceIds":["a"]}'
    trailing = repair.repair_locally('{"recommendation":"TRIAL","evidenceIds":["a",],}')
    assert trailing.stage == "local" and trailing.content == '{"recommendation":"TRIAL","evidenceIds":["a"]}'
    broken = repair.repair_locally("I recommend REVISE because the fabric is thin")
    assert not broken.parsed and broken.stage == "unrepaired"
    assert not repair.repair_locally(None).parsed
    assert not repair.repair_locally('{"recommendation": 3}').parsed


def test_local_repair_uses_java_whitespace_and_trim_rules():
    # java.util.regex \s is ASCII only: a comma before a no-break space and brace is not a trailing comma
    assert repair.local_repair('{"a":1,\u00a0}') == '{"a":1,\u00a0}'
    assert repair.local_repair("\u3000 {} \n") == "\u3000 {}"  # String.trim() keeps U+3000


def test_conclusion_word_must_be_a_whole_word():
    assert repair.has_conclusion_word("final: HOLD.")
    assert repair.has_conclusion_word("(REVISE)")
    assert not repair.has_conclusion_word("PRODUCED a sample")
    assert not repair.has_conclusion_word("HOLDING pattern")
    assert not repair.has_conclusion_word("产品HOLD")  # a CJK letter counts as a letter in Java too
    assert not repair.has_conclusion_word("hold")
    assert not repair.has_conclusion_word(None)
    assert not repair.has_conclusion_word("没有明确结论")


def test_conclusion_preserved_requires_the_repaired_word_in_the_original():
    original = "I would REVISE the strap; evidence " + EV_1
    assert repair.conclusion_preserved(original, '{"recommendation":"REVISE","summary":"s","evidenceIds":[]}')
    assert not repair.conclusion_preserved(original, '{"recommendation":"PRODUCE","summary":"s","evidenceIds":[]}')
    assert not repair.conclusion_preserved("no conclusion here", '{"recommendation":"HOLD"}')
    assert not repair.conclusion_preserved(original, "not json")
    assert not repair.conclusion_preserved(original, '{"recommendation":"MAYBE"}')


def test_parse_final_matches_java_fields_and_flags_malformed_ids():
    parsed = final.parse_final('x {"recommendation":"PRODUCE","evidenceIds":["%s","nope"],"pollReadings":[1]} y'
                               % EV_1)
    assert parsed["recommendation"] == "PRODUCE"
    assert parsed["summary"].startswith("x {")  # summary missing: Jackson asText(content) default
    assert parsed["evidenceIds"] == [EV_1]
    assert parsed["malformedEvidenceIds"] is True
    assert parsed["pollReadings"] == [1]
    assert final.parse_final("no json") is None
    assert final.parse_final('{"recommendation": null}') is None


async def _verify_all(ids):
    return {"validIds": [i for i in ids if i in (EV_1, EV_2)], "invalidIds": [i for i in ids if i not in (EV_1, EV_2)]}


@pytest.mark.parametrize("content, reason", [
    ("plain text", "FINAL_PARSE_FAILED"),
    ('{"recommendation":"MAYBE","evidenceIds":["%s"]}' % EV_1, "INVALID_RECOMMENDATION"),
    ('{"recommendation":"HOLD","evidenceIds":[]}', "EVIDENCE_VALIDATION_FAILED"),
    ('{"recommendation":"HOLD","evidenceIds":["e0000000-0000-4000-8000-0000000000ff"]}', "EVIDENCE_VALIDATION_FAILED"),
    ('{"recommendation":"HOLD","evidenceIds":["%s","bad"]}' % EV_1, "EVIDENCE_VALIDATION_FAILED"),
])
async def test_rejections_use_java_reasons(content, reason):
    outcome = await final.validate(content, "t", _verify_all)
    assert outcome == final.Rejected(reason)


async def test_ids_fall_back_to_uuids_in_the_text_and_accepted_output_keeps_verified_ids():
    outcome = await final.validate('{"recommendation":"TRIAL","summary":"s"} cites %s and %s' % (EV_2, EV_1), "t",
                                   _verify_all)
    assert outcome == final.Accepted({"recommendation": "TRIAL", "summary": "s", "evidenceIds": [EV_2, EV_1]})


async def test_consistency_hook_runs_before_evidence_and_returns_retry():
    async def check(output, turn_id):
        return "fix the poll numbers"

    async def never(ids):
        raise AssertionError("evidence checked before consistency")

    outcome = await final.validate('{"recommendation":"HOLD","evidenceIds":["%s"]}' % EV_1, "t", never, check)
    assert outcome == final.Retry("fix the poll numbers")
