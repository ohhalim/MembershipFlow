from __future__ import annotations

import asyncio
import json
import logging
from collections.abc import Iterator
from datetime import datetime
from pathlib import Path
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient
from gemini_fakes import (
    FakeGemini,
    call_part,
    fake_gemini,
    gemini_answer,
    gemini_error,
    quota_error,
    slow_answer,
    text_part,
)
from langchain_core.callbacks import AsyncCallbackManagerForLLMRun
from langchain_core.language_models import BaseChatModel
from langchain_core.messages import AIMessage, BaseMessage
from langchain_core.outputs import ChatGeneration, ChatResult
from price_alert_fakes import (
    FakeBackend,
    lake_side_script,
    scripted_model,
    tool_call,
    watch_item,
)

from membershipflow_ai.api.app import create_app
from membershipflow_ai.config.settings import Settings
from membershipflow_ai.price_alert import agent as agent_module
from membershipflow_ai.price_alert import usage as usage_module
from membershipflow_ai.price_alert.agent import EMPTY_REPLY_TEXT, STEP_LIMIT_TEXT

CHAT = {"messages": [{"role": "user", "content": "레이크사이드 1억 아래면 알려줘"}]}
RECORD_KEYS = {
    "event",
    "time",
    "outcome",
    "steps",
    "model",
    "fallback_used",
    "llm_calls",
    "llm_calls_by_model",
    "llm_quota_errors",
    "llm_timeout_errors",
    "llm_other_errors",
    "llm_errors",
    "input_tokens",
    "output_tokens",
    "total_ms",
    "llm_ms",
    "tool_ms",
    "tool_errors",
    "tools",
    "proposal",
}


@pytest.fixture
def log_file(tmp_path: Path) -> Iterator[Path]:
    yield tmp_path / "agent.json"
    usage_module.configure_usage_log(None)


def records(log_file: Path) -> list[dict[str, Any]]:
    return [json.loads(line) for line in log_file.read_text(encoding="utf-8").splitlines()]


def chat_app(log_file: Path, backend: FakeBackend, model: Any = None, **overrides: Any) -> Any:
    values: dict[str, Any] = {"gemini_api_key": "", **overrides}
    settings = Settings(
        _env_file=None,
        spring_base_url="http://backend:8081",
        agent_usage_log_file=log_file,
        **values,
    )
    return create_app(settings, model=model, backend_transport=backend.transport())


def chat(
    log_file: Path,
    model: Any = None,
    *,
    backend: FakeBackend | None = None,
    token: str | None = "token-1",
    **overrides: Any,
) -> tuple[httpx.Response, dict[str, Any]]:
    client = TestClient(chat_app(log_file, backend or FakeBackend(), model, **overrides))
    if token is not None:
        client.cookies.set("access_token", token)
    response = client.post("/agent/chat", json=CHAT)
    [record] = records(log_file)
    return response, record


def gemini_chat(
    log_file: Path,
    gemini: FakeGemini,
    monkeypatch: pytest.MonkeyPatch,
    backend: FakeBackend | None = None,
) -> tuple[httpx.Response, dict[str, Any]]:
    monkeypatch.setenv("GOOGLE_GEMINI_BASE_URL", gemini.url)
    return chat(
        log_file,
        backend=backend,
        gemini_api_key="secret-gemini-key",
        agent_llm_model="primary",
        AI_LLM_FALLBACK_MODELS=["backup"],
    )


def test_gemini_answer_is_logged_with_tokens_model_and_tool_times(
    log_file: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    script = [
        gemini_answer(call_part("FindCourse", query="레이크"), tokens=(100, 10, 5)),
        gemini_answer(
            call_part("ProposeAlert", course_id=10, target_price=100_000_000), tokens=(200, 20, 0)
        ),
        gemini_answer(text_part("등록 버튼을 눌러 주세요."), tokens=(300, 30, 0), version="served"),
    ]
    with fake_gemini(primary=script) as gemini:
        response, record = gemini_chat(log_file, gemini, monkeypatch)

    assert response.status_code == 200
    assert set(record) == RECORD_KEYS
    assert record["event"] == "agent_chat"
    assert datetime.fromisoformat(record["time"]).utcoffset() is not None
    assert record["outcome"] == "ok"
    assert record["steps"] == 3
    assert record["model"] == "served"
    assert record["fallback_used"] is False
    assert record["llm_calls"] == 3
    assert record["llm_calls_by_model"] == {"primary": 3}
    assert record["llm_errors"] == []
    assert record["input_tokens"] == 600
    assert record["output_tokens"] == 65
    assert [(tool["name"], tool["ok"]) for tool in record["tools"]] == [
        ("FindCourse", True),
        ("ProposeAlert", True),
    ]
    assert record["tool_errors"] == 0
    assert record["proposal"] is True
    assert 0 < record["llm_ms"] <= record["total_ms"]
    assert record["tool_ms"] <= record["total_ms"]


@pytest.mark.parametrize("tool", ["ProposeDisableAlert", "ProposeRemoveWatchlist"])
def test_change_card_is_logged_as_proposal(log_file: Path, tool: str) -> None:
    model = scripted_model(
        tool_call(tool, {"course_id": 10}, "c1"), AIMessage(content="버튼을 눌러 주세요.")
    )
    backend = FakeBackend(watchlist=[watch_item(55, 10, "레이크사이드CC")])

    response, record = chat(log_file, model, backend=backend)

    assert response.json()["change"]["watchlistId"] == 55
    assert record["proposal"] is True
    assert [call["name"] for call in record["tools"]] == [tool]


def test_quota_failure_answered_by_fallback_is_visible(
    log_file: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    primary = [
        gemini_answer(call_part("FindCourse", query="레이크")),
        quota_error("GenerateRequestsPerDayPerProjectPerModel-FreeTier"),
    ]
    backup = [gemini_answer(text_part("레이크사이드CC입니다."), version="backup-001")]
    with fake_gemini(primary=primary, backup=backup) as gemini:
        response, record = gemini_chat(log_file, gemini, monkeypatch)

    assert response.status_code == 200
    assert gemini.requested == {"primary": 2, "backup": 1}
    assert record["outcome"] == "ok"
    assert record["steps"] == 2
    assert record["model"] == "backup-001"
    assert record["fallback_used"] is True
    assert record["llm_calls"] == 3
    assert record["llm_calls_by_model"] == {"primary": 2, "backup": 1}
    assert record["llm_quota_errors"] == 1
    assert record["llm_errors"] == [
        {
            "model": "primary",
            "kind": "quota",
            "type": "GoogleRateLimitError",
            "status": 429,
            "quota_period": "day",
        }
    ]
    assert record["input_tokens"] == 200


def test_every_model_failing_is_named_after_the_primary_failure(
    log_file: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    primary = [quota_error("GenerateRequestsPerMinutePerProjectPerModel-FreeTier")]
    backup = [gemini_error(503, "UNAVAILABLE")]
    with fake_gemini(primary=primary, backup=backup) as gemini:
        response, record = gemini_chat(log_file, gemini, monkeypatch)

    assert response.status_code == 503
    assert record["outcome"] == "llm_quota"
    assert record["steps"] == 1
    assert record["model"] is None
    assert record["fallback_used"] is False
    assert record["llm_calls"] == 2
    assert (record["llm_quota_errors"], record["llm_other_errors"]) == (1, 1)
    assert [
        (error["model"], error["kind"], error["status"], error["quota_period"])
        for error in record["llm_errors"]
    ] == [("primary", "quota", 429, "minute"), ("backup", "error", 503, None)]
    assert record["input_tokens"] is None
    assert record["output_tokens"] is None


def test_client_and_server_timeouts_are_timeouts(
    log_file: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(agent_module, "AGENT_LLM_TIMEOUT_SECONDS", 0.2)
    with fake_gemini(
        primary=[slow_answer(0.5)], backup=[gemini_error(504, "DEADLINE_EXCEEDED")]
    ) as gemini:
        response, record = gemini_chat(log_file, gemini, monkeypatch)

    assert response.status_code == 503
    assert record["outcome"] == "llm_timeout"
    assert record["llm_timeout_errors"] == 2
    assert [error["status"] for error in record["llm_errors"]] == [None, 504]
    assert record["llm_ms"] >= 200


def test_other_gemini_failure_is_llm_error(log_file: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    with fake_gemini(
        primary=[gemini_error(400, "INVALID_ARGUMENT")], backup=[gemini_error(503, "UNAVAILABLE")]
    ) as gemini:
        response, record = gemini_chat(log_file, gemini, monkeypatch)

    assert response.status_code == 503
    assert record["outcome"] == "llm_error"
    assert [error["status"] for error in record["llm_errors"]] == [400, 503]


def test_missing_token_counts_are_null_not_zero(
    log_file: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    script = [
        gemini_answer(call_part("FindCourse", query="레이크"), tokens=(100, 10, 5)),
        gemini_answer(text_part("답"), tokens=None),
    ]
    with fake_gemini(primary=script) as gemini:
        _, record = gemini_chat(log_file, gemini, monkeypatch)

    assert record["outcome"] == "ok"
    assert record["input_tokens"] is None
    assert record["output_tokens"] is None


def test_step_limit_and_empty_reply_have_their_own_outcome(log_file: Path) -> None:
    looping = scripted_model(*[tool_call("FindCourse", {"query": "레이크"}, "c")] * 2)
    client = TestClient(chat_app(log_file, FakeBackend(), looping, agent_max_steps=2))
    client.cookies.set("access_token", "token-1")
    limited = client.post("/agent/chat", json=CHAT).json()
    client = TestClient(chat_app(log_file, FakeBackend(), scripted_model(AIMessage(content=""))))
    client.cookies.set("access_token", "token-1")
    empty = client.post("/agent/chat", json=CHAT).json()

    assert (limited["reply"], empty["reply"]) == (STEP_LIMIT_TEXT, EMPTY_REPLY_TEXT)
    assert [(record["outcome"], record["steps"]) for record in records(log_file)] == [
        ("step_limit", 2),
        ("empty_reply", 1),
    ]


@pytest.mark.parametrize(
    ("backend", "token", "status", "outcome"),
    [
        (FakeBackend(), None, 401, "unauthorized"),
        (FakeBackend(), "expired", 401, "unauthorized"),
        (FakeBackend(fail_paths={"/api/v1/auth/me"}), "token-1", 503, "backend_unavailable"),
    ],
)
def test_requests_stopped_before_the_model(
    log_file: Path, backend: FakeBackend, token: str | None, status: int, outcome: str
) -> None:
    response, record = chat(log_file, lake_side_script(), backend=backend, token=token)

    assert response.status_code == status
    assert record["outcome"] == outcome
    assert (record["steps"], record["llm_calls"], record["llm_ms"]) == (0, 0, 0)
    assert record["model"] is None
    assert record["input_tokens"] is None


def test_login_expiring_during_a_tool_call_is_unauthorized(log_file: Path) -> None:
    class ExpiringBackend(FakeBackend):
        def _handle(self, request: httpx.Request) -> httpx.Response:
            if request.url.path == "/api/v1/courses":
                return httpx.Response(401)
            return super()._handle(request)

    response, record = chat(log_file, lake_side_script(), backend=ExpiringBackend())

    assert response.status_code == 401
    assert record["outcome"] == "unauthorized"
    assert record["llm_calls"] == 1
    assert [(tool["name"], tool["ok"]) for tool in record["tools"]] == [("FindCourse", False)]


def test_backend_failure_in_a_tool_is_a_tool_error_on_an_ok_request(log_file: Path) -> None:
    model = scripted_model(
        tool_call("ListMyWatchlist", {}, "c1"), AIMessage(content="지금은 조회할 수 없습니다.")
    )
    response, record = chat(log_file, model, backend=FakeBackend(fail_paths={"/api/v1/watchlist"}))

    assert response.status_code == 200
    assert record["outcome"] == "ok"
    assert record["tool_errors"] == 1
    assert record["tools"][0]["ok"] is False


def test_daily_limit_and_missing_key_have_their_own_outcome(log_file: Path) -> None:
    reply = AIMessage(content="무엇을 도와드릴까요?")
    client = TestClient(
        chat_app(log_file, FakeBackend(), scripted_model(reply), agent_daily_limit=1)
    )
    client.cookies.set("access_token", "token-1")
    statuses = [client.post("/agent/chat", json=CHAT).status_code for _ in range(2)]
    client = TestClient(chat_app(log_file, FakeBackend()))
    client.cookies.set("access_token", "token-1")
    statuses.append(client.post("/agent/chat", json=CHAT).status_code)

    assert statuses == [200, 429, 503]
    assert [record["outcome"] for record in records(log_file)] == [
        "ok",
        "daily_limit",
        "not_configured",
    ]


def test_failure_outside_the_model_is_internal_error(log_file: Path) -> None:
    class BrokenBackend(FakeBackend):
        def _handle(self, request: httpx.Request) -> httpx.Response:
            if request.url.path == "/api/v1/courses":
                return httpx.Response(200, content=b"not json")
            return super()._handle(request)

    response, record = chat(log_file, lake_side_script(), backend=BrokenBackend())

    assert response.status_code == 503
    assert record["outcome"] == "internal_error"


def test_log_line_has_no_conversation_member_token_or_error_text(
    log_file: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    leak = "https://generativelanguage.example/v1?key=secret-gemini-key"
    primary = [
        gemini_answer(call_part("FindCourse", query="비밀검색어")),
        gemini_answer(call_part("비밀도구", value="비밀인자")),
        gemini_error(429, "RESOURCE_EXHAUSTED", message=f"quota exceeded {leak}"),
    ]
    backup = [gemini_answer(text_part("비밀답변"))]
    with fake_gemini(primary=primary, backup=backup) as gemini:
        response, record = gemini_chat(log_file, gemini, monkeypatch)

    assert response.json()["reply"] == "비밀답변"
    line = log_file.read_text(encoding="utf-8")
    for secret in (
        "비밀",
        "레이크사이드",
        "1억",
        "회원",
        "m@test.com",
        "token-1",
        "secret",
        "http",
    ):
        assert secret not in line
    assert [tool["name"] for tool in record["tools"]] == ["FindCourse", "unknown"]
    assert set(record) == RECORD_KEYS
    assert line.strip() in capsys.readouterr().err.splitlines()


@pytest.mark.parametrize("broken", ["record", "write"])
def test_reply_is_sent_even_if_usage_logging_fails(
    log_file: Path,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
    broken: str,
) -> None:
    def fail(*args: Any, **kwargs: Any) -> Any:
        raise OSError("disk full /secret/path")

    app = chat_app(log_file, FakeBackend(), lake_side_script())
    if broken == "record":
        monkeypatch.setattr(usage_module.ChatUsage, "record", fail)
    else:
        monkeypatch.setattr(usage_module.usage_logger, "info", fail)
    client = TestClient(app)
    client.cookies.set("access_token", "token-1")
    response = client.post("/agent/chat", json=CHAT)

    assert response.status_code == 200
    assert response.json()["proposal"]["courseId"] == 10
    assert "agent usage log failed error=OSError" in caplog.text
    assert "/secret/path" not in caplog.text


def test_unwritable_log_file_does_not_stop_startup(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    app = chat_app(tmp_path / "missing" / "agent.json", FakeBackend(), lake_side_script())
    client = TestClient(app)
    client.cookies.set("access_token", "token-1")

    assert client.post("/agent/chat", json=CHAT).status_code == 200
    assert "agent usage log file unavailable error=FileNotFoundError" in caplog.text


def test_blank_log_file_setting_means_no_file() -> None:
    assert Settings(_env_file=None, agent_usage_log_file="").agent_usage_log_file is None


def test_cancelled_request_is_logged(log_file: Path) -> None:
    class WaitingModel(BaseChatModel):
        model: str = "waiting"

        @property
        def _llm_type(self) -> str:
            return "waiting"

        def _generate(self, *args: Any, **kwargs: Any) -> ChatResult:
            raise NotImplementedError

        async def _agenerate(self, *args: Any, **kwargs: Any) -> ChatResult:
            started.set()
            await asyncio.sleep(60)
            raise AssertionError

    started = asyncio.Event()

    async def cancel() -> None:
        app = chat_app(log_file, FakeBackend(), WaitingModel())
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://agent") as client:
            headers = {"Authorization": "Bearer token-1"}
            task = asyncio.create_task(client.post("/agent/chat", json=CHAT, headers=headers))
            await asyncio.wait_for(started.wait(), 5)
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task

    asyncio.run(cancel())
    [record] = records(log_file)

    assert record["outcome"] == "cancelled"
    assert (record["steps"], record["llm_calls"]) == (1, 1)


class NumberedModel(BaseChatModel):
    @property
    def _llm_type(self) -> str:
        return "numbered"

    def _generate(self, *args: Any, **kwargs: Any) -> ChatResult:
        raise NotImplementedError

    async def _agenerate(
        self,
        messages: list[BaseMessage],
        stop: list[str] | None = None,
        run_manager: AsyncCallbackManagerForLLMRun | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        number = int(str(next(message.content for message in messages if message.type == "human")))
        done = sum(message.type == "tool" for message in messages)
        await asyncio.sleep(0.01 * (number % 3 + 1))
        answer = (
            AIMessage(content="끝")
            if done >= number
            else tool_call("FindCourse" if number % 2 else "ListMyWatchlist", {"query": "레"}, "c")
        )
        answer.usage_metadata = {
            "input_tokens": number * 1000,
            "output_tokens": number,
            "total_tokens": number * 1001,
        }
        answer.response_metadata = {"model_name": f"model-{number}"}
        return ChatResult(generations=[ChatGeneration(message=answer)])


async def test_concurrent_requests_do_not_mix(log_file: Path) -> None:
    app = chat_app(log_file, FakeBackend(), NumberedModel(), agent_max_steps=20)
    numbers = range(1, 13)
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://agent",
        headers={"Authorization": "Bearer token-1"},
    ) as client:
        responses = await asyncio.gather(
            *[
                client.post(
                    "/agent/chat", json={"messages": [{"role": "user", "content": str(number)}]}
                )
                for number in numbers
            ]
        )

    assert {response.status_code for response in responses} == {200}
    logged = {record["model"]: record for record in records(log_file)}
    assert len(records(log_file)) == len(logged) == len(numbers)
    for number in numbers:
        record = logged[f"model-{number}"]
        tool = "FindCourse" if number % 2 else "ListMyWatchlist"
        assert record["steps"] == record["llm_calls"] == number + 1
        assert record["input_tokens"] == number * 1000 * (number + 1)
        assert record["output_tokens"] == number * (number + 1)
        assert [item["name"] for item in record["tools"]] == [tool] * number


def test_existing_chat_log_line_is_kept(log_file: Path, caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level(logging.INFO, logger="membershipflow_ai.api.app")

    chat(log_file, lake_side_script())

    assert "agent chat member=7 steps=4 tools=FindCourse" in caplog.text
    assert "agent_chat" not in caplog.text
