from __future__ import annotations

import json
from collections.abc import Iterable
from typing import Any

import httpx
from langchain_core.language_models.fake_chat_models import GenericFakeChatModel
from langchain_core.messages import AIMessage

COURSES = [
    {
        "id": 10,
        "name": "레이크사이드CC",
        "region": "경기",
        "membershipType": "REGULAR",
        "latestPrice": 120_000_000,
        "latestPriceSource": "동부회원권",
    },
]
LATEST = [
    {
        "sourceName": "동부회원권",
        "price": 120_000_000,
        "collectedAt": "2026-12-21T07:05:00",
        "fresh": True,
    },
    {
        "sourceName": "에이스회원권",
        "price": 125_000_000,
        "collectedAt": "2026-12-21T07:06:00",
        "fresh": True,
    },
]


class FakeBackend:
    def __init__(
        self,
        *,
        token: str = "token-1",
        member_id: int = 7,
        subscriber: bool = False,
        watchlist: list[dict[str, Any]] | None = None,
        fail_paths: Iterable[str] = (),
        course_info: dict[str, Any] | None = None,
        membership_types: dict[int, str] | None = None,
    ) -> None:
        self.token = token
        self.member_id = member_id
        self.subscriber = subscriber
        self.watchlist = watchlist or []
        self.fail_paths = set(fail_paths)
        self.course_info = course_info
        self.membership_types = membership_types or {}
        self.requests: list[httpx.Request] = []

    def transport(self) -> httpx.MockTransport:
        return httpx.MockTransport(self._handle)

    def _handle(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        if request.headers.get("Authorization") != f"Bearer {self.token}":
            return httpx.Response(401)
        path = request.url.path
        if path in self.fail_paths:
            return httpx.Response(500)
        if path == "/api/v1/auth/me":
            return httpx.Response(
                200, json={"id": self.member_id, "email": "m@test.com", "name": "회원"}
            )
        if path == "/api/v1/subscriptions/me":
            if not self.subscriber:
                return httpx.Response(200)
            return httpx.Response(200, json={"id": 1, "serviceActive": True})
        if path == "/api/v1/courses":
            query = request.url.params.get("q", "")
            hits = [course for course in COURSES if query and query in course["name"]]
            return httpx.Response(200, json={"content": hits, "page": {"totalElements": len(hits)}})
        if path == "/api/v1/courses/10":
            return httpx.Response(200, json={**COURSES[0], "holes": 18, "info": self.course_info})
        if path == "/api/v1/courses/10/prices/latest":
            return httpx.Response(200, json=LATEST)
        course_id = path.removeprefix("/api/v1/courses/")
        if course_id.isdigit() and int(course_id) in self.membership_types:
            return httpx.Response(
                200, json={"membershipType": self.membership_types[int(course_id)]}
            )
        if path == "/api/v1/watchlist":
            return httpx.Response(200, json=self.watchlist)
        return httpx.Response(404, json={"code": "COURSE_NOT_FOUND"})


def watch_item(item_id: int, course_id: int, name: str, **overrides: Any) -> dict[str, Any]:
    return {
        "id": item_id,
        "courseId": course_id,
        "courseName": name,
        "targetPrice": 90_000_000,
        "alertYn": True,
        "latestPrice": 120_000_000,
        **overrides,
    }


def tool_call(name: str, args: dict[str, Any], call_id: str) -> AIMessage:
    return AIMessage(content="", tool_calls=[{"name": name, "args": args, "id": call_id}])


def scripted_model(*messages: AIMessage) -> GenericFakeChatModel:
    return GenericFakeChatModel(messages=iter(messages))


def lake_side_script(target_price: int = 100_000_000) -> GenericFakeChatModel:
    return scripted_model(
        tool_call("FindCourse", {"query": "레이크"}, "c1"),
        tool_call("GetLatestPrices", {"course_id": 10}, "c2"),
        tool_call("ProposeAlert", {"course_id": 10, "target_price": target_price}, "c3"),
        AIMessage(content="레이크사이드CC 현재가는 1억 2,000만 원입니다. 등록 버튼을 눌러 주세요."),
    )


def tool_results(messages: list[Any]) -> list[dict[str, Any]]:
    return [json.loads(message.content) for message in messages if message.type == "tool"]
