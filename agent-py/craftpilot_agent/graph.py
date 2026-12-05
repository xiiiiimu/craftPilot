"""The research agent as a LangGraph state graph, equivalent to the Java ``AgentLoop`` research loop.

::

    START -> rebuild -> (route) -> model -> tools -> model -> ... -> final -> END
                                     ^                                 |
                                     +------------- RETRY -------------+

* ``rebuild``: a resumed run (``resumed=true`` at claim) first reads the transcript, so the state is exactly what
  Java has committed. Then it routes: last turn with tool calls missing results -> ``tools`` (the broker's
  operation key makes a repeated call idempotent); last turn without tool calls and no correction -> ``final``
  (final answers are idempotent per turn id); otherwise -> ``model``.
* ``model``: builds the messages like ``ContextBuilder`` and calls the Java gateway; the reply is the next turn.
* ``tools``: runs the turn's tool calls one by one, in ordinal order, through MCP (``ToolBroker.dispatch``). A tool
  that ran and failed (``{"ok": false}``) is a result for the model; only a refusal (``{"code"}``) stops the run.
* ``final``: submits the turn id; ``RETRY`` stores the correction on the turn and goes back to ``model``.

State lives in memory only (no LangGraph checkpointer): the Java database is the only durable copy, and an
interrupted run is rebuilt from it. The turn and tool budgets, the deadline and every judgement of the answer stay in
Java; the graph stops as soon as Java says the run is no longer ours (:class:`~craftpilot_agent.client.RunStopped`).
"""

from __future__ import annotations

import json
import logging
from typing import Any, TypedDict

from langgraph.graph import END, START, StateGraph

from .client import InternalApi, Lease, McpSession, RunStopped
from .context import pending_calls, render_messages

LOG = logging.getLogger("craftpilot_agent")


class AgentState(TypedDict, total=False):
    turns: list[dict]
    outcome: dict | None
    model_calls: int


class ResearchAgent:
    """Holds the per-run collaborators; :meth:`run` drives one claimed run to a stop."""

    def __init__(self, api: InternalApi, mcp: McpSession, lease: Lease, claim: dict):
        self.api = api
        self.mcp = mcp
        self.lease = lease
        self.instructions = claim["prompt"]["instructions"]
        self.task_message = claim["taskMessage"]
        self.resumed = bool(claim.get("resumed"))
        self.max_turns = int(claim["limits"]["maxTurns"])
        self.graph = self._build()

    def _build(self):
        graph = StateGraph(AgentState)
        graph.add_node("rebuild", self.rebuild)
        graph.add_node("model", self.model)
        graph.add_node("tools", self.tools)
        graph.add_node("final", self.final)
        graph.add_edge(START, "rebuild")
        graph.add_conditional_edges("rebuild", self.route_after_rebuild, ["model", "tools", "final"])
        graph.add_conditional_edges("model", self.route_after_model, ["tools", "final"])
        graph.add_edge("tools", "model")
        graph.add_conditional_edges("final", self.route_after_final, ["model", END])
        return graph.compile()

    async def run(self) -> AgentState:
        # every model turn passes at most model -> tools/final, plus rebuild and one corrective turn
        limit = 3 * (self.max_turns + 2) + 5
        return await self.graph.ainvoke({"turns": [], "outcome": None, "model_calls": 0},
                                        {"recursion_limit": limit})

    # ------------------------------------------------------------------ nodes

    async def rebuild(self, state: AgentState) -> AgentState:
        if not self.resumed:
            return {}
        turns = await self.api.transcript(self.lease)
        LOG.info("agent_rebuilt run=%s epoch=%d turns=%d", self.lease.run_id, self.lease.epoch, len(turns))
        return {"turns": turns}

    async def model(self, state: AgentState) -> AgentState:
        calls = state.get("model_calls", 0) + 1
        # same key for the same turn of the same epoch: a retried request is replayed, not charged again
        key = f"{self.lease.run_id}:{self.lease.epoch}:{calls}"
        messages = render_messages(self.instructions, self.task_message, state["turns"])
        response = await self.api.chat(self.lease, key, messages)
        message = response["choices"][0]["message"]
        tool_calls = [
            {"id": c["id"], "name": c["function"]["name"], "arguments": c["function"].get("arguments") or ""}
            for c in message.get("tool_calls") or []
        ]
        turn = {
            "turnId": response["id"],
            "assistant": {"content": message.get("content"), "toolCalls": tool_calls},
            "toolResults": [],
            "consistencyFeedback": None,
        }
        LOG.info("agent_turn run=%s turn=%s tool_calls=%d", self.lease.run_id, response["id"], len(tool_calls))
        return {"turns": state["turns"] + [turn], "model_calls": calls}

    async def tools(self, state: AgentState) -> AgentState:
        turns = list(state["turns"])
        turn = dict(turns[-1])
        results = list(turn.get("toolResults") or [])
        for call in pending_calls(turn):
            result = await self.mcp.call_tool(call["id"], call["name"], _arguments(call["arguments"]))
            structured = _structured(result)
            failed = isinstance(structured, dict) and structured.get("ok") is False
            if result.get("isError") and not failed:
                # a broker refusal ({"code": ...}): Java has failed the run with this code, as the Java loop does
                code = _error_payload(result).get("code", "TOOL_REFUSED")
                self.lease.stop(code)
                raise RunStopped(code)
            # a tool that ran and failed ({"ok": false, ...}, also isError in MCP) is a result for the model, as
            # in the Java loop; the run goes on
            results.append({"callId": call["id"], "status": "FAILED_FINAL" if failed else "SUCCEEDED",
                            "result": structured})
        turn["toolResults"] = results
        turns[-1] = turn
        return {"turns": turns}

    async def final(self, state: AgentState) -> AgentState:
        turn = state["turns"][-1]
        outcome = await self.api.submit_final(self.lease, turn["turnId"])
        LOG.info("agent_final run=%s turn=%s outcome=%s", self.lease.run_id, turn["turnId"], outcome.get("outcome"))
        if outcome.get("outcome") == "RETRY":
            turns = list(state["turns"])
            turns[-1] = {**turn, "consistencyFeedback": outcome.get("correction")}
            return {"turns": turns, "outcome": outcome}
        return {"outcome": outcome}

    # ------------------------------------------------------------------ routing

    @staticmethod
    def route_after_rebuild(state: AgentState) -> str:
        turns = state.get("turns") or []
        if not turns:
            return "model"
        last = turns[-1]
        if (last.get("assistant") or {}).get("toolCalls"):
            return "tools" if pending_calls(last) else "model"
        return "model" if last.get("consistencyFeedback") is not None else "final"

    @staticmethod
    def route_after_model(state: AgentState) -> str:
        return "tools" if state["turns"][-1]["assistant"]["toolCalls"] else "final"

    @staticmethod
    def route_after_final(state: AgentState) -> str:
        outcome = state.get("outcome") or {}
        return "model" if outcome.get("outcome") == "RETRY" else END


def _arguments(raw: str) -> Any:
    """MCP arguments are a JSON object; Java compares them as JSON values with what the model sent. Arguments that
    are not JSON cannot be repeated: Java binds such a call by id and name and refuses it like the Java loop."""
    try:
        return json.loads(raw) if raw else {}
    except ValueError:
        return {}


def _structured(result: dict) -> Any:
    if "structuredContent" in result:
        return result["structuredContent"]
    return _error_payload(result)


def _error_payload(result: dict) -> dict:
    for item in result.get("content") or []:
        if item.get("type") == "text":
            try:
                parsed = json.loads(item.get("text") or "")
            except ValueError:
                continue
            if isinstance(parsed, dict):
                return parsed
    return {}
