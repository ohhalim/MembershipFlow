from __future__ import annotations

from typing import Any

import pytest
from langchain_core.messages import AIMessage, HumanMessage
from price_alert_fakes import FakeBackend, scripted_model, tool_call, watch_item

from membershipflow_ai.price_alert.agent import SYSTEM_PROMPT, AgentReply, PriceAlertAgent
from membershipflow_ai.price_alert.backend import BackendClient
from membershipflow_ai.price_alert.tools import AlertProposal, ToolExecutor, WatchlistChange

LAKE_SIDE = watch_item(55, 10, "레이크사이드CC")
ALERT_OFF = watch_item(56, 75, "팔공", targetPrice=None, alertYn=False)
CHANGE_TOOLS = ("ProposeDisableAlert", "ProposeRemoveWatchlist")


async def run_tools(
    backend: FakeBackend, *calls: tuple[str, dict[str, Any]]
) -> tuple[AgentReply, list[dict[str, Any]]]:
    results: list[dict[str, Any]] = []

    class Recorder(ToolExecutor):
        async def run(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
            results.append(await super().run(name, args))
            return results[-1]

    model = scripted_model(
        *[tool_call(name, args, f"c{index}") for index, (name, args) in enumerate(calls)],
        AIMessage(content="화면의 버튼을 눌러 주세요."),
    )
    async with BackendClient(
        "http://backend:8081", backend.token, transport=backend.transport()
    ) as api:
        reply = await PriceAlertAgent(model, 6).reply([HumanMessage("알림 꺼 줘")], Recorder(api))
    return reply, results


async def test_disable_alert_is_proposed_with_its_target_price() -> None:
    backend = FakeBackend(watchlist=[ALERT_OFF, LAKE_SIDE])

    reply, results = await run_tools(
        backend, ("ListMyWatchlist", {}), ("ProposeDisableAlert", {"course_id": 10})
    )

    assert reply.proposal == WatchlistChange(
        kind="DISABLE_ALERT",
        watchlist_id=55,
        course_id=10,
        course_name="레이크사이드CC",
        target_price=90_000_000,
        alert_enabled=True,
    )
    assert results[1] == {
        "proposed": True,
        "applied": False,
        "courseName": "레이크사이드CC",
        "targetPrice": 90_000_000,
        "alertEnabled": True,
    }


async def test_remove_is_proposed_even_when_alert_is_off() -> None:
    reply, _ = await run_tools(
        FakeBackend(watchlist=[LAKE_SIDE, ALERT_OFF]), ("ProposeRemoveWatchlist", {"course_id": 75})
    )

    assert reply.proposal == WatchlistChange(
        kind="REMOVE_WATCHLIST",
        watchlist_id=56,
        course_id=75,
        course_name="팔공",
        target_price=None,
        alert_enabled=False,
    )


@pytest.mark.parametrize("tool", CHANGE_TOOLS)
async def test_change_never_calls_write_api(tool: str) -> None:
    backend = FakeBackend(watchlist=[LAKE_SIDE])

    reply, _ = await run_tools(backend, (tool, {"course_id": 10}))

    assert reply.proposal is not None
    assert {request.method for request in backend.requests} == {"GET"}


@pytest.mark.parametrize("tool", CHANGE_TOOLS)
@pytest.mark.parametrize("course_id", [10, 56, 999])
async def test_course_outside_my_watchlist_is_not_proposed(tool: str, course_id: int) -> None:
    reply, results = await run_tools(
        FakeBackend(watchlist=[ALERT_OFF]), (tool, {"course_id": course_id})
    )

    assert reply.proposal is None
    assert results == [{"error": "내 관심 종목에 없는 종목입니다"}]


async def test_alert_already_off_is_reported_without_proposal() -> None:
    reply, results = await run_tools(
        FakeBackend(watchlist=[ALERT_OFF]), ("ProposeDisableAlert", {"course_id": 75})
    )

    assert reply.proposal is None
    assert results == [
        {"proposed": False, "courseName": "팔공", "reason": "이미 알림이 꺼져 있습니다"}
    ]


@pytest.mark.parametrize("tool", CHANGE_TOOLS)
async def test_change_is_not_proposed_when_watchlist_cannot_be_read(tool: str) -> None:
    backend = FakeBackend(watchlist=[LAKE_SIDE], fail_paths={"/api/v1/watchlist"})

    reply, results = await run_tools(backend, (tool, {"course_id": 10}))

    assert reply.proposal is None
    assert "조회에 실패" in results[0]["error"]


async def test_only_the_last_proposal_is_kept() -> None:
    register = ("ProposeAlert", {"course_id": 10, "target_price": 80_000_000})
    remove = ("ProposeRemoveWatchlist", {"course_id": 10})
    disable = ("ProposeDisableAlert", {"course_id": 10})

    change_last, change_results = await run_tools(
        FakeBackend(watchlist=[LAKE_SIDE]), register, disable, remove
    )
    register_last, _ = await run_tools(FakeBackend(watchlist=[LAKE_SIDE]), remove, register)

    assert isinstance(change_last.proposal, WatchlistChange)
    assert change_last.proposal.kind == "REMOVE_WATCHLIST"
    assert isinstance(register_last.proposal, AlertProposal)
    assert ["replacedProposal" in result for result in change_results] == [False, True, True]


async def test_failed_proposal_keeps_the_previous_one() -> None:
    reply, results = await run_tools(
        FakeBackend(watchlist=[LAKE_SIDE, ALERT_OFF]),
        ("ProposeRemoveWatchlist", {"course_id": 10}),
        ("ProposeDisableAlert", {"course_id": 75}),
        ("ProposeRemoveWatchlist", {"course_id": 999}),
    )

    assert isinstance(reply.proposal, WatchlistChange)
    assert reply.proposal.course_id == 10
    assert not any("replacedProposal" in result for result in results)


async def test_same_name_items_are_listed_with_membership_type() -> None:
    watchlist = [watch_item(1, 21, "뉴코리아"), watch_item(2, 22, "뉴코리아"), LAKE_SIDE]

    _, named = await run_tools(
        FakeBackend(watchlist=watchlist, membership_types={21: "MALE", 22: "FEMALE"}),
        ("ListMyWatchlist", {}),
    )
    _, unknown = await run_tools(FakeBackend(watchlist=watchlist), ("ListMyWatchlist", {}))

    assert [item.get("membershipType", "-") for item in named[0]["watchlist"]] == [
        "MALE",
        "FEMALE",
        "-",
    ]
    assert [item["courseId"] for item in unknown[0]["watchlist"]] == [21, 22, 10]


def test_prompt_allows_removal_proposal_and_keeps_payment_out_of_scope() -> None:
    refused = next(line for line in SYSTEM_PROMPT.splitlines() if "범위 밖" in line)

    assert "관심 종목 삭제" not in refused
    assert all(word in refused for word in ("결제", "구독 해지", "탈퇴"))
