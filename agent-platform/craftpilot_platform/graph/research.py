"""The single-agent research graph, equivalent to the Java ``AgentLoop`` research loop on platform gateways.

::

    START -> rebuild -> model -> tools -> model -> ... -> final -> END
                          ^                                  |
                          +--------- RETRY (correction) -----+

* ``rebuild``: reads the run's authorization snapshot and builds the task message (research memory appended to the
  objective, survey counts from the business side). Every model turn rebuilds its messages from the Agent DB
  transcript (:mod:`.context`), so a run taken over in a new epoch continues from what was committed, exactly as the
  Java loop does after a recovery; no state of an older epoch is reused (design 8.2).
* ``model``: one call through :class:`ModelGateway` (reserve, call, settle, commit the turn).
* ``tools``: the turn's calls through :class:`ToolGateway` (ledger first, bounded parallel read-only execution).
* ``final``: local repair, then at most one model repair (only with a conclusion word, and only if it preserves
  it), then the answer checks; accepted -> FINISHING and the write-back; rejected -> FAILED with the Java reason.

Stops: a lost lease ends the graph without touching the run (the claim loop owns what happens next); a budget
refusal, a refused tool call, a failed model call or DEADLINE fail the run with that code.

The optional checkpointer is keyed ``{merchant}:{run}:epoch:{epoch}`` (design 8.1): a takeover lands on a new thread.
"""

from __future__ import annotations

import logging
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
from . import context

LOG = logging.getLogger("craftpilot_platform")


class ResearchState(TypedDict, total=False):
    calls: int
    turn_id: str
    content: str | None
    tool_calls: list[dict]
    corrected: bool
    route: str
    outcome: str


class ResearchGraph:
    def __init__(self, pool, lease: Lease, models: ModelGateway, tools: ToolGateway, business, finisher,
                 settings: Settings, instructions: str, tool_schemas: list[dict],
                 consistency: answers.ConsistencyCheck | None = None, checkpointer: Any = None):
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
        self.task_message = ""
        self.graph = self._build(checkpointer)

    @staticmethod
    def thread_id(lease: Lease) -> str:
        return f"{lease.merchant_id}:{lease.run_id}:epoch:{lease.epoch}"

    def _build(self, checkpointer):
        graph = StateGraph(ResearchState)
        graph.add_node("rebuild", self._guard(self.rebuild))
        graph.add_node("model", self._guard(self.model))
        graph.add_node("tools", self._guard(self.run_tools))
        graph.add_node("final", self._guard(self.final))
        graph.add_edge(START, "rebuild")
        for node in ("rebuild", "model", "tools", "final"):
            graph.add_conditional_edges(node, lambda s: s.get("route", END), ["model", "tools", "final", END])
        return graph.compile(checkpointer=checkpointer)

    async def run(self) -> ResearchState:
        limit = 3 * (self.settings.max_turns + 2) + 5
        config = {"recursion_limit": limit, "configurable": {"thread_id": self.thread_id(self.lease)}}
        return await self.graph.ainvoke({"calls": 0, "corrected": False}, config)

    # ------------------------------------------------------------------ nodes

    async def rebuild(self, state: ResearchState) -> ResearchState:
        lease = self.lease
        async with self.pool.acquire() as conn:
            await fence(conn, lease)
            objective = await conn.fetchval("SELECT objective FROM ticket WHERE merchant_id = $1 AND id = $2",
                                            lease.merchant_id, lease.ticket_id)
        if self.settings.research_memory:
            objective = context.objective_with_memory(objective, await self.business.list_memory(lease.token))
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
        turn = await self.models.infer(self.lease, seq=calls, messages=await self.messages(), tools=self.tool_schemas)
        LOG.info("platform_turn run=%s turn=%s tool_calls=%d", self.lease.run_id, turn.turn_no, len(turn.tool_calls))
        return {"calls": calls, "turn_id": str(turn.turn_id), "content": turn.content, "tool_calls": turn.tool_calls,
                "route": "tools" if turn.tool_calls else "final"}

    async def run_tools(self, state: ResearchState) -> ResearchState:
        await self.tools.dispatch_batch(self.lease, _uuid(state["turn_id"]), state["tool_calls"])
        return {"route": "model"}

    async def final(self, state: ResearchState) -> ResearchState:
        answer, calls = state.get("content"), state.get("calls", 0)
        if self.settings.final_parse_repair:
            answer, calls = await self._repair(answer, calls)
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
        return {"calls": calls, "outcome": result, "route": END}

    # ------------------------------------------------------------------ helpers

    async def _repair(self, content: str | None, calls: int) -> tuple[str, int]:
        local = repair.repair_locally(content)
        if local.parsed:
            return local.content, calls
        if not repair.has_conclusion_word(content):
            return content or "", calls  # nothing to preserve: do not invent a conclusion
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


def _uuid(value: str) -> UUID:
    return UUID(str(value))
