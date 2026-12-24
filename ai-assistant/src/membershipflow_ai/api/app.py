from __future__ import annotations

import logging
import time
from collections.abc import Callable
from datetime import datetime
from typing import Literal

import httpx
from fastapi import FastAPI, HTTPException, Request
from langchain_core.messages import AIMessage, BaseMessage, HumanMessage
from pydantic import BaseModel, ConfigDict, Field, model_validator
from pydantic.alias_generators import to_camel

from membershipflow_ai.config.settings import Settings
from membershipflow_ai.price_alert.agent import PriceAlertAgent, ToolModel, build_tool_model
from membershipflow_ai.price_alert.backend import (
    BackendClient,
    BackendUnauthorized,
    BackendUnavailable,
)
from membershipflow_ai.price_alert.rate_limit import DailyLimiter, now_kst
from membershipflow_ai.price_alert.tools import AlertProposal, ChangeKind, WatchlistChange
from membershipflow_ai.price_alert.usage import (
    TimedToolExecutor,
    configure_usage_log,
    log_chat_usage,
)

logger = logging.getLogger(__name__)

ACCESS_TOKEN_COOKIE = "access_token"


class ChatTurn(BaseModel):
    role: Literal["user", "assistant"]
    content: str = Field(min_length=1, max_length=1000)


class ChatRequest(BaseModel):
    messages: list[ChatTurn] = Field(min_length=1, max_length=20)

    @model_validator(mode="after")
    def _ends_with_user(self) -> ChatRequest:
        if self.messages[-1].role != "user":
            raise ValueError("마지막 메시지는 사용자 메시지여야 합니다")
        return self


class ProposalBody(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True)

    course_id: int
    course_name: str
    target_price: int
    current_price: int | None
    watchlist_id: int | None
    subscriber: bool
    membership_type: str | None

    @classmethod
    def of(cls, proposal: AlertProposal) -> ProposalBody:
        return cls(
            course_id=proposal.course_id,
            course_name=proposal.course_name,
            target_price=proposal.target_price,
            current_price=proposal.current_price,
            watchlist_id=proposal.watchlist_id,
            subscriber=proposal.subscriber,
            membership_type=proposal.membership_type,
        )


class ChangeBody(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True)

    kind: ChangeKind
    watchlist_id: int
    course_id: int
    course_name: str
    target_price: int | None
    alert_enabled: bool
    membership_type: str | None

    @classmethod
    def of(cls, change: WatchlistChange) -> ChangeBody:
        return cls(
            kind=change.kind,
            watchlist_id=change.watchlist_id,
            course_id=change.course_id,
            course_name=change.course_name,
            target_price=change.target_price,
            alert_enabled=change.alert_enabled,
            membership_type=change.membership_type,
        )


class ChatResponse(BaseModel):
    reply: str
    proposal: ProposalBody | None
    change: ChangeBody | None
    remaining: int


def _access_token(request: Request) -> str | None:
    header = request.headers.get("Authorization", "")
    if header.startswith("Bearer ") and header[7:].strip():
        return header[7:].strip()
    cookie = request.cookies.get(ACCESS_TOKEN_COOKIE)
    return cookie or None


def _history(turns: list[ChatTurn]) -> list[BaseMessage]:
    return [
        HumanMessage(turn.content) if turn.role == "user" else AIMessage(turn.content)
        for turn in turns
    ]


def create_app(
    settings: Settings | None = None,
    model: ToolModel | None = None,
    backend_transport: httpx.AsyncBaseTransport | None = None,
    clock: Callable[[], datetime] = now_kst,
) -> FastAPI:
    settings = settings or Settings()
    logging.basicConfig(
        level=settings.log_level, format="%(asctime)s %(levelname)s %(name)s %(message)s"
    )
    configure_usage_log(settings.agent_usage_log_file)
    tool_model = (
        model
        if model is not None
        else build_tool_model(
            settings.gemini_api_key,
            settings.agent_llm_model or settings.llm_model,
            settings.llm_fallback_models,
        )
    )
    agent = (
        PriceAlertAgent(tool_model, settings.agent_max_steps) if tool_model is not None else None
    )
    limiter = DailyLimiter(settings.agent_daily_limit, clock)
    app = FastAPI(
        title="MembershipFlow 가격 알림 도우미", docs_url=None, redoc_url=None, openapi_url=None
    )

    @app.get("/agent/health")
    async def health() -> dict[str, str]:
        return {"status": "UP"}

    @app.post("/agent/chat", response_model=ChatResponse)
    @log_chat_usage
    async def chat(body: ChatRequest, request: Request) -> ChatResponse:
        token = _access_token(request)
        if token is None:
            raise HTTPException(status_code=401, detail="로그인이 필요합니다")
        if agent is None:
            raise HTTPException(status_code=503, detail="가격 알림 도우미를 사용할 수 없습니다")
        started = time.monotonic()
        async with BackendClient(
            settings.spring_base_url, token, transport=backend_transport
        ) as backend:
            try:
                member = await backend.me()
            except BackendUnauthorized as exc:
                raise HTTPException(status_code=401, detail="로그인이 필요합니다") from exc
            except BackendUnavailable as exc:
                raise HTTPException(status_code=503, detail="잠시 뒤 다시 시도해 주세요") from exc
            if not limiter.try_acquire(member.id):
                raise HTTPException(
                    status_code=429, detail="오늘 사용할 수 있는 횟수를 모두 사용했습니다"
                )
            try:
                reply = await agent.reply(_history(body.messages), TimedToolExecutor(backend))
            except BackendUnauthorized as exc:
                limiter.release(member.id)
                raise HTTPException(status_code=401, detail="로그인이 필요합니다") from exc
            except Exception as exc:
                limiter.release(member.id)
                logger.warning(
                    "agent chat failed member=%s error=%s", member.id, type(exc).__name__
                )
                raise HTTPException(status_code=503, detail="잠시 뒤 다시 시도해 주세요") from exc
        logger.info(
            "agent chat member=%s steps=%d tools=%s proposal=%s elapsed_ms=%d",
            member.id,
            reply.steps,
            ",".join(reply.tools) or "-",
            reply.proposal is not None,
            (time.monotonic() - started) * 1000,
        )
        return ChatResponse(
            reply=reply.text,
            proposal=ProposalBody.of(reply.proposal)
            if isinstance(reply.proposal, AlertProposal)
            else None,
            change=ChangeBody.of(reply.proposal)
            if isinstance(reply.proposal, WatchlistChange)
            else None,
            remaining=limiter.remaining(member.id),
        )

    return app
