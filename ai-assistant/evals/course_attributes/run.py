from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import os
import time
from pathlib import Path
from typing import Any

from membershipflow_ai.course_attributes.extractor import (
    build_extraction_model,
    extract,
    source_text,
)

MAX_ATTEMPTS = 3
RETRY_WAIT_SECONDS = 40.0


def text_key(source: str) -> str:
    return hashlib.sha256(source.encode()).hexdigest()[:16]


def unique_sources(courses: list[dict[str, Any]]) -> dict[str, dict[str, Any]]:
    found: dict[str, dict[str, Any]] = {}
    for course in courses:
        source = source_text(course)
        if not source:
            continue
        entry = found.setdefault(text_key(source), {"source": source, "courseIds": []})
        entry["courseIds"].append(course["id"])
    return found


def is_daily_quota(message: str) -> bool:
    return "PerDay" in message or "per day" in message.lower()


async def run(args: argparse.Namespace) -> None:
    courses = json.loads(args.courses.read_text())
    sources = unique_sources(courses)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    done = (
        {json.loads(line)["key"] for line in args.out.read_text().splitlines()}
        if args.out.exists()
        else set()
    )
    pending = [(key, entry) for key, entry in sources.items() if key not in done][: args.limit]
    print(f"courses={len(courses)} unique={len(sources)} done={len(done)} pending={len(pending)}")
    model = build_extraction_model(os.environ["GEMINI_API_KEY"], args.model)
    interval = 60.0 / args.rpm
    for index, (key, entry) in enumerate(pending, 1):
        for attempt in range(1, MAX_ATTEMPTS + 1):
            started = time.monotonic()
            try:
                result = await extract(model, entry["source"])
            except Exception as exc:
                message = str(exc)
                print(f"{index} attempt={attempt} {type(exc).__name__} {message[:160]}")
                if is_daily_quota(message):
                    print("daily quota reached, stopping")
                    return
                await asyncio.sleep(RETRY_WAIT_SECONDS)
                continue
            elapsed = time.monotonic() - started
            row = {
                "key": key,
                "courseIds": entry["courseIds"],
                "raw": result.raw.model_dump(mode="json"),
                "grounded": result.grounded.attributes.model_dump(mode="json"),
                "rejected": result.grounded.rejected,
                "inputTokens": result.input_tokens,
                "outputTokens": result.output_tokens,
                "model": result.model_name,
                "elapsedSeconds": round(elapsed, 2),
                "attempts": attempt,
            }
            with args.out.open("a") as handle:
                handle.write(json.dumps(row, ensure_ascii=False) + "\n")
            await asyncio.sleep(max(0.0, interval - elapsed))
            break
    print("finished")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--courses", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--model", default="gemini-2.5-flash")
    parser.add_argument("--rpm", type=float, default=5.0)
    parser.add_argument("--limit", type=int, default=None)
    asyncio.run(run(parser.parse_args()))


if __name__ == "__main__":
    main()
