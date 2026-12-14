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
from ..graph.delegation import DELEGATE_SCHEMAS, DelegationService, delegation_tool_schemas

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


FOLLOWUP_SCHEMA = {
    "type": "object",
    "required": ["question"],
    "properties": {"question": {"type": "string", "minLength": 1, "maxLength": 500},
                   "options": {"type": "array", "items": {"type": "string"}}},
    "additionalProperties": False,
}


def followup_tool_schemas() -> list[dict]:
    return [{"type": "function",
             "function": {"name": "request_followup", "description": "Request a survey follow-up question",
                          "parameters": FOLLOWUP_SCHEMA}}]


def active_research_tool_schemas(settings: Settings, *, allow_vision: bool = True,
                                 allow_material: bool = True) -> list[dict]:
    """U4 tools, plus delegate_* when U5/U6 delegation switches are on (default: U4 list)."""
    tools = research_tool_schemas()
    extra = []
    for schema in delegation_tool_schemas():
        name = schema["function"]["name"]
        if name == "delegate_retrieve":
            if settings.multi_agent_retrieve_enabled:
                extra.append(schema)
            continue
        if not settings.delegation_enabled:
            continue
        if name == "delegate_vision" and not allow_vision:
            continue
        if name == "delegate_material" and not allow_material:
            continue
        extra.append(schema)
    return tools + extra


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

    def __init__(self, business, mcp: McpLookup | None = None, delegation: DelegationService | None = None,
                 settings: Settings | None = None):
        self.business = business
        self.mcp = mcp
        self.delegation = delegation
        self.settings = settings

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
        if name == "delegate_vision":
            if self.delegation is None or not (self.settings and self.settings.delegation_enabled):
                raise BusinessError("FORBIDDEN", 403)
            return await self.delegation.submit_vision(lease, args)
        if name == "delegate_material":
            if self.delegation is None or not (self.settings and self.settings.delegation_enabled):
                raise BusinessError("FORBIDDEN", 403)
            return await self.delegation.submit_material(lease, args)
        if name == "delegate_retrieve":
            if self.delegation is None or not (self.settings and self.settings.multi_agent_retrieve_enabled):
                raise BusinessError("FORBIDDEN", 403)
            return await self.delegation.submit_retrieve(lease, args)
        if name == "request_followup":
            if not (self.settings and self.settings.followup_enabled):
                return tool_failure("request_followup", "FOLLOWUP_NOT_AVAILABLE")
            return {"ok": True, "tool": "request_followup", "question": args.get("question")}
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
        schemas = dict(input_schemas or INPUT_SCHEMAS)
        if settings.delegation_enabled or settings.multi_agent_retrieve_enabled:
            schemas.update(DELEGATE_SCHEMAS)
        if settings.followup_enabled:
            schemas["request_followup"] = FOLLOWUP_SCHEMA
        self.input_schemas = schemas

    async def dispatch_batch(self, lease: Lease, turn_id: uuid.UUID, calls: list[dict]) -> list[dict]:
        """Runs the turn's calls (``{id, name, arguments, ordinal}``) and returns their results in ordinal order."""
        calls = sorted(calls, key=lambda c: c["ordinal"])
        # Validate every call before inserting DISPATCHING rows so one bad trailing call cannot strand
        # earlier siblings (D03-r2: 8 readonly + invalid delegate_vision → INVALID_REQUEST).
        for call in calls:
            name = call["name"]
            if name not in self.input_schemas:
                raise ToolRefused("FORBIDDEN", f"Tool {name} is not allowed", 403)
            _validated(name, call.get("arguments") or "", self.input_schemas)
        if self.settings.parallel_readonly_tools and len(calls) > 1:
            prepared: list[_Prepared] = []
            try:
                for call in calls:
                    prepared.append(await self._prepare(lease, turn_id, call))
            except BaseException as ex:
                await self._abandon_prepared(lease, prepared, getattr(ex, "code", type(ex).__name__)[:60])
                raise
            gate = asyncio.Semaphore(max(1, self.settings.parallel_readonly_limit))

            async def run(item: _Prepared):
                if item.cached is not None:
                    return None
                async with gate:
                    return await self._execute(lease, item)

            outcomes = await asyncio.gather(*(run(p) for p in prepared), return_exceptions=True)
            results = []
            for index, (item, outcome) in enumerate(zip(prepared, outcomes)):
                if item.cached is not None:
                    results.append(item.cached)
                    continue
                if isinstance(outcome, BaseException):
                    code = getattr(outcome, "code", type(outcome).__name__)[:60]
                    await self._write(lease, item, "FAILED_FINAL", None, code)
                    await self._abandon_prepared(lease, prepared[index + 1:], code)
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
            except ToolRefused as refused:
                await self._write(lease, item, "FAILED_FINAL", None, refused.code)
                raise
            results.append(await self._write(lease, item, status, result, error))
        return results

    async def _abandon_prepared(self, lease: Lease, prepared: list[_Prepared], error: str) -> None:
        """Mark prepared-but-unfinished DISPATCHING rows FAILED_FINAL so they cannot strand."""
        for item in prepared:
            if item.cached is not None:
                continue
            try:
                await self._write(lease, item, "FAILED_FINAL", None, error)
            except LeaseLost:
                continue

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
            # U5-3: authorization errors (FORBIDDEN) fail the parent; argument mistakes are soft tool results
            # so the model can correct revision ids without killing the run.
            if item.name.startswith("delegate_") and ex.code == "FORBIDDEN":
                raise ToolRefused(ex.code, str(ex) or ex.code, ex.status or 403) from ex
            error = ex.code[:60]
        except LeaseLost:
            raise
        except ToolRefused:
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
