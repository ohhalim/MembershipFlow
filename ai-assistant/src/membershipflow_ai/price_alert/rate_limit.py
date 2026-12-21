from __future__ import annotations

from collections.abc import Callable
from datetime import date, datetime
from zoneinfo import ZoneInfo

KST = ZoneInfo("Asia/Seoul")


def now_kst() -> datetime:
    return datetime.now(KST)


class DailyLimiter:
    def __init__(self, limit: int, clock: Callable[[], datetime] = now_kst) -> None:
        self._limit = limit
        self._clock = clock
        self._day: date | None = None
        self._used: dict[int, int] = {}

    def try_acquire(self, member_id: int) -> bool:
        self._roll_over()
        used = self._used.get(member_id, 0)
        if used >= self._limit:
            return False
        self._used[member_id] = used + 1
        return True

    def release(self, member_id: int) -> None:
        used = self._used.get(member_id, 0)
        if used > 0:
            self._used[member_id] = used - 1

    def remaining(self, member_id: int) -> int:
        self._roll_over()
        return max(self._limit - self._used.get(member_id, 0), 0)

    def _roll_over(self) -> None:
        today = self._clock().astimezone(KST).date()
        if today != self._day:
            self._day = today
            self._used.clear()
