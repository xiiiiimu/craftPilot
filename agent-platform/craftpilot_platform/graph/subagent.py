"""U5-2 sub-agents: independent model↔tool loops that charge the parent run budget/ledger."""

from __future__ import annotations

import json
import logging
from dataclasses import replace
from typing import Any
from uuid import UUID

from ..business.client import BusinessError
from ..errors import BudgetStop, LeaseLost, ToolRefused
from ..gateway.model import ModelFailed, ModelGateway
from ..gateway.tools import INPUT_SCHEMAS, ToolGateway, tool_failure
from ..governance.events import append_event
from ..governance.lease import Lease, fence
from .delegation import AUTH_GAP_CODES

LOG = logging.getLogger("craftpilot_platform")

VISION_INSTRUCTIONS = (
    "You are a CraftPilot vision sub-agent. Call vision_get_comparison once with the given comparisonId. "
    "Summarize ONLY fields the tool actually returned (status, visibleDifferences, gapCode, uncertainty). "
    "If the tool fails or returns no usable differences, say that clearly. "
    "Do not invent, guess, or speculate about visual differences. Do not invent evidence IDs."
)
MATERIAL_INSTRUCTIONS = (
    "You are a CraftPilot material sub-agent. Call mcp_material_lookup for the material, "
    "then summarize ONLY what the tool returned. If the tool fails, say so clearly. "
    "Do not invent evidence."
)
RETRIEVE_INSTRUCTIONS = (
    "You are a CraftPilot retrieval sub-agent. Use only the provided readonly tools to gather "
    "evidence and stats for the given focus. Summarize ONLY tool results and list evidence IDs "
    "the tools actually returned. Do not invent evidence or a final PRODUCE/REVISE recommendation."
)

VISION_TOOLS = [
    {"type": "function",
     "function": {"name": "vision_get_comparison", "description": "Authorized vision comparison",
                  "parameters": INPUT_SCHEMAS["vision_get_comparison"]}},
]
MATERIAL_TOOLS = [
    {"type": "function",
     "function": {"name": "mcp_material_lookup", "description": "Authorized MCP material lookup",
                  "parameters": INPUT_SCHEMAS["mcp_material_lookup"]}},
    {"type": "function",
     "function": {"name": "sample_get_snapshot", "description": "Authorized sample snapshot",
                  "parameters": INPUT_SCHEMAS["sample_get_snapshot"]}},
]
RETRIEVE_TOOLS = [
    {"type": "function",
     "function": {"name": "evidence_search", "description": "Search survey evidence",
                  "parameters": INPUT_SCHEMAS["evidence_search"]}},
    {"type": "function",
     "function": {"name": "survey_get_stats", "description": "Survey stats and polls",
                  "parameters": INPUT_SCHEMAS["survey_get_stats"]}},
    {"type": "function",
     "function": {"name": "sample_get_snapshot", "description": "Authorized sample snapshot",
                  "parameters": INPUT_SCHEMAS["sample_get_snapshot"]}},
]


class AuthFailed(Exception):
    def __init__(self, code: str, message: str = ""):
        super().__init__(message or code)
        self.code = code


class VisionUnavailable(Exception):
    def __init__(self, message: str = "VISION_UNAVAILABLE"):
        super().__init__(message)
        self.code = "VISION_UNAVAILABLE"


class SubAgentRunner:
    """Runs one child handoff as its own agent_task model loop against the parent run ledger."""

    def __init__(self, pool, models: ModelGateway, tools: ToolGateway, business=None):
        self.pool = pool
        self.models = models
        self.tools = tools
        self.business = business

    async def run(self, parent: Lease, handoff: dict) -> dict[str, Any]:
        role = handoff["target_role"]
        child_lease = replace(parent, task_id=handoff["child_task_id"])
        await self._mark_running(parent, handoff["id"], handoff["child_task_id"])
        try:
            if role == "VISION":
                scope = await self._ensure_vision_scope(parent, handoff)
                result = await self._loop(child_lease, handoff, VISION_INSTRUCTIONS, VISION_TOOLS,
                                          self._vision_task(handoff, scope), role="VISION")
            elif role == "RETRIEVE":
                result = await self._loop(child_lease, handoff, RETRIEVE_INSTRUCTIONS, RETRIEVE_TOOLS,
                                          self._retrieve_task(handoff), role="RETRIEVE")
            else:
                result = await self._loop(child_lease, handoff, MATERIAL_INSTRUCTIONS, MATERIAL_TOOLS,
                                          self._material_task(handoff), role="MATERIAL")
            await self._complete(parent, handoff, True, result)
            return {"status": "SUCCEEDED", "result": result}
        except AuthFailed as auth:
            body = {"gapCode": auth.code, "message": str(auth)}
            await self._complete(parent, handoff, False, body)
            raise
        except VisionUnavailable as missing:
            body = {"gapCode": "VISION_UNAVAILABLE", "message": str(missing)}
            await self._complete(parent, handoff, False, body)
            return {"status": "FAILED", "result": body}
        except LeaseLost as lost:
            if lost.code == "RUN_CANCELLED":
                await self._cancel(parent, handoff)
                return {"status": "CANCELLED", "result": {"gapCode": "CANCELLED", "message": lost.code}}
            raise
        except (BudgetStop, ModelFailed, ToolRefused, BusinessError, Exception) as failed:
            code = getattr(failed, "code", type(failed).__name__)
            if code in AUTH_GAP_CODES:
                body = {"gapCode": code, "message": str(failed)}
                await self._complete(parent, handoff, False, body)
                raise AuthFailed(code, str(failed)) from failed
            if role == "VISION":
                gap = "VISION_UNAVAILABLE"
            elif role == "RETRIEVE":
                gap = "RETRIEVE_UNAVAILABLE"
            else:
                gap = "MATERIAL_UNAVAILABLE"
            body = {"gapCode": gap, "message": f"{code}: {failed}"[:400]}
            await self._complete(parent, handoff, False, body)
            return {"status": "FAILED", "result": body}

    async def _ensure_vision_scope(self, parent: Lease, handoff: dict) -> dict:
        scope = dict(handoff.get("evidence_scope") or {})
        comparison = scope.get("comparisonId")
        if comparison:
            return scope
        revisions = scope.get("revisions") or []
        if self.business is not None and len(revisions) >= 2:
            try:
                found = await self.business.find_vision_comparison(
                    parent.token, str(revisions[0]), str(revisions[1]))
                comparison = (found or {}).get("comparisonId")
            except BusinessError:
                comparison = None
        if not comparison:
            raise VisionUnavailable("missing comparisonId and no comparison for revision pair")
        scope["comparisonId"] = comparison
        return scope

    async def _loop(self, lease: Lease, handoff: dict, instructions: str, tool_schemas: list[dict],
                    task: str, *, role: str) -> dict:
        messages = [{"role": "system", "content": instructions}, {"role": "user", "content": task}]
        vision_ok = False
        evidence_id: str | None = None
        max_turns = 4
        for _ in range(max_turns):
            await self._fence(lease)
            seq = await self._next_seq(lease)
            turn = await self.models.infer(lease, seq=seq, messages=messages, tools=tool_schemas)
            if not turn.tool_calls:
                if role == "VISION" and not vision_ok:
                    raise VisionUnavailable("vision tool did not return a usable comparison")
                body = {"summary": (turn.content or "").strip() or "ok", "role": handoff["target_role"]}
                if evidence_id:
                    body["evidenceId"] = evidence_id
                return body
            messages.append({"role": "assistant", "content": turn.content,
                             "tool_calls": [{"id": c["id"], "type": "function",
                                             "function": {"name": c["name"], "arguments": c["arguments"]}}
                                            for c in turn.tool_calls]})
            try:
                results = await self.tools.dispatch_batch(lease, turn.turn_id, turn.tool_calls)
            except BusinessError as ex:
                if ex.code in AUTH_GAP_CODES:
                    raise AuthFailed(ex.code, str(ex)) from ex
                if role == "VISION":
                    raise VisionUnavailable(f"{ex.code}: {ex}") from ex
                raise
            for call, result in zip(turn.tool_calls, results):
                if isinstance(result, dict) and result.get("ok") is False:
                    err = str(result.get("error") or "")
                    if err in AUTH_GAP_CODES:
                        raise AuthFailed(err, err)
                    if call.get("name") == "vision_get_comparison" or role == "VISION":
                        raise VisionUnavailable(err or "vision tool failed")
                if call.get("name") == "vision_get_comparison" and _vision_tool_ok(result):
                    vision_ok = True
                    if isinstance(result, dict) and result.get("evidenceId"):
                        evidence_id = str(result["evidenceId"])
                messages.append({"role": "tool", "tool_call_id": call["id"],
                                 "content": json.dumps(result, ensure_ascii=False)})
        if role == "VISION" and not vision_ok:
            raise VisionUnavailable("vision sub-agent reached turn limit without a usable comparison")
        body = {"summary": "sub-agent reached turn limit", "role": handoff["target_role"]}
        if evidence_id:
            body["evidenceId"] = evidence_id
        return body

    @staticmethod
    def _vision_task(handoff: dict, scope: dict) -> str:
        revisions = scope.get("revisions") if isinstance(scope, dict) else scope
        comparison = scope.get("comparisonId") if isinstance(scope, dict) else None
        return (f"Objective: {handoff['objective']}. Compare revisions {revisions}. "
                f"Call vision_get_comparison with comparisonId={comparison}. "
                f"Summarize only the tool result.")

    @staticmethod
    def _material_task(handoff: dict) -> str:
        scope = handoff.get("evidence_scope") or {}
        code = scope.get("materialCode") if isinstance(scope, dict) else None
        connector = scope.get("connectorId") if isinstance(scope, dict) else None
        return (f"Objective: {handoff['objective']}. Look up materialCode={code} "
                f"via mcp_material_lookup (connectorId={connector}).")

    @staticmethod
    def _retrieve_task(handoff: dict) -> str:
        scope = handoff.get("evidence_scope") or {}
        focus = scope.get("focus") if isinstance(scope, dict) else None
        revision = scope.get("revisionId") if isinstance(scope, dict) else None
        return (f"Objective: {handoff['objective']}. Focus={focus}. "
                f"Use evidence_search and survey_get_stats on revisionId={revision}. "
                f"Return a short summary and any evidence IDs from tool results.")

    async def _fence(self, lease: Lease) -> None:
        async with self.pool.acquire() as conn:
            await fence(conn, lease)

    async def _next_seq(self, lease: Lease) -> int:
        """Call sequence shared with the parent run so usage charges one ledger (unique call_key)."""
        async with self.pool.acquire() as conn:
            used = await conn.fetchval(
                "SELECT COUNT(*) FROM model_call WHERE merchant_id = $1 AND run_id = $2",
                lease.merchant_id, lease.run_id)
        return int(used or 0) + 1

    async def _mark_running(self, parent: Lease, handoff_id: UUID, child_task_id: UUID) -> None:
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, parent, lock=True)
            await conn.execute("""
                UPDATE handoff SET status = 'RUNNING'
                WHERE merchant_id = $1 AND id = $2 AND status = 'SUBMITTED'
                """, parent.merchant_id, handoff_id)
            await conn.execute("""
                UPDATE agent_task SET status = 'RUNNING',
                       started_at = COALESCE(started_at, clock_timestamp())
                WHERE merchant_id = $1 AND id = $2
                """, parent.merchant_id, child_task_id)

    async def _complete(self, parent: Lease, handoff: dict, success: bool, result: dict) -> None:
        status = "SUCCEEDED" if success else "FAILED"
        async with self.pool.acquire() as conn, conn.transaction():
            await conn.execute("""
                UPDATE handoff SET status = $3, result_json = $4::jsonb, finished_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2 AND status IN ('SUBMITTED', 'RUNNING')
                """, parent.merchant_id, handoff["id"], status, result)
            await conn.execute("""
                UPDATE agent_task SET status = $3, result_json = $4::jsonb, finished_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2
                """, parent.merchant_id, handoff["child_task_id"], status, result)
            await append_event(conn, parent.merchant_id, parent.survey_id, parent.run_id,
                               "HANDOFF_" + status, {"handoffId": str(handoff["id"])})

    async def _cancel(self, parent: Lease, handoff: dict) -> None:
        body = {"gapCode": "CANCELLED", "message": "parent cancelled"}
        async with self.pool.acquire() as conn, conn.transaction():
            await conn.execute("""
                UPDATE handoff SET status = 'CANCELLED', result_json = $3::jsonb, finished_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2 AND status IN ('SUBMITTED', 'RUNNING')
                """, parent.merchant_id, handoff["id"], body)
            await conn.execute("""
                UPDATE agent_task SET status = 'CANCELLED', result_json = $3::jsonb,
                       finished_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2
                """, parent.merchant_id, handoff["child_task_id"], body)


def _vision_tool_ok(result: Any) -> bool:
    if not isinstance(result, dict) or result.get("ok") is False:
        return False
    status = str(result.get("status") or "").upper()
    if status in {"FAILED", "GAP", "ERROR"}:
        return False
    if result.get("error"):
        return False
    return True
