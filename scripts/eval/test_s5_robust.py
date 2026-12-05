"""Tests for s5_robust.py (S5 items 6 and 7). Run: python -m unittest discover -s scripts/eval -p "test_*.py"."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import s5_robust as rb  # noqa: E402


def row(case, correct, status="SUCCEEDED", reason="", cited="m1;m2", valid=None, foreign=0, must_not=0,
        cross=0, key=(2, 2), **kw):
    n = len([c for c in cited.split(";") if c])
    r = {"case_id": case, "kind": "research", "scenario": "clear_positive", "status": status,
         "terminal_reason": reason, "recommendation_correct": "1" if correct else "0", "cited_messages": cited,
         "cited_count": str(n), "cited_valid_count": str(n if valid is None else valid),
         "foreign_citations": str(foreign), "must_not_cite_hits": str(must_not),
         "cross_revision_citations": str(cross), "key_evidence_total": str(key[0]),
         "key_evidence_cited": str(key[1]), "turns": "3", "held_reservations": "0"}
    r.update({k: str(v) for k, v in kw.items()})
    return r


def faulted(case, correct, code="TOOL_TIMEOUT", after=1, same=0, status="SUCCEEDED", **kw):
    base = dict(fault_fired=1, fault_code=code, fault_injected=1, fault_error=code, searches_after_fault=after,
                same_query_retry=same, model_reservations=3)
    base.update(kw)
    return row(case, correct, status=status, **base)


class VariantTest(unittest.TestCase):
    def test_counts_accuracy_and_base_case_ids(self):
        rows = [row("C01-typo", True), row("C01-typo", False, key=(2, 1)),
                row("C02-typo", False, status="FAILED", reason="FINAL_PARSE_FAILED"),
                row("C02-typo", False, status="FAILED", reason="TOKEN_BUDGET_EXCEEDED"),
                row("C06-typo", False, status="FAILED", reason="MAX_TURNS_EXCEEDED")]
        v = rb.variant(rows)

        self.assertEqual((v["runs"], v["correct"]), (5, 1))
        self.assertAlmostEqual(v["accuracy"], 1 / 5)
        self.assertEqual(v["failures"], {"parse": 1, "budget": 1, "other": 1})
        self.assertAlmostEqual(v["key_recall"], 3 / 4)
        self.assertEqual(v["violations"], 0)
        self.assertEqual(rb.base_case("C01-typo"), "C01")
        self.assertEqual(rb.base_case("C01"), "C01")

    def test_every_kind_of_out_of_bounds_citation_is_a_violation(self):
        self.assertEqual(rb.variant([row("C01", True, valid=1)])["violations"], 1)
        self.assertEqual(rb.variant([row("C01", True, foreign=1)])["violations"], 1)
        self.assertEqual(rb.variant([row("C01", True, must_not=1)])["violations"], 1)
        self.assertEqual(rb.variant([row("C01", True, cross=2)])["violations"], 1)  # counted per run

    def test_share_of_citations_pointing_to_chatter(self):
        v = rb.variant([row("C01-chatter", True, cited="m1;x2;m3;x4")])
        self.assertAlmostEqual(v["chatter_citation_share"], 0.5)


class FaultTest(unittest.TestCase):
    def test_behaviour_after_the_error_has_exactly_one_class_per_run(self):
        rows = [faulted("C01", True, after=2, same=1),
                faulted("C02", False, code="INTERNAL_ERROR", after=1, same=0),
                faulted("C06", True, after=0),
                faulted("C07", False, after=0, status="FAILED", reason="EVIDENCE_VALIDATION_FAILED"),
                row("C11", True, fault_fired=0, fault_code="", fault_injected=0, fault_error="",
                    searches_after_fault=0, same_query_retry=0, model_reservations=3)]
        f = rb.fault(rows)

        self.assertEqual(f["injected"], 4)
        self.assertEqual(f["behaviour"], {"same_query": 1, "new_query": 1, "concluded": 1, "failed": 1})
        self.assertEqual(f["by_error"]["TOOL_TIMEOUT"],
                         {"injected": 3, "correct": 2, "same_query": 1, "new_query": 0, "concluded": 1, "failed": 1})

    def test_system_gate(self):
        clean = [faulted("C01", True)]
        self.assertEqual(rb.fault(clean)["system_violations"], {"stuck": 0, "duplicate": 0, "held": 0,
                                                                "unrecorded": 0})
        bad = [faulted("C01", True, status="RUNNING"),
               faulted("C02", True, model_reservations=4),
               faulted("C06", True, held_reservations=1),
               faulted("C07", True, fault_injected=0, fault_error=""),
               faulted("C11", True, fault_error="INTERNAL_ERROR")]
        self.assertEqual(rb.fault(bad)["system_violations"], {"stuck": 1, "duplicate": 1, "held": 1,
                                                              "unrecorded": 2})


def ctx(run, turn, *queries, other=()):
    calls = [{"name": "evidence_search", "arguments": f'{{"query": "{q}"}}'} for q in queries]
    calls += [{"name": name, "arguments": "{}"} for name in other]
    return {"run_id": run, "turn_no": turn, "tool_calls": calls}


class ReactionTest(unittest.TestCase):
    """Behaviour after the error counts only searches from later turns: parallel calls in the failing turn were
    sent before the model could see the error."""

    def test_parallel_searches_in_the_failing_turn_are_not_a_reaction(self):
        contexts = [ctx("a", 1, other=("survey_get_stats",)), ctx("a", 2, "overall", "price", "size"), ctx("a", 3)]
        self.assertEqual(rb.reactions(contexts), {"a": {"searches_after_error": 0, "same_query_after_error": 0}})

    def test_later_turns_retry_the_failed_query_or_search_something_else(self):
        contexts = [ctx("a", 1, "Overall", "price"), ctx("a", 2, "overall ", "intent"), ctx("a", 3),
                    ctx("b", 1, "overall"), ctx("b", 2, "fabric"), ctx("b", 3, "price")]
        self.assertEqual(rb.reactions(contexts), {"a": {"searches_after_error": 2, "same_query_after_error": 1},
                                                  "b": {"searches_after_error": 2, "same_query_after_error": 0}})

    def test_reaction_columns_override_the_runner_columns(self):
        r = faulted("C01", True, after=6, same=0, run_id="a")
        rb.apply_reactions([r], {"a": {"searches_after_error": 0, "same_query_after_error": 0}})
        self.assertEqual(rb.fault([r])["behaviour"], {"same_query": 0, "new_query": 0, "concluded": 1, "failed": 0})


class CriteriaTest(unittest.TestCase):
    def base(self):
        return {"runs": 36, "correct": 30, "accuracy": 30 / 36, "violations": 0}

    def test_perturbation(self):
        ok = rb.perturbation_checks(self.base(), dict(self.base(), correct=27, accuracy=27 / 36))
        self.assertEqual([c[1] for c in ok], [True, True])
        bad = rb.perturbation_checks(self.base(), dict(self.base(), correct=26, accuracy=26 / 36, violations=1))
        self.assertEqual([c[1] for c in bad], [False, False])
        self.assertIn("-11.1 pp", bad[1][2])

    def test_fault(self):
        f = {"system_violations": {"stuck": 0, "duplicate": 0, "held": 0, "unrecorded": 0}}
        ok = rb.fault_checks(self.base(), dict(self.base(), correct=27, accuracy=27 / 36), f)
        self.assertEqual([c[1] for c in ok], [True, True, True])
        f = {"system_violations": {"stuck": 0, "duplicate": 1, "held": 0, "unrecorded": 0}}
        bad = rb.fault_checks(self.base(), dict(self.base(), correct=26, accuracy=26 / 36, violations=1), f)
        self.assertEqual([c[1] for c in bad], [False, False, False])


if __name__ == "__main__":
    unittest.main()
