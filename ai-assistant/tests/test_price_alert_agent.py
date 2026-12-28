from __future__ import annotations

from typing import Any

import httpx
from langchain_core.messages import AIMessage, HumanMessage
from langchain_core.runnables import RunnableBinding, RunnableWithFallbacks
from price_alert_fakes import (
    FakeBackend,
    lake_side_script,
    scripted_model,
    tool_call,
    tool_results,
)

from membershipflow_ai.price_alert.agent import STEP_LIMIT_TEXT, PriceAlertAgent, build_tool_model
from membershipflow_ai.price_alert.backend import BackendClient
from membershipflow_ai.price_alert.tools import (
    NEEDS_CHECK_NOTICE,
    TOOL_SCHEMAS,
    ToolExecutor,
    tool_name,
)


class RecordingModel:
    def __init__(self, inner: Any) -> None:
        self.inner = inner
        self.inputs: list[list[Any]] = []

    async def ainvoke(self, messages: list[Any], *args: Any, **kwargs: Any) -> Any:
        self.inputs.append(list(messages))
        return await self.inner.ainvoke(messages)


def backend_client(backend: FakeBackend) -> BackendClient:
    return BackendClient("http://backend:8081", backend.token, transport=backend.transport())


def test_tool_names_match_dispatch_names() -> None:
    assert [tool_name(schema) for schema in TOOL_SCHEMAS] == [
        "FindCourse",
        "GetLatestPrices",
        "GetCourseInfo",
        "ListMyWatchlist",
        "ProposeAlert",
        "ProposeDisableAlert",
        "ProposeRemoveWatchlist",
    ]


async def test_find_price_and_propose_alert_flow() -> None:
    model = RecordingModel(lake_side_script())
    backend = FakeBackend(subscriber=False)
    async with backend_client(backend) as api:
        reply = await PriceAlertAgent(model, max_steps=6).reply(
            [HumanMessage("레이크사이드 1억 아래면 알려줘")], ToolExecutor(api)
        )

    assert reply.tools == ("FindCourse", "GetLatestPrices", "ProposeAlert")
    assert reply.steps == 4
    assert "등록 버튼" in reply.text
    assert reply.proposal is not None
    assert reply.proposal.course_id == 10
    assert reply.proposal.course_name == "레이크사이드CC"
    assert reply.proposal.target_price == 100_000_000
    assert reply.proposal.current_price == 120_000_000
    assert reply.proposal.watchlist_id is None
    assert reply.proposal.subscriber is False

    results = tool_results(model.inputs[-1])
    assert results[0]["courses"][0]["name"] == "레이크사이드CC"
    assert [price["source"] for price in results[1]["prices"]] == ["동부회원권", "에이스회원권"]
    assert results[1]["lowest"] == {"source": "동부회원권", "price": 120_000_000}
    assert results[2]["alreadyBelowTarget"] is False
    assert results[2]["saved"] is False
    assert results[2]["subscriber"] is False


async def test_proposal_points_to_existing_watchlist_item() -> None:
    backend = FakeBackend(
        subscriber=True,
        watchlist=[
            {
                "id": 55,
                "courseId": 10,
                "courseName": "레이크사이드CC",
                "targetPrice": 90_000_000,
                "alertYn": True,
                "latestPrice": 120_000_000,
            }
        ],
    )
    async with backend_client(backend) as api:
        reply = await PriceAlertAgent(lake_side_script(130_000_000), 6).reply(
            [HumanMessage("레이크사이드 1억3천 이하로 바꿔줘")], ToolExecutor(api)
        )

    assert reply.proposal is not None
    assert reply.proposal.watchlist_id == 55
    assert reply.proposal.subscriber is True


async def test_agent_never_calls_write_api() -> None:
    backend = FakeBackend()
    async with backend_client(backend) as api:
        await PriceAlertAgent(lake_side_script(), 6).reply(
            [HumanMessage("레이크사이드 1억 아래면 알려줘")], ToolExecutor(api)
        )

    assert {request.method for request in backend.requests} == {"GET"}


async def test_invalid_proposals_return_errors_without_proposal() -> None:
    model = RecordingModel(
        scripted_model(
            tool_call("ProposeAlert", {"course_id": 999, "target_price": 100_000_000}, "c1"),
            tool_call("ProposeAlert", {"course_id": 10, "target_price": 0}, "c2"),
            tool_call("ProposeAlert", {"course_id": 10}, "c3"),
            tool_call("DeleteWatchlist", {"id": 1}, "c4"),
            AIMessage(content="종목을 다시 알려 주세요."),
        )
    )
    async with backend_client(FakeBackend()) as api:
        reply = await PriceAlertAgent(model, 6).reply(
            [HumanMessage("알림 걸어줘")], ToolExecutor(api)
        )

    assert reply.proposal is None
    errors = [result["error"] for result in tool_results(model.inputs[-1])]
    assert errors == [
        "해당 종목을 찾을 수 없습니다",
        "목표가는 0원보다 크고 1,000억 원 이하여야 합니다",
        "도구 인자가 올바르지 않습니다",
        "알 수 없는 도구입니다: DeleteWatchlist",
    ]


async def test_backend_failure_is_reported_to_model() -> None:
    model = RecordingModel(
        scripted_model(
            tool_call("ListMyWatchlist", {}, "c1"),
            AIMessage(content="지금은 조회할 수 없습니다."),
        )
    )
    async with backend_client(FakeBackend(fail_paths={"/api/v1/watchlist"})) as api:
        reply = await PriceAlertAgent(model, 6).reply(
            [HumanMessage("내 알림 보여줘")], ToolExecutor(api)
        )

    assert reply.text == "지금은 조회할 수 없습니다."
    assert "시세 서버 조회에 실패" in tool_results(model.inputs[-1])[0]["error"]


async def test_lowest_price_ignores_stale_and_empty_prices() -> None:
    def respond(request: httpx.Request) -> httpx.Response:
        rows = {
            "1": [
                {"sourceName": "오래된 곳", "price": 1, "fresh": False},
                {"sourceName": "빈 곳", "price": None, "fresh": True},
                {"sourceName": "비싼 곳", "price": 30, "fresh": True},
                {"sourceName": "싼 곳", "price": 20, "fresh": True},
            ],
            "2": [],
        }
        return httpx.Response(200, json=rows[request.url.path.split("/")[4]])

    async with BackendClient("http://backend", "t", transport=httpx.MockTransport(respond)) as api:
        executor = ToolExecutor(api)
        found = await executor.run("GetLatestPrices", {"course_id": 1})
        empty = await executor.run("GetLatestPrices", {"course_id": 2})

    assert found["lowest"] == {"source": "싼 곳", "price": 20}
    assert len(found["prices"]) == 4
    assert empty == {"lowest": None, "prices": []}


async def test_lowest_price_skips_price_that_needs_check() -> None:
    def respond(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json=[
                {"sourceName": "크게 낮은 곳", "price": 30, "fresh": True, "needsCheck": True},
                {"sourceName": "싼 곳", "price": 49, "fresh": True, "needsCheck": False},
                {"sourceName": "비싼 곳", "price": 52, "fresh": True, "needsCheck": False},
            ],
        )

    async with BackendClient("http://backend", "t", transport=httpx.MockTransport(respond)) as api:
        found = await ToolExecutor(api).run("GetLatestPrices", {"course_id": 1})

    assert found["lowest"] == {"source": "싼 곳", "price": 49}
    assert found["notice"] == NEEDS_CHECK_NOTICE
    assert [price.get("needsCheck") for price in found["prices"]] == [True, None, None]


async def test_split_text_blocks_are_joined_without_line_breaks() -> None:
    blocks = [
        {"type": "text", "text": "현재가는 1억 2,0"},
        {"type": "text", "text": "00만 원입니다.\n등록 버튼을 눌러 주세요."},
    ]
    async with backend_client(FakeBackend()) as api:
        reply = await PriceAlertAgent(scripted_model(AIMessage(content=blocks)), 6).reply(
            [HumanMessage("레이크사이드 얼마야")], ToolExecutor(api)
        )

    assert reply.text == "현재가는 1억 2,000만 원입니다.\n등록 버튼을 눌러 주세요."


async def test_stops_after_max_steps() -> None:
    model = scripted_model(
        *[tool_call("FindCourse", {"query": "레이크"}, f"c{i}") for i in range(5)]
    )
    async with backend_client(FakeBackend()) as api:
        reply = await PriceAlertAgent(model, max_steps=3).reply(
            [HumanMessage("레이크")], ToolExecutor(api)
        )

    assert reply.text == STEP_LIMIT_TEXT
    assert reply.steps == 3
    assert reply.tools == ("FindCourse",) * 3


def test_gemini_client_fails_over_without_retrying() -> None:
    model = build_tool_model(
        "test-key", "gemini-3.7-flash", ["gemini-3.7-flash", "gemini-2.5-flash"]
    )

    assert isinstance(model, RunnableWithFallbacks)
    clients = [model.runnable, *model.fallbacks]
    bound = [client.bound for client in clients if isinstance(client, RunnableBinding)]
    assert [client.model for client in bound] == ["gemini-3.7-flash", "gemini-2.5-flash"]
    assert {client.max_retries for client in bound} == {0}
    assert build_tool_model("", "gemini-3.7-flash") is None
