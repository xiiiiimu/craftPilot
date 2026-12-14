"""Model gateway (design 6.1): reserve -> call upstream -> settle, one ``agent_turn`` per call.

* The reservation, the turn count and the REQUESTED turn are written under the lease fence before the call.
* A call that returned is always settled, whether or not the lease is still held; with the lease lost the turn is
  ABANDONED and the reply is not handed to the graph. A call that raised is released and its turn FAILED.
* A process that dies mid call leaves the turn REQUESTED and the reservation HELD; the next claim recovers them
  (:mod:`craftpilot_platform.governance.orphans`).
* ``call_key`` (merchant, run, epoch, call sequence) is unique: repeating a call that already succeeded returns the
  recorded reply without a new reservation or upstream call.
"""

from __future__ import annotations

import json
import os
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Protocol

import httpx

from ..config import Settings
from ..errors import LeaseLost, PlatformError
from ..governance import budget
from ..governance.events import append_event
from ..governance.lease import Lease, fence
from ..graph.context import truncate_utf16
from ..json_compat import dumps_chat_request_body, dumps_compact

CHAT_TEMPERATURE = 0.1

# P1-3 strict final schema (Java AgentLoop.FINAL_FORMAT); used by the parse-repair stage
FINAL_FORMAT = {"type": "json_schema", "json_schema": {
    "name": "research_final", "strict": True, "schema": {
        "type": "object",
        "properties": {
            "recommendation": {"type": "string", "enum": ["PRODUCE", "REVISE", "TRIAL", "HOLD"]},
            "summary": {"type": "string"},
            "evidenceIds": {"type": "array", "items": {"type": "string"}}},
        "required": ["recommendation", "summary", "evidenceIds"],
        "additionalProperties": False}}}


class ChatModel(Protocol):
    async def complete(self, *, messages: list[dict], tools: list[dict], tool_choice: str | None,
                       response_format: dict | None, max_tokens: int) -> dict:
        """An OpenAI-compatible chat completion response (``id``, ``choices[0].message``, ``usage``)."""


class ModelFailed(PlatformError):
    def __init__(self, cause: BaseException):
        super().__init__("MODEL_" + type(cause).__name__, str(cause)[:200])


@dataclass
class ModelTurn:
    turn_id: uuid.UUID
    turn_no: int
    content: str | None
    tool_calls: list[dict] = field(default_factory=list)  # {id, name, arguments, ordinal}
    replayed: bool = False


class ModelGateway:
    def __init__(self, pool, chat: ChatModel, settings: Settings):
        self.pool = pool
        self.chat = chat
        self.settings = settings

    @staticmethod
    def call_key(lease: Lease, seq: int) -> str:
        return f"{lease.merchant_id}:{lease.run_id}:epoch:{lease.epoch}:call:{seq}"

    async def infer(self, lease: Lease, *, seq: int, messages: list[dict], tools: list[dict],
                    tool_choice: str | None = "auto", response_format: dict | None = None,
                    request_summary: str | None = None, layers: dict[str, Any] | None = None) -> ModelTurn:
        tool_choice = "none" if tool_choice == "none" else "auto"
        m, run = lease.merchant_id, lease.run_id
        key = self.call_key(lease, seq)
        replay = await self._replay(m, key)
        if replay is not None:
            return replay
        serialized = json.dumps(messages, ensure_ascii=False, separators=(",", ":")) + (
            json.dumps(tools, ensure_ascii=False, separators=(",", ":")) if tools else "")
        estimate = budget.estimate_tokens(serialized, len(messages))
        max_out = self.settings.max_output_tokens
        reserve_cost = budget.estimate_cost(estimate, max_out, self.settings.input_usd_per_mtok,
                                            self.settings.output_usd_per_mtok)
        turn_id, call_id = uuid.uuid4(), uuid.uuid4()
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, lease, lock=True)
            reservation = await budget.reserve_turn(conn, m, lease.survey_id, run, estimate + max_out, reserve_cost)
            turn_no = await conn.fetchval(
                "SELECT COALESCE(MAX(turn_no), 0) + 1 FROM agent_turn WHERE merchant_id = $1 AND run_id = $2", m, run)
            await conn.execute("""
                INSERT INTO agent_turn (merchant_id, id, survey_id, run_id, task_id, turn_no, status, lease_epoch,
                                        request_summary, model_call_id)
                VALUES ($1, $2, $3, $4, $5, $6, 'REQUESTED', $7, $8, $9)
                """, m, turn_id, lease.survey_id, run, lease.task_id, turn_no, lease.epoch,
                request_summary or f"turn-{turn_no}", call_id)
            await conn.execute("""
                INSERT INTO model_call (merchant_id, id, run_id, turn_id, call_key, reservation_id, status)
                VALUES ($1, $2, $3, $4, $5, $6, 'REQUESTED')
                """, m, call_id, run, turn_id, key, reservation)
            await conn.execute("""
                INSERT INTO context_snapshot
                (merchant_id, id, run_id, turn_id, messages_json, token_estimate, layers_json)
                VALUES ($1, $2, $3, $4, $5, $6, $7)
                """, m, uuid.uuid4(), run, turn_id, messages, estimate, layers)
            await append_event(conn, m, lease.survey_id, run, "TURN_STARTED", {"turnId": turn_id, "turnNo": turn_no})

        try:
            response = await self.chat.complete(messages=messages, tools=tools, tool_choice=tool_choice,
                                                response_format=response_format, max_tokens=max_out)
        except Exception as ex:  # a hard stop (CancelledError, process death) leaves HELD for orphan recovery
            async with self.pool.acquire() as conn, conn.transaction():
                await budget.release(conn, m, reservation, run)
                await conn.execute("""
                    UPDATE agent_turn SET status = 'FAILED', completed_at = clock_timestamp()
                    WHERE merchant_id = $1 AND id = $2 AND status = 'REQUESTED'
                    """, m, turn_id)
                await conn.execute("""
                    UPDATE model_call SET status = 'FAILED', error_code = $3, completed_at = clock_timestamp()
                    WHERE merchant_id = $1 AND id = $2
                    """, m, call_id, type(ex).__name__[:80])
            raise ModelFailed(ex) from ex

        message = (response.get("choices") or [{}])[0].get("message") or {}
        content = message.get("content")
        tool_calls = [{"id": c.get("id"), "name": (c.get("function") or {}).get("name"),
                       "arguments": (c.get("function") or {}).get("arguments") or "", "ordinal": i}
                      for i, c in enumerate(message.get("tool_calls") or [])]
        usage = response.get("usage") or {}
        tokens_in, tokens_out = usage.get("prompt_tokens"), usage.get("completion_tokens")
        exact = tokens_in is not None and tokens_out is not None
        cost = (budget.estimate_cost(tokens_in, tokens_out, self.settings.input_usd_per_mtok,
                                     self.settings.output_usd_per_mtok) if exact else None)
        async with self.pool.acquire() as conn, conn.transaction():
            await budget.settle_model(conn, m, reservation, run, call_id, tokens_in, tokens_out, cost,
                                      "EXACT" if exact else "UNKNOWN", response.get("id"))
            await conn.execute("""
                UPDATE model_call SET status = 'SUCCEEDED', provider_request_id = $3, response_json = $4,
                       tokens_in = $5, tokens_out = $6, cost_usd = $7, completed_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2
                """, m, call_id, response.get("id"), {"content": content, "toolCalls": tool_calls}, tokens_in,
                tokens_out, cost)
        async with self.pool.acquire() as conn, conn.transaction():
            try:
                await fence(conn, lease, lock=True)
            except LeaseLost:
                await conn.execute("""
                    UPDATE agent_turn SET status = 'ABANDONED', completed_at = clock_timestamp()
                    WHERE merchant_id = $1 AND id = $2 AND status = 'REQUESTED'
                    """, m, turn_id)
                raise
            await conn.execute("""
                UPDATE agent_turn SET status = 'RESPONSE_COMMITTED', response_summary = $3, response_content = $4,
                       tool_batch_json = $5, input_tokens = $6, output_tokens = $7, completed_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2
                """, m, turn_id, truncate_utf16(content), content, tool_calls, tokens_in, tokens_out)
        return ModelTurn(turn_id, turn_no, content, tool_calls)

    async def _replay(self, merchant, key: str) -> ModelTurn | None:
        async with self.pool.acquire() as conn:
            row = await conn.fetchrow("""
                SELECT mc.status, mc.response_json, mc.turn_id, t.turn_no
                FROM model_call mc JOIN agent_turn t ON t.merchant_id = mc.merchant_id AND t.id = mc.turn_id
                WHERE mc.merchant_id = $1 AND mc.call_key = $2
                """, merchant, key)
        if row is None:
            return None
        if row["status"] != "SUCCEEDED":
            raise PlatformError("MODEL_CALL_UNSETTLED", "A call with this key did not complete")
        body = row["response_json"] or {}
        return ModelTurn(row["turn_id"], row["turn_no"], body.get("content"), body.get("toolCalls") or [], True)


def build_chat_request_body(*, model: str, messages: list[dict], tools: list[dict], tool_choice: str | None,
                            max_tokens: int, response_format: dict | None) -> dict[str, Any]:
    """Same field order as Java ``ChatModelGateway.chatRequestBody``."""
    body: dict[str, Any] = {"model": model, "messages": messages, "tools": tools,
                            "tool_choice": tool_choice if tool_choice is not None else "auto",
                            "temperature": CHAT_TEMPERATURE, "max_tokens": max_tokens}
    if response_format is not None:
        body["response_format"] = response_format
    return body


class OpenAICompatibleChat:
    """``POST {base}/v1/chat/completions`` (or ``{base}/chat/completions`` when ``base`` already ends in ``/v1``).

    Matches Java ``ChatModelGateway`` URL joining so ``CRAFTPILOT_CHAT_BASE_URL=https://api.openai.com`` works.
    """

    def __init__(self, base_url: str, api_key: str, model: str, transport: httpx.AsyncBaseTransport | None = None,
                 timeout: float = 120.0):
        self._http = httpx.AsyncClient(base_url=normalize_chat_base(base_url), transport=transport, timeout=timeout)
        self._key = api_key
        self.model = model

    async def complete(self, *, messages, tools, tool_choice, response_format, max_tokens) -> dict:
        body = build_chat_request_body(model=self.model, messages=messages,
                                       tools=list(tools) if tools is not None else [],
                                       tool_choice=tool_choice, max_tokens=max_tokens,
                                       response_format=response_format)
        payload = dumps_chat_request_body(body)
        _maybe_capture_request_body(body, payload)
        response = await self._http.post("/chat/completions", content=payload,
                                         headers={"Authorization": f"Bearer {self._key}",
                                                  "Content-Type": "application/json"})
        response.raise_for_status()
        return response.json()

    async def aclose(self) -> None:
        await self._http.aclose()


def _maybe_capture_request_body(body: dict[str, Any], payload: bytes) -> None:
    """When CRAFTPILOT_CAPTURE_MODEL_REQUESTS is set, write the outbound JSON for request-body equivalence checks."""
    capture_dir = os.environ.get("CRAFTPILOT_CAPTURE_MODEL_REQUESTS")
    if not capture_dir:
        return
    scenario = os.environ.get("CRAFTPILOT_CAPTURE_SCENARIO", "capture")
    side = os.environ.get("CRAFTPILOT_CAPTURE_SIDE", "platform")
    root = Path(capture_dir)
    root.mkdir(parents=True, exist_ok=True)
    (root / f"{scenario}-{side}.json").write_bytes(payload)
    (root / f"{scenario}-{side}.pretty.json").write_text(
        json.dumps(body, ensure_ascii=False, indent=2), encoding="utf-8")


def normalize_chat_base(base_url: str) -> str:
    """Strip trailing slash; append ``/v1`` when missing (same rule as Java ChatModelGateway)."""
    base = (base_url or "").rstrip("/")
    if base.endswith("/v1"):
        return base
    return base + "/v1"
