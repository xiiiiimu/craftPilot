#!/usr/bin/env python3
"""Emit platform OpenAICompatibleChat request bodies for U4 request-body equivalence (stub mode)."""

from __future__ import annotations

import asyncio
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "agent-platform"))

from craftpilot_platform.gateway.model import FINAL_FORMAT, OpenAICompatibleChat  # noqa: E402
from craftpilot_platform.gateway.tools import research_tool_schemas  # noqa: E402


async def main() -> int:
    if len(sys.argv) != 3:
        print("usage: capture_platform_gateway.py <chatBaseUrl> <captureDir>", file=sys.stderr)
        return 2
    base_url, capture_dir = sys.argv[1], sys.argv[2]
    scenarios_path = ROOT / "backend/src/test/resources/eval/request-body-scenarios.json"
    scenarios = json.loads(scenarios_path.read_text(encoding="utf-8"))["scenarios"]
    chat = OpenAICompatibleChat(base_url, "stub", os.environ.get("CRAFTPILOT_CHAT_MODEL", "gpt-4o-mini"))

    os.environ["CRAFTPILOT_CAPTURE_MODEL_REQUESTS"] = capture_dir
    os.environ["CRAFTPILOT_CAPTURE_SIDE"] = "platform"

    for spec in scenarios:
        os.environ["CRAFTPILOT_CAPTURE_SCENARIO"] = spec["name"]
        messages = spec.get("messages")
        if messages is None and spec.get("messagesFile"):
            messages = json.loads((scenarios_path.parent / spec["messagesFile"]).read_text(encoding="utf-8"))
        tools = spec.get("tools")
        if tools == "research":
            tool_list = research_tool_schemas()
        elif tools == "empty":
            tool_list = []
        else:
            tool_list = tools or []
        rf = spec.get("response_format")
        response_format = FINAL_FORMAT if rf == "FINAL_FORMAT" else rf
        await chat.complete(
            messages=messages,
            tools=tool_list,
            tool_choice=spec.get("tool_choice"),
            response_format=response_format,
            max_tokens=int(spec.get("max_tokens", 800)),
        )
    await chat.aclose()
    return 0


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
