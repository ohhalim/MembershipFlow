from __future__ import annotations

import re
from dataclasses import dataclass, field

from membershipflow_ai.course_attributes.schema import CourseAttributes

REGION_PREFIXES: tuple[tuple[str, str], ...] = (
    ("서울", "서울"),
    ("인천", "인천"),
    ("경기", "경기"),
    ("강원", "강원"),
    ("충청북", "충북"),
    ("충북", "충북"),
    ("충청남", "충남"),
    ("충남", "충남"),
    ("대전", "대전"),
    ("세종", "세종"),
    ("전라북", "전북"),
    ("전북", "전북"),
    ("전라남", "전남"),
    ("전남", "전남"),
    ("광주광역", "광주"),
    ("경상북", "경북"),
    ("경북", "경북"),
    ("경상남", "경남"),
    ("경남", "경남"),
    ("대구", "대구"),
    ("부산", "부산"),
    ("울산", "울산"),
    ("제주", "제주"),
)
MIN_HOLES = 6
MAX_HOLES = 108
MAX_DRIVE_MINUTES = 300
MIN_EVIDENCE_LENGTH = 2


@dataclass(frozen=True)
class GroundedAttributes:
    attributes: CourseAttributes
    rejected: dict[str, str] = field(default_factory=dict)
    inferred: frozenset[str] = frozenset()


def compact(text: str) -> str:
    return re.sub(r"\s+", "", text)


def minutes_in(text: str) -> set[int]:
    flat = compact(text)
    with_hours = r"(\d+)시간(반)?(?:(\d+)분)?"
    found = {
        int(hours) * 60 + (30 if half else 0) + int(extra or 0)
        for hours, half, extra in re.findall(with_hours, flat)
    }
    rest = re.sub(with_hours, " ", flat)
    found |= {int(value) for value in re.findall(r"(\d+)분", rest)}
    found |= {int(value) for value in re.findall(r"(\d+)[~-]\d+분", rest)}
    return found


def evidence_in_source(evidence: str, source: str) -> bool:
    flat = compact(source)
    quotes = [compact(quote) for quote in re.split(r"\.{2,}|…", evidence)]
    quotes = [quote for quote in quotes if quote]
    return bool(quotes) and all(
        len(quote) >= MIN_EVIDENCE_LENGTH and quote in flat for quote in quotes
    )


def holes_supported(total: int, evidence: str) -> bool:
    values = [
        int(value) for value in re.findall(r"(\d+)(?:홀|H|h)", compact(evidence)) if int(value) > 0
    ]
    if total in values:
        return True
    return len(values) > 1 and total == sum(values)


def region_named(region: str, evidence: str) -> bool:
    flat = compact(evidence)
    return any(value == region and prefix in flat for prefix, value in REGION_PREFIXES)


def _reject_reason(name: str, attributes: CourseAttributes, source: str) -> str | None:
    fact = getattr(attributes, name)
    if not evidence_in_source(fact.evidence, source):
        return "evidence_not_in_source"
    if name == "holes" and attributes.holes is not None:
        total = attributes.holes.total
        if not MIN_HOLES <= total <= MAX_HOLES:
            return "out_of_range"
        if not holes_supported(total, attributes.holes.evidence):
            return "value_not_in_evidence"
    if name == "drive" and attributes.drive is not None:
        minutes = attributes.drive.minutes
        if not 0 < minutes <= MAX_DRIVE_MINUTES:
            return "out_of_range"
        if minutes not in minutes_in(attributes.drive.evidence):
            return "value_not_in_evidence"
        if compact(attributes.drive.origin) not in compact(source):
            return "origin_not_in_source"
    if (
        name == "operator"
        and attributes.operator is not None
        and compact(attributes.operator.name) not in compact(source)
    ):
        return "value_not_in_source"
    return None


def ground(attributes: CourseAttributes, source: str) -> GroundedAttributes:
    rejected: dict[str, str] = {}
    for name in type(attributes).model_fields:
        if getattr(attributes, name) is None:
            continue
        reason = _reject_reason(name, attributes, source)
        if reason is not None:
            rejected[name] = reason
    kept = attributes.model_copy(update=dict.fromkeys(rejected))
    region = kept.region
    inferred = region is not None and not region_named(region.value, region.evidence)
    return GroundedAttributes(kept, rejected, frozenset({"region"} if inferred else ()))
