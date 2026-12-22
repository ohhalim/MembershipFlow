from __future__ import annotations

from typing import Any

import pytest
from langchain_core.messages import AIMessage
from langchain_core.runnables import RunnableLambda

from membershipflow_ai.course_attributes.baseline import regex_attributes
from membershipflow_ai.course_attributes.extractor import ExtractionFailed, extract, source_text
from membershipflow_ai.course_attributes.grounding import evidence_in_source, ground, minutes_in
from membershipflow_ai.course_attributes.schema import CourseAttributes
from membershipflow_ai.course_attributes.scoring import Score, flat_values, score

SOURCE = (
    "경기도 여주시 가남읍 1\n"
    "강남에서 1시간 20분 거리이며 한빛그룹이 운영합니다.\n"
    "회원제 18홀과 퍼블릭 9홀로 정확한 샷을 요구하는 난코스입니다."
)


def attributes(**facts: Any) -> CourseAttributes:
    return CourseAttributes.model_validate(facts)


def test_ground_keeps_facts_supported_by_source() -> None:
    result = ground(
        attributes(
            region={"value": "경기", "evidence": "경기도 여주시"},
            holes={"total": 27, "evidence": "회원제 18홀과 퍼블릭 9홀"},
            drive={"origin": "강남", "minutes": 80, "evidence": "강남에서 1시간 20분"},
            difficulty={"value": "어려움", "evidence": "난코스"},
            operator={"name": "한빛그룹", "evidence": "한빛그룹이 운영"},
        ),
        SOURCE,
    )

    assert result.rejected == {}
    assert result.attributes.holes is not None
    assert result.attributes.holes.total == 27


@pytest.mark.parametrize(
    ("facts", "reason"),
    [
        (
            {"region": {"value": "강원", "evidence": "강원도 춘천시"}},
            {"region": "evidence_not_in_source"},
        ),
        (
            {"holes": {"total": 36, "evidence": "회원제 18홀과 퍼블릭 9홀"}},
            {"holes": "value_not_in_evidence"},
        ),
        (
            {"holes": {"total": 9000, "evidence": "회원제 18홀"}},
            {"holes": "out_of_range"},
        ),
        (
            {"drive": {"origin": "강남", "minutes": 40, "evidence": "강남에서 1시간 20분"}},
            {"drive": "value_not_in_evidence"},
        ),
        (
            {"drive": {"origin": "잠실", "minutes": 80, "evidence": "1시간 20분"}},
            {"drive": "origin_not_in_source"},
        ),
        (
            {"operator": {"name": "다른그룹", "evidence": "운영합니다"}},
            {"operator": "value_not_in_source"},
        ),
        (
            {"difficulty": {"value": "어려움", "evidence": " "}},
            {"difficulty": "evidence_not_in_source"},
        ),
    ],
)
def test_ground_drops_unsupported_fact(facts: dict[str, Any], reason: dict[str, str]) -> None:
    result = ground(attributes(**facts), SOURCE)

    assert result.rejected == reason
    assert getattr(result.attributes, next(iter(reason))) is None


@pytest.mark.parametrize(
    ("value", "evidence", "inferred"),
    [
        ("경기", "경기도 여주시", set()),
        ("경기", "여주시", {"region"}),
        ("충남", "경기도 여주시", {"region"}),
    ],
)
def test_ground_marks_region_not_named_in_evidence(
    value: str, evidence: str, inferred: set[str]
) -> None:
    result = ground(attributes(region={"value": value, "evidence": evidence}), SOURCE)

    assert result.inferred == inferred
    assert result.attributes.region is not None


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("강남에서 40분거리", {40}),
        ("서울 기준 1시간 미만", {60}),
        ("1시간 30분", {90}),
        ("1시간반", {90}),
        ("30~40분", {30, 40}),
        ("분당에서 30분, 서울에서 1시간 10분", {30, 70}),
        ("거리가 가깝다", set()),
    ],
)
def test_minutes_in(text: str, expected: set[int]) -> None:
    assert minutes_in(text) == expected


@pytest.mark.parametrize(
    ("evidence", "expected"),
    [
        ("회원제 18홀과 퍼블릭 9홀", True),
        ("경기도 여주시... 정확한 샷을 요구", True),
        ("경기도 여주시... 초보자도 편안", False),
        ("...", False),
        ("", False),
    ],
)
def test_evidence_in_source(evidence: str, expected: bool) -> None:
    assert evidence_in_source(evidence, SOURCE) is expected


def test_source_text_excludes_price_outlook() -> None:
    course = {"address": "경기도", "courseIntro": "18홀", "priceOutlook": "3억 후반대"}

    assert source_text(course) == "경기도\n18홀"


def test_regex_baseline() -> None:
    assert regex_attributes(SOURCE) == {
        "region": "경기",
        "holes": 18,
        "drive": 80,
        "difficulty": "어려움",
        "operator": "한빛그룹",
    }


async def test_extract_returns_grounded_values_and_usage() -> None:
    parsed = attributes(
        region={"value": "경기", "evidence": "경기도 여주시"},
        operator={"name": "없는그룹", "evidence": "한빛그룹이 운영"},
    )
    raw = AIMessage(
        "",
        usage_metadata={"input_tokens": 100, "output_tokens": 20, "total_tokens": 120},
        response_metadata={"model_name": "gemini-test"},
    )
    seen: list[Any] = []

    def respond(messages: Any) -> dict[str, Any]:
        seen.append(messages)
        return {"raw": raw, "parsed": parsed, "parsing_error": None}

    result = await extract(RunnableLambda(respond), SOURCE)

    assert result.grounded.attributes.region is not None
    assert result.grounded.attributes.operator is None
    assert result.raw.operator is not None
    assert (result.input_tokens, result.output_tokens) == (100, 20)
    assert result.model_name == "gemini-test"
    assert SOURCE in seen[0][1].content


async def test_extract_fails_when_response_is_not_structured() -> None:
    model = RunnableLambda(lambda _: {"raw": AIMessage(""), "parsed": None, "parsing_error": None})

    with pytest.raises(ExtractionFailed):
        await extract(model, SOURCE)


def test_flat_values_reads_each_attribute() -> None:
    dumped = attributes(
        holes={"total": 27, "evidence": "18홀과 퍼블릭 9홀"},
        operator={"name": "한빛그룹", "evidence": "한빛그룹이 운영"},
    ).model_dump(mode="json")

    assert flat_values(dumped) == {
        "region": None,
        "holes": 27,
        "drive": None,
        "difficulty": None,
        "operator": "한빛그룹",
    }


def test_score_counts_every_outcome() -> None:
    result = score("holes", [(27, 27), (18, 27), (None, 18), (9, None), (None, None)])

    assert result == Score(correct=1, wrong=1, missed=1, extra=1, empty=1)
    assert result.precision == pytest.approx(1 / 3)
    assert result.recall == pytest.approx(1 / 3)


def test_score_operator_ignores_spacing_and_suffix() -> None:
    assert score("operator", [("한빛 그룹", "한빛그룹"), ("한빛", "한빛그룹")]).correct == 2


def test_score_without_expected_values_has_no_recall() -> None:
    assert score("region", [(None, None)]).recall is None
