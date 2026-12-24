from __future__ import annotations

import httpx
import pytest
from price_alert_fakes import FakeBackend

from membershipflow_ai.price_alert.backend import (
    BackendClient,
    BackendNotFound,
    BackendRateLimited,
    BackendUnauthorized,
    BackendUnavailable,
)
from membershipflow_ai.price_alert.tools import ToolExecutor


def client(backend: FakeBackend, token: str = "token-1") -> BackendClient:
    return BackendClient("http://backend:8081/", token, transport=backend.transport())


async def test_forwards_user_token_as_bearer() -> None:
    backend = FakeBackend()
    async with client(backend) as api:
        member = await api.me()

    assert member.id == 7
    assert backend.requests[0].headers["Authorization"] == "Bearer token-1"
    assert str(backend.requests[0].url) == "http://backend:8081/api/v1/auth/me"


async def test_unauthorized_token_raises_unauthorized() -> None:
    async with client(FakeBackend(), token="expired") as api:
        with pytest.raises(BackendUnauthorized):
            await api.me()


async def test_server_error_and_missing_course_are_distinguished() -> None:
    backend = FakeBackend(fail_paths={"/api/v1/watchlist"})
    async with client(backend) as api:
        with pytest.raises(BackendUnavailable):
            await api.watchlist()
        with pytest.raises(BackendNotFound):
            await api.course(999)


async def test_connection_failure_raises_unavailable() -> None:
    def refuse(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("refused", request=request)

    api = BackendClient("http://backend:8081", "token-1", transport=httpx.MockTransport(refuse))
    async with api:
        with pytest.raises(BackendUnavailable):
            await api.me()


@pytest.mark.parametrize(("subscriber", "expected"), [(False, False), (True, True)])
async def test_subscription_status_handles_empty_body(subscriber: bool, expected: bool) -> None:
    async with client(FakeBackend(subscriber=subscriber)) as api:
        assert await api.is_subscriber() is expected


async def test_search_reads_page_content() -> None:
    backend = FakeBackend()
    async with client(backend) as api:
        courses = await api.search_courses("레이크")

    assert [course["id"] for course in courses] == [10]
    assert backend.requests[0].url.params["size"] == "5"


async def test_client_without_token_sends_no_authorization_header() -> None:
    requests: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(200, json=[])

    async with BackendClient(
        "http://backend:8081", None, transport=httpx.MockTransport(respond)
    ) as api:
        assert await api.latest_prices(10) == []

    assert "Authorization" not in requests[0].headers


async def test_rate_limit_is_distinct_but_assistant_answer_is_unchanged() -> None:
    def tool_transport(status: int) -> httpx.MockTransport:
        return httpx.MockTransport(lambda _: httpx.Response(status))

    async with BackendClient("http://backend:8081", "t", transport=tool_transport(429)) as api:
        with pytest.raises(BackendRateLimited):
            await api.latest_prices(10)
        limited = await ToolExecutor(api).run("GetLatestPrices", {"course_id": 10})
    async with BackendClient("http://backend:8081", "t", transport=tool_transport(500)) as api:
        failed = await ToolExecutor(api).run("GetLatestPrices", {"course_id": 10})

    assert "error" in limited
    assert limited == failed
