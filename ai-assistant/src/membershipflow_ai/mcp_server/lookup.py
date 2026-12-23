from __future__ import annotations

from collections.abc import Callable
from datetime import datetime, timedelta
from typing import Any, Literal

from pydantic import BaseModel

from membershipflow_ai.mcp_server.client import LookupFailed, PublicBackendClient
from membershipflow_ai.mcp_server.payloads import (
    CourseInfoResult,
    CourseSearchResult,
    LatestPricesResult,
    PriceHistoryResult,
    PriceMoversResult,
    SourceGapsResult,
)
from membershipflow_ai.price_alert.rate_limit import now_kst
from membershipflow_ai.price_alert.tools import (
    GetCourseInfo,
    GetLatestPrices,
    ToolExecutor,
    tool_name,
)

Direction = Literal["up", "down"]
Period = Literal["1d", "7d", "30d", "90d"]

RANKING_SORT: dict[Direction, str] = {"up": "GAIN", "down": "LOSS"}
NO_COURSES = "검색 결과가 없습니다. 이름을 줄이거나 CC, 골프장 같은 말을 빼고 다시 검색합니다."
NO_LATEST_PRICES = "종목은 있지만 최근 48시간 안에 수집된 시세가 없습니다."
NO_MOVERS = "이 기간에 해당 방향으로 움직인 종목이 없습니다."
NO_SOURCE_GAPS = "두 곳 이상의 거래소에 시세가 있는 종목이 없습니다."
NO_HISTORY = "종목은 있지만 이 기간에 수집된 시세가 없습니다."


def _message(items: Any, empty_message: str) -> dict[str, Any]:
    return (
        {"status": "ok", "message": None}
        if items
        else {"status": "empty", "message": empty_message}
    )


class MarketLookup:
    def __init__(
        self, backend: PublicBackendClient, clock: Callable[[], datetime] = now_kst
    ) -> None:
        self._backend = backend
        self._executor = ToolExecutor(backend)
        self._clock = clock

    async def search_courses(self, query: str, limit: int) -> CourseSearchResult:
        page = await self._backend.course_page(query, limit)
        courses = page.get("content")
        return CourseSearchResult.model_validate(
            {
                **_message(courses, NO_COURSES),
                "total": page.get("totalElements"),
                "courses": courses,
            }
        )

    async def latest_prices(self, course_id: int) -> LatestPricesResult:
        result = await self._run(GetLatestPrices, course_id)
        return LatestPricesResult.model_validate(
            {**result, **_message(result.get("prices"), NO_LATEST_PRICES), "courseId": course_id}
        )

    async def course_info(self, course_id: int) -> CourseInfoResult:
        result = await self._run(GetCourseInfo, course_id)
        return CourseInfoResult.model_validate(
            {
                **result,
                "status": "ok" if result.get("info") else "empty",
                "message": result.get("notice"),
                "courseId": course_id,
            }
        )

    async def price_movers(
        self, direction: Direction, period: Period, limit: int
    ) -> PriceMoversResult:
        page = await self._backend.ranking(period, RANKING_SORT[direction], limit)
        courses = page.get("content")
        return PriceMoversResult.model_validate(
            {
                **_message(courses, NO_MOVERS),
                "period": period,
                "direction": direction,
                "total": page.get("totalElements"),
                "courses": courses,
            }
        )

    async def source_gaps(self, limit: int) -> SourceGapsResult:
        courses = await self._backend.source_comparison(limit)
        return SourceGapsResult.model_validate(
            {**_message(courses, NO_SOURCE_GAPS), "courses": courses}
        )

    async def price_history(self, course_id: int, days: int) -> PriceHistoryResult:
        start = self._clock().date() - timedelta(days=days)
        chart = await self._backend.price_chart(course_id, start)
        return PriceHistoryResult.model_validate(
            {**chart, **_message(chart.get("points"), NO_HISTORY), "courseId": course_id}
        )

    async def _run(self, schema: type[BaseModel], course_id: int) -> dict[str, Any]:
        result = await self._executor.run(tool_name(schema), {"course_id": course_id})
        if "error" in result:
            raise LookupFailed("unavailable", str(result["error"]))
        return result
