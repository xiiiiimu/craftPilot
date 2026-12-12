"""Research requests from the business side (contract 5.3): ``createResearchRequest`` / ``cancelResearchRequest``.

Create writes the authorization snapshot (ticket, revisions), an assignment, an attempt, a QUEUED run and its
research task in one transaction, deduplicated on ``idempotencyKey``. The ticket and run ids are the business ids
when the caller sends them (``ticketId``, ``runId``), so run tokens name the ticket and run the business side knows.
"""

from __future__ import annotations

import hashlib
import json
import uuid
from datetime import datetime
from typing import Any
from uuid import UUID

import asyncpg

from ..config import WORKFLOW_ID, Settings
from ..errors import PlatformError, invalid
from .events import append_event

ACTIVE = ("QUEUED", "RUNNING", "RECOVERING")


def _uuid(body: dict, name: str, required: bool = True) -> UUID | None:
    raw = body.get(name)
    if raw in (None, ""):
        if required:
            raise invalid(f"Missing {name}")
        return None
    try:
        return UUID(str(raw))
    except ValueError:
        raise invalid(f"Invalid UUID for {name}") from None


def _hash(value: Any) -> str:
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest()


async def create_research_request(pool, body: dict, settings: Settings) -> dict:
    merchant = _uuid(body, "merchantId")
    survey = _uuid(body, "surveyId")
    created_by = _uuid(body, "createdBy")
    ticket_id = _uuid(body, "ticketId", required=False)
    run_id = _uuid(body, "runId", required=False)
    objective = body.get("objective")
    if not isinstance(objective, str) or not objective.strip() or len(objective) > 500:
        raise invalid("objective must be 1-500 characters")
    raw_revisions = body.get("revisionIds")
    if not isinstance(raw_revisions, list) or not raw_revisions:
        raise invalid("revisionIds must be a non-empty list")
    try:
        revisions = sorted({UUID(str(r)) for r in raw_revisions})
    except ValueError:
        raise invalid("Invalid UUID in revisionIds") from None
    key = body.get("idempotencyKey")
    if not isinstance(key, str) or not key.strip() or len(key) > 200:
        raise invalid("idempotencyKey must be 1-200 characters")
    workflow = body.get("workflowId") or WORKFLOW_ID
    if workflow != WORKFLOW_ID:
        raise PlatformError("WORKFLOW_DISABLED", f"Workflow {workflow} is not served by the agent platform", 400)
    deadline = _deadline(body.get("deadlineAt"))
    source_type = str(body.get("sourceType") or "MANUAL")[:40]
    request_hash = _hash({"surveyId": str(survey), "objective": objective, "revisionIds": [str(r) for r in revisions],
                          "ticketId": str(ticket_id) if ticket_id else None, "createdBy": str(created_by),
                          "workflowId": workflow, "runId": str(run_id) if run_id else None})
    for _ in range(2):
        existing = await _existing(pool, merchant, key, request_hash)
        if existing is not None:
            return existing
        try:
            return await _insert(pool, settings, merchant, survey, ticket_id or uuid.uuid4(), run_id or uuid.uuid4(),
                                 created_by, objective, revisions, deadline, source_type, key, request_hash, workflow)
        except asyncpg.UniqueViolationError:
            continue  # a concurrent request with the same key won; replay it
    raise PlatformError("IDEMPOTENCY_CONFLICT", "Research request key collided", 409)


async def _existing(pool, merchant: UUID, key: str, request_hash: str) -> dict | None:
    async with pool.acquire() as conn:
        row = await conn.fetchrow("""
            SELECT t.id AS ticket_id, t.request_hash, r.id AS run_id, r.status
            FROM ticket t JOIN agent_run r ON r.merchant_id = t.merchant_id AND r.ticket_id = t.id
            WHERE t.merchant_id = $1 AND t.idempotency_key = $2
            ORDER BY r.created_at LIMIT 1
            """, merchant, key)
    if row is None:
        return None
    if row["request_hash"] != request_hash:
        raise PlatformError("IDEMPOTENCY_CONFLICT", "Same idempotency key with a different request", 409)
    return {"ticketId": str(row["ticket_id"]), "runId": str(row["run_id"]), "status": row["status"],
            "created": False}


async def _insert(pool, settings: Settings, merchant, survey, ticket, run, created_by, objective, revisions,
                  deadline, source_type, key, request_hash, workflow) -> dict:
    assignment, attempt, task = uuid.uuid4(), uuid.uuid4(), uuid.uuid4()
    async with pool.acquire() as conn, conn.transaction():
        await conn.execute("""
            INSERT INTO ticket (merchant_id, id, survey_id, objective, deadline_at, created_by, source_type,
                                idempotency_key, request_hash)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)
            """, merchant, ticket, survey, objective, deadline, created_by, source_type, key, request_hash)
        await conn.executemany("""
            INSERT INTO ticket_revision (merchant_id, ticket_id, revision_id) VALUES ($1, $2, $3)
            """, [(merchant, ticket, r) for r in revisions])
        await conn.execute("""
            INSERT INTO assignment (merchant_id, id, ticket_id, status) VALUES ($1, $2, $3, 'READY')
            """, merchant, assignment, ticket)
        await conn.execute("""
            INSERT INTO agent_run_attempt (merchant_id, id, ticket_id, assignment_id, attempt_no, status)
            VALUES ($1, $2, $3, $4, 1, 'PENDING')
            """, merchant, attempt, ticket, assignment)
        await conn.execute("""
            INSERT INTO agent_run (merchant_id, id, survey_id, ticket_id, attempt_id, workflow_id, status,
                                   execution_deadline, max_turns, max_tool_calls, token_budget, cost_budget_usd)
            VALUES ($1, $2, $3, $4, $5, $6, 'QUEUED', clock_timestamp() + make_interval(secs => $7),
                    $8, $9, $10, 1.000000)
            """, merchant, run, survey, ticket, attempt, workflow, float(settings.run_timeout_seconds),
            settings.max_turns, settings.max_tool_calls, settings.research_token_budget)
        await conn.execute("""
            INSERT INTO agent_task (merchant_id, id, run_id, logical_key, status)
            VALUES ($1, $2, $3, 'research-main', 'READY')
            """, merchant, task, run)
        await append_event(conn, merchant, survey, run, "RUN_QUEUED",
                           {"ticketId": ticket, "sourceType": source_type, "workflowId": workflow})
    return {"ticketId": str(ticket), "runId": str(run), "status": "QUEUED", "created": True}


async def cancel_research_request(pool, body: dict) -> dict:
    merchant = _uuid(body, "merchantId")
    ticket = _uuid(body, "ticketId", required=False)
    run = _uuid(body, "runId", required=False)
    if ticket is None and run is None:
        raise invalid("ticketId or runId is required")
    reason = str(body.get("reason") or "cancelled")[:120]
    key = body.get("idempotencyKey")
    if not isinstance(key, str) or not key.strip() or len(key) > 200:
        raise invalid("idempotencyKey must be 1-200 characters")
    expected = body.get("expectedVersion")
    request_hash = _hash({"ticketId": str(ticket) if ticket else None, "runId": str(run) if run else None,
                          "expectedVersion": expected, "reason": reason})
    async with pool.acquire() as conn, conn.transaction():
        replay = await conn.fetchrow("""
            SELECT request_hash, response_json FROM research_command
            WHERE merchant_id = $1 AND kind = 'cancel' AND idempotency_key = $2
            """, merchant, key)
        if replay is not None:
            if replay["request_hash"] != request_hash:
                raise PlatformError("IDEMPOTENCY_CONFLICT", "Same idempotency key with a different request", 409)
            return replay["response_json"]
        row = await conn.fetchrow("""
            SELECT id, survey_id, status, version FROM agent_run
            WHERE merchant_id = $1 AND ($2::uuid IS NULL OR ticket_id = $2) AND ($3::uuid IS NULL OR id = $3)
            ORDER BY created_at DESC LIMIT 1 FOR UPDATE
            """, merchant, ticket, run)
        if row is None:
            raise PlatformError("NOT_FOUND", "Run not found", 404)
        if expected is not None and int(expected) != row["version"]:
            raise PlatformError("VERSION_CONFLICT", "Run version mismatch", 409)
        status, version = row["status"], row["version"]
        if status in ACTIVE:
            updated = await conn.fetchrow("""
                UPDATE agent_run SET status = 'CANCEL_REQUESTED', lease_epoch = lease_epoch + 1,
                       terminal_reason = $3, version = version + 1, updated_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2
                RETURNING status, version
                """, merchant, row["id"], reason)
            status, version = updated["status"], updated["version"]
            await append_event(conn, merchant, row["survey_id"], row["id"], "CANCEL_REQUESTED", {"reason": reason})
        response = {"runId": str(row["id"]), "status": status, "version": version}
        await conn.execute("""
            INSERT INTO research_command (merchant_id, kind, idempotency_key, request_hash, response_json)
            VALUES ($1, 'cancel', $2, $3, $4)
            """, merchant, key, request_hash, response)
    return response


def _deadline(raw: Any) -> datetime | None:
    if raw in (None, ""):
        return None
    try:
        return datetime.fromisoformat(str(raw).replace("Z", "+00:00"))
    except ValueError:
        raise invalid("deadlineAt must be an ISO-8601 instant") from None
