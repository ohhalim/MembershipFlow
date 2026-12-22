from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import Any

from membershipflow_ai.course_attributes.grounding import compact
from membershipflow_ai.course_attributes.schema import ATTRIBUTE_NAMES

VALUE_FIELDS: dict[str, str] = {
    "region": "value",
    "holes": "total",
    "drive": "minutes",
    "difficulty": "value",
    "operator": "name",
}


@dataclass(frozen=True)
class Score:
    correct: int
    wrong: int
    missed: int
    extra: int
    empty: int

    @property
    def precision(self) -> float | None:
        answered = self.correct + self.wrong + self.extra
        return self.correct / answered if answered else None

    @property
    def recall(self) -> float | None:
        expected = self.correct + self.wrong + self.missed
        return self.correct / expected if expected else None


def flat_values(attributes: Mapping[str, Any]) -> dict[str, Any]:
    return {name: (attributes.get(name) or {}).get(VALUE_FIELDS[name]) for name in ATTRIBUTE_NAMES}


def same_value(name: str, predicted: Any, expected: Any) -> bool:
    if name != "operator":
        return bool(predicted == expected)
    left, right = compact(str(predicted)), compact(str(expected))
    return left in right or right in left


def score(name: str, pairs: Iterable[tuple[Any, Any]]) -> Score:
    counts = dict.fromkeys(("correct", "wrong", "missed", "extra", "empty"), 0)
    for predicted, expected in pairs:
        if expected is None:
            counts["empty" if predicted is None else "extra"] += 1
        elif predicted is None:
            counts["missed"] += 1
        else:
            counts["correct" if same_value(name, predicted, expected) else "wrong"] += 1
    return Score(**counts)
