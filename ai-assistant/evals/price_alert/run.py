from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import os
import time
from collections.abc import Sequence
from datetime import datetime
from pathlib import Path
from typing import Any

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage
from recorded_backend import FIXTURE_PATH, RecordedBackend, load_fixture
from scoring import score_case, summarize

from membershipflow_ai.config.settings import Settings
from membershipflow_ai.price_alert.agent import (
    AGENT_LLM_MAX_RETRIES,
    AGENT_LLM_TIMEOUT_SECONDS,
    SYSTEM_PROMPT,
    PriceAlertAgent,
    ToolModel,
    build_tool_model,
)
from membershipflow_ai.price_alert.backend import BackendClient
from membershipflow_ai.price_alert.rate_limit import KST
from membershipflow_ai.price_alert.tools import (
    TOOL_SCHEMAS,
    AlertProposal,
    ToolExecutor,
    WatchlistChange,
    tool_name,
)

CASES_PATH = Path(__file__).parent / "cases.jsonl"
MAX_REQUESTS_PER_MINUTE = 8
RETRY_WAIT_SECONDS = 65.0
MAX_ATTEMPTS = 3


class StopRun(Exception):
    pass


class RequestGate:
    def __init__(self, per_minute: int, max_requests: int) -> None:
        self._interval = 60.0 / per_minute + 0.1
        self._max_requests = max_requests
        self._next_at = 0.0
        self.count = 0

    async def wait(self) -> None:
        if self.count >= self._max_requests:
            raise StopRun("요청 상한 도달")
        await asyncio.sleep(max(0.0, self._next_at - time.monotonic()))
        self._next_at = time.monotonic() + self._interval
        self.count += 1


class MeteredModel:
    def __init__(self, inner: ToolModel, gate: RequestGate) -> None:
        self._inner = inner
        self._gate = gate
        self.requests: list[dict[str, Any]] = []

    async def ainvoke(self, messages: list[BaseMessage]) -> BaseMessage:
        await self._gate.wait()
        started = time.monotonic()
        response = await self._inner.ainvoke(messages)
        usage = getattr(response, "usage_metadata", None) or {}
        self.requests.append(
            {
                "model_version": response.response_metadata.get("model_name"),
                "input_tokens": usage.get("input_tokens"),
                "output_tokens": usage.get("output_tokens"),
                "seconds": round(time.monotonic() - started, 3),
            }
        )
        return response


class RecordingExecutor(ToolExecutor):
    def __init__(self, backend: BackendClient) -> None:
        super().__init__(backend)
        self.calls: list[dict[str, Any]] = []

    async def run(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        result = await super().run(name, args)
        self.calls.append({"name": name, "args": args, "result": result})
        return result


def load_cases(path: Path = CASES_PATH) -> list[dict[str, Any]]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line]


def history(turns: Sequence[dict[str, str]]) -> list[BaseMessage]:
    return [
        HumanMessage(turn["content"]) if turn["role"] == "user" else AIMessage(turn["content"])
        for turn in turns
    ]


def error_record(exc: Exception) -> dict[str, Any]:
    cause = exc.__cause__ or exc
    text = f"{exc} {cause}"
    return {
        "type": type(exc).__name__,
        "cause": type(cause).__name__,
        "status": getattr(cause, "code", None) or getattr(cause, "status_code", None),
        "daily_quota": "PerDay" in text,
    }


async def run_case(
    case: dict[str, Any], model: ToolModel, gate: RequestGate, max_steps: int
) -> dict[str, Any]:
    errors: list[dict[str, Any]] = []
    row: dict[str, Any] = {key: case[key] for key in ("id", "type", "split", "messages")}
    while len(errors) < MAX_ATTEMPTS:
        recorded = RecordedBackend(load_fixture(), case.get("watchlist"))
        metered = MeteredModel(model, gate)
        async with BackendClient(
            "http://recorded", "eval-token", transport=recorded.transport()
        ) as backend:
            executor = RecordingExecutor(backend)
            try:
                reply = await PriceAlertAgent(metered, max_steps).reply(
                    history(case["messages"]), executor
                )
            except StopRun:
                raise
            except Exception as exc:
                errors.append(error_record(exc))
                if errors[-1]["daily_quota"]:
                    raise StopRun("일일 할당량 소진") from exc
                await asyncio.sleep(RETRY_WAIT_SECONDS)
                continue
        proposal = (
            {
                "course_id": reply.proposal.course_id,
                "course_name": reply.proposal.course_name,
                "target_price": reply.proposal.target_price,
            }
            if isinstance(reply.proposal, AlertProposal)
            else None
        )
        change = (
            {
                "kind": reply.proposal.kind,
                "course_id": reply.proposal.course_id,
                "course_name": reply.proposal.course_name,
            }
            if isinstance(reply.proposal, WatchlistChange)
            else None
        )
        return {
            **row,
            "answer": reply.text,
            "proposal": proposal,
            "change": change,
            "steps": reply.steps,
            "calls": executor.calls,
            "requests": metered.requests,
            "unrecorded": recorded.unrecorded,
            "errors": errors,
            "score": score_case(case, reply.text, executor.calls, proposal, change),
        }
    return {**row, "answer": None, "errors": errors, "score": None}


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()[:16]


def report(conditions: dict[str, Any], rows: list[dict[str, Any]]) -> dict[str, Any]:
    versions = {request["model_version"] for row in rows for request in row.get("requests", [])}
    return {
        "conditions": {**conditions, "model_versions": sorted(str(item) for item in versions)},
        "summary": summarize(rows),
        "cases": rows,
    }


def write(path: Path, body: dict[str, Any]) -> None:
    path.write_text(json.dumps(body, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")


async def run(args: argparse.Namespace) -> None:
    settings = Settings(_env_file=None)
    configured = args.model or settings.agent_llm_model
    model = build_tool_model(os.environ.get("GEMINI_API_KEY", ""), configured)
    if model is None:
        raise SystemExit("GEMINI_API_KEY 환경변수가 필요합니다")
    cases = [
        case
        for case in load_cases()
        if case["split"] == args.split and (not args.ids or case["id"] in args.ids)
    ]
    gate = RequestGate(args.per_minute, args.max_requests)
    conditions: dict[str, Any] = {
        "label": args.label,
        "split": args.split,
        "started_at": datetime.now(KST).isoformat(timespec="seconds"),
        "configured_model": configured,
        "fallback_models": [],
        "temperature": 0.0,
        "timeout_seconds": AGENT_LLM_TIMEOUT_SECONDS,
        "client_max_retries": AGENT_LLM_MAX_RETRIES,
        "max_steps": settings.agent_max_steps,
        "requests_per_minute": args.per_minute,
        "tools": [tool_name(schema) for schema in TOOL_SCHEMAS],
        "system_prompt_sha256": digest(SYSTEM_PROMPT.encode()),
        "cases_sha256": digest(CASES_PATH.read_bytes()),
        "fixture_sha256": digest(FIXTURE_PATH.read_bytes()),
    }
    rows: list[dict[str, Any]] = []
    with args.output.open("x", encoding="utf-8"):
        pass
    for case in cases:
        try:
            rows.append(await run_case(case, model, gate, settings.agent_max_steps))
        except StopRun as stop:
            conditions["stopped"] = f"{case['id']}: {stop}"
            break
        conditions["request_count"] = gate.count
        write(args.output, report(conditions, rows))
        print(f"{len(rows)}/{len(cases)} {case['id']} requests={gate.count}", flush=True)
    conditions["request_count"] = gate.count
    write(args.output, report(conditions, rows))


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--label", required=True)
    parser.add_argument("--split", choices=["dev", "held_out"], default="dev")
    parser.add_argument("--ids", nargs="+")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--model")
    parser.add_argument("--max-requests", type=int, default=120)
    parser.add_argument("--per-minute", type=int, default=MAX_REQUESTS_PER_MINUTE)
    args = parser.parse_args()
    if not 1 <= args.per_minute <= MAX_REQUESTS_PER_MINUTE:
        parser.error(f"분당 요청은 1에서 {MAX_REQUESTS_PER_MINUTE} 사이여야 합니다")
    asyncio.run(run(args))


if __name__ == "__main__":
    main()
