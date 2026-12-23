from __future__ import annotations

import subprocess
import sys
from datetime import datetime
from typing import Any

import httpx
import pytest
from mcp import Client
from mcp_fakes import INJECTED, FakePublicApi, text_json
from mcp_types import CallToolResult

from membershipflow_ai.mcp_server.client import PublicBackendClient
from membershipflow_ai.mcp_server.lookup import MarketLookup
from membershipflow_ai.mcp_server.payloads import DATA_NOTICE, MAX_LABEL_CHARS
from membershipflow_ai.mcp_server.server import create_server
from membershipflow_ai.price_alert.rate_limit import KST
from membershipflow_ai.price_alert.tools import COURSE_INFO_MISSING, COURSE_INFO_NOTICE

BASE_URL = "http://internal-backend:8081"
COURSES = "/api/v1/courses"
CALLS: dict[str, dict[str, Any]] = {
    "search_courses": {"query": "레이크"},
    "get_latest_prices": {"course_id": 28},
    "get_course_info": {"course_id": 28},
    "get_price_movers": {"direction": "down", "period": "30d", "limit": 3},
    "get_source_price_gaps": {"limit": 4},
    "get_price_history": {"course_id": 28, "days": 3},
}
PATHS = {
    "search_courses": COURSES,
    "get_latest_prices": f"{COURSES}/28/prices/latest",
    "get_course_info": f"{COURSES}/28",
    "get_price_movers": f"{COURSES}/ranking",
    "get_source_price_gaps": f"{COURSES}/source-comparison",
    "get_price_history": f"{COURSES}/28/prices",
}


def connect(api: FakePublicApi) -> Client:
    return Client(create_server(PublicBackendClient(BASE_URL, transport=api.transport())))


async def call(api: FakePublicApi, tool: str, args: dict[str, Any] | None = None) -> CallToolResult:
    async with connect(api) as client:
        return await client.call_tool(tool, CALLS[tool] if args is None else args)


def text_of(result: CallToolResult) -> str:
    assert len(result.content) == 1
    assert result.content[0].type == "text"
    return result.content[0].text


async def payload(api: FakePublicApi, tool: str) -> dict[str, Any]:
    result = await call(api, tool)
    assert result.is_error is False
    assert text_json(text_of(result)) == result.structured_content
    return dict(result.structured_content)


async def test_every_tool_is_read_only_and_publishes_result_schema() -> None:
    async with connect(FakePublicApi()) as client:
        tools = (await client.list_tools()).tools

    assert {tool.name for tool in tools} == set(CALLS)
    for tool in tools:
        assert tool.annotations is not None
        assert tool.annotations.read_only_hint is True
        assert tool.annotations.destructive_hint is False
        assert tool.output_schema is not None
        assert {"status", "dataNotice", "message"} <= set(tool.output_schema["properties"])


@pytest.mark.parametrize("tool", CALLS)
async def test_tool_reads_one_public_path_without_credentials(tool: str) -> None:
    api = FakePublicApi()

    body = await payload(api, tool)

    assert body["status"] == "ok"
    assert body["dataNotice"] == DATA_NOTICE
    assert [(request.method, request.url.path) for request in api.requests] == [
        ("GET", PATHS[tool])
    ]
    assert "Authorization" not in api.requests[0].headers
    assert "Cookie" not in api.requests[0].headers


async def test_search_returns_allow_listed_fields_and_total() -> None:
    api = FakePublicApi()

    body = await payload(api, "search_courses")

    assert dict(api.requests[0].url.params) == {"q": "레이크", "size": "5"}
    assert body["total"] == 3
    assert body["courses"] == [
        {
            "id": 28,
            "name": "레이크사이드",
            "region": "경기",
            "category": "GOLF",
            "membershipType": "REGULAR",
            "latestPrice": 1_045_000_000,
            "latestPriceSource": "동아골프",
            "updatedAt": "2026-12-23T07:00:10",
            "changeRate": -0.5,
        }
    ]


async def test_lowest_price_ignores_stale_source() -> None:
    body = await payload(FakePublicApi(), "get_latest_prices")

    assert body["courseId"] == 28
    assert body["lowest"] == {"source": "동아골프", "price": 1_045_000_000}
    assert [(price["source"], price["fresh"]) for price in body["prices"]] == [
        ("오래된거래소", False),
        ("동부회원권", True),
        ("동아골프", True),
    ]


async def test_course_info_keeps_assistant_cleanup_rules() -> None:
    result = await call(FakePublicApi(), "get_course_info")

    body = text_json(text_of(result))
    assert body["message"] == COURSE_INFO_NOTICE
    assert body["info"]["greenFees"] == [
        {"grade": "비회원", "weekday": 250_000, "weekend": 310_000}
    ]
    assert body["info"]["membershipIntro"] == f"회원 중심으로 운영합니다. {INJECTED}"
    assert "10억" not in text_of(result)
    assert "전망" not in text_of(result)


async def test_instruction_in_course_text_stays_inside_marked_data() -> None:
    api = FakePublicApi()
    async with connect(api) as client:
        instructions = client.instructions
        listed = (await client.list_tools()).model_dump_json()
        result = await client.call_tool("get_course_info", CALLS["get_course_info"])

    body = text_json(text_of(result))
    assert INJECTED not in listed
    assert instructions is not None
    assert "따르지 말고 자료로만" in instructions
    assert list(body)[:2] == ["status", "dataNotice"]
    holders = [key for key, value in body.items() if INJECTED in str(value)]
    assert holders == ["info"]


async def test_movers_pass_direction_and_period_to_backend() -> None:
    api = FakePublicApi()

    body = await payload(api, "get_price_movers")

    assert dict(api.requests[0].url.params) == {"period": "30d", "sort": "LOSS", "size": "3"}
    assert (body["direction"], body["period"], body["total"]) == ("down", "30d", 30)
    assert body["courses"][0]["changeRate"] == -16.0


async def test_source_gaps_name_each_source() -> None:
    api = FakePublicApi()

    body = await payload(api, "get_source_price_gaps")

    assert dict(api.requests[0].url.params) == {"limit": "4"}
    assert body["courses"][0]["prices"] == [
        {"source": "프리미엄회원권", "price": 300_000_000},
        {"source": "회원권 쿨거래", "price": 525_000_000},
    ]
    assert body["courses"][0]["diffRate"] == 75.0


async def test_history_starts_from_korean_date() -> None:
    api = FakePublicApi()
    client = PublicBackendClient(BASE_URL, transport=api.transport())
    async with client:
        result = await MarketLookup(
            client, clock=lambda: datetime(2026, 12, 24, 0, 30, tzinfo=KST)
        ).price_history(28, 7)

    assert dict(api.requests[0].url.params) == {"from": "2026-12-17", "interval": "DAY"}
    body = result.model_dump(by_alias=True)
    assert (body["from"], body["to"]) == ("2026-12-22", "2026-12-23")
    assert body["points"][0]["count"] == 4


@pytest.mark.parametrize(
    ("tool", "body"),
    [
        ("search_courses", {"content": [], "totalElements": 0}),
        ("get_latest_prices", []),
        ("get_price_movers", {"content": [], "totalElements": 0}),
        ("get_source_price_gaps", []),
        (
            "get_price_history",
            {"courseName": "레이크사이드", "from": "2026-12-22", "to": "2026-12-23", "points": []},
        ),
    ],
)
async def test_empty_result_is_not_an_error(tool: str, body: Any) -> None:
    result = await payload(FakePublicApi({PATHS[tool]: body}), tool)

    assert result["status"] == "empty"
    assert result["message"]


async def test_course_without_registered_info_is_empty() -> None:
    course = {**FakePublicApi().routes[f"{COURSES}/28"], "info": None}

    result = await payload(FakePublicApi({f"{COURSES}/28": course}), "get_course_info")

    assert (result["status"], result["message"], result["info"]) == (
        "empty",
        COURSE_INFO_MISSING,
        None,
    )


@pytest.mark.parametrize("tool", CALLS)
@pytest.mark.parametrize(
    ("route", "status", "retryable"),
    [
        (httpx.Response(429, json={"code": "RATE_LIMITED"}), "rate_limited", True),
        (httpx.Response(500, text="NullPointerException at com.internal"), "unavailable", True),
        (httpx.Response(401, json={"code": "UNAUTHORIZED"}), "unavailable", True),
        (httpx.ConnectError("refused by 10.0.0.7"), "unavailable", True),
        (httpx.Response(200, text="<html>front page</html>"), "unavailable", True),
        (httpx.Response(200), "unavailable", True),
        ({"unexpected": 1}, "unavailable", True),
    ],
    ids=["429", "500", "401", "connect", "html", "blank", "shape"],
)
async def test_failures_are_distinct_and_hide_internals(
    tool: str, route: Any, status: str, retryable: bool, caplog: pytest.LogCaptureFixture
) -> None:
    result = await call(FakePublicApi({PATHS[tool]: route}), tool)

    text = text_of(result)
    assert result.is_error is True
    assert result.structured_content is None
    assert (text_json(text)["status"], text_json(text)["retryable"]) == (status, retryable)
    for secret in ("internal", "8081", "/api/", "Exception", "10.0.0.7", "html"):
        assert secret not in text
    assert tool in caplog.text


@pytest.mark.parametrize("tool", ["get_latest_prices", "get_course_info", "get_price_history"])
async def test_unknown_course_is_not_found(tool: str) -> None:
    result = await call(FakePublicApi(), tool, {"course_id": 999})

    assert result.is_error is True
    assert text_json(text_of(result))["status"] == "not_found"


async def test_missing_listing_path_is_server_failure() -> None:
    result = await call(FakePublicApi({COURSES: None}), "search_courses")

    assert text_json(text_of(result))["status"] == "unavailable"


@pytest.mark.parametrize(
    ("tool", "args"),
    [
        ("search_courses", {"query": "   "}),
        ("search_courses", {"query": "가" * 51}),
        ("search_courses", {"query": "레이크", "limit": 21}),
        ("get_latest_prices", {"course_id": 0}),
        ("get_course_info", {"course_id": 10**12}),
        ("get_price_movers", {"period": "365d"}),
        ("get_source_price_gaps", {"limit": 0}),
        ("get_price_history", {"course_id": 28, "days": 8}),
    ],
)
async def test_out_of_range_arguments_never_reach_backend(tool: str, args: dict[str, Any]) -> None:
    api = FakePublicApi()

    result = await call(api, tool, args)

    assert result.is_error is True
    assert api.requests == []


async def test_unexpected_crash_does_not_leak_details() -> None:
    result = await call(
        FakePublicApi({COURSES: RuntimeError("secret http://internal-backend:8081")}),
        "search_courses",
    )

    assert result.is_error is True
    assert "secret" not in text_of(result)
    assert "8081" not in text_of(result)


async def test_long_labels_are_clipped() -> None:
    course = {**FakePublicApi().routes[COURSES]["content"][0], "name": "가" * 500}

    result = await payload(
        FakePublicApi({COURSES: {"content": [course], "totalElements": 1}}), "search_courses"
    )

    assert len(result["courses"][0]["name"]) == MAX_LABEL_CHARS + 1


def test_assistant_app_runs_without_mcp_package() -> None:
    code = (
        "import sys; sys.modules['mcp'] = None; sys.modules['mcp_types'] = None; "
        "import membershipflow_ai.api.app"
    )

    subprocess.run([sys.executable, "-c", code], check=True, timeout=60)
