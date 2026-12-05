"""HTTP clients for the Java runtime's management port: worker endpoints, the model gateway and the MCP server.

Every request carries the worker secret (``Authorization: Bearer``); every request about a run also carries the
current run token (``X-Run-Token``), read from :class:`Lease` at send time so a token renewed by the heartbeat is
used at once. Neither value is ever logged or put into an exception message.

Stop rules (contract 2.5): any 401, and any 409 that is not retryable, raises :class:`RunStopped`; the worker must
not send anything more for that run. ``TURN_IN_PROGRESS`` (409, retryable) and transport errors on the gateway are
retried with the same ``Idempotency-Key``, which the gateway replays without charging again.
"""

from __future__ import annotations

import asyncio
import itertools
import logging
from dataclasses import dataclass, field
from typing import Any

import httpx

LOG = logging.getLogger("craftpilot_agent")

MCP_PROTOCOL = "2025-06-18"
CALL_ID_META = "craftpilot/callId"


class RunStopped(Exception):
    """The run is no longer ours (fenced, cancelled, past its deadline, failed by Java): stop working on it."""

    def __init__(self, code: str, status: int | None = None):
        super().__init__(code)
        self.code = code
        self.status = status


class WorkerError(Exception):
    """An unexpected answer from Java that is not a stop signal (bad request, server error)."""


@dataclass
class Lease:
    """The run this worker holds, as handed out by claim. ``token`` is replaced by every successful heartbeat."""

    run_id: str
    epoch: int
    token: str
    lease_seconds: float
    stopped: asyncio.Event = field(default_factory=asyncio.Event)
    stop_code: str | None = None

    def stop(self, code: str) -> None:
        if not self.stopped.is_set():
            self.stop_code = code
            self.stopped.set()

    def check(self) -> None:
        """Checkpoint before every request: raise if the heartbeat (or an earlier call) saw the run go."""
        if self.stopped.is_set():
            raise RunStopped(self.stop_code or "STOPPED")

    def __repr__(self) -> str:  # never show the token
        return f"Lease(run_id={self.run_id!r}, epoch={self.epoch})"


def _error_code(response: httpx.Response) -> str:
    try:
        body = response.json()
    except ValueError:
        return f"HTTP_{response.status_code}"
    if isinstance(body, dict):
        error = body.get("error")
        if isinstance(error, dict):  # JSON-RPC error from /internal/mcp
            data = error.get("data")
            if isinstance(data, dict) and data.get("code"):
                return str(data["code"])
        if body.get("code"):
            return str(body["code"])
    return f"HTTP_{response.status_code}"


def _retryable(response: httpx.Response) -> bool:
    try:
        body = response.json()
    except ValueError:
        return False
    return isinstance(body, dict) and body.get("retryable") is True


class InternalApi:
    """Worker endpoints (claim, heartbeat, abandon, transcript, final) and the model gateway."""

    def __init__(self, http: httpx.AsyncClient, secret: str, *, retry_delay: float = 0.5, gateway_attempts: int = 5):
        self._http = http
        self._auth = {"Authorization": f"Bearer {secret}"}
        self._retry_delay = retry_delay
        self._gateway_attempts = gateway_attempts

    def _headers(self, lease: Lease | None = None, extra: dict | None = None) -> dict:
        headers = dict(self._auth)
        if lease is not None:
            headers["X-Run-Token"] = lease.token
        if extra:
            headers.update(extra)
        return headers

    def _stop_or_raise(self, response: httpx.Response, what: str, lease: Lease | None) -> None:
        if response.status_code < 400:
            return
        code = _error_code(response)
        if response.status_code in (401, 409):
            if lease is not None:
                lease.stop(code)
            raise RunStopped(code, response.status_code)
        raise WorkerError(f"{what}: HTTP {response.status_code} {code}")

    async def claim(self, worker_id: str) -> dict | None:
        response = await self._http.post("/internal/v1/runs:claim", json={"workerId": worker_id},
                                         headers=self._headers())
        if response.status_code == 204:
            return None
        if response.status_code != 200:
            raise WorkerError(f"claim: HTTP {response.status_code} {_error_code(response)}")
        return response.json()

    async def heartbeat(self, lease: Lease) -> None:
        response = await self._http.post(f"/internal/v1/runs/{lease.run_id}/heartbeat", headers=self._headers(lease))
        self._stop_or_raise(response, "heartbeat", lease)
        lease.token = response.json()["runToken"]

    async def abandon(self, lease: Lease, reason: str) -> None:
        response = await self._http.post(f"/internal/v1/runs/{lease.run_id}/abandon", json={"reason": reason},
                                         headers=self._headers(lease))
        if response.status_code >= 400:
            LOG.info("agent_abandon_refused run=%s code=%s", lease.run_id, _error_code(response))

    async def transcript(self, lease: Lease) -> list[dict]:
        lease.check()
        response = await self._http.get(f"/internal/v1/runs/{lease.run_id}/transcript", headers=self._headers(lease))
        self._stop_or_raise(response, "transcript", lease)
        return response.json()["turns"]

    async def submit_final(self, lease: Lease, turn_id: str) -> dict:
        lease.check()
        response = await self._http.post(f"/internal/v1/runs/{lease.run_id}/final", json={"turnId": turn_id},
                                          headers=self._headers(lease))
        self._stop_or_raise(response, "final", lease)
        return response.json()

    async def chat(self, lease: Lease, idempotency_key: str, messages: list[dict]) -> dict:
        """One model turn through the gateway. Only ``messages`` matter: Java fixes model, tools and limits."""
        body = {"messages": messages}
        for attempt in itertools.count(1):
            lease.check()
            try:
                response = await self._http.post("/internal/llm/v1/chat/completions", json=body,
                                                 headers=self._headers(lease, {"Idempotency-Key": idempotency_key}))
            except httpx.TransportError as ex:
                if attempt >= self._gateway_attempts:
                    raise WorkerError(f"gateway unreachable: {type(ex).__name__}") from ex
                LOG.info("agent_gateway_retry run=%s attempt=%d reason=%s", lease.run_id, attempt, type(ex).__name__)
                await asyncio.sleep(self._retry_delay)
                continue
            if response.status_code == 409 and _retryable(response) and attempt < self._gateway_attempts:
                LOG.info("agent_gateway_retry run=%s attempt=%d reason=%s", lease.run_id, attempt,
                         _error_code(response))
                await asyncio.sleep(self._retry_delay)
                continue
            if response.status_code == 502:
                # MODEL_UPSTREAM_FAILED: Java has already failed the run, as the Java loop does
                lease.stop(_error_code(response))
                raise RunStopped(_error_code(response), 502)
            self._stop_or_raise(response, "gateway", lease)
            return response.json()
        raise AssertionError("unreachable")


class McpSession:
    """A minimal Streamable HTTP MCP client for ``/internal/mcp`` (JSON responses only, as the server sends)."""

    def __init__(self, http: httpx.AsyncClient, secret: str, lease: Lease):
        self._http = http
        self._secret = secret
        self._lease = lease
        self._session: str | None = None
        self._ids = itertools.count(1)

    def _headers(self) -> dict:
        headers = {
            "Authorization": f"Bearer {self._secret}",
            "X-Run-Token": self._lease.token,
            "Accept": "application/json, text/event-stream",
            "MCP-Protocol-Version": MCP_PROTOCOL,
        }
        if self._session is not None:
            headers["Mcp-Session-Id"] = self._session
        return headers

    async def _post(self, payload: dict) -> httpx.Response:
        self._lease.check()
        response = await self._http.post("/internal/mcp", json=payload, headers=self._headers())
        if response.status_code in (401, 409):
            code = _error_code(response)
            self._lease.stop(code)
            raise RunStopped(code, response.status_code)
        return response

    async def initialize(self) -> None:
        self._session = None
        response = await self._post({
            "jsonrpc": "2.0", "id": next(self._ids), "method": "initialize",
            "params": {"protocolVersion": MCP_PROTOCOL, "capabilities": {},
                       "clientInfo": {"name": "craftpilot-agent", "version": "0.1.0"}},
        })
        if response.status_code != 200 or "result" not in response.json():
            raise WorkerError(f"mcp initialize: HTTP {response.status_code} {_error_code(response)}")
        self._session = response.headers.get("Mcp-Session-Id")
        if not self._session:
            raise WorkerError("mcp initialize: no Mcp-Session-Id")
        await self._post({"jsonrpc": "2.0", "method": "notifications/initialized"})

    async def call_tool(self, call_id: str, name: str, arguments: Any) -> dict:
        """Execute one model tool call; returns the JSON-RPC ``result`` (``structuredContent``, ``isError``)."""
        if self._session is None:
            await self.initialize()
        payload = {"jsonrpc": "2.0", "id": next(self._ids), "method": "tools/call",
                   "params": {"name": name, "arguments": arguments, "_meta": {CALL_ID_META: call_id}}}
        response = await self._post(payload)
        if response.status_code == 404:  # session lost (Java restarted): the spec says initialize again
            await self.initialize()
            payload["id"] = next(self._ids)
            response = await self._post(payload)
        body = response.json() if response.content else {}
        if response.status_code != 200 or "error" in body:
            raise WorkerError(f"mcp tools/call: HTTP {response.status_code} {_error_code(response)}")
        return body["result"]
