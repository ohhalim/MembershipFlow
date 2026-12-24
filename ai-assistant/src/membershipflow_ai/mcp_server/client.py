from __future__ import annotations

from datetime import date
from typing import Any, Literal

import httpx

from membershipflow_ai.price_alert.backend import (
    BackendClient,
    BackendNotFound,
    BackendRateLimited,
    BackendUnauthorized,
    BackendUnavailable,
)

COURSES_PATH = "/api/v1/courses"
RANKING_PATH = f"{COURSES_PATH}/ranking"
SOURCE_COMPARISON_PATH = f"{COURSES_PATH}/source-comparison"
LISTING_PATHS = frozenset({COURSES_PATH, RANKING_PATH, SOURCE_COMPARISON_PATH})

FailureStatus = Literal["not_found", "rate_limited", "unavailable"]


class LookupFailed(Exception):
    def __init__(self, status: FailureStatus, detail: str) -> None:
        super().__init__(detail)
        self.status = status


class PublicBackendClient(BackendClient):
    def __init__(self, base_url: str, *, transport: httpx.AsyncBaseTransport | None = None) -> None:
        super().__init__(base_url, None, transport=transport)

    async def course(self, course_id: int) -> dict[str, Any]:
        course = await super().course(course_id)
        if course.get("id") != course_id:
            raise LookupFailed("unavailable", f"{COURSES_PATH}/{course_id} 응답 형식 오류")
        return course

    async def latest_prices(self, course_id: int) -> list[dict[str, Any]]:
        path = f"{COURSES_PATH}/{course_id}/prices/latest"
        prices = await self._get(path)
        if not isinstance(prices, list):
            raise LookupFailed("unavailable", f"{path} 응답 형식 오류")
        return prices

    async def course_page(self, query: str, size: int) -> dict[str, Any]:
        return await self._get_object(COURSES_PATH, {"q": query, "size": size})

    async def ranking(self, period: str, sort: str, size: int) -> dict[str, Any]:
        return await self._get_object(RANKING_PATH, {"period": period, "sort": sort, "size": size})

    async def source_comparison(self, limit: int) -> Any:
        return await self._get(SOURCE_COMPARISON_PATH, {"limit": limit})

    async def price_chart(self, course_id: int, start: date) -> dict[str, Any]:
        return await self._get_object(
            f"{COURSES_PATH}/{course_id}/prices", {"from": start.isoformat(), "interval": "DAY"}
        )

    async def _get_object(self, path: str, params: dict[str, str | int]) -> dict[str, Any]:
        body = await self._get(path, params)
        if not isinstance(body, dict):
            raise LookupFailed("unavailable", f"{path} 응답 형식 오류")
        return body

    async def _get(self, path: str, params: dict[str, str | int] | None = None) -> Any:
        try:
            body = await super()._get(path, params)
        except BackendNotFound as exc:
            status: FailureStatus = "unavailable" if path in LISTING_PATHS else "not_found"
            raise LookupFailed(status, f"{path} status=404") from exc
        except BackendRateLimited as exc:
            raise LookupFailed("rate_limited", str(exc)) from exc
        except BackendUnauthorized as exc:
            raise LookupFailed("unavailable", f"{path} status=401") from exc
        except BackendUnavailable as exc:
            raise LookupFailed("unavailable", str(exc)) from exc
        except ValueError as exc:
            raise LookupFailed("unavailable", f"{path} 응답이 JSON이 아님") from exc
        if body is None:
            raise LookupFailed("unavailable", f"{path} 빈 응답")
        return body
