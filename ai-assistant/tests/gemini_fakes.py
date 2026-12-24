from __future__ import annotations

import json
import threading
import time
from collections import defaultdict
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

Answer = Callable[[], tuple[int, dict[str, Any]]]


def gemini_answer(
    part: dict[str, Any], *, tokens: tuple[int, int, int] | None = (100, 10, 5), version: str = "m"
) -> Answer:
    body: dict[str, Any] = {
        "candidates": [{"content": {"role": "model", "parts": [part]}, "finishReason": "STOP"}],
        "modelVersion": version,
    }
    if tokens is not None:
        prompt, output, thoughts = tokens
        body["usageMetadata"] = {
            "promptTokenCount": prompt,
            "candidatesTokenCount": output,
            "thoughtsTokenCount": thoughts,
            "totalTokenCount": prompt + output + thoughts,
        }
    return lambda: (200, body)


def text_part(text: str) -> dict[str, Any]:
    return {"text": text}


def call_part(name: str, **args: Any) -> dict[str, Any]:
    return {"functionCall": {"name": name, "args": args}}


def gemini_error(
    status: int, name: str, message: str = "failed", quota_id: str | None = None
) -> Answer:
    details = (
        [
            {
                "@type": "type.googleapis.com/google.rpc.QuotaFailure",
                "violations": [{"quotaId": quota_id, "quotaValue": "500"}],
            }
        ]
        if quota_id
        else []
    )
    error = {"code": status, "message": message, "status": name, "details": details}
    return lambda: (status, {"error": error})


def quota_error(quota_id: str = "GenerateRequestsPerDayPerProjectPerModel-FreeTier") -> Answer:
    return gemini_error(429, "RESOURCE_EXHAUSTED", quota_id=quota_id)


def slow_answer(seconds: float) -> Answer:
    def respond() -> tuple[int, dict[str, Any]]:
        time.sleep(seconds)
        return gemini_answer(text_part("늦은 답"))()

    return respond


@dataclass
class FakeGemini:
    url: str
    scripts: dict[str, list[Answer]]
    requested: dict[str, int] = field(default_factory=lambda: defaultdict(int))


@contextmanager
def fake_gemini(**scripts: list[Answer]) -> Iterator[FakeGemini]:
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            self.rfile.read(int(self.headers["Content-Length"]))
            model = self.path.split("/models/")[1].split(":")[0]
            state.requested[model] += 1
            status, body = state.scripts[model].pop(0)()
            data = json.dumps(body).encode()
            try:
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def log_message(self, format: str, *args: Any) -> None:
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    state = FakeGemini(f"http://127.0.0.1:{server.server_port}", scripts)
    thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.02})
    thread.start()
    try:
        yield state
    finally:
        server.shutdown()
        server.server_close()
        thread.join()
