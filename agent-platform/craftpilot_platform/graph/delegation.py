"""U5-2: register vision / material handoffs during research (no wait; join runs the children)."""

from __future__ import annotations

import hashlib
import uuid
from datetime import datetime, timezone
from typing import Any
from uuid import UUID

from ..business.client import BusinessError
from ..config import Settings
from ..governance.events import append_event
from ..governance.lease import Lease, fence

AUTH_GAP_CODES = frozenset({"FORBIDDEN", "REVISION_NOT_AUTHORIZED", "CONNECTOR_REVOKED"})

DELEGATE_SCHEMAS: dict[str, dict] = {
    "delegate_vision": {
        "type": "object",
        "required": ["leftRevisionId", "rightRevisionId", "objective"],
        "properties": {
            "leftRevisionId": {"type": "string"},
            "rightRevisionId": {"type": "string"},
            "objective": {"type": "string", "minLength": 1, "maxLength": 500},
            "comparisonId": {"type": "string"},
        },
        "additionalProperties": False,
    },
    "delegate_material": {
        "type": "object",
        "required": ["objective"],
        "properties": {
            "objective": {"type": "string", "minLength": 1, "maxLength": 500},
            "connectorId": {"type": "string"},
            "materialCode": {"type": "string"},
        },
        "additionalProperties": False,
    },
    "delegate_retrieve": {
        "type": "object",
        "required": ["objective", "focus"],
        "properties": {
            "objective": {"type": "string", "minLength": 1, "maxLength": 500},
            "focus": {"type": "string", "minLength": 1, "maxLength": 120},
            "revisionId": {"type": "string"},
        },
        "additionalProperties": False,
    },
}


def delegation_tool_schemas() -> list[dict]:
    return [{"type": "function",
             "function": {"name": name, "description": "CraftPilot sub-agent delegation",
                          "parameters": DELEGATE_SCHEMAS[name]}}
            for name in sorted(DELEGATE_SCHEMAS)]


def handoff_key_vision(left: UUID, right: UUID) -> str:
    a, b = sorted((left, right), key=str)
    return f"vision:{a}:{b}"


def handoff_key_material(connector_id: str, objective: str) -> str:
    digest = hashlib.sha256(objective.encode("utf-8")).hexdigest()[:16]
    return f"material:{connector_id or 'default'}:{digest}"


def handoff_key_retrieve(focus: str, revision_id: str | None) -> str:
    digest = hashlib.sha256(f"{focus}|{revision_id or ''}".encode("utf-8")).hexdigest()[:16]
    return f"retrieve:{digest}"


class DelegationService:
    def __init__(self, pool, settings: Settings):
        self.pool = pool
        self.settings = settings

    async def submit_vision(self, lease: Lease, args: dict) -> dict:
        try:
            left = UUID(str(args["leftRevisionId"]))
            right = UUID(str(args["rightRevisionId"]))
        except (KeyError, ValueError) as ex:
            raise BusinessError("INVALID_REQUEST", 400) from ex
        if left not in lease.revision_ids or right not in lease.revision_ids:
            raise BusinessError("FORBIDDEN", 403, message="Revision not in authorized scope")
        if left == right:
            raise BusinessError("INVALID_REQUEST", 400, message="Vision needs two distinct revisions")
        key = handoff_key_vision(left, right)
        used = await self._count_role(lease, "VISION")
        if used >= self.settings.vision_delegation_quota:
            return {"ok": False, "error": "DELEGATION_QUOTA_EXCEEDED", "tool": "delegate_vision"}
        scope = {"revisions": [str(left), str(right)], "comparisonId": args.get("comparisonId")}
        return await self._submit(lease, key, "VISION", str(args.get("objective") or "Compare revisions"),
                                  scope, args)

    async def submit_material(self, lease: Lease, args: dict) -> dict:
        connector = str(args.get("connectorId") or "default")
        objective = str(args.get("objective") or "")
        if not objective.strip():
            raise BusinessError("INVALID_REQUEST", 400)
        key = handoff_key_material(connector, objective)
        used = await self._count_role(lease, "MATERIAL")
        if used >= self.settings.material_delegation_quota:
            return {"ok": False, "error": "DELEGATION_QUOTA_EXCEEDED", "tool": "delegate_material"}
        scope = {"connectorId": connector, "materialCode": args.get("materialCode")}
        return await self._submit(lease, key, "MATERIAL", objective, scope, args)

    async def submit_retrieve(self, lease: Lease, args: dict) -> dict:
        objective = str(args.get("objective") or "").strip()
        focus = str(args.get("focus") or "").strip()
        if not objective or not focus:
            raise BusinessError("INVALID_REQUEST", 400)
        revision = args.get("revisionId")
        if revision:
            try:
                rev = UUID(str(revision))
            except ValueError as ex:
                raise BusinessError("INVALID_REQUEST", 400) from ex
            if rev not in lease.revision_ids:
                raise BusinessError("FORBIDDEN", 403, message="Revision not in authorized scope")
        else:
            rev = lease.revision_ids[0] if lease.revision_ids else None
        key = handoff_key_retrieve(focus, str(rev) if rev else None)
        used = await self._count_role(lease, "RETRIEVE")
        if used >= self.settings.retrieve_delegation_quota:
            return {"ok": False, "error": "DELEGATION_QUOTA_EXCEEDED", "tool": "delegate_retrieve"}
        scope = {"focus": focus, "revisionId": str(rev) if rev else None}
        return await self._submit(lease, key, "RETRIEVE", objective, scope, args)

    async def _count_role(self, lease: Lease, role: str) -> int:
        async with self.pool.acquire() as conn:
            return int(await conn.fetchval("""
                SELECT COUNT(*) FROM handoff
                WHERE merchant_id = $1 AND run_id = $2 AND target_role = $3
                  AND status NOT IN ('CANCELLED', 'EXPIRED')
                """, lease.merchant_id, lease.run_id, role) or 0)

    async def _submit(self, lease: Lease, key: str, role: str, objective: str, scope: dict | list,
                      args: dict) -> dict:
        m, run = lease.merchant_id, lease.run_id
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, lease, lock=True)
            existing = await conn.fetchrow("""
                SELECT id, child_task_id, status FROM handoff
                WHERE merchant_id = $1 AND run_id = $2 AND handoff_key = $3
                """, m, run, key)
            if existing is not None:
                return {"handoffId": str(existing["id"]), "childTaskId": str(existing["child_task_id"]),
                        "handoffKey": key, "status": existing["status"], "created": False}
            child = uuid.uuid4()
            handoff = uuid.uuid4()
            deadline = await conn.fetchval(
                "SELECT execution_deadline FROM agent_run WHERE merchant_id = $1 AND id = $2", m, run)
            token_budget = max(500, self.settings.research_token_budget // 4)
            tool_budget = max(2, self.settings.max_tool_calls // 4)
            await conn.execute("""
                INSERT INTO agent_task
                (merchant_id, id, run_id, parent_task_id, survey_id, logical_key, status, started_at)
                VALUES ($1, $2, $3, $4, $5, $6, 'READY', clock_timestamp())
                """, m, child, run, lease.task_id, lease.survey_id, f"handoff:{key}")
            await conn.execute("""
                INSERT INTO handoff
                (merchant_id, id, survey_id, run_id, handoff_key, parent_task_id, child_task_id, target_role,
                 skill_id, skill_version, objective, evidence_scope_json, token_budget, tool_budget,
                 deadline_at, status)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12::jsonb, $13, $14, $15, 'SUBMITTED')
                """, m, handoff, lease.survey_id, run, key, lease.task_id, child, role,
                f"{role.lower()}-skill", "1", objective, scope, token_budget, tool_budget, deadline)
            await append_event(conn, m, lease.survey_id, run, "HANDOFF_SUBMITTED",
                               {"handoffKey": key, "role": role, "childTaskId": str(child), "args": args})
        return {"handoffId": str(handoff), "childTaskId": str(child), "handoffKey": key,
                "status": "SUBMITTED", "created": True}


JOIN_GAP_PROMPT = (
    "子任务汇合结果（缺口须在最终答案中显式降级或说明，不得假装已完成视觉/物料核查）。\n"
    "最终答案 evidenceIds 只能填写下列「可引用证据 ID」。"
    "handoffId / childTaskId / comparisonId / revisionId / pollId 等均不可引用。\n"
)


def join_summary_text(result: dict[str, Any]) -> str:
    gaps = result.get("gaps") or []
    lines = [JOIN_GAP_PROMPT]
    citeable: list[str] = []
    for member in result.get("members") or []:
        status = member.get("status")
        key = member.get("handoffKey")
        evidence = member.get("evidenceId")
        if evidence:
            citeable.append(str(evidence))
        if status == "SUCCEEDED":
            if evidence:
                lines.append(
                    f"- {key}: SUCCEEDED 可引用证据 ID={evidence} {member.get('summary') or ''}".rstrip())
            else:
                lines.append(
                    f"- {key}: SUCCEEDED（无业务侧证据 ID，不可把 comparisonId/revisionId 当 evidenceIds） "
                    f"{member.get('summary') or ''}".rstrip())
        else:
            lines.append(f"- {key}: {status} gap={member.get('gapCode') or 'UNKNOWN'} "
                         f"{member.get('message') or ''}".rstrip())
    if citeable:
        lines.append("可引用证据 ID: " + ", ".join(citeable))
    else:
        lines.append("可引用证据 ID: （无）")
    if gaps:
        lines.append("缺口码: " + ", ".join(str(g) for g in gaps))
    else:
        lines.append("无缺口。")
    return "\n".join(lines)


def utcnow() -> datetime:
    return datetime.now(timezone.utc)
