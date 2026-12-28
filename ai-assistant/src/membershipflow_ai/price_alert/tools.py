from __future__ import annotations

import re
from collections import Counter
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any, Literal

from langchain_core.messages import BaseMessage
from langchain_core.utils.function_calling import convert_to_openai_tool
from pydantic import BaseModel, Field, ValidationError

from membershipflow_ai.price_alert.backend import (
    BackendClient,
    BackendNotFound,
    BackendUnavailable,
)

MAX_TARGET_PRICE = 100_000_000_000
MAX_INTRO_CHARS = 200
MAX_DETAIL_CHARS = 100
MAX_GRADE_CHARS = 30
MAX_GREEN_FEES = 10
COURSE_INFO_NOTICE = "등록된 소개 자료 기준이며 현재와 다를 수 있습니다"
NEEDS_CHECK_NOTICE = (
    "needsCheck인 가격은 다른 거래소보다 크게 낮아 최저가에서 뺐다. "
    "이 가격을 말할 때는 거래소에 먼저 확인하라고 덧붙인다"
)
COURSE_INFO_MISSING = "등록된 요금과 소개 정보가 없습니다"
NOT_WATCHED = "내 관심 종목에 없는 종목입니다"
ALERT_ALREADY_OFF = "이미 알림이 꺼져 있습니다"
SAME_NAME = "이름이 같은 관심 종목이 여러 개다. 등급과 목표가를 보여 주고 어느 종목인지 묻는다"
MEMBERSHIP_LABELS = {
    "REGULAR": ("정회원", "일반"),
    "WEEKDAY": ("주중",),
    "WEEKEND": ("주말",),
    "FAMILY": ("가족",),
    "INDIVIDUAL": ("개인",),
    "CORPORATE": ("법인",),
    "SHAREHOLDER": ("주주",),
    "PREFERRED": ("우대",),
    "MALE": ("남자", "남성"),
    "FEMALE": ("여자", "여성"),
}
SENTENCE_END = re.compile(r"(?<=[.!?])\s+|\n+")
MONEY_SENTENCE = re.compile(
    r"시세|현재가|거래가|분양가|\d\s*(?:억|천만|백만|만)\s*원?|\d,\d{3}\s*원"
)


class FindCourse(BaseModel):
    """회원권 종목을 이름으로 검색한다. 이름 일부만 넣어도 된다."""

    query: str = Field(
        min_length=1,
        description="골프장이나 콘도 이름, 일부만 넣어도 된다. CC, 골프장 같은 말은 뺀다",
    )


class GetLatestPrices(BaseModel):
    """종목의 거래소별 최신 시세를 조회한다."""

    course_id: int = Field(description="FindCourse 결과의 id")


class GetCourseInfo(BaseModel):
    """골프장의 등급별 그린피, 캐디피, 카트비, 홀 수, 위치, 소개를 조회한다. 시세는 없다."""

    course_id: int = Field(description="FindCourse 결과의 id")


class ListMyWatchlist(BaseModel):
    """현재 사용자의 관심 종목, 목표가, 알림 여부를 조회한다."""


class ProposeAlert(BaseModel):
    """가격 알림 등록을 제안한다. 화면에 확인 카드가 뜨고 사용자가 등록을 눌러야 저장된다."""

    course_id: int = Field(description="FindCourse 결과의 id")
    target_price: int = Field(description="원 단위 목표가. 시세가 이 값 이하가 되면 알림을 보낸다")


class ProposeDisableAlert(BaseModel):
    """관심 종목의 알림 끄기를 제안한다. 종목과 목표가는 남고 버튼을 눌러야 꺼진다."""

    course_id: int = Field(description="ListMyWatchlist 결과의 courseId")


class ProposeRemoveWatchlist(BaseModel):
    """관심 종목 삭제를 제안한다. 목표가와 알림도 사라지고 버튼을 눌러야 삭제된다."""

    course_id: int = Field(description="ListMyWatchlist 결과의 courseId")


TOOL_SCHEMAS: tuple[type[BaseModel], ...] = (
    FindCourse,
    GetLatestPrices,
    GetCourseInfo,
    ListMyWatchlist,
    ProposeAlert,
    ProposeDisableAlert,
    ProposeRemoveWatchlist,
)


def tool_name(schema: type[BaseModel]) -> str:
    return str(convert_to_openai_tool(schema)["function"]["name"])


def clip(value: Any, limit: int) -> str | None:
    if not isinstance(value, str):
        return None
    text = " ".join(value.split())
    return text if len(text) <= limit else f"{text[:limit].rstrip()}…"


def intro_text(value: Any) -> str | None:
    if not isinstance(value, str):
        return None
    kept = [part for part in SENTENCE_END.split(value) if not MONEY_SENTENCE.search(part)]
    return clip(" ".join(kept), MAX_INTRO_CHARS) or None


@dataclass(frozen=True)
class AlertProposal:
    course_id: int
    course_name: str
    target_price: int
    current_price: int | None
    watchlist_id: int | None
    subscriber: bool
    membership_type: str | None = None


ChangeKind = Literal["DISABLE_ALERT", "REMOVE_WATCHLIST"]


@dataclass(frozen=True)
class WatchlistChange:
    kind: ChangeKind
    watchlist_id: int
    course_id: int
    course_name: str
    target_price: int | None
    alert_enabled: bool
    membership_type: str | None = None


Proposal = AlertProposal | WatchlistChange


class ToolExecutor:
    def __init__(self, backend: BackendClient) -> None:
        self._backend = backend
        self._handlers = {
            tool_name(FindCourse): self._find_course,
            tool_name(GetLatestPrices): self._latest_prices,
            tool_name(GetCourseInfo): self._course_info,
            tool_name(ListMyWatchlist): self._watchlist,
            tool_name(ProposeAlert): self._propose_alert,
            tool_name(ProposeDisableAlert): self._propose_disable_alert,
            tool_name(ProposeRemoveWatchlist): self._propose_remove_watchlist,
        }
        self.proposal: Proposal | None = None
        self._last_request = ""
        self._last_reply = ""

    def follow(self, history: Sequence[BaseMessage]) -> None:
        for message in history:
            if message.type == "human":
                self._last_request = message.text
            elif message.type == "ai":
                self._last_reply = message.text

    async def run(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        handler = self._handlers.get(name)
        if handler is None:
            return {"error": f"알 수 없는 도구입니다: {name}"}
        previous = self.proposal
        try:
            result = await handler(args)
        except ValidationError:
            return {"error": "도구 인자가 올바르지 않습니다"}
        except BackendNotFound:
            return {"error": "해당 종목을 찾을 수 없습니다"}
        except BackendUnavailable:
            return {"error": "시세 서버 조회에 실패했습니다. 잠시 뒤 다시 시도해 달라고 안내한다"}
        if previous is not None and self.proposal is not previous:
            result["replacedProposal"] = previous.course_name
        return result

    async def _find_course(self, args: dict[str, Any]) -> dict[str, Any]:
        query = FindCourse.model_validate(args).query
        courses = await self._backend.search_courses(query)
        return {
            "courses": [
                {
                    "id": course.get("id"),
                    "name": course.get("name"),
                    "region": course.get("region"),
                    "membershipType": course.get("membershipType"),
                    "latestPrice": course.get("latestPrice"),
                    "latestPriceSource": course.get("latestPriceSource"),
                }
                for course in courses
            ]
        }

    async def _latest_prices(self, args: dict[str, Any]) -> dict[str, Any]:
        course_id = GetLatestPrices.model_validate(args).course_id
        prices = await self._backend.latest_prices(course_id)
        fresh = [price for price in prices if price.get("fresh") and price.get("price")]
        trusted = [price for price in fresh if not price.get("needsCheck")]
        lowest = min(trusted, key=lambda price: int(price["price"]), default=None)
        return {
            "lowest": {"source": lowest.get("sourceName"), "price": lowest.get("price")}
            if lowest
            else None,
            **({"notice": NEEDS_CHECK_NOTICE} if len(trusted) < len(fresh) else {}),
            "prices": [
                {
                    "source": price.get("sourceName"),
                    "price": price.get("price"),
                    "collectedAt": price.get("collectedAt"),
                    "fresh": price.get("fresh"),
                    **({"needsCheck": True} if price.get("needsCheck") else {}),
                }
                for price in prices
            ],
        }

    async def _course_info(self, args: dict[str, Any]) -> dict[str, Any]:
        course = await self._backend.course(GetCourseInfo.model_validate(args).course_id)
        base = {key: course.get(key) for key in ("name", "region", "holes")}
        info = course.get("info")
        if not isinstance(info, dict):
            return {**base, "info": None, "notice": COURSE_INFO_MISSING}
        fees = info.get("greenFees")
        return {
            **base,
            "info": {
                "address": clip(info.get("address"), MAX_DETAIL_CHARS),
                "greenFees": [
                    {
                        "grade": clip(fee.get("grade"), MAX_GRADE_CHARS),
                        "weekday": fee.get("weekday"),
                        "weekend": fee.get("weekend"),
                    }
                    for fee in (fees if isinstance(fees, list) else [])[:MAX_GREEN_FEES]
                ],
                "caddieFee": clip(info.get("caddieFee"), MAX_DETAIL_CHARS),
                "cartFee": clip(info.get("cartFee"), MAX_DETAIL_CHARS),
                "membershipIntro": intro_text(info.get("membershipIntro")),
                "courseIntro": intro_text(info.get("courseIntro")),
            },
            "notice": COURSE_INFO_NOTICE,
        }

    async def _watchlist(self, args: dict[str, Any]) -> dict[str, Any]:
        ListMyWatchlist.model_validate(args)
        items = await self._backend.watchlist()
        names = Counter(item.get("courseName") for item in items)
        return {
            "watchlist": [
                {
                    "courseId": item.get("courseId"),
                    "courseName": item.get("courseName"),
                    "targetPrice": item.get("targetPrice"),
                    "alertEnabled": item.get("alertYn"),
                    "latestPrice": item.get("latestPrice"),
                    **(
                        {"membershipType": await self._membership_type(item)}
                        if names[item.get("courseName")] > 1
                        else {}
                    ),
                }
                for item in items
            ]
        }

    async def _membership_type(self, item: dict[str, Any]) -> Any:
        try:
            course = await self._backend.course(int(item["courseId"]))
        except (BackendNotFound, BackendUnavailable):
            return None
        return course.get("membershipType")

    async def _propose_alert(self, args: dict[str, Any]) -> dict[str, Any]:
        request = ProposeAlert.model_validate(args)
        if not 0 < request.target_price <= MAX_TARGET_PRICE:
            return {"error": "목표가는 0원보다 크고 1,000억 원 이하여야 합니다"}
        course = await self._backend.course(request.course_id)
        watchlist = await self._backend.watchlist()
        subscriber = await self._backend.is_subscriber()
        existing = next(
            (item for item in watchlist if item.get("courseId") == request.course_id), None
        )
        latest = course.get("latestPrice")
        current_price = int(latest) if isinstance(latest, int) else None
        self.proposal = AlertProposal(
            course_id=request.course_id,
            course_name=str(course.get("name") or ""),
            target_price=request.target_price,
            current_price=current_price,
            watchlist_id=int(existing["id"]) if existing and existing.get("id") else None,
            subscriber=subscriber,
            membership_type=course.get("membershipType"),
        )
        return {
            "proposed": True,
            "saved": False,
            "courseName": self.proposal.course_name,
            "targetPrice": request.target_price,
            "currentPrice": current_price,
            "alreadyBelowTarget": current_price is not None
            and current_price <= request.target_price,
            "alreadyWatching": existing is not None,
            "subscriber": subscriber,
        }

    async def _propose_disable_alert(self, args: dict[str, Any]) -> dict[str, Any]:
        course_id = ProposeDisableAlert.model_validate(args).course_id
        return await self._propose_change("DISABLE_ALERT", course_id)

    async def _propose_remove_watchlist(self, args: dict[str, Any]) -> dict[str, Any]:
        course_id = ProposeRemoveWatchlist.model_validate(args).course_id
        return await self._propose_change("REMOVE_WATCHLIST", course_id)

    async def _propose_change(self, kind: ChangeKind, course_id: int) -> dict[str, Any]:
        items = await self._backend.watchlist()
        item = next((item for item in items if item.get("courseId") == course_id), None)
        if item is None:
            return {"error": NOT_WATCHED}
        name = str(item.get("courseName") or "")
        membership_type = await self._membership_type(item)
        same_name = [other for other in items if other.get("courseName") == name]
        if len(same_name) > 1 and not self._chosen(name, membership_type):
            return {
                "proposed": False,
                "courseName": name,
                "reason": SAME_NAME,
                "candidates": [
                    {
                        "membershipType": await self._membership_type(other),
                        "targetPrice": other.get("targetPrice"),
                    }
                    for other in same_name
                ],
            }
        if kind == "DISABLE_ALERT" and not item.get("alertYn"):
            return {"proposed": False, "courseName": name, "reason": ALERT_ALREADY_OFF}
        target = item.get("targetPrice")
        change = WatchlistChange(
            kind=kind,
            watchlist_id=int(item["id"]),
            course_id=course_id,
            course_name=name,
            target_price=int(target) if isinstance(target, int) else None,
            alert_enabled=bool(item.get("alertYn")),
            membership_type=membership_type,
        )
        self.proposal = change
        return {
            "proposed": True,
            "applied": False,
            "courseName": change.course_name,
            "targetPrice": change.target_price,
            "alertEnabled": change.alert_enabled,
        }

    def _chosen(self, course_name: str, membership_type: str | None) -> bool:
        labels = MEMBERSHIP_LABELS.get(membership_type or "", ())
        return course_name in self._last_reply or any(
            label in self._last_request for label in labels
        )
