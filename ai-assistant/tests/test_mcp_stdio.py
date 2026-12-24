from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path
from threading import Timer
from typing import Any

import pytest
from mcp import Client, StdioServerParameters
from mcp_fakes import FakePublicApi, http_server, text_json

COMMAND = str(Path(sys.executable).parent / "membershipflow-mcp")
ENV_NAME = "MEMBERSHIPFLOW_BASE_URL"
TIMEOUT_SECONDS = 60


@pytest.mark.parametrize("mode", ["legacy", "auto"])
async def test_client_lists_and_calls_tools_over_stdio(mode: str) -> None:
    api = FakePublicApi()
    with http_server(api) as url:
        params = StdioServerParameters(command=COMMAND, env={ENV_NAME: url})
        async with Client(params, mode=mode, read_timeout_seconds=TIMEOUT_SECONDS) as client:
            assert client.server_info is not None
            assert client.server_info.name == "membershipflow"
            tools = (await client.list_tools()).tools
            found = await client.call_tool("search_courses", {"query": "레이크"})
            missing = await client.call_tool("get_latest_prices", {"course_id": 999})

    assert len(tools) == 6
    assert found.structured_content["courses"][0]["name"] == "레이크사이드"
    assert missing.is_error is True
    assert text_json(missing.content[0].text)["status"] == "not_found"
    assert [request.url.path for request in api.requests] == [
        "/api/v1/courses",
        "/api/v1/courses/999/prices/latest",
    ]


def test_stdout_carries_only_protocol_messages() -> None:
    messages: list[dict[str, Any]] = [
        {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {
                "protocolVersion": "2025-06-18",
                "capabilities": {},
                "clientInfo": {"name": "test", "version": "1"},
            },
        },
        {"jsonrpc": "2.0", "method": "notifications/initialized"},
        {
            "jsonrpc": "2.0",
            "id": 2,
            "method": "tools/call",
            "params": {"name": "get_course_info", "arguments": {"course_id": 999}},
        },
    ]
    with (
        http_server(FakePublicApi()) as url,
        subprocess.Popen(
            [COMMAND],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            env={**os.environ, ENV_NAME: url, "PYTHONIOENCODING": "utf-8"},
        ) as process,
    ):
        assert process.stdin is not None
        assert process.stdout is not None
        lines = []
        watchdog = Timer(TIMEOUT_SECONDS, process.kill)
        watchdog.start()
        try:
            for message in messages:
                process.stdin.write(json.dumps(message) + "\n")
                process.stdin.flush()
                if "id" in message:
                    lines.append(process.stdout.readline())
            rest, stderr = process.communicate(timeout=TIMEOUT_SECONDS)
        finally:
            watchdog.cancel()

    assert [json.loads(line)["id"] for line in lines] == [1, 2]
    assert rest == ""
    assert "status=not_found" in stderr


@pytest.mark.parametrize(
    "value", ["membershipflow.site", "file:///etc/hosts", "http://", "http://localhost:port"]
)
def test_invalid_base_url_stops_with_message_on_stderr(value: str) -> None:
    result = subprocess.run(
        [COMMAND],
        input="",
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=TIMEOUT_SECONDS,
        env={**os.environ, ENV_NAME: value, "PYTHONIOENCODING": "utf-8"},
    )

    assert result.returncode == 1
    assert result.stdout == ""
    assert ENV_NAME in result.stderr
    assert "Traceback" not in result.stderr
