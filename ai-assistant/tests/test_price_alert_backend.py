from __future__ import annotations

import httpx
import pytest
from price_alert_fakes import FakeBackend

from membershipflow_ai.price_alert.backend import (
    BackendClient,
    BackendNotFound,
    BackendUnauthorized,
    BackendUnavailable,
)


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
