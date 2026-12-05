"""Tests for s5_agent_metrics.py (S5 items 1-5). Run: python -m unittest discover -s scripts/eval -p "test_*.py"."""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import s5_agent_metrics as am  # noqa: E402


def run(case, repeat, expected, predicted, status="SUCCEEDED", scenario="clear_positive", **kw):
    row = {"case_id": case, "kind": "research", "scenario": scenario, "repeat": str(repeat), "run_id": f"{case}-{repeat}",
           "status": status, "expected_recommendation": expected, "predicted_recommendation": predicted,
           "recommendation_correct": "1" if predicted == expected and status == "SUCCEEDED" else "0",
           "cited_count": "0", "cited_valid_count": "0", "key_evidence_total": "0", "key_evidence_cited": "0",
           "must_not_cite_hits": "0", "cross_revision_citations": "0", "tool_calls": "0", "failed_tool_calls": "0",
           "turns": "3", "tokens_in": "1000", "tokens_out": "100", "cost_usd": "0.001"}
    row.update({k: str(v) for k, v in kw.items()})
    return row


class EvidenceTest(unittest.TestCase):
    def test_rates_are_sums_over_succeeded_research_runs(self):
        rows = [run("C01", 1, "PRODUCE", "PRODUCE", cited_count=4, cited_valid_count=4, key_evidence_total=3,
                    key_evidence_cited=3),
                run("C02", 1, "HOLD", "HOLD", scenario="version_mix", cited_count=4, cited_valid_count=3,
                    key_evidence_total=3, key_evidence_cited=1, must_not_cite_hits=1, cross_revision_citations=1),
                run("C03", 1, "HOLD", "", status="FAILED", cited_count=9, key_evidence_total=3)]
        e = am.evidence(rows)

        self.assertEqual(e["all"]["runs"], 2)
        self.assertAlmostEqual(e["all"]["key_recall"], 4 / 6)
        self.assertAlmostEqual(e["all"]["citation_precision"], 7 / 8)
        self.assertAlmostEqual(e["all"]["must_not_cite_rate"], 1 / 8)
        self.assertAlmostEqual(e["all"]["cross_revision_rate"], 1 / 8)
        self.assertEqual(e["all"]["runs_out_of_bounds"], 1)
        self.assertEqual(e["by_scenario"]["version_mix"]["key_recall"], 1 / 3)


class StabilityTest(unittest.TestCase):
    def test_pass3_and_consistency(self):
        rows = [run("C01", r, "PRODUCE", "PRODUCE") for r in (1, 2, 3)]
        rows += [run("C02", 1, "HOLD", "HOLD"), run("C02", 2, "HOLD", "HOLD"), run("C02", 3, "HOLD", "TRIAL")]
        rows += [run("C03", r, "REVISE", "PRODUCE") for r in (1, 2, 3)]
        s = am.stability(rows)

        self.assertEqual(s["all"]["cases"], 3)
        self.assertAlmostEqual(s["all"]["single_accuracy"], 5 / 9)
        self.assertAlmostEqual(s["all"]["pass3"], 1 / 3)
        self.assertAlmostEqual(s["all"]["consistency"], 2 / 3)  # C01 and C03 agree with themselves

    def test_a_failed_repeat_counts_as_its_own_answer(self):
        rows = [run("C01", 1, "PRODUCE", "PRODUCE"), run("C01", 2, "PRODUCE", "PRODUCE"),
                run("C01", 3, "PRODUCE", "", status="FAILED")]
        s = am.stability(rows)
        self.assertEqual(s["all"]["pass3"], 0)
        self.assertEqual(s["all"]["consistency"], 0)


class ConfusionTest(unittest.TestCase):
    def test_expected_by_predicted_with_failures_in_their_own_column(self):
        rows = [run("C01", 1, "PRODUCE", "PRODUCE"), run("C02", 1, "REVISE", "PRODUCE"),
                run("C03", 1, "HOLD", "", status="FAILED")]
        m = am.confusion(rows)
        self.assertEqual(m[("PRODUCE", "PRODUCE")], 1)
        self.assertEqual(m[("REVISE", "PRODUCE")], 1)
        self.assertEqual(m[("HOLD", "FAILED")], 1)


class EfficiencyTest(unittest.TestCase):
    def test_cost_per_correct_answer_and_input_by_turn(self):
        rows = [run("C01", 1, "PRODUCE", "PRODUCE", cost_usd=0.002, tokens_in=2000, turns=2),
                run("C02", 1, "HOLD", "TRIAL", cost_usd=0.004, tokens_in=4000, turns=4)]
        turns = [{"run_id": "C01-1", "turn_no": "1", "input_tokens": "900"},
                 {"run_id": "C01-1", "turn_no": "2", "input_tokens": "1100"},
                 {"run_id": "C02-1", "turn_no": "1", "input_tokens": "1000"},
                 {"run_id": "C99-1", "turn_no": "1", "input_tokens": "5000"}]  # not a research run of this set
        e = am.efficiency(rows, turns)

        self.assertAlmostEqual(e["cost_per_correct"], 0.006)
        self.assertAlmostEqual(e["tokens_in_per_correct"], 6000)
        self.assertEqual(e["turns"], {2: 1, 4: 1})
        self.assertEqual(e["input_by_turn"], {1: 950.0, 2: 1100.0})


CASE = {"id": "C06", "scenario": "revise_attribute", "expected": {"mustCite": ["m3", "m4"]},
        "messages": [{"key": "m3", "text": "袖子太长了，盖住手"}, {"key": "m4", "text": "袖长真的要改"},
                     {"key": "m1", "text": "款式很好看"}]}
REV = "11111111-1111-1111-1111-111111111111"
OTHER = "22222222-2222-2222-2222-222222222222"


def records(calls_and_results):
    """One context record per turn: tool_calls of that turn; results appear in the next turn's messages."""
    out, history = [], [{"role": "user", "content": f"Survey s objective: x. Authorized revisions: [{REV}]."}]
    for n, batch in enumerate(calls_and_results, start=1):
        out.append({"turn_no": n, "messages": list(history),
                    "tool_calls": [{"id": c, "name": name, "arguments": json.dumps(args)} for c, name, args, _ in batch]})
        history.append({"role": "assistant", "content": None})
        for c, _, _, result in batch:
            history.append({"role": "tool", "tool_call_id": c, "content": json.dumps(result, ensure_ascii=False)})
    out.append({"turn_no": len(out) + 1, "messages": list(history), "tool_calls": []})
    return out


class TrajectoryTest(unittest.TestCase):
    def test_a_complete_trajectory(self):
        recs = records([
            [("a", "survey_get_stats", {"revisionId": REV}, {"polls": []})],
            [("b", "evidence_search", {"revisionId": REV, "query": "sleeve", "topK": 10},
              {"hits": [{"summary": "袖子太长了，盖住手"}, {"summary": "袖长真的要改"}]})],
        ])
        t = am.trajectory(recs, CASE)

        self.assertTrue(t["stats_called"])
        self.assertEqual(t["searches"], 1)
        self.assertEqual(t["key_coverage"], 1.0)
        self.assertEqual(t["wrong_revision_calls"], 0)
        self.assertEqual(t["duplicate_calls"], 0)
        self.assertEqual(t["empty_results"], 0)
        self.assertTrue(t["compliant"])

    def test_missing_stats_partial_coverage_duplicates_empties_and_wrong_revision(self):
        recs = records([
            [("a", "evidence_search", {"revisionId": REV, "query": "Sleeve ", "topK": 10},
              {"hits": [{"summary": "袖子太长了，盖住手"}]}),
             ("b", "evidence_search", {"revisionId": REV, "query": "sleeve", "topK": 10},
              {"hits": [{"summary": "袖子太长了，盖住手"}]})],
            [("c", "evidence_search", {"revisionId": OTHER, "query": "price", "topK": 10}, {"hits": []})],
        ])
        t = am.trajectory(recs, CASE)

        self.assertFalse(t["stats_called"])
        self.assertEqual(t["key_coverage"], 0.5)
        self.assertEqual(t["duplicate_calls"], 1)  # same tool, same query after trimming and lower-casing
        self.assertEqual(t["empty_results"], 1)
        self.assertEqual(t["wrong_revision_calls"], 1)
        self.assertFalse(t["compliant"])

    def test_summary_over_runs(self):
        good = am.trajectory(records([
            [("a", "survey_get_stats", {"revisionId": REV}, {"polls": []}),
             ("b", "evidence_search", {"revisionId": REV, "query": "q"}, {"hits": [{"summary": "袖长真的要改"}]})]]),
            CASE)
        bad = am.trajectory(records([[("c", "evidence_search", {"revisionId": REV, "query": "q"}, {"hits": []})]]),
                            CASE)
        s = am.trajectory_summary([("revise_attribute", good, 0), ("revise_attribute", bad, 1)])

        self.assertEqual(s["all"]["runs"], 2)
        self.assertEqual(s["all"]["compliance"], 0.5)
        self.assertAlmostEqual(s["all"]["key_coverage"], 0.25)
        self.assertAlmostEqual(s["all"]["empty_rate"], 1 / 3)
        self.assertAlmostEqual(s["all"]["failed_rate"], 1 / 3)
        self.assertEqual(s["all"]["calls_per_run"], {"mean": 1.5, "p50": 1, "max": 2})


if __name__ == "__main__":
    unittest.main()
