from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import httpx

FIXTURE_PATH = Path(__file__).parent / "fixtures" / "backend.json"
LIST_FIELDS = (
    "id",
    "name",
    "region",
    "category",
    "membershipType",
    "holes",
    "latestPrice",
    "latestPriceSource",
    "updatedAt",
)


def load_fixture(path: Path = FIXTURE_PATH) -> dict[str, Any]:
    return dict(json.loads(path.read_text(encoding="utf-8")))


class RecordedBackend:
    def __init__(
        self, fixture: dict[str, Any], watchlist: list[dict[str, Any]] | None = None
    ) -> None:
        self._courses = {course["id"]: course for course in fixture["courses"]}
        self._watchlist = fixture["watchlist"] if watchlist is None else watchlist
        self._subscriber = fixture["subscriber"]
        self.unrecorded: list[str] = []

    def transport(self) -> httpx.MockTransport:
        return httpx.MockTransport(self._handle)

    def _handle(self, request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if request.method != "GET":
            return httpx.Response(405)
        if path == "/api/v1/subscriptions/me":
            return httpx.Response(200, json={"id": 1, "serviceActive": self._subscriber})
        if path == "/api/v1/watchlist":
            return httpx.Response(200, json=self._watchlist)
        if path == "/api/v1/courses":
            query = request.url.params.get("q", "")
            size = int(request.url.params.get("size", "20"))
            hits = [course for course in self._courses.values() if query in course["name"]]
            return httpx.Response(
                200,
                json={"content": [{key: hit[key] for key in LIST_FIELDS} for hit in hits[:size]]},
            )
        parts = path.removeprefix("/api/v1/courses/").split("/")
        course = self._courses.get(int(parts[0])) if parts[0].isdigit() else None
        if course is None:
            return httpx.Response(404, json={"code": "COURSE_NOT_FOUND"})
        if parts[1:] == ["prices", "latest"]:
            return httpx.Response(
                200,
                json=[
                    {
                        "sourceName": price["source"],
                        "price": price["price"],
                        "collectedAt": price["collectedAt"],
                        "fresh": price["fresh"],
                    }
                    for price in course["sourcePrices"]
                ],
            )
        if "info" not in course:
            self.unrecorded.append(path)
            return httpx.Response(500)
        return httpx.Response(
            200, json={**{key: course[key] for key in LIST_FIELDS}, "info": course["info"]}
        )
