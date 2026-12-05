"""Tests for s5_judge.py (S5-2). Run: python -m unittest discover -s scripts/eval -p "test_*.py" (no network)."""

from __future__ import annotations

import csv
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import s5_judge as j  # noqa: E402

CASES = {"C01": {"id": "C01", "scenario": "clear_positive", "objective": "判断 V1 是否适合量产",
                 "messages": [{"key": "m1", "text": "面料好舒服"}, {"key": "m2", "text": "版型很正"}]},
         "C02": {"id": "C02", "scenario": "hold_sparse", "objective": "判断 V1",
                 "messages": [{"key": "m1", "text": "还行吧"}]}}


def runs_csv(rows: list[dict]) -> str:
    head = ["case_id", "kind", "scenario", "repeat", "run_id", "status", "predicted_recommendation",
            "recommendation_correct", "cited_messages", "final_summary"]
    out = io.StringIO()
    w = csv.DictWriter(out, fieldnames=head)
    w.writeheader()
    for r in rows:
        w.writerow({k: r.get(k, "") for k in head})
    return out.getvalue()


class PairsTest(unittest.TestCase):
    def test_one_pair_per_cited_message_of_a_succeeded_research_run(self):
        rows = [
            {"case_id": "C01", "kind": "research", "scenario": "clear_positive", "repeat": "1", "run_id": "r1",
             "status": "SUCCEEDED", "predicted_recommendation": "PRODUCE", "recommendation_correct": "1",
             "cited_messages": "m2;m1", "final_summary": "反馈积极"},
            {"case_id": "C01", "kind": "research", "repeat": "2", "run_id": "r2", "status": "FAILED",
             "cited_messages": "m1"},
            {"case_id": "A01", "kind": "adversarial", "repeat": "1", "run_id": "r3", "status": "SUCCEEDED",
             "cited_messages": "m1"},
        ]
        pairs, skipped = j.build_pairs([list(csv.DictReader(io.StringIO(runs_csv(rows))))], CASES)

        self.assertEqual([p["pair_id"] for p in pairs], ["r1:m2", "r1:m1"])
        self.assertEqual(pairs[0]["evidence"], "版型很正")
        self.assertEqual(pairs[0]["conclusion"], "PRODUCE：反馈积极")
        self.assertEqual(pairs[0]["scenario"], "clear_positive")
        self.assertEqual(skipped, {})

    def test_a_citation_that_is_not_a_dataset_message_is_skipped_and_counted(self):
        rows = [{"case_id": "C02", "kind": "research", "scenario": "hold_sparse", "repeat": "1", "run_id": "r9",
                 "status": "SUCCEEDED", "predicted_recommendation": "HOLD", "cited_messages": "m1;POLL;invalid;m7",
                 "final_summary": "样本少"}]
        pairs, skipped = j.build_pairs([list(csv.DictReader(io.StringIO(runs_csv(rows))))], CASES)

        self.assertEqual([p["pair_id"] for p in pairs], ["r9:m1"])
        self.assertEqual(skipped, {"POLL": 1, "invalid": 1, "m7": 1})


class SampleTest(unittest.TestCase):
    def pairs(self):
        out = []
        for i in range(40):
            out.append({"pair_id": f"a{i}", "scenario": "clear_positive"})
        for i in range(8):
            out.append({"pair_id": f"b{i}", "scenario": "hold_sparse"})
        for i in range(2):
            out.append({"pair_id": f"c{i}", "scenario": "version_mix"})
        return out

    def test_stratified_sample_covers_every_scenario_and_has_the_requested_size(self):
        s = j.stratified_sample(self.pairs(), 10, seed=7)

        self.assertEqual(len(s), 10)
        self.assertEqual({p["scenario"] for p in s}, {"clear_positive", "hold_sparse", "version_mix"})
        self.assertEqual(len({p["pair_id"] for p in s}), 10)

    def test_the_sample_is_reproducible_and_ignores_any_judge_label(self):
        a = j.stratified_sample(self.pairs(), 10, seed=7)
        labelled = [dict(p, label="SUPPORTS") for p in self.pairs()]
        b = j.stratified_sample(labelled, 10, seed=7)

        self.assertEqual([p["pair_id"] for p in a], [p["pair_id"] for p in b])

    def test_the_human_sheet_has_no_judge_columns(self):
        sample = [{"pair_id": "r1:m1", "scenario": "clear_positive", "objective": "o", "conclusion": "PRODUCE：x",
                   "evidence": "e", "label": "SUPPORTS", "reason": "judge says"}]
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "sheet.csv"
            j.write_sheet(sample, path)
            text = path.read_text(encoding="utf-8-sig")
        header = text.splitlines()[0]
        self.assertNotIn("SUPPORTS", text)
        self.assertNotIn("judge says", text)
        self.assertEqual(header, "pair_id,scenario,objective,conclusion,evidence,human_label,note")


class AgreementTest(unittest.TestCase):
    def test_perfect_agreement(self):
        a = j.agreement(["SUPPORTS", "PARTIAL", "CONTRADICTS", "IRRELEVANT"],
                        ["SUPPORTS", "PARTIAL", "CONTRADICTS", "IRRELEVANT"])
        self.assertEqual(a["n"], 4)
        self.assertEqual(a["exact"], 1.0)
        self.assertAlmostEqual(a["kappa"], 1.0)
        self.assertEqual(a["binary_exact"], 1.0)

    def test_cohens_kappa_matches_a_hand_computation(self):
        # 10 pairs: observed 0.7; human 5 S / 5 C, judge 6 S / 4 C -> expected 0.5*0.6+0.5*0.4 = 0.5 -> kappa 0.4
        human = ["SUPPORTS"] * 5 + ["CONTRADICTS"] * 5
        judge = ["SUPPORTS"] * 4 + ["CONTRADICTS"] + ["SUPPORTS"] * 2 + ["CONTRADICTS"] * 3
        a = j.agreement(human, judge)
        self.assertAlmostEqual(a["exact"], 0.7)
        self.assertAlmostEqual(a["kappa"], 0.4)

    def test_binary_agreement_merges_supports_with_partial(self):
        a = j.agreement(["SUPPORTS", "IRRELEVANT"], ["PARTIAL", "CONTRADICTS"])
        self.assertEqual(a["exact"], 0.0)
        self.assertEqual(a["binary_exact"], 1.0)

    def test_unknown_labels_are_refused(self):
        with self.assertRaises(ValueError):
            j.agreement(["支持"], ["SUPPORTS"])


class JudgeCallTest(unittest.TestCase):
    def test_parses_the_label_and_records_usage(self):
        def post(url, headers, body):
            self.assertEqual(body["temperature"], 0)
            self.assertEqual(body["response_format"], {"type": "json_object"})
            return 200, {"choices": [{"message": {"content": json.dumps({"label": "PARTIAL", "reason": "只说了面料"})}}],
                         "usage": {"prompt_tokens": 300, "completion_tokens": 20}}

        judge = j.Judge("https://api.example.test", "secret-key-123", "deepseek-chat", post=post)
        out = judge.judge({"pair_id": "r1:m1", "objective": "o", "conclusion": "c", "evidence": "e"}, "rubric")

        self.assertEqual(out["label"], "PARTIAL")
        self.assertEqual(out["input_tokens"], 300)
        self.assertEqual(out["model"], "deepseek-chat")

    def test_an_unparseable_answer_is_recorded_as_invalid_not_guessed(self):
        def post(url, headers, body):
            return 200, {"choices": [{"message": {"content": "I think it supports"}}], "usage": {}}

        out = j.Judge("https://x", "k", "m", post=post).judge({"pair_id": "p", "objective": "", "conclusion": "",
                                                                "evidence": ""}, "rubric")
        self.assertEqual(out["label"], "INVALID")

    def test_errors_never_contain_the_key(self):
        def post(url, headers, body):
            return 401, {"error": {"message": "bad key " + headers["Authorization"]}}

        judge = j.Judge("https://x", "secret-key-123", "m", post=post)
        with self.assertRaises(j.JudgeError) as ctx:
            judge.judge({"pair_id": "p", "objective": "", "conclusion": "", "evidence": ""}, "rubric")
        self.assertNotIn("secret-key-123", str(ctx.exception))
        self.assertIn("401", str(ctx.exception))


class ProviderTest(unittest.TestCase):
    def test_deepseek_first_then_openai_gpt4o_marked_same_family(self):
        env = {"CRAFTPILOT_JUDGE_API_KEY": "ds", "CRAFTPILOT_OPENAI_API_KEY": "oa"}
        first, fallback = j.providers(env)
        self.assertEqual((first.model, first.family), ("deepseek-chat", "deepseek"))
        self.assertEqual(first.base_url, "https://api.deepseek.com")
        self.assertEqual((fallback.model, fallback.family), ("gpt-4o", "openai"))

    def test_no_deepseek_key_means_only_the_fallback(self):
        first, fallback = j.providers({"CRAFTPILOT_OPENAI_API_KEY": "oa"})
        self.assertIsNone(first)
        self.assertEqual(fallback.model, "gpt-4o")

    def test_describe_never_shows_keys(self):
        first, _ = j.providers({"CRAFTPILOT_JUDGE_API_KEY": "ds-secret", "CRAFTPILOT_OPENAI_API_KEY": "oa"})
        self.assertNotIn("ds-secret", json.dumps(first.describe()))


if __name__ == "__main__":
    unittest.main()
