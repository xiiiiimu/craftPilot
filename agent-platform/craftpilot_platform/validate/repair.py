"""Local stages of the final-answer repair chain (Java ``FinalAnswerRepair``), rule for rule.

A stage succeeds when the text yields a JSON object with a textual ``recommendation``. Stage 4 (one model call with
tools disabled and the strict schema) runs in the graph; it is skipped when the original has no conclusion word, and
its result is kept only if the recommendation is a conclusion word of the original (:func:`conclusion_preserved`).
"""

from __future__ import annotations

import json
import re
import unicodedata
from dataclasses import dataclass
from typing import Any

RECOMMENDATIONS = ("PRODUCE", "REVISE", "TRIAL", "HOLD")

# java.util.regex \s is ASCII whitespace only
_TRAILING_OBJECT = re.compile(r",[ \t\n\x0b\f\r]*}")
_TRAILING_ARRAY = re.compile(r",[ \t\n\x0b\f\r]*]")

REPAIR_SYSTEM = ("Convert the existing research answer into the required JSON object. Do not change the conclusion. "
                 "Keep the same recommendation. Return only the JSON object.")


@dataclass(frozen=True)
class Result:
    content: str
    stage: str  # strict | extract | local | unrepaired
    parsed: bool


def java_trim(text: str) -> str:
    """``String.trim()``: strips code points <= U+0020 only."""
    start, end = 0, len(text)
    while start < end and text[start] <= " ":
        start += 1
    while end > start and text[end - 1] <= " ":
        end -= 1
    return text[start:end]


def _read_object(text: str) -> dict | None:
    try:
        node = json.loads(text, parse_constant=_reject)
    except (ValueError, TypeError):
        return None
    return node if isinstance(node, dict) else None


def _reject(_: str) -> Any:
    raise ValueError("NaN/Infinity are not JSON")


def _has_recommendation(node: dict | None) -> bool:
    return node is not None and isinstance(node.get("recommendation"), str)


def strictly_parseable(content: str | None) -> bool:
    if content is None:
        return False
    trimmed = java_trim(content)
    if not trimmed.startswith("{") or not trimmed.endswith("}"):
        return False
    return _has_recommendation(_read_object(trimmed))


def extractable(content: str | None) -> bool:
    if content is None:
        return False
    start, end = content.find("{"), content.rfind("}")
    if start < 0 or end <= start:
        return False
    return _has_recommendation(_read_object(content[start:end + 1]))


def local_repair(content: str | None) -> str:
    if content is None:
        return ""
    text = content.replace("```json", "```").replace("```JSON", "```").replace("```", "")
    text = _TRAILING_OBJECT.sub("}", text)
    text = _TRAILING_ARRAY.sub("]", text)
    return java_trim(text)


def repair_locally(content: str | None) -> Result:
    if strictly_parseable(content):
        return Result(content, "strict", True)
    if extractable(content):
        return Result(content, "extract", True)
    local = local_repair(content)
    if extractable(local) or strictly_parseable(local):
        return Result(local, "local", True)
    return Result(content, "unrepaired", False)


def recommendation_of(content: str | None) -> str | None:
    if content is None:
        return None
    node = _read_object(java_trim(content))
    if not _has_recommendation(node):
        start, end = content.find("{"), content.rfind("}")
        if start >= 0 and end > start:
            node = _read_object(content[start:end + 1])
    return node["recommendation"] if _has_recommendation(node) else None


def _letter_or_digit(ch: str) -> bool:
    category = unicodedata.category(ch)
    return category.startswith("L") or category == "Nd"


def contains_word(text: str, word: str) -> bool:
    start = 0
    while start <= len(text) - len(word):
        at = text.find(word, start)
        if at < 0:
            return False
        after = at + len(word)
        left = at == 0 or not _letter_or_digit(text[at - 1])
        right = after >= len(text) or not _letter_or_digit(text[after])
        if left and right:
            return True
        start = at + 1
    return False


def has_conclusion_word(original: str | None) -> bool:
    """True when the original contains PRODUCE, REVISE, TRIAL or HOLD as a whole word."""
    return original is not None and any(contains_word(original, w) for w in RECOMMENDATIONS)


def conclusion_preserved(original: str | None, repaired: str | None) -> bool:
    """The repaired recommendation must be a conclusion word that appears in the original text."""
    following = recommendation_of(repaired)
    if following is None or not has_conclusion_word(original):
        return False
    return following in RECOMMENDATIONS and contains_word(original, following)


def repair_messages(original: str | None) -> list[dict]:
    return [{"role": "system", "content": REPAIR_SYSTEM}, {"role": "user", "content": original or ""}]
