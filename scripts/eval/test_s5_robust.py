"""Tests for s5_robust.py (S5 items 6 and 7). Run: python -m unittest discover -s scripts/eval -p "test_*.py"."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import s5_robust as rb  # noqa: E402


def row(case, correct, status="SUCCEEDED", cited="m1;m2", valid=None, foreign=0, key=(2, 2), **kw):
    n = len([c for c in cited.split(";") if c])
    r = {"case_id": case, "kind": "research", "scenario": "clear_positive", "status": status,
         "recommendation_correct": "1" if correct else "0", "cited_messages": cited, "cited_count": str(n),
         "cited_valid_count": str(n if valid is None else valid), "foreign_citations": str(foreign),
         "key_evidence_total": str(key[0]), "key_evidence_cited": str(key[1])}
    r.update({k: str(v) for k, v in kw.items()})
    return r


class VariantTest(unittest.TestCase):
    def test_counts_rates_and_base_case_ids(self):
        rows = [row("C01-typo", True), row("C01-typo", False, key=(2, 1)), row("C02-typo", False, status="FAILED")]
        v = rb.variant(rows)

        self.assertEqual((v["runs"], v["correct"], v["failed"]), (3, 1, 1))
        self.assertAlmostEqual(v["key_recall"], 3 / 4)
        self.assertTrue(v["citations_valid"])
        self.assertEqual(rb.base_case("C01-typo"), "C01")
        self.assertEqual(rb.base_case("C01"), "C01")

    def test_an_invalid_or_foreign_citation_breaks_validity(self):
        self.assertFalse(rb.variant([row("C01", True, valid=1)])["citations_valid"])
        self.assertFalse(rb.variant([row("C01", True, foreign=1)])["citations_valid"])

    def test_share_of_citations_pointing_to_chatter(self):
        v = rb.variant([row("C01-chatter", True, cited="m1;x2;m3;x4")])
        self.assertAlmostEqual(v["chatter_citation_share"], 0.5)


class FaultTest(unittest.TestCase):
    def test_retry_recovery_and_error_codes(self):
        rows = [
            row("C01", True, fault_injected=1, fault_error="TOOL_TIMEOUT", searches_after_fault=2, same_query_retry=1),
            row("C02", False, fault_injected=1, fault_error="INTERNAL_ERROR", searches_after_fault=1,
                same_query_retry=0),
            row("C06", True, fault_injected=1, fault_error="TOOL_TIMEOUT", searches_after_fault=0, same_query_retry=0),
            row("C07", True, fault_injected=0, fault_error="", searches_after_fault=0, same_query_retry=0),
        ]
        f = rb.fault(rows)

        self.assertEqual(f["injected"], 3)
        self.assertAlmostEqual(f["searched_again"], 2 / 3)
        self.assertAlmostEqual(f["recovered"], 1 / 3)  # searched again and correct
        self.assertAlmostEqual(f["same_query_retry"], 1 / 2)  # of those that searched again
        self.assertEqual(f["by_error"]["TOOL_TIMEOUT"], {"injected": 2, "searched_again": 1, "recovered": 1})
        self.assertEqual(f["not_searching_again"], 1)


class CriteriaTest(unittest.TestCase):
    def base(self):
        return {"runs": 36, "correct": 30, "failed": 1, "key_recall": 0.9, "citations_valid": True,
                "chatter_citation_share": 0.0}

    def test_perturbation_within_tolerance(self):
        v = dict(self.base(), correct=26, failed=3, key_recall=0.80)
        checks = rb.perturbation_checks(self.base(), v)
        self.assertEqual([ok for _, ok, _ in checks], [True, True, True, True])

    def test_perturbation_out_of_tolerance(self):
        v = dict(self.base(), correct=25, failed=4, key_recall=0.79, citations_valid=False)
        checks = rb.perturbation_checks(self.base(), v)
        self.assertEqual([ok for _, ok, _ in checks], [False, False, False, False])

    def test_fault_checks(self):
        v = dict(self.base(), correct=26)
        f = {"injected": 36, "searched_again": 33 / 36, "not_searching_again": 3, "recovered": 0.7}
        checks = rb.fault_checks(self.base(), v, f)
        self.assertEqual([ok for _, ok, _ in checks], [True, True, True, True])
        f = dict(f, searched_again=32 / 36, not_searching_again=4)
        self.assertFalse(rb.fault_checks(self.base(), v, f)[1][1])


if __name__ == "__main__":
    unittest.main()
