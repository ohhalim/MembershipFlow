from __future__ import annotations

from dataclasses import dataclass
from types import TracebackType
from typing import Any

import httpx


class BackendUnauthorized(Exception):
    pass


class BackendNotFound(Exception):
    pass


class BackendUnavailable(Exception):
    pass


class BackendRateLimited(BackendUnavailable):
    pass


@dataclass(frozen=True)
class Member:
    id: int
    name: str


class BackendClient:
    def __init__(
        self,
        base_url: str,
        access_token: str | None,
        *,
        timeout: float = 5.0,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        headers = {} if access_token is None else {"Authorization": f"Bearer {access_token}"}
        self._client = httpx.AsyncClient(
            base_url=base_url.rstrip("/"),
            headers=headers,
            timeout=timeout,
            transport=transport,
        )

    async def __aenter__(self) -> BackendClient:
        return self

    async def __aexit__(
        self,
        exc_type: type[BaseException] | None,
        exc: BaseException | None,
        tb: TracebackType | None,
    ) -> None:
        await self._client.aclose()

    async def me(self) -> Member:
        body = await self._get("/api/v1/auth/me")
        return Member(id=int(body["id"]), name=str(body.get("name") or ""))

    async def is_subscriber(self) -> bool:
        body = await self._get("/api/v1/subscriptions/me")
        return isinstance(body, dict) and bool(body.get("serviceActive"))

    async def search_courses(self, query: str, size: int = 5) -> list[dict[str, Any]]:
        body = await self._get("/api/v1/courses", {"q": query, "size": size})
        content = body.get("content") if isinstance(body, dict) else None
        return list(content) if isinstance(content, list) else []

    async def course(self, course_id: int) -> dict[str, Any]:
        body = await self._get(f"/api/v1/courses/{course_id}")
        if not isinstance(body, dict):
            raise BackendUnavailable(f"course {course_id} 응답 형식 오류")
        return body

    async def latest_prices(self, course_id: int) -> list[dict[str, Any]]:
        body = await self._get(f"/api/v1/courses/{course_id}/prices/latest")
        return list(body) if isinstance(body, list) else []

    async def watchlist(self) -> list[dict[str, Any]]:
        body = await self._get("/api/v1/watchlist")
        return list(body) if isinstance(body, list) else []

    async def _get(self, path: str, params: dict[str, str | int] | None = None) -> Any:
        try:
            response = await self._client.get(path, params=params)
        except httpx.HTTPError as exc:
            raise BackendUnavailable(f"{path} 연결 실패: {type(exc).__name__}") from exc
        if response.status_code == 401:
            raise BackendUnauthorized(path)
        if response.status_code == 404:
            raise BackendNotFound(path)
        if response.status_code == 429:
            raise BackendRateLimited(f"{path} status=429")
        if response.status_code >= 400:
            raise BackendUnavailable(f"{path} status={response.status_code}")
        if not response.content:
            return None
        return response.json()
