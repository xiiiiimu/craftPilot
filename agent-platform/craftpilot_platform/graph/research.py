"""U5 research workflow graph (extends the U4 single-agent loop).

::

    START -> snapshot -> research (rebuild → model ⇄ tools) -> join -> review -> final -> END

Default settings (``delegation_enabled=false``, ``followup_enabled=false``): snapshot freezes scope, join and
review are zero-side-effect passthroughs, and the research tool list matches U4. Checkpointer thread remains
``{merchant}:{run}:epoch:{epoch}``.
"""

from __future__ import annotations

import json
import logging
import uuid
from typing import Any, TypedDict
from uuid import UUID

from langgraph.graph import END, START, StateGraph

from ..business.client import BusinessError
from ..config import Settings
from ..errors import FENCE_CODES, BudgetStop, LeaseLost, PlatformError, ToolRefused
from ..gateway.model import FINAL_FORMAT, ModelFailed, ModelGateway
from ..gateway.tools import ToolGateway
from ..governance.events import append_event
from ..governance.lease import Lease, fail_run, fence
from ..validate import final as answers
from ..validate import repair
from . import citation, context, followup, memory_cap, plan as research_plan
from .delegation import DelegationService, join_summary_text
from .subagent import AuthFailed, SubAgentRunner

LOG = logging.getLogger("craftpilot_platform")


class ResearchState(TypedDict, total=False):
    calls: int
    turn_id: str
    content: str | None
    tool_calls: list[dict]
    corrected: bool
    route: str
    outcome: str
    join_result: dict
    resume: bool
    followup_requested: bool
    citation_recheck_done: bool
    plan_gap_done: bool
    research_plan: dict
    fallback_hold: bool


class ResearchGraph:
    def __init__(self, pool, lease: Lease, models: ModelGateway, tools: ToolGateway, business, finisher,
                 settings: Settings, instructions: str, tool_schemas: list[dict],
                 consistency: answers.ConsistencyCheck | None = None, checkpointer: Any = None,
                 review_tool_schemas: list[dict] | None = None,
                 subagents: SubAgentRunner | None = None,
                 delegation: DelegationService | None = None):
        self.pool = pool
        self.lease = lease
        self.models = models
        self.tools = tools
        self.business = business
        self.finisher = finisher
        self.settings = settings
        self.instructions = instructions
        self.consistency = consistency
        self.tool_schemas = tool_schemas
        self.review_tool_schemas = review_tool_schemas or []
        self.subagents = subagents or SubAgentRunner(pool, models, tools)
        self.delegation = delegation or DelegationService(pool, settings)
        self.task_message = ""
        self.memory_layers: dict[str, Any] | None = None
        self.graph = self._build(checkpointer)

    @staticmethod
    def thread_id(lease: Lease) -> str:
        return f"{lease.merchant_id}:{lease.run_id}:epoch:{lease.epoch}"

    def _build(self, checkpointer):
        graph = StateGraph(ResearchState)
        graph.add_node("entry", self._guard(self.entry))
        graph.add_node("snapshot", self._guard(self.snapshot))
        graph.add_node("plan", self._guard(self.plan_node))
        graph.add_node("rebuild", self._guard(self.rebuild))
        graph.add_node("model", self._guard(self.model))
        graph.add_node("tools", self._guard(self.run_tools))
        graph.add_node("join", self._guard(self.join))
        graph.add_node("review", self._guard(self.review))
        graph.add_node("final", self._guard(self.final))
        graph.add_edge(START, "entry")
        for node in ("entry", "snapshot", "plan", "rebuild", "model", "tools", "join", "review", "final"):
            graph.add_conditional_edges(
                node, lambda s: s.get("route", END),
                ["snapshot", "plan", "rebuild", "model", "tools", "join", "review", "final", END])
        return graph.compile(checkpointer=checkpointer)

    async def run(self) -> ResearchState:
        limit = 3 * (self.settings.max_turns + 2) + 20
        config = {"recursion_limit": limit, "configurable": {"thread_id": self.thread_id(self.lease)}}
        resume = await self._graph_entry() == "REVIEW_RESUME"
        return await self.graph.ainvoke({"calls": 0, "corrected": False, "resume": resume}, config)

    async def _graph_entry(self) -> str:
        async with self.pool.acquire() as conn:
            return await conn.fetchval(
                "SELECT graph_entry FROM agent_run WHERE merchant_id = $1 AND id = $2",
                self.lease.merchant_id, self.lease.run_id) or "START"

    # ------------------------------------------------------------------ nodes

    async def entry(self, state: ResearchState) -> ResearchState:
        if state.get("resume"):
            return {"route": "review", "resume": True}
        return {"route": "snapshot"}

    async def snapshot(self, state: ResearchState) -> ResearchState:
        lease = self.lease
        async with self.pool.acquire() as conn:
            await fence(conn, lease)
            existing = await conn.fetchrow("""
                SELECT evidence_watermark, revision_ids, survey_status, payload_json
                FROM research_scope WHERE merchant_id = $1 AND run_id = $2
                """, lease.merchant_id, lease.run_id)
        if existing is not None:
            await self._event("NODE_SNAPSHOT", {"reused": True,
                                               "evidenceWatermark": existing["evidence_watermark"]})
            if self.settings.explicit_plan_enabled:
                return {"route": "plan"}
            return {"route": "rebuild"}
        frozen = await self.business.freeze_research_scope(lease.token)
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, lease, lock=True)
            await conn.execute("""
                INSERT INTO research_scope
                (merchant_id, run_id, survey_id, evidence_watermark, revision_ids, survey_status, payload_json)
                VALUES ($1, $2, $3, $4, $5::jsonb, $6, $7::jsonb)
                ON CONFLICT (merchant_id, run_id) DO NOTHING
                """, lease.merchant_id, lease.run_id, lease.survey_id,
                frozen.get("evidenceWatermark"),
                frozen.get("revisionIds") or [str(r) for r in lease.revision_ids],
                frozen.get("surveyStatus"), frozen)
            await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "NODE_SNAPSHOT",
                               {"reused": False, "evidenceWatermark": frozen.get("evidenceWatermark"),
                                "created": frozen.get("created")})
        if self.settings.explicit_plan_enabled:
            return {"route": "plan"}
        return {"route": "rebuild"}

    async def plan_node(self, state: ResearchState) -> ResearchState:
        """U6-2: force a structured plan before the research loop."""
        lease = self.lease
        async with self.pool.acquire() as conn:
            await fence(conn, lease)
            existing = await conn.fetchval("""
                SELECT payload_json FROM research_scope WHERE merchant_id = $1 AND run_id = $2
                """, lease.merchant_id, lease.run_id)
        payload = existing if isinstance(existing, dict) else {}
        if isinstance(payload.get("plan"), dict):
            await self._event("NODE_PLAN", {"reused": True})
            return {"route": "rebuild", "research_plan": payload["plan"]}
        await self.rebuild(state)
        calls = state.get("calls", 0) + 1
        messages = await self.messages()
        messages = messages + [{"role": "user", "content": research_plan.PLAN_PROMPT}]
        turn = await self.models.infer(lease, seq=calls, messages=messages, tools=[], tool_choice="none",
                                       request_summary="research-plan")
        parsed = research_plan.parse_plan(turn.content)
        if parsed is None:
            await self._event("NODE_PLAN", {"ok": False, "gap": "PLAN_PARSE_FAILED"})
            return {"calls": calls, "route": "rebuild"}
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, lease, lock=True)
            await conn.execute("""
                UPDATE research_scope
                SET payload_json = COALESCE(payload_json, '{}'::jsonb) || $3::jsonb
                WHERE merchant_id = $1 AND run_id = $2
                """, lease.merchant_id, lease.run_id, {"plan": parsed})
            await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "NODE_PLAN",
                               {"ok": True, "steps": len(parsed.get("steps") or [])})
        return {"calls": calls, "research_plan": parsed, "route": "rebuild"}

    async def rebuild(self, state: ResearchState) -> ResearchState:
        lease = self.lease
        async with self.pool.acquire() as conn:
            await fence(conn, lease)
            objective = await conn.fetchval("SELECT objective FROM ticket WHERE merchant_id = $1 AND id = $2",
                                            lease.merchant_id, lease.ticket_id)
        if self.settings.research_memory:
            selection = memory_cap.select(
                await self.business.list_memory(lease.token),
                lease.survey_id,
                self.settings.research_memory_max_items,
                self.settings.research_memory_max_tokens,
            )
            objective = selection.append_to_objective(objective)
            self.memory_layers = {
                "memoryIds": selection.memory_ids,
                "memoryTruncatedCount": selection.truncated_count,
            }
        else:
            self.memory_layers = None
        counts = await self.business.research_counts(lease.token)
        self.task_message = context.task_message(lease.survey_id, objective, lease.revision_ids,
                                                 int(counts.get("activeEvidence", 0)),
                                                 int(counts.get("openIssues", 0)))
        return {"route": "model"}

    async def messages(self) -> list[dict]:
        async with self.pool.acquire() as conn:
            history = await context.load_history(conn, self.lease.merchant_id, self.lease.run_id)
        return context.legacy_messages(self.instructions, self.task_message, history)

    async def model(self, state: ResearchState) -> ResearchState:
        calls = state.get("calls", 0) + 1
        turn = await self.models.infer(self.lease, seq=calls, messages=await self.messages(), tools=self.tool_schemas,
                                       layers=self.memory_layers)
        LOG.info("platform_turn run=%s turn=%s tool_calls=%d", self.lease.run_id, turn.turn_no, len(turn.tool_calls))
        # U5: finished research loop goes to join (not directly to final)
        return {"calls": calls, "turn_id": str(turn.turn_id), "content": turn.content, "tool_calls": turn.tool_calls,
                "route": "tools" if turn.tool_calls else "join"}

    async def run_tools(self, state: ResearchState) -> ResearchState:
        await self.tools.dispatch_batch(self.lease, _uuid(state["turn_id"]), state["tool_calls"])
        return {"route": "model"}

    async def join(self, state: ResearchState) -> ResearchState:
        lease = self.lease
        async with self.pool.acquire() as conn:
            await fence(conn, lease)
            handoffs = [dict(r) for r in await conn.fetch("""
                SELECT id, handoff_key, parent_task_id, child_task_id, target_role, objective,
                       evidence_scope_json AS evidence_scope, token_budget, tool_budget, status, result_json
                FROM handoff WHERE merchant_id = $1 AND run_id = $2
                ORDER BY created_at
                """, lease.merchant_id, lease.run_id)]
        if not handoffs:
            await self._event("NODE_JOIN", {"members": 0, "passthrough": True})
            return {"route": "review", "join_result": {"members": [], "gaps": []}}

        join_id = await self._ensure_join(handoffs)
        members_out: list[dict] = []
        gaps: list[str] = []
        auth_fail: str | None = None
        for row in handoffs:
            if row["status"] in ("SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED"):
                member = self._member_from_row(row)
            else:
                try:
                    outcome = await self.subagents.run(lease, row)
                except AuthFailed as auth:
                    auth_fail = auth.code
                    member = {"handoffKey": row["handoff_key"], "status": "FAILED", "gapCode": auth.code,
                              "message": str(auth)}
                else:
                    member = {"handoffKey": row["handoff_key"], "status": outcome["status"],
                              **_flatten_result(outcome.get("result") or {})}
            members_out.append(member)
            if member.get("status") != "SUCCEEDED" and member.get("gapCode"):
                gaps.append(member["gapCode"])
            await self._sync_join_member(join_id, row, member)

        result = {"members": members_out, "gaps": gaps}
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, lease, lock=True)
            await conn.execute("""
                UPDATE task_join SET status = 'COMPLETED', result_json = $3::jsonb,
                       completed_at = clock_timestamp(), result_version = result_version + 1
                WHERE merchant_id = $1 AND id = $2
                """, lease.merchant_id, join_id, result)
            await append_event(conn, lease.merchant_id, lease.survey_id, lease.run_id, "NODE_JOIN", result)
            await self._inject_join_turn(conn, lease, result)

        if auth_fail:
            await fail_run(self.pool, lease, auth_fail)
            return {"outcome": auth_fail, "join_result": result, "route": END}
        return {"route": "review", "join_result": result}

    async def review(self, state: ResearchState) -> ResearchState:
        """Follow-up off → passthrough (or post-join reason). Follow-up on → optional request_followup then pause."""
        members = (state.get("join_result") or {}).get("members") or []
        # U5: after children join, force one parent model turn that sees the join summary before final.
        if members and not state.get("resume"):
            # seq must continue past sub-agent model_calls on the same run (shared ledger / call_key).
            async with self.pool.acquire() as conn:
                used = await conn.fetchval(
                    "SELECT COUNT(*) FROM model_call WHERE merchant_id = $1 AND run_id = $2",
                    self.lease.merchant_id, self.lease.run_id)
            calls = int(used or 0) + 1
            turn = await self.models.infer(self.lease, seq=calls, messages=await self.messages(),
                                           tools=[], tool_choice="none")
            state = {**state, "calls": calls, "turn_id": str(turn.turn_id), "content": turn.content}
            await self._event("NODE_REVIEW", {"post_join_reason": True, "members": len(members)})

        if not self.settings.followup_enabled:
            if not members:
                await self._event("NODE_REVIEW", {"passthrough": True})
            return {"route": "final", "content": state.get("content"), "turn_id": state.get("turn_id"),
                    "calls": state.get("calls", 0)}

        if state.get("resume"):
            # resume path: rebuild task message, no request_followup tools, one answer turn optional
            await self.rebuild(state)
            calls = state.get("calls", 0) + 1
            turn = await self.models.infer(self.lease, seq=calls, messages=await self.messages(),
                                           tools=[], tool_choice="none")
            async with self.pool.acquire() as conn:
                await conn.execute("""
                    UPDATE agent_run SET graph_entry = 'START' WHERE merchant_id = $1 AND id = $2
                    """, self.lease.merchant_id, self.lease.run_id)
            return {"calls": calls, "turn_id": str(turn.turn_id), "content": turn.content, "route": "final",
                    "resume": False}

        if not self.review_tool_schemas:
            return {"route": "final", "content": state.get("content"), "turn_id": state.get("turn_id"),
                    "calls": state.get("calls", 0)}

        # one review turn that may call request_followup
        await self.rebuild(state)
        calls = state.get("calls", 0) + 1
        turn = await self.models.infer(self.lease, seq=calls, messages=await self.messages(),
                                       tools=self.review_tool_schemas)
        if not turn.tool_calls:
            return {"calls": calls, "turn_id": str(turn.turn_id), "content": turn.content, "route": "final"}
        await self.tools.dispatch_batch(self.lease, turn.turn_id, turn.tool_calls)
        asked = any(c.get("name") == "request_followup" for c in turn.tool_calls)
        if asked:
            op_key = followup.followup_operation_key(self.lease.run_id)
            submitted = await self.business.submit_followup(
                self.lease.token, "follow-up from review", None, None, op_key)
            await followup.pause_for_approval(
                self.pool, self.lease, followup_id=UUID(str(submitted["followupId"])),
                operation_key=op_key, question="follow-up from review")
            self.lease.stopped = "WAITING_APPROVAL"
            return {"calls": calls, "outcome": "WAITING_APPROVAL", "route": END, "followup_requested": True}
        return {"calls": calls, "turn_id": str(turn.turn_id), "content": turn.content, "route": "final"}

    async def final(self, state: ResearchState) -> ResearchState:
        answer, calls = state.get("content"), state.get("calls", 0)
        if self.settings.final_parse_repair:
            answer, calls = await self._repair(answer, calls)

        plan_redirect = await self._maybe_plan_gap(state, answer, calls)
        if plan_redirect is not None:
            return plan_redirect

        cite_redirect, answer, calls, fallback = await self._citation_gate(state, answer, calls)
        if cite_redirect is not None:
            return cite_redirect

        retried = bool(state.get("corrected"))

        async def consistency(output: dict, turn_id: str) -> str | None:
            correction = await self.consistency(output, turn_id)
            if correction is not None and retried:
                raise _Inconsistent()
            return correction

        try:
            outcome = await answers.validate(answer, state["turn_id"], self._verify,
                                             consistency if self.consistency else None)
        except _Inconsistent:
            outcome = answers.Rejected("INCONSISTENT_FINAL")
        if isinstance(outcome, answers.Retry):
            await self._store_correction(state["turn_id"], outcome.correction, answer)
            return {"calls": calls, "corrected": True, "route": "model"}
        if isinstance(outcome, answers.Rejected):
            if outcome.reason == "EVIDENCE_VALIDATION_FAILED":
                details = await answers.evidence_failure_details(answer, self._verify)
                async with self.pool.acquire() as conn, conn.transaction():
                    await append_event(conn, self.lease.merchant_id, self.lease.survey_id, self.lease.run_id,
                                       "EVIDENCE_VALIDATION_FAILED", details)
            await fail_run(self.pool, self.lease, outcome.reason)
            return {"calls": calls, "outcome": outcome.reason, "route": END}
        await self.finisher.enter_finishing(self.lease, outcome.final_output)
        result = await self.finisher.write_back(self.lease) if self.settings.publish_research_report else "SUCCEEDED"
        return {"calls": calls, "outcome": result, "route": END, "fallback_hold": fallback}

    # ------------------------------------------------------------------ helpers

    async def _load_plan(self, state: ResearchState) -> dict | None:
        if isinstance(state.get("research_plan"), dict):
            return state["research_plan"]
        async with self.pool.acquire() as conn:
            payload = await conn.fetchval("""
                SELECT payload_json FROM research_scope WHERE merchant_id = $1 AND run_id = $2
                """, self.lease.merchant_id, self.lease.run_id)
        if isinstance(payload, dict) and isinstance(payload.get("plan"), dict):
            return payload["plan"]
        return None

    async def _tool_names_used(self) -> list[str]:
        async with self.pool.acquire() as conn:
            rows = await conn.fetch("""
                SELECT DISTINCT tool_name FROM tool_invocation
                WHERE merchant_id = $1 AND run_id = $2 AND status = 'SUCCEEDED'
                """, self.lease.merchant_id, self.lease.run_id)
        return [str(r["tool_name"]) for r in rows]

    async def _inject_nudge(self, text: str, *, summary: str) -> None:
        lease = self.lease
        async with self.pool.acquire() as conn, conn.transaction():
            turn_no = await conn.fetchval(
                "SELECT COALESCE(MAX(turn_no), 0) + 1 FROM agent_turn WHERE merchant_id = $1 AND run_id = $2",
                lease.merchant_id, lease.run_id)
            await conn.execute("""
                INSERT INTO agent_turn
                (merchant_id, id, survey_id, run_id, task_id, turn_no, status, lease_epoch,
                 request_summary, response_summary, response_content, completed_at)
                VALUES ($1, $2, $3, $4, $5, $6, 'RESPONSE_COMMITTED', $7, $8, $9::varchar, $10::text,
                        clock_timestamp())
                """, lease.merchant_id, uuid.uuid4(), lease.survey_id, lease.run_id, lease.task_id, turn_no,
                lease.epoch, summary, text[:1000], text)

    async def _maybe_plan_gap(self, state: ResearchState, answer: str | None, calls: int) -> ResearchState | None:
        if not self.settings.explicit_plan_enabled or state.get("plan_gap_done"):
            return None
        plan = await self._load_plan(state)
        if not plan:
            return None
        marked = research_plan.mark_steps_done(plan, await self._tool_names_used())
        gaps = research_plan.unfinished_required(marked)
        if not gaps:
            return None
        nudge = research_plan.gap_nudge(gaps)
        await self._inject_nudge(nudge, summary="plan-gap")
        await self._event("PLAN_GAP_RECHECK", {"gaps": [g.get("id") for g in gaps]})
        return {"calls": calls, "content": answer, "turn_id": state.get("turn_id"),
                "plan_gap_done": True, "research_plan": marked, "route": "model"}

    async def _citation_gate(self, state: ResearchState, answer: str | None, calls: int
                             ) -> tuple[ResearchState | None, str | None, int, bool]:
        """Returns (redirect_state_or_None, answer, calls, fallback_hold)."""
        if not self.settings.citation_self_check_enabled:
            return None, answer, calls, bool(state.get("fallback_hold"))
        parsed = answers.parse_final(answer)
        if parsed is None:
            return None, answer, calls, bool(state.get("fallback_hold"))
        evidence_ids = list(parsed.get("evidenceIds") or [])
        history = await self.messages()
        blurbs = citation.extract_evidence_blurbs(history, evidence_ids)
        calls += 1
        judge = await self.models.infer(
            self.lease, seq=calls,
            messages=citation.build_judge_messages(parsed["recommendation"], parsed.get("summary") or "", blurbs),
            tools=[], tool_choice="none", request_summary="citation-judge")
        grades = citation.parse_judge_response(judge.content, evidence_ids)
        threshold = self.settings.citation_support_threshold
        ok = not citation.insufficient(grades, threshold=threshold)
        await self._event("CITATION_SELF_CHECK", {
            "passed": ok, "grades": grades, "supportRate": citation.support_rate(grades),
            "recheckDone": bool(state.get("citation_recheck_done")),
        })
        if ok:
            return None, answer, calls, bool(state.get("fallback_hold"))
        if not state.get("citation_recheck_done"):
            await self._inject_nudge(citation.recheck_nudge(grades), summary="citation-recheck")
            await self._event("CITATION_RECHECK", {"grades": grades})
            return ({"calls": calls, "content": answer, "turn_id": state.get("turn_id"),
                     "citation_recheck_done": True, "route": "model"},
                    answer, calls, False)
        hold = citation.fallback_hold_content(answer)
        await self._event("CITATION_FALLBACK_HOLD", {"grades": grades, "prior": parsed.get("recommendation")})
        return None, hold, calls, True

    async def _repair(self, content: str | None, calls: int) -> tuple[str, int]:
        local = repair.repair_locally(content)
        if local.parsed:
            return local.content, calls
        if not repair.has_conclusion_word(content):
            return content or "", calls
        calls += 1
        try:
            turn = await self.models.infer(self.lease, seq=calls, messages=repair.repair_messages(content), tools=[],
                                           tool_choice="none", response_format=FINAL_FORMAT,
                                           request_summary="parse-repair")
        except ModelFailed:
            return content or "", calls
        after = repair.repair_locally(turn.content)
        candidate = after.content if after.parsed else turn.content
        if not repair.conclusion_preserved(content, candidate):
            return content or "", calls
        return candidate, calls

    async def _verify(self, evidence_ids: list[str]) -> dict:
        return await self.business.verify_evidence(self.lease.token, evidence_ids)

    async def _store_correction(self, turn_id: str, correction: str, answer: str | None) -> None:
        output = answers.parse_final(answer) or {}
        async with self.pool.acquire() as conn:
            await conn.execute("""
                UPDATE agent_turn SET consistency_feedback = $3
                WHERE merchant_id = $1 AND id = $2
                """, self.lease.merchant_id, _uuid(turn_id),
                {"message": correction, "firstRecommendation": output.get("recommendation")})

    async def _event(self, event_type: str, payload: dict) -> None:
        async with self.pool.acquire() as conn, conn.transaction():
            await append_event(conn, self.lease.merchant_id, self.lease.survey_id, self.lease.run_id,
                               event_type, payload)

    async def _ensure_join(self, handoffs: list[dict]) -> UUID:
        lease = self.lease
        async with self.pool.acquire() as conn, conn.transaction():
            await fence(conn, lease, lock=True)
            existing = await conn.fetchval("""
                SELECT id FROM task_join WHERE merchant_id = $1 AND run_id = $2 AND join_key = 'research-join'
                """, lease.merchant_id, lease.run_id)
            if existing is not None:
                return existing
            join_id = uuid.uuid4()
            deadline = await conn.fetchval(
                "SELECT execution_deadline FROM agent_run WHERE merchant_id = $1 AND id = $2",
                lease.merchant_id, lease.run_id)
            await conn.execute("""
                INSERT INTO task_join
                (merchant_id, id, survey_id, run_id, parent_task_id, join_key, policy, deadline_at, status)
                VALUES ($1, $2, $3, $4, $5, 'research-join', 'ALL_REQUIRED', $6, 'WAITING')
                """, lease.merchant_id, join_id, lease.survey_id, lease.run_id, lease.task_id, deadline)
            for row in handoffs:
                await conn.execute("""
                    INSERT INTO task_join_member
                    (merchant_id, join_id, child_task_id, handoff_id, required, status)
                    VALUES ($1, $2, $3, $4, false, 'PENDING')
                    ON CONFLICT DO NOTHING
                    """, lease.merchant_id, join_id, row["child_task_id"], row["id"])
            return join_id

    async def _sync_join_member(self, join_id: UUID, handoff: dict, member: dict) -> None:
        status = {"SUCCEEDED": "SUCCEEDED", "FAILED": "FAILED", "CANCELLED": "CANCELLED"}.get(
            member.get("status"), "FAILED")
        async with self.pool.acquire() as conn:
            await conn.execute("""
                UPDATE task_join_member
                SET status = $4, result_json = $5::jsonb, completed_at = clock_timestamp(),
                    result_epoch = result_epoch + 1
                WHERE merchant_id = $1 AND join_id = $2 AND child_task_id = $3
                """, self.lease.merchant_id, join_id, handoff["child_task_id"], status, member)

    async def _inject_join_turn(self, conn, lease: Lease, result: dict) -> None:
        """Synthetic committed turn so review/final see the join summary in the transcript."""
        text = join_summary_text(result)
        turn_no = await conn.fetchval(
            "SELECT COALESCE(MAX(turn_no), 0) + 1 FROM agent_turn WHERE merchant_id = $1 AND run_id = $2",
            lease.merchant_id, lease.run_id)
        turn_id = uuid.uuid4()
        summary = text[:1000]
        await conn.execute("""
            INSERT INTO agent_turn
            (merchant_id, id, survey_id, run_id, task_id, turn_no, status, lease_epoch,
             request_summary, response_summary, response_content, completed_at)
            VALUES ($1, $2, $3, $4, $5, $6, 'RESPONSE_COMMITTED', $7, 'join-summary', $8::varchar, $9::text,
                    clock_timestamp())
            """, lease.merchant_id, turn_id, lease.survey_id, lease.run_id, lease.task_id, turn_no,
            lease.epoch, summary, text)

    @staticmethod
    def _member_from_row(row: dict) -> dict:
        body = row.get("result_json") or {}
        if isinstance(body, str):
            body = json.loads(body)
        return {"handoffKey": row["handoff_key"], "status": row["status"], **_flatten_result(body)}

    def _guard(self, node):
        async def guarded(state: ResearchState) -> ResearchState:
            try:
                return await node(state)
            except LeaseLost as stop:
                if stop.code == "DEADLINE":
                    await fail_run(self.pool, self.lease, "DEADLINE")
                self.lease.stopped = stop.code
                LOG.info("platform_stopped run=%s epoch=%d code=%s", self.lease.run_id, self.lease.epoch, stop.code)
                return {"outcome": stop.code, "route": END}
            except (BudgetStop, ToolRefused, ModelFailed) as refused:
                await fail_run(self.pool, self.lease, refused.code)
                return {"outcome": refused.code, "route": END}
            except BusinessError as failed:
                if failed.code in FENCE_CODES:
                    self.lease.stopped = failed.code
                    return {"outcome": failed.code, "route": END}
                await fail_run(self.pool, self.lease, "BUSINESS_" + failed.code)
                return {"outcome": failed.code, "route": END}
            except PlatformError as other:
                if other.code == "RUN_TERMINAL":
                    return {"outcome": other.code, "route": END}
                raise
        guarded.__name__ = node.__name__
        return guarded


class _Inconsistent(Exception):
    pass


def _flatten_result(body: dict) -> dict:
    out = {}
    if "summary" in body:
        out["summary"] = body["summary"]
    if "gapCode" in body:
        out["gapCode"] = body["gapCode"]
    if "message" in body:
        out["message"] = body["message"]
    if body.get("evidenceId"):
        out["evidenceId"] = str(body["evidenceId"])
    return out


def _uuid(value: str) -> UUID:
    return UUID(str(value))
