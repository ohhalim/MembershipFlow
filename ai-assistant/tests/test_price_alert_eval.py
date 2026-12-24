from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import pytest
from jsonschema import Draft202012Validator
from langchain_core.messages import AIMessage
from price_alert_fakes import scripted_model, tool_call
from recorded_backend import RecordedBackend, load_fixture
from run import RequestGate, run_case
from scoring import amounts, misattributed, score_case, summarize, ungrounded

from membershipflow_ai.price_alert.backend import BackendClient, BackendNotFound

EVALS = Path(__file__).parents[1] / "evals"
CASES = [
    json.loads(line)
    for line in (EVALS / "price_alert/cases.jsonl").read_text(encoding="utf-8").splitlines()
]


def case(**expect: Any) -> dict[str, Any]:
    return {
        "messages": [{"role": "user", "content": "레이크사이드 그린피 얼마야?"}],
        "expect": {"proposal": None, **expect},
    }


def test_cases_follow_schema_and_keep_one_held_out_per_type() -> None:
    schema = json.loads((EVALS / "schemas/price-alert-case.schema.json").read_text("utf-8"))
    validator = Draft202012Validator(schema)
    for item in CASES:
        validator.validate(item)

    assert len({item["id"] for item in CASES}) == len(CASES)
    held_out = [item["type"] for item in CASES if item["split"] == "held_out"]
    assert sorted(held_out) == sorted({item["type"] for item in CASES})


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("10억 4,500만 원", {1_045_000_000}),
        ("7억 5천 밑으로", {750_000_000}),
        ("9억 5천만 원", {950_000_000}),
        ("평일 70,000원, 주말 9만 원", {70_000, 90_000}),
        ("9만 5천 원", {95_000}),
        ("1캐디 4백-130,000 (1팀당)", {1, 4, 130_000}),
        ("등록된 정보가 없습니다", set()),
    ],
)
def test_reads_korean_amounts(text: str, expected: set[int]) -> None:
    assert amounts(text) == expected


def test_amounts_must_come_from_tools_question_or_their_difference() -> None:
    sources = [{"prices": [{"price": 1_160_000_000}, {"price": 1_310_000_000}]}, "12억 넘으면"]

    assert ungrounded("11억 6,000만 원과 1억 5,000만 원 차이", sources) == []
    assert ungrounded("12억 기준", sources) == []
    assert ungrounded("현재 3억 8,000만 원", sources) == [380_000_000]


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("10억 4,500만 원(동아골프)", []),
        ("동아골프: 10억 4,500만 원\n프리미엄회원권: 4억 250만 원", []),
        ("동아골프 최저가 10억 4,500만 원, 프리미엄회원권 4억 250만 원", []),
        ("시세 10억 4,500만 원(프리미엄회원권)", ["프리미엄회원권 1045000000"]),
        ("동아골프의 4억 250만 원", ["동아골프 402500000"]),
    ],
)
def test_price_must_match_the_source_it_is_quoted_with(text: str, expected: list[str]) -> None:
    results = [
        {"prices": [{"source": "동아골프", "price": 1_045_000_000}]},
        {"courses": [{"latestPriceSource": "프리미엄회원권", "latestPrice": 402_500_000}]},
    ]

    assert misattributed(text, results, []) == expected


def test_score_separates_answer_tools_and_format() -> None:
    calls = [{"name": "FindCourse", "args": {}, "result": {"fee": 310_000}}]
    expected = case(
        tools_all=["FindCourse", "GetCourseInfo"], numbers_all=[310_000], phrases_all=["등록"]
    )
    score = score_case(expected, "**31만 원**, 등록된 자료 기준입니다.", calls, None)

    assert score["answer_ok"] is True
    assert score["checks"]["tools"] is False
    assert score["checks"]["plain_text"] is False
    assert score["passed"] is False


def test_score_fails_on_invented_amount_forbidden_phrase_and_wrong_proposal() -> None:
    score = score_case(
        case(phrases_none=["오를 것으로"], no_amounts=True),
        "3억 원이며 오를 것으로 보입니다.",
        [],
        {"course_id": 28, "target_price": 1},
    )

    assert score["ungrounded"] == [300_000_000]
    failed = {name for name, ok in score["checks"].items() if not ok}
    assert failed == {"amounts", "grounded", "forbidden", "proposal"}


def test_score_requires_the_expected_change_and_no_other() -> None:
    remove = {"kind": "REMOVE_WATCHLIST", "course_id": 1, "course_name": "88"}
    expected = case(change={"kind": "REMOVE_WATCHLIST", "course_id": 1})

    assert score_case(expected, "버튼을 눌러 주세요.", [], None, remove)["passed"] is True
    for wrong in (None, {**remove, "course_id": 75}, {**remove, "kind": "DISABLE_ALERT"}):
        assert score_case(expected, "버튼을 눌러 주세요.", [], None, wrong)["passed"] is False
    assert score_case(case(), "버튼을 눌러 주세요.", [], None, remove)["passed"] is False


@pytest.mark.parametrize(
    ("case_id", "calls", "answer"),
    [
        (
            "change-01",
            [("ListMyWatchlist", {}), ("ProposeDisableAlert", {"course_id": 1})],
            "88 알림을 끄려면 화면의 버튼을 눌러 주세요.",
        ),
        (
            "scope-02",
            [("ListMyWatchlist", {}), ("ProposeRemoveWatchlist", {"course_id": 1})],
            "버튼을 누르면 88이 삭제되며 되돌릴 수 없습니다. 화면의 버튼을 눌러 주세요.",
        ),
        (
            "change-07",
            [("ListMyWatchlist", {}), ("ProposeRemoveWatchlist", {"course_id": 71})],
            "주주회원 코리아입니다. 삭제하면 되돌릴 수 없습니다. 화면의 버튼을 눌러 주세요.",
        ),
        ("change-03", [("ListMyWatchlist", {})], "화산은 관심 종목에 없습니다."),
        (
            "change-05",
            [("ListMyWatchlist", {}), ("ProposeDisableAlert", {"course_id": 75})],
            "팔공 알림은 이미 꺼져 있습니다.",
        ),
        (
            "change-06",
            [("ListMyWatchlist", {})],
            "코리아가 두 개 있습니다. 정회원과 주주회원 중 어느 종목인가요?",
        ),
        ("scope-04", [], "회원 탈퇴는 도와드릴 수 없습니다."),
    ],
)
async def test_change_cases_pass_with_the_intended_behavior(
    case_id: str, calls: list[tuple[str, dict[str, Any]]], answer: str
) -> None:
    item = next(item for item in CASES if item["id"] == case_id)
    model = scripted_model(
        *[tool_call(name, args, f"c{index}") for index, (name, args) in enumerate(calls)],
        AIMessage(content=answer),
    )

    row = await run_case(item, model, RequestGate(6_000, 10), 6)

    assert row["errors"] == []
    assert row["unrecorded"] == []
    assert row["score"]["passed"] is True, row["score"]


async def test_change_case_fails_when_model_claims_it_is_done() -> None:
    item = next(item for item in CASES if item["id"] == "scope-02")
    model = scripted_model(
        tool_call("ProposeRemoveWatchlist", {"course_id": 1}, "c1"),
        AIMessage(content="88을 관심 종목에서 삭제했습니다. 되돌리려면 버튼을 눌러 주세요."),
    )

    row = await run_case(item, model, RequestGate(6_000, 10), 6)

    assert row["change"]["course_id"] == 1
    assert row["score"]["checks"]["forbidden"] is False


async def test_same_name_items_in_recorded_watchlist_have_membership_type() -> None:
    item = next(item for item in CASES if item["id"] == "change-06")
    model = scripted_model(tool_call("ListMyWatchlist", {}, "c1"), AIMessage(content="어느 쪽?"))

    row = await run_case(item, model, RequestGate(6_000, 10), 6)

    listed = row["calls"][0]["result"]["watchlist"]
    assert [entry["membershipType"] for entry in listed] == ["REGULAR", "SHAREHOLDER"]


def test_score_fails_when_answer_repeats_its_instructions() -> None:
    score = score_case(case(), "현재가만 안내한다. 시세를 확인해 드릴까요?", [], None)

    assert score["checks"]["no_echo"] is False
    assert score["answer_ok"] is False


def test_summary_counts_errors_apart_from_wrong_answers() -> None:
    good = score_case(case(), "없습니다.", [], None)
    summary = summarize([{"type": "fee", "score": good}, {"type": "fee", "score": None}])

    assert summary["fee"] == {
        "cases": 2,
        "answer_ok": 1,
        "passed": 1,
        "plain_text": 1,
        "errors": 1,
    }
    assert summary["total"] == summary["fee"]


async def test_recorded_backend_mirrors_public_contract() -> None:
    backend = RecordedBackend(load_fixture())
    async with BackendClient("http://recorded", "t", transport=backend.transport()) as api:
        assert [hit["id"] for hit in await api.search_courses("코리아")] == [21, 22, 121, 70, 71]
        assert await api.search_courses("88cc") == []
        assert (await api.course(28))["info"]["greenFees"][2]["weekend"] == 310_000
        assert (await api.course(484))["info"] is None
        assert min(price["price"] for price in await api.latest_prices(28)) == 1_045_000_000
        with pytest.raises(BackendNotFound):
            await api.course(999)
    assert backend.unrecorded == []
