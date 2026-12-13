"""Tool gateway (design 6.2; Java ``ToolBroker``).

Each call is recorded in ``tool_invocation`` under ``operation_key = run:turn:ordinal:name:sha256(arguments)``
before it runs. A key that already SUCCEEDED returns the recorded result without running the tool or spending a tool
slot. Read-only batches are prepared one call at a time (fence, slot, ledger row; each committed), then executed with
bounded concurrency, and the results are written back in ordinal order, each only if its row still belongs to this
epoch.

A tool that ran and failed is a result for the model (``{"ok": false, "error", "tool"}``); a fence code from the
business side stops the run (:class:`LeaseLost`); an unknown tool or invalid arguments refuse the call
(:class:`ToolRefused`).
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import uuid
from dataclasses import dataclass
from typing import Any, Awaitable, Callable, Protocol

from ..business.client import BusinessError
from ..config import Settings
from ..errors import FENCE_CODES, LeaseLost, ToolRefused
from ..governance import budget
from ..governance.events import append_event
from ..governance.lease import Lease, fence
from ..graph.context import jsonb_text

_UUID = {"type": "string", "description": "UUID"}

# Fallback for tests when ``ToolGateway`` is constructed without a fetched ``tool_release``.
INPUT_SCHEMAS: dict[str, dict] = {
    "evidence_search": {"type": "object", "required": ["revisionId", "query"], "properties": {
        "revisionId": _UUID, "query": {"type": "string", "minLength": 1, "maxLength": 500},
        "topK": {"type": "integer", "minimum": 1, "maximum": 20}}, "additionalProperties": False},
    "evidence_verify": {"type": "object", "required": ["evidenceId"], "properties": {"evidenceId": _UUID},
                        "additionalProperties": False},
    "mcp_material_lookup": {"type": "object", "required": ["materialCode"], "properties": {
        "materialCode": {"type": "string", "minLength": 1, "maxLength": 80}, "connectorId": {"type": "string"}},
        "additionalProperties": False},
    "sample_get_snapshot": {"type": "object", "required": ["revisionId"], "properties": {"revisionId": _UUID},
                            "additionalProperties": False},
    "survey_get_stats": {"type": "object", "required": ["revisionId"], "properties": {"revisionId": _UUID},
                         "additionalProperties": False},
    "vision_get_comparison": {"type": "object", "required": ["comparisonId"], "properties": {"comparisonId": _UUID},
                              "additionalProperties": False},
}


def research_tool_schemas() -> list[dict]:
    """The research tools as Java offers them: ordered by tool name, one generic description."""
    return [{"type": "function", "function": {"name": name, "description": "CraftPilot authorized read-only tool",
                                              "parameters": INPUT_SCHEMAS[name]}}
            for name in sorted(INPUT_SCHEMAS)]


def sha256_hex(text: str | None) -> str:
    return hashlib.sha256((text or "").encode("utf-8")).hexdigest()


def operation_key(run: uuid.UUID, turn: uuid.UUID, ordinal: int, name: str, arguments: str) -> str:
    return f"{run}:{turn}:{ordinal}:{name}:{sha256_hex(arguments)}"


class ToolExecutor(Protocol):
    async def execute(self, lease: Lease, name: str, args: dict) -> dict:
        """Runs one tool; raises :class:`BusinessError` with a contract code on refusal or failure."""


McpLookup = Callable[[Lease, dict], Awaitable[dict]]


class BusinessToolExecutor:
    """Research tools over the BusinessPort HTTP client; ``mcp_material_lookup`` goes to the MCP connector."""

    def __init__(self, business, mcp: McpLookup | None = None):
        self.business = business
        self.mcp = mcp

    async def execute(self, lease: Lease, name: str, args: dict) -> dict:
        token = lease.token
        if name == "sample_get_snapshot":
            return await self.business.sample_snapshot(token, args["revisionId"])
        if name == "survey_get_stats":
            return await self.business.survey_stats(token, args["revisionId"])
        if name == "evidence_search":
            return await self.business.search_evidence(token, args["revisionId"], args["query"],
                                                       int(args.get("topK", 5)))
        if name == "evidence_verify":
            evidence = str(args["evidenceId"])
            checked = await self.business.verify_evidence(token, [evidence])
            valid = [str(v) for v in checked.get("validIds") or []]
            invalid = [str(v) for v in checked.get("invalidIds") or []]
            return {"evidenceId": evidence, "valid": evidence in valid, "validIds": valid, "invalidIds": invalid}
        if name == "vision_get_comparison":
            return await self.business.vision_comparison(token, args["comparisonId"])
        if name == "mcp_material_lookup":
            if self.mcp is None:
                raise BusinessError("MCP_NOT_CONFIGURED", 503, False)
            return await self.mcp(lease, args)
        if name == "request_followup":
            # Java returns this when followup is not offered; U4 platform does not execute follow-ups.
            return tool_failure("request_followup", "FOLLOWUP_NOT_AVAILABLE")
        raise BusinessError("FORBIDDEN", 403)


@dataclass
class _Prepared:
    invocation_id: uuid.UUID
    ordinal: int
    name: str
    args: dict
    cached: dict | None


def tool_failure(name: str, error: str) -> dict:
    """Java ``ToolBroker`` failed-map key order before jsonb canonicalization."""
    return {"ok": False, "error": error, "tool": name}


def normalize_tool_result(result: dict) -> dict:
    """Round-trip through PostgreSQL jsonb text so tool messages match Java ``result_json::text``."""
    return json.loads(jsonb_text(result))


class ToolGateway:
    def __init__(self, pool, executor: ToolExecutor, settings: Settings,
                 input_schemas: dict[str, dict] | None = None):
        self.pool = pool
        self.executor = executor
        self.settings = settings
        self.input_schemas = input_schemas or INPUT_SCHEMAS

    async def dispatch_batch(self, lease: Lease, turn_id: uuid.UUID, calls: list[dict]) -> list[dict]:
        """Runs the turn's calls (``{id, name, arguments, ordinal}``) and returns their results in ordinal order."""
        calls = sorted(calls, key=lambda c: c["ordinal"])
        if self.settings.parallel_readonly_tools and len(calls) > 1:
            prepared = [await self._prepare(lease, turn_id, call) for call in calls]
            gate = asyncio.Semaphore(max(1, self.settings.parallel_readonly_limit))

            async def run(item: _Prepared):
                if item.cached is not None:
                    return None
                async with gate:
                    return await self._execute(lease, item)

            outcomes = await asyncio.gather(*(run(p) for p in prepared), return_exceptions=True)
            results = []
            for item, outcome in zip(prepared, outcomes):
                if item.cached is not None:
                    results.append(item.cached)
                    continue
                if isinstance(outcome, BaseException):
                    await self._write(lease, item, "FAILED_FINAL", None, getattr(outcome, "code", "STOPPED"))
                    raise outcome
                status, result, error = outcome
                results.append(await self._write(lease, item, status, result, error))
            return results
        results = []
        for call in calls:
            item = await self._prepare(lease, turn_id, call)
            if item.cached is not None:
                results.append(item.cached)
                continue
            try:
                status, result, error = await self._execute(lease, item)
            except LeaseLost as stop:
                await self._write(lease, item, "FAILED_FINAL", None, stop.code)
                raise
            results.append(await self._write(lease, item, status, result, error))
        return results

    async def _prepare(self, lease: Lease, turn_id: uuid.UUID, call: dict) -> _Prepared:
        name, raw, ordinal = call["name"], call.get("arguments") or "", int(call["ordinal"])
        if name not in self.input_schemas:
            raise ToolRefused("FORBIDDEN", f"Tool {name} is not allowed", 403)
        args = _validated(name, raw, self.input_schemas)
        key = operation_key(lease.run_id, turn_id, ordinal, name, raw)
        m = lease.merchant_id
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, lease, lock=True)
            existing = await conn.fetchrow("""
                SELECT id, status, result_json FROM tool_invocation WHERE merchant_id = $1 AND operation_key = $2
                """, m, key)
            if existing is not None and existing["status"] == "SUCCEEDED":
                return _Prepared(existing["id"], ordinal, name, args, existing["result_json"] or {})
            await budget.consume_tool_slot(conn, m, lease.run_id)
            invocation = existing["id"] if existing is not None else uuid.uuid4()
            if existing is None:
                await conn.execute("""
                    INSERT INTO tool_invocation
                    (merchant_id, id, survey_id, run_id, task_id, turn_id, ordinal, tool_name, arguments_json,
                     arguments_text, arguments_hash, operation_key, status, lease_epoch, dispatch_count)
                    VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, 'DISPATCHING', $13, 1)
                    """, m, invocation, lease.survey_id, lease.run_id, lease.task_id, turn_id, ordinal, name, args,
                    raw, sha256_hex(raw), key, lease.epoch)
            else:
                await conn.execute("""
                    UPDATE tool_invocation SET status = 'DISPATCHING', lease_epoch = $3, result_json = NULL,
                           error_code = NULL, dispatch_count = dispatch_count + 1
                    WHERE merchant_id = $1 AND id = $2
                    """, m, invocation, lease.epoch)
            await append_event(conn, m, lease.survey_id, lease.run_id, "TOOL_CALL", {"tool": name, "ordinal": ordinal})
        return _Prepared(invocation, ordinal, name, args, None)

    async def _execute(self, lease: Lease, item: _Prepared) -> tuple[str, dict, str | None]:
        try:
            return "SUCCEEDED", await self.executor.execute(lease, item.name, item.args), None
        except BusinessError as ex:
            if ex.code in FENCE_CODES:
                raise LeaseLost(ex.code) from ex
            error = ex.code[:60]
        except LeaseLost:
            raise
        except Exception as ex:  # the tool body failed: a result for the model, as in Java
            error = type(ex).__name__[:60]
        return "FAILED_FINAL", tool_failure(item.name, error), error

    async def _write(self, lease: Lease, item: _Prepared, status: str, result: dict | None,
                     error: str | None) -> dict:
        stored = None if result is None else normalize_tool_result(result)
        async with self.pool.acquire() as conn, conn.transaction():
            written = await conn.fetchval("""
                WITH done AS (
                    UPDATE tool_invocation SET status = $4, result_json = $5, error_code = $6,
                           completed_at = clock_timestamp()
                    WHERE merchant_id = $1 AND id = $2 AND lease_epoch = $3 AND status = 'DISPATCHING'
                    RETURNING 1
                )
                SELECT COUNT(*) FROM done
                """, lease.merchant_id, item.invocation_id, lease.epoch, status, stored, error)
            if not written:
                raise LeaseLost("LEASE_FENCE", "Tool invocation was taken over")
            if status != "FAILED_FINAL" or result is not None:
                await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "TOOL_RESULT",
                                   {"tool": item.name, "ordinal": item.ordinal, "status": status})
        return stored if stored is not None else {}


def _validated(name: str, raw: str, schemas: dict[str, dict]) -> dict:
    """Arguments must be a JSON object with the schema's required fields and no others (Java validateSchema)."""
    try:
        args: Any = json.loads(raw) if raw else {}
    except ValueError:
        raise ToolRefused("INVALID_REQUEST", "Tool arguments must be valid JSON", 400) from None
    if not isinstance(args, dict):
        raise ToolRefused("INVALID_REQUEST", "Tool arguments must be a JSON object", 400)
    schema = schemas[name]
    for required in schema["required"]:
        if required not in args:
            raise ToolRefused("INVALID_REQUEST", f"Missing required tool argument: {required}", 400)
    for key in args:
        if key not in schema["properties"]:
            raise ToolRefused("INVALID_REQUEST", f"Unexpected tool argument: {key}", 400)
    return args
