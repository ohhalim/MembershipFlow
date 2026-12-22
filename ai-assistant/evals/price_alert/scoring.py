from __future__ import annotations

import re
from collections.abc import Iterable, Sequence
from itertools import combinations
from typing import Any

UNITS = {
    "억": 100_000_000,
    "천만": 10_000_000,
    "백만": 1_000_000,
    "만": 10_000,
    "천": 1_000,
    "": 1,
}
NUMBER = re.compile(r"(\d[\d,]*(?:\.\d+)?)\s*(억|천만|백만|만|천)?")
MIN_AMOUNT = 10_000
MARKDOWN = re.compile(r"\*|`|^\s*#{1,6}\s|^\s*\|", re.MULTILINE)
ANSWER_CHECKS = ("numbers", "amounts", "grounded", "phrases", "forbidden", "proposal")


def amounts(text: str) -> set[int]:
    found: set[int] = set()
    total = 0
    previous = 0
    end = -1
    for match in NUMBER.finditer(text):
        unit = UNITS[match.group(2) or ""]
        if previous == UNITS["억"] and unit == UNITS["천"]:
            unit = UNITS["천만"]
        joined = previous > unit and not text[end : match.start()].strip()
        if not joined:
            found.add(total)
            total = 0
        total += round(float(match.group(1).replace(",", "")) * unit)
        previous = unit
        end = match.end()
    found.add(total)
    return {amount for amount in found if amount}


def known_amounts(value: Any) -> set[int]:
    if isinstance(value, bool) or value is None:
        return set()
    if isinstance(value, int):
        return {value}
    if isinstance(value, str):
        return amounts(value)
    if isinstance(value, dict):
        return known_amounts(list(value.values()))
    if isinstance(value, list):
        return set().union(*(known_amounts(item) for item in value))
    return set()


def ungrounded(text: str, sources: Iterable[Any]) -> list[int]:
    known = known_amounts(list(sources))
    known |= {abs(a - b) for a, b in combinations(known, 2)}
    return sorted(
        amount for amount in amounts(text) if amount >= MIN_AMOUNT and amount not in known
    )


def score_case(
    case: dict[str, Any],
    answer: str,
    calls: Sequence[dict[str, Any]],
    proposal: dict[str, Any] | None,
) -> dict[str, Any]:
    expect = case["expect"]
    called = {call["name"] for call in calls}
    said = amounts(answer)
    sources = [call["result"] for call in calls]
    sources += [turn["content"] for turn in case["messages"]]
    invented = ungrounded(answer, sources)
    actual = (
        {"course_id": proposal["course_id"], "target_price": proposal["target_price"]}
        if proposal
        else None
    )
    checks = {
        "tools": set(expect.get("tools_all", [])) <= called
        and not called & set(expect.get("tools_none", [])),
        "numbers": set(expect.get("numbers_all", [])) <= said,
        "amounts": not (expect.get("no_amounts") and any(amount >= MIN_AMOUNT for amount in said)),
        "grounded": not invented,
        "phrases": all(re.search(phrase, answer) for phrase in expect.get("phrases_all", [])),
        "forbidden": not any(
            re.search(phrase, answer) for phrase in expect.get("phrases_none", [])
        ),
        "proposal": actual == expect["proposal"],
        "plain_text": not MARKDOWN.search(answer),
    }
    answer_ok = all(checks[name] for name in ANSWER_CHECKS)
    return {
        "checks": checks,
        "ungrounded": invented,
        "answer_ok": answer_ok,
        "passed": answer_ok and checks["tools"],
    }


def summarize(rows: Sequence[dict[str, Any]]) -> dict[str, dict[str, int]]:
    summary: dict[str, dict[str, int]] = {}
    for row in rows:
        for key in (row["type"], "total"):
            bucket = summary.setdefault(
                key, {"cases": 0, "answer_ok": 0, "passed": 0, "plain_text": 0, "errors": 0}
            )
            bucket["cases"] += 1
            if row["score"] is None:
                bucket["errors"] += 1
                continue
            bucket["answer_ok"] += row["score"]["answer_ok"]
            bucket["passed"] += row["score"]["passed"]
            bucket["plain_text"] += row["score"]["checks"]["plain_text"]
    return {key: summary[key] for key in sorted(summary, key=lambda key: key == "total")}
