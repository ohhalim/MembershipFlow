from __future__ import annotations

import logging
from datetime import datetime, timedelta
from typing import Any

import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage
from price_alert_fakes import (
    FakeBackend,
    lake_side_script,
    scripted_model,
    tool_call,
    watch_item,
)

from membershipflow_ai.api.app import create_app
from membershipflow_ai.config.settings import Settings
from membershipflow_ai.price_alert.rate_limit import KST, DailyLimiter

CHAT = {"messages": [{"role": "user", "content": "레이크사이드 1억 아래면 알려줘"}]}


def settings(**overrides: Any) -> Settings:
    return Settings(
        _env_file=None,
        gemini_api_key="",
        spring_base_url="http://backend:8081",
        **overrides,
    )


def make_client(
    backend: FakeBackend, model: Any = None, token: str | None = "token-1", **overrides: Any
) -> TestClient:
    app = create_app(
        settings(**overrides),
        model=model if model is not None else lake_side_script(),
        backend_transport=backend.transport(),
    )
    client = TestClient(app)
    if token is not None:
        client.cookies.set("access_token", token)
    return client


def test_chat_returns_reply_and_camel_case_proposal() -> None:
    backend = FakeBackend()
    response = make_client(backend).post("/agent/chat", json=CHAT)

    assert response.status_code == 200
    body = response.json()
    assert "등록 버튼" in body["reply"]
    assert body["proposal"] == {
        "courseId": 10,
        "courseName": "레이크사이드CC",
        "targetPrice": 100_000_000,
        "currentPrice": 120_000_000,
        "watchlistId": None,
        "subscriber": False,
        "membershipType": "REGULAR",
    }
    assert body["change"] is None
    assert body["remaining"] == 29
    assert {request.headers["Authorization"] for request in backend.requests} == {"Bearer token-1"}


@pytest.mark.parametrize(
    ("tool", "kind"),
    [("ProposeDisableAlert", "DISABLE_ALERT"), ("ProposeRemoveWatchlist", "REMOVE_WATCHLIST")],
)
def test_change_is_returned_apart_from_proposal(tool: str, kind: str) -> None:
    backend = FakeBackend(watchlist=[watch_item(55, 10, "레이크사이드CC")])
    model = scripted_model(
        tool_call(tool, {"course_id": 10}, "c1"), AIMessage(content="버튼을 눌러 주세요.")
    )

    body = make_client(backend, model=model).post("/agent/chat", json=CHAT).json()

    assert body["proposal"] is None
    assert body["change"] == {
        "kind": kind,
        "watchlistId": 55,
        "courseId": 10,
        "courseName": "레이크사이드CC",
        "targetPrice": 90_000_000,
        "alertEnabled": True,
        "membershipType": "REGULAR",
    }


def test_bearer_header_is_accepted() -> None:
    response = make_client(FakeBackend(), token=None).post(
        "/agent/chat", json=CHAT, headers={"Authorization": "Bearer token-1"}
    )

    assert response.status_code == 200


def test_missing_token_is_401_without_backend_call() -> None:
    backend = FakeBackend()
    response = make_client(backend, token=None).post("/agent/chat", json=CHAT)

    assert response.status_code == 401
    assert backend.requests == []


def test_expired_token_is_401() -> None:
    response = make_client(FakeBackend(), token="expired").post("/agent/chat", json=CHAT)

    assert response.status_code == 401


def test_daily_limit_returns_429() -> None:
    backend = FakeBackend()
    reply = AIMessage(content="무엇을 도와드릴까요?")
    client = make_client(backend, model=scripted_model(reply, reply, reply), agent_daily_limit=2)

    statuses = [client.post("/agent/chat", json=CHAT).status_code for _ in range(3)]

    assert statuses == [200, 200, 429]


def test_conversation_must_end_with_user_message() -> None:
    body = {
        "messages": [{"role": "user", "content": "안녕"}, {"role": "assistant", "content": "네"}]
    }
    response = make_client(FakeBackend()).post("/agent/chat", json=body)

    assert response.status_code == 422


def test_without_gemini_key_chat_is_503_and_health_is_up() -> None:
    client = TestClient(create_app(settings(), backend_transport=FakeBackend().transport()))
    client.cookies.set("access_token", "token-1")

    assert client.get("/agent/health").json() == {"status": "UP"}
    response = client.post("/agent/chat", json=CHAT)
    assert response.status_code == 503


def test_model_failure_is_503_and_does_not_use_daily_quota() -> None:
    class BrokenModel:
        async def ainvoke(self, *args: Any, **kwargs: Any) -> Any:
            raise RuntimeError("gemini rate limited")

    client = make_client(FakeBackend(), model=BrokenModel(), agent_daily_limit=1)

    statuses = [client.post("/agent/chat", json=CHAT).status_code for _ in range(3)]

    assert statuses == [503, 503, 503]


def test_limiter_resets_on_new_kst_day() -> None:
    now = [datetime(2026, 12, 21, 23, 59, tzinfo=KST)]
    limiter = DailyLimiter(1, clock=lambda: now[0])

    assert limiter.try_acquire(7) is True
    assert limiter.try_acquire(7) is False
    assert limiter.try_acquire(8) is True
    now[0] += timedelta(minutes=2)
    assert limiter.remaining(7) == 1
    assert limiter.try_acquire(7) is True


def test_chat_log_has_member_and_steps_but_not_message(caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level(logging.INFO, logger="membershipflow_ai.api.app")

    make_client(FakeBackend()).post("/agent/chat", json=CHAT)

    assert (
        "agent chat member=7 steps=4 tools=FindCourse,GetLatestPrices,ProposeAlert" in caplog.text
    )
    assert "레이크사이드 1억" not in caplog.text
