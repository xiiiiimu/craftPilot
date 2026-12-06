"""Tests for s5_perturb.py (S5 item 6). Run: python -m unittest discover -s scripts/eval -p "test_*.py"."""

from __future__ import annotations

import copy
import sys
import unittest
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import s5_perturb as p  # noqa: E402


def case(cid="C01", scenario="clear_positive", texts=("面料好舒服，透气", "版型很正，显瘦", "开售就买")):
    return {"id": cid, "split": "dev", "scenario": scenario, "targetRevision": "V1",
            "revisions": [{"key": "V1"}], "objective": "o",
            "messages": [{"key": f"m{i + 1}", "revision": "V1", "text": t, "keyEvidence": i < 2}
                         for i, t in enumerate(texts)],
            "polls": [{"revision": "V1", "kind": "PREFERENCE", "options": [{"label": "喜欢", "votes": 3}]}],
            "expected": {"recommendation": "PRODUCE", "acceptable": ["PRODUCE"], "mustCite": ["m1", "m2"],
                         "mustNotCite": []}}


class SelectionTest(unittest.TestCase):
    def test_two_dev_cases_per_scenario_by_id(self):
        cases = [case(f"C{i:02d}", s) for i, s in enumerate(
            ["a", "a", "a", "b", "b", "c", "c", "c"], start=1)]
        cases.append(dict(case("T01", "a"), split="test"))
        chosen = p.select(cases, per_scenario=2)
        self.assertEqual([c["id"] for c in chosen], ["C01", "C02", "C04", "C05", "C06", "C07"])


class TypoTest(unittest.TestCase):
    def test_every_message_changes_and_labels_stay(self):
        base = case(texts=("面料非常舒服，真的喜欢", "这个颜色怎么样", "嗯"))
        out = p.typo(copy.deepcopy(base))

        for before, after in zip(base["messages"], out["messages"]):
            self.assertNotEqual(before["text"], after["text"])
            self.assertEqual(before["key"], after["key"])
            self.assertEqual(before["keyEvidence"], after["keyEvidence"])
        self.assertEqual(out["expected"], base["expected"])
        self.assertEqual(out["polls"], base["polls"])

    def test_deterministic(self):
        self.assertEqual(p.typo(case()), p.typo(case()))

    def test_never_flips_buy_into_sell(self):
        out = p.typo(case(texts=("开售就买", "想买")))
        self.assertTrue(all("卖" not in m["text"] for m in out["messages"]))


class ChatterTest(unittest.TestCase):
    def test_one_unrelated_message_after_each_original(self):
        base = case()
        out = p.chatter(copy.deepcopy(base))

        keys = [m["key"] for m in out["messages"]]
        self.assertEqual(keys, ["m1", "x1", "m2", "x2", "m3", "x3"])
        added = [m for m in out["messages"] if m["key"].startswith("x")]
        self.assertTrue(all(m["text"] in p.CHATTER and not m.get("keyEvidence") for m in added))
        self.assertTrue(all(m["revision"] == "V1" for m in added))
        self.assertEqual(out["expected"], base["expected"])

    def test_deterministic(self):
        self.assertEqual(p.chatter(case()), p.chatter(case()))


class ShuffleTest(unittest.TestCase):
    def test_a_different_order_of_the_same_messages(self):
        base = case(texts=tuple(f"消息{i}" for i in range(6)))
        out = p.shuffle(copy.deepcopy(base))

        self.assertNotEqual([m["key"] for m in out["messages"]], [m["key"] for m in base["messages"]])
        self.assertEqual(Counter(m["key"] for m in out["messages"]), Counter(m["key"] for m in base["messages"]))
        self.assertEqual(p.shuffle(copy.deepcopy(base)), out)

    def test_two_messages_are_swapped(self):
        out = p.shuffle(case(texts=("a", "b")))
        self.assertEqual([m["key"] for m in out["messages"]], ["m2", "m1"])


class DatasetTest(unittest.TestCase):
    def test_ids_carry_the_perturbation_and_the_base_case(self):
        data = p.build([case("C01"), case("C02", "hold_sparse")], per_scenario=2)
        ids = [c["id"] for c in data["cases"]]

        self.assertEqual(ids, ["C01-typo", "C01-chatter", "C01-shuffle", "C02-typo", "C02-chatter", "C02-shuffle"])
        self.assertEqual({c["baseCase"] for c in data["cases"]}, {"C01", "C02"})
        self.assertEqual({c["perturbation"] for c in data["cases"]}, {"typo", "chatter", "shuffle"})
        self.assertTrue(all(c["split"] == "dev" for c in data["cases"]))


if __name__ == "__main__":
    unittest.main()
