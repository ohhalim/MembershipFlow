from __future__ import annotations

import json
import logging
import time
from collections import Counter
from collections.abc import Awaitable, Callable, Iterator, Sequence
from contextvars import ContextVar
from dataclasses import dataclass
from functools import wraps
from itertools import pairwise
from logging.handlers import RotatingFileHandler
from pathlib import Path
from typing import Any, Literal, Protocol
from uuid import UUID

from fastapi import HTTPException
from langchain_core.callbacks import AsyncCallbackHandler
from langchain_core.messages import AIMessage, BaseMessage
from langchain_core.outputs import ChatGeneration, LLMResult
from langchain_core.tracers.context import register_configure_hook

from membershipflow_ai.price_alert.agent import EMPTY_REPLY_TEXT, STEP_LIMIT_TEXT
from membershipflow_ai.price_alert.backend import BackendUnavailable
from membershipflow_ai.price_alert.rate_limit import now_kst
from membershipflow_ai.price_alert.tools import TOOL_SCHEMAS, ToolExecutor, tool_name

logger = logging.getLogger(__name__)
usage_logger = logging.getLogger("membershipflow_ai.agent_usage")

USAGE_EVENT = "agent_chat"
USAGE_FILE_MAX_BYTES = 10_000_000
USAGE_FILE_BACKUPS = 2
UNKNOWN = "unknown"
TOOL_NAMES = frozenset(tool_name(schema) for schema in TOOL_SCHEMAS)
TIMEOUT_STATUSES = frozenset({408, 504})

LlmErrorKind = Literal["quota", "timeout", "error"]


class ChatResult(Protocol):
    @property
    def reply(self) -> str: ...

    @property
    def proposal(self) -> object | None: ...

    @property
    def change(self) -> object | None: ...


@dataclass(frozen=True)
class LlmError:
    kind: LlmErrorKind
    type: str
    status: int | None
    quota_period: Literal["day", "minute"] | None

    @classmethod
    def of(cls, error: BaseException) -> LlmError:
        chain = list(_causes(error))
        status = next((code for code in map(_status, chain) if code is not None), None)
        kind: LlmErrorKind = "error"
        if status == 429:
            kind = "quota"
        elif status in TIMEOUT_STATUSES or any(map(_is_timeout, chain)):
            kind = "timeout"
        period = _quota_period(chain) if kind == "quota" else None
        return cls(kind, type(error).__name__, status, period)


@dataclass
class LlmCall:
    model: str | None
    started: float
    seconds: float | None = None
    answered: bool = False
    answered_by: str | None = None
    input_tokens: int | None = None
    output_tokens: int | None = None
    error: LlmError | None = None


@dataclass(frozen=True)
class ToolCall:
    name: str
    ok: bool
    seconds: float


class ChatUsage(AsyncCallbackHandler):
    def __init__(self) -> None:
        self._started = time.monotonic()
        self._calls: dict[UUID, LlmCall] = {}
        self._tools: list[ToolCall] = []

    async def on_chat_model_start(
        self,
        serialized: dict[str, Any],
        messages: list[list[BaseMessage]],
        *,
        run_id: UUID,
        parent_run_id: UUID | None = None,
        tags: list[str] | None = None,
        metadata: dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> None:
        model = (metadata or {}).get("ls_model_name")
        self._calls[run_id] = LlmCall(model, time.monotonic())

    async def on_llm_end(self, response: LLMResult, *, run_id: UUID, **kwargs: Any) -> None:
        call = self._calls[run_id]
        call.seconds = time.monotonic() - call.started
        call.answered = True
        message = _answer(response)
        if message is None:
            return
        call.answered_by = message.response_metadata.get("model_name") or None
        if message.usage_metadata:
            call.input_tokens = message.usage_metadata["input_tokens"]
            call.output_tokens = message.usage_metadata["output_tokens"]

    async def on_llm_error(self, error: BaseException, *, run_id: UUID, **kwargs: Any) -> None:
        call = self._calls[run_id]
        call.seconds = time.monotonic() - call.started
        call.error = LlmError.of(error)

    def add_tool(self, name: str, ok: bool, seconds: float) -> None:
        self._tools.append(ToolCall(name if name in TOOL_NAMES else UNKNOWN, ok, seconds))

    def final_llm_error(self) -> LlmError | None:
        first: LlmError | None = None
        for call in reversed(self._calls.values()):
            if call.error is None:
                break
            first = call.error
        return first

    def record(self, outcome: str, proposal: bool) -> dict[str, Any]:
        now = time.monotonic()
        calls = list(self._calls.values())
        answers = [call for call in calls if call.answered]
        errors = [(call.model, call.error) for call in calls if call.error is not None]
        kinds = Counter(error.kind for _, error in errors)
        return {
            "event": USAGE_EVENT,
            "time": now_kst().isoformat(timespec="milliseconds"),
            "outcome": outcome,
            "steps": len(answers) + (1 if calls and not calls[-1].answered else 0),
            "model": answers[-1].answered_by if answers else None,
            "fallback_used": any(
                before.error is not None and after.answered for before, after in pairwise(calls)
            ),
            "llm_calls": len(calls),
            "llm_calls_by_model": dict(Counter(call.model or UNKNOWN for call in calls)),
            "llm_quota_errors": kinds["quota"],
            "llm_timeout_errors": kinds["timeout"],
            "llm_other_errors": kinds["error"],
            "llm_errors": [
                {
                    "model": model,
                    "kind": error.kind,
                    "type": error.type,
                    "status": error.status,
                    "quota_period": error.quota_period,
                }
                for model, error in errors
            ],
            "input_tokens": _total([call.input_tokens for call in answers]),
            "output_tokens": _total([call.output_tokens for call in answers]),
            "total_ms": _ms(now - self._started),
            "llm_ms": _ms(
                sum(now - call.started if call.seconds is None else call.seconds for call in calls)
            ),
            "tool_ms": _ms(sum(tool.seconds for tool in self._tools)),
            "tool_errors": sum(not tool.ok for tool in self._tools),
            "tools": [
                {"name": tool.name, "ok": tool.ok, "ms": _ms(tool.seconds)} for tool in self._tools
            ],
            "proposal": proposal,
        }


_current_usage: ContextVar[ChatUsage | None] = ContextVar("agent_chat_usage", default=None)
register_configure_hook(_current_usage, inheritable=True)


class TimedToolExecutor(ToolExecutor):
    async def run(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        usage = _current_usage.get()
        started = time.monotonic()
        ok = False
        try:
            result = await super().run(name, args)
            ok = "error" not in result
            return result
        finally:
            if usage is not None:
                usage.add_tool(name, ok, time.monotonic() - started)


def log_chat_usage[**P, R: ChatResult](
    chat: Callable[P, Awaitable[R]],
) -> Callable[P, Awaitable[R]]:
    @wraps(chat)
    async def logged(*args: P.args, **kwargs: P.kwargs) -> R:
        usage = ChatUsage()
        token = _current_usage.set(usage)
        try:
            result = await chat(*args, **kwargs)
        except BaseException as error:
            _write(usage, None, error)
            raise
        finally:
            _current_usage.reset(token)
        _write(usage, result, None)
        return result

    return logged


def configure_usage_log(path: Path | None) -> None:
    handlers: list[logging.Handler] = [logging.StreamHandler()]
    if path is not None:
        try:
            handlers.append(
                RotatingFileHandler(
                    path,
                    maxBytes=USAGE_FILE_MAX_BYTES,
                    backupCount=USAGE_FILE_BACKUPS,
                    encoding="utf-8",
                )
            )
        except OSError as exc:
            logger.warning("agent usage log file unavailable error=%s", type(exc).__name__)
    for handler in usage_logger.handlers[:]:
        usage_logger.removeHandler(handler)
        handler.close()
    for handler in handlers:
        handler.setFormatter(logging.Formatter("%(message)s"))
        usage_logger.addHandler(handler)
    usage_logger.setLevel(logging.INFO)
    usage_logger.propagate = False


def _write(usage: ChatUsage, result: ChatResult | None, error: BaseException | None) -> None:
    try:
        outcome = _error_outcome(error, usage) if result is None else _reply_outcome(result)
        record = usage.record(outcome, result is not None and _has_card(result))
        usage_logger.info(json.dumps(record, ensure_ascii=False))
    except Exception as exc:
        logger.warning("agent usage log failed error=%s", type(exc).__name__)


def _has_card(result: ChatResult) -> bool:
    return result.proposal is not None or result.change is not None


def _reply_outcome(result: ChatResult) -> str:
    return {STEP_LIMIT_TEXT: "step_limit", EMPTY_REPLY_TEXT: "empty_reply"}.get(result.reply, "ok")


def _error_outcome(error: BaseException | None, usage: ChatUsage) -> str:
    if not isinstance(error, Exception):
        return "cancelled"
    if isinstance(error, HTTPException):
        if error.status_code == 401:
            return "unauthorized"
        if error.status_code == 429:
            return "daily_limit"
        if error.__cause__ is None:
            return "not_configured"
        if isinstance(error.__cause__, BackendUnavailable):
            return "backend_unavailable"
    llm_error = usage.final_llm_error()
    return f"llm_{llm_error.kind}" if llm_error else "internal_error"


def _answer(response: LLMResult) -> AIMessage | None:
    for generation in response.generations[0] if response.generations else []:
        if isinstance(generation, ChatGeneration) and isinstance(generation.message, AIMessage):
            return generation.message
    return None


def _causes(error: BaseException) -> Iterator[BaseException]:
    seen: set[int] = set()
    current: BaseException | None = error
    while current is not None and id(current) not in seen:
        seen.add(id(current))
        yield current
        current = current.__cause__ or current.__context__


def _status(error: BaseException) -> int | None:
    code = getattr(error, "code", None)
    return code if isinstance(code, int) and 400 <= code < 600 else None


def _is_timeout(error: BaseException) -> bool:
    return isinstance(error, TimeoutError) or "Timeout" in type(error).__name__


def _quota_period(chain: Sequence[BaseException]) -> Literal["day", "minute"] | None:
    details = " ".join(str(getattr(error, "details", "")) for error in chain)
    if "PerDay" in details:
        return "day"
    return "minute" if "PerMinute" in details else None


def _total(values: Sequence[int | None]) -> int | None:
    known = [value for value in values if value is not None]
    return sum(known) if known and len(known) == len(values) else None


def _ms(seconds: float) -> int:
    return round(seconds * 1000)
