"""S5 item 6: deterministic input perturbations of dev research cases (no model involved).

Usage: python scripts/eval/s5_perturb.py   (writes backend/src/test/resources/eval/research-cases-v3p.json and an
empty adversarial-cases-v3p.json, so the runner can load dataset version v3p)

Cases: the first two dev cases of every scenario by id (12). For each, three versions with the id suffixes
-typo, -chatter, -shuffle; labels (expected, mustCite, mustNotCite, keyEvidence), polls and revisions unchanged:

  typo     every message changes: up to two substitutions from a fixed table of common typos and colloquial forms
           (的→滴, 什么→啥, 喜欢→稀饭 ...), then a colloquial ending; nothing that flips meaning (买 never becomes 卖)
  chatter  after every original message one unrelated chat line (keys x1, x2, ...) on the target revision
  shuffle  the same messages in a different order

Every choice is seeded by crc32 of the case id and message key, so the output is the same on every run.
"""

from __future__ import annotations

import copy
import json
import random
import zlib
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
EVAL = ROOT / "backend" / "src" / "test" / "resources" / "eval"

SUBSTITUTIONS = [
    ("什么", "啥"), ("怎么", "咋"), ("非常", "超"), ("真的", "真滴"), ("这样", "酱紫"), ("喜欢", "稀饭"),
    ("觉得", "jio得"), ("没有", "木有"), ("好看", "好康"), ("知道", "造"), ("的", "滴"), ("很", "蛮"),
    ("颜色", "眼色"), ("面料", "面了"), ("尺码", "尺马"), ("做工", "作工"), ("在", "再"), ("太", "忒"),
    ("舒服", "舒伏"), ("已经", "以经"), ("一下", "一哈"), ("可以", "阔以"), ("还是", "还系"),
]
ENDINGS = ["哈哈", "~", "emmm", "233", "嘿嘿", "hhh"]
CHATTER = [
    "今天好热啊", "有人知道快递几点到吗", "周末有空一起逛街吗", "哈哈哈哈哈", "群主辛苦了", "刚下班，累死",
    "这个表情包笑死我了", "晚饭吃什么好", "@所有人 记得签到", "外面下雨了", "早上好～", "我先潜水了",
]
KINDS = ("typo", "chatter", "shuffle")


def _rng(*parts: str) -> random.Random:
    return random.Random(zlib.crc32(":".join(parts).encode("utf-8")))


def select(cases: list[dict], per_scenario: int = 2) -> list[dict]:
    by = defaultdict(list)
    for c in sorted((c for c in cases if c.get("split") == "dev"), key=lambda c: c["id"]):
        by[c["scenario"]].append(c)
    return sorted((c for v in by.values() for c in v[:per_scenario]), key=lambda c: c["id"])


def typo(case: dict) -> dict:
    out = copy.deepcopy(case)
    for m in out["messages"]:
        rng = _rng(case["id"], m["key"], "typo")
        text = m["text"]
        options = [s for s in SUBSTITUTIONS if s[0] in text]
        for src, dst in rng.sample(options, min(2, len(options))):
            text = text.replace(src, dst, 1)
        text += rng.choice(ENDINGS)
        m["text"] = text
    return out


def chatter(case: dict) -> dict:
    out = copy.deepcopy(case)
    messages = []
    for i, m in enumerate(out["messages"], start=1):
        messages.append(m)
        rng = _rng(case["id"], m["key"], "chatter")
        messages.append({"key": f"x{i}", "revision": out["targetRevision"], "text": rng.choice(CHATTER)})
    out["messages"] = messages
    return out


def shuffle(case: dict) -> dict:
    out = copy.deepcopy(case)
    messages = list(out["messages"])
    original = [m["key"] for m in messages]
    _rng(case["id"], "shuffle").shuffle(messages)
    if [m["key"] for m in messages] == original and len(messages) > 1:
        messages = messages[1:] + messages[:1]
    out["messages"] = messages
    return out


def build(cases: list[dict], per_scenario: int = 2) -> dict:
    out = []
    for c in select(cases, per_scenario):
        for kind, fn in zip(KINDS, (typo, chatter, shuffle)):
            v = fn(c)
            v["id"] = f"{c['id']}-{kind}"
            v["baseCase"] = c["id"]
            v["perturbation"] = kind
            out.append(v)
    return {"dataset": "research-cases", "version": "v3p", "simulated": True,
            "note": "S5 item 6: deterministic perturbations of v3 dev cases by scripts/eval/s5_perturb.py; "
                    "do not edit by hand, regenerate", "cases": out}


def main() -> None:
    with open(EVAL / "research-cases-v3.json", encoding="utf-8") as f:
        cases = json.load(f)["cases"]
    data = build(cases)
    (EVAL / "research-cases-v3p.json").write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n",
                                                  encoding="utf-8", newline="\n")
    (EVAL / "adversarial-cases-v3p.json").write_text(json.dumps(
        {"dataset": "adversarial-cases", "version": "v3p", "simulated": True,
         "note": "empty on purpose: v3p holds research-case perturbations only", "cases": []}, indent=2) + "\n",
        encoding="utf-8", newline="\n")
    print(f"{len(data['cases'])} perturbed cases from {len({c['baseCase'] for c in data['cases']})} dev cases: "
          + ", ".join(sorted({c['baseCase'] for c in data['cases']})))


if __name__ == "__main__":
    main()
