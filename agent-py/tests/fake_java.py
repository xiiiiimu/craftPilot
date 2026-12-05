"""An in-process stand-in for the Java management port (contract endpoints), served via ``httpx.MockTransport``.

It checks what Java checks that matters to the worker (worker secret, current run token, exact system prompt,
idempotency keys, MCP session and call-id binding) and records every request, so tests can assert both on the
worker's behaviour and on what it sent.
"""

from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass, field
from typing import Any, Callable

import httpx

SECRET = "s" * 40
INSTRUCTIONS = "You are the CraftPilot research agent. Return JSON."
TASK = "Survey sv-1 objective: Decide. Authorized revisions: [rev-1]. Active evidence count: 2."
RUN = "run-1"


def claim_body(*, resumed: bool = False, epoch: int = 1, lease_seconds: float = 30, max_turns: int = 8) -> dict:
    return {
        "runId": RUN, "leaseEpoch": epoch, "leaseUntil": "2026-12-05T00:00:30Z", "runToken": f"tok-{epoch}-0",
        "resumed": resumed, "objective": "Decide", "revisionIds": ["rev-1"], "taskMessage": TASK,
        "prompt": {"specId": "research-agent-r3", "version": "2", "contentHash": "h", "instructions": INSTRUCTIONS},
        "limits": {"maxTurns": max_turns, "maxToolCalls": 16, "tokenBudget": 24000, "leaseSeconds": lease_seconds},
    }


def reply(content: str | None = None, calls: list[tuple[str, str, str]] = ()) -> dict:
    """A model reply: text and/or tool calls as (id, name, arguments-string)."""
    message: dict[str, Any] = {"role": "assistant", "content": content}
    if calls:
        message["tool_calls"] = [{"id": i, "type": "function", "function": {"name": n, "arguments": a}}
                                 for i, n, a in calls]
    return message


def api_error(status: int, code: str, retryable: bool = False) -> httpx.Response:
    return httpx.Response(status, json={"code": code, "message": "x", "traceId": "t", "retryable": retryable})


@dataclass
class FakeJava:
    claims: list[dict] = field(default_factory=list)
    replies: list[Any] = field(default_factory=list)  # dict reply, httpx.Response, or Exception to raise
    finals: list[dict] = field(default_factory=list)
    transcript_turns: list[dict] = field(default_factory=list)
    tool_results: dict[str, Any] = field(default_factory=dict)  # tool name -> structuredContent or ("error", code)
    heartbeat_status: Callable[[int], httpx.Response | None] | None = None
    model_delay: float = 0.0
    requests: list[tuple[str, dict, Any]] = field(default_factory=list)
    token_seq: int = 0
    token: str = ""
    sessions: int = 0
    turn_no: int = 0
    committed: dict[str, dict] = field(default_factory=dict)  # idempotency key -> response
    last_tool_calls: list[dict] = field(default_factory=list)

    def transport(self) -> httpx.MockTransport:
        return httpx.MockTransport(self.handle)

    def calls(self, path: str) -> list[tuple[str, dict, Any]]:
        return [r for r in self.requests if r[0] == path]

    async def handle(self, request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content) if request.content else None
        path = request.url.path
        self.requests.append((path, dict(request.headers), body))
        if request.headers.get("authorization") != f"Bearer {SECRET}":
            return api_error(401, "WORKER_UNAUTHENTICATED")
        if path == "/internal/v1/runs:claim":
            if not self.claims:
                return httpx.Response(204)
            claim = self.claims.pop(0)
            self.token = claim["runToken"]
            return httpx.Response(200, json=claim)
        if request.headers.get("x-run-token") != self.token:
            return api_error(401, "RUN_TOKEN_INVALID")
        if path.endswith("/heartbeat"):
            if self.heartbeat_status is not None:
                refused = self.heartbeat_status(len(self.calls(path)))
                if refused is not None:
                    return refused
            self.token_seq += 1
            self.token = f"tok-renewed-{self.token_seq}"
            return httpx.Response(200, json={"leaseUntil": "later", "runToken": self.token})
        if path.endswith("/abandon"):
            return httpx.Response(200, json={})
        if path.endswith("/transcript"):
            return httpx.Response(200, json={"turns": self.transcript_turns})
        if path.endswith("/final"):
            outcome = self.finals.pop(0)
            return outcome if isinstance(outcome, httpx.Response) else httpx.Response(200, json=outcome)
        if path == "/internal/llm/v1/chat/completions":
            return await self.chat(request, body)
        if path == "/internal/mcp":
            return self.mcp(request, body)
        return httpx.Response(404)

    async def chat(self, request: httpx.Request, body: dict) -> httpx.Response:
        messages = body["messages"]
        systems = [m for m in messages if m["role"] == "system"]
        if len(systems) != 1 or messages[0] != {"role": "system", "content": INSTRUCTIONS}:
            return api_error(422, "PROMPT_MISMATCH")
        key = request.headers.get("idempotency-key")
        if key in self.committed:
            return httpx.Response(200, json=self.committed[key])
        if self.model_delay:
            await asyncio.sleep(self.model_delay)
        item = self.replies.pop(0)
        if isinstance(item, Exception):
            raise item
        if isinstance(item, httpx.Response):
            return item
        self.turn_no += 1
        response = {"id": f"turn-{self.turn_no}", "object": "chat.completion",
                    "choices": [{"index": 0, "message": item, "finish_reason": "stop"}]}
        self.committed[key] = response
        self.last_tool_calls = item.get("tool_calls") or []
        return httpx.Response(200, json=response, headers={"X-CraftPilot-Turn-No": str(self.turn_no)})

    def mcp(self, request: httpx.Request, body: dict) -> httpx.Response:
        method = body.get("method")
        if method == "initialize":
            self.sessions += 1
            return httpx.Response(200, json={"jsonrpc": "2.0", "id": body["id"], "result": {
                "protocolVersion": "2025-06-18", "capabilities": {"tools": {}}, "serverInfo": {"name": "fake"}}},
                headers={"Mcp-Session-Id": f"session-{self.sessions}"})
        if request.headers.get("mcp-session-id") != f"session-{self.sessions}":
            return httpx.Response(400, json={"jsonrpc": "2.0", "id": body.get("id"),
                                             "error": {"code": -32600, "data": {"code": "SESSION_REQUIRED"}}})
        if method == "notifications/initialized":
            return httpx.Response(202)
        params = body["params"]
        call_id = params["_meta"]["craftpilot/callId"]
        bound = next((c for c in self.last_tool_calls if c["id"] == call_id), None)
        if (bound is None or bound["function"]["name"] != params["name"]
                or json.loads(bound["function"]["arguments"]) != params["arguments"]):
            return httpx.Response(200, json={"jsonrpc": "2.0", "id": body["id"], "error": {
                "code": -32602, "message": "x", "data": {"code": "TOOL_CALL_NOT_REQUESTED"}}})
        result = self.tool_results.get(params["name"], {"ok": True})
        if isinstance(result, tuple):
            payload = {"code": result[1]}
            return httpx.Response(200, json={"jsonrpc": "2.0", "id": body["id"], "result": {
                "content": [{"type": "text", "text": json.dumps(payload)}], "isError": True}})
        # like ExternalMcpServer: a tool that ran and failed ({"ok": false, ...}) is flagged isError too
        return httpx.Response(200, json={"jsonrpc": "2.0", "id": body["id"], "result": {
            "content": [{"type": "text", "text": json.dumps(result)}], "structuredContent": result,
            "isError": result.get("ok") is False}})
