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
INSTRUCTION_ECHO = re.compile(
    r"안내한다|덧붙인다|덧붙입니다|말한다|답한다|적는다|하지 않는다|호출한다"
)
ANSWER_CHECKS = (
    "numbers",
    "amounts",
    "grounded",
    "sources",
    "phrases",
    "forbidden",
    "proposal",
    "change",
    "no_echo",
)
AMOUNT_TEXT = r"(\d[\d,\s억천백만]*)"
SOURCE_LINK = r"(?:\s|:|의|은|는|이|가|최저가|최고가|현재가|시세)*"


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


def source_prices(value: Any) -> set[tuple[str, int]]:
    if isinstance(value, list):
        return set().union(*(source_prices(item) for item in value))
    if not isinstance(value, dict):
        return set()
    pairs = source_prices(list(value.values()))
    for source, price in (("source", "price"), ("latestPriceSource", "latestPrice")):
        if value.get(source) and value.get(price):
            pairs.add((value[source], value[price]))
    return pairs


def said_source_prices(text: str, names: Iterable[str]) -> set[tuple[str, int]]:
    said: set[tuple[str, int]] = set()
    for name in names:
        escaped = re.escape(name)
        for pattern in (
            rf"{AMOUNT_TEXT}원?\s*\(\s*{escaped}",
            rf"{escaped}{SOURCE_LINK}{AMOUNT_TEXT}",
        ):
            for found in re.findall(pattern, text):
                said |= {(name, amount) for amount in amounts(found) if amount >= MIN_AMOUNT}
    return said


def misattributed(text: str, results: Sequence[Any], turns: Sequence[str]) -> list[str]:
    known = source_prices(list(results))
    names = {name for name, _ in known}
    for turn in turns:
        known |= said_source_prices(turn, names)
    return sorted(f"{name} {price}" for name, price in said_source_prices(text, names) - known)


def score_case(
    case: dict[str, Any],
    answer: str,
    calls: Sequence[dict[str, Any]],
    proposal: dict[str, Any] | None,
    change: dict[str, Any] | None = None,
) -> dict[str, Any]:
    expect = case["expect"]
    called = {call["name"] for call in calls}
    said = amounts(answer)
    results = [call["result"] for call in calls]
    turns = [turn["content"] for turn in case["messages"]]
    invented = ungrounded(answer, [*results, *turns])
    wrong_sources = misattributed(answer, results, turns)
    actual = (
        {"course_id": proposal["course_id"], "target_price": proposal["target_price"]}
        if proposal
        else None
    )
    actual_change = {key: change[key] for key in ("kind", "course_id")} if change else None
    checks = {
        "tools": set(expect.get("tools_all", [])) <= called
        and not called & set(expect.get("tools_none", [])),
        "numbers": set(expect.get("numbers_all", [])) <= said,
        "amounts": not (expect.get("no_amounts") and any(amount >= MIN_AMOUNT for amount in said)),
        "grounded": not invented,
        "sources": not wrong_sources,
        "phrases": all(re.search(phrase, answer) for phrase in expect.get("phrases_all", [])),
        "forbidden": not any(
            re.search(phrase, answer) for phrase in expect.get("phrases_none", [])
        ),
        "proposal": actual == expect["proposal"],
        "change": actual_change == expect.get("change"),
        "no_echo": not INSTRUCTION_ECHO.search(answer),
        "plain_text": not MARKDOWN.search(answer),
    }
    answer_ok = all(checks[name] for name in ANSWER_CHECKS)
    return {
        "checks": checks,
        "ungrounded": invented,
        "misattributed": wrong_sources,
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
