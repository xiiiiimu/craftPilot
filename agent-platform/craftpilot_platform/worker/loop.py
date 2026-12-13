"""The worker: claim a run, keep its lease alive, run the graph or finish a FINISHING write-back."""

from __future__ import annotations

import asyncio
import logging
from typing import Any

from ..config import Settings
from ..errors import LeaseLost
from ..gateway.model import ChatModel, ModelGateway
from ..gateway.tools import (INPUT_SCHEMAS, BusinessToolExecutor, McpLookup, ToolExecutor, ToolGateway,
                             active_research_tool_schemas, followup_tool_schemas)
from ..governance import lease as leases
from ..governance.tokens import RunTokenService
from ..graph.delegation import DelegationService
from ..graph.research import ResearchGraph
from ..graph.subagent import SubAgentRunner
from ..validate.final import ConsistencyCheck
from .finishing import Finisher
from .terminal_sync import TerminalSync

LOG = logging.getLogger("craftpilot_platform")


class Worker:
    def __init__(self, pool, settings: Settings, tokens: RunTokenService, chat: ChatModel, business, instructions: str,
                 tool_schemas: list[dict] | None = None, input_schemas: dict[str, dict] | None = None,
                 executor: ToolExecutor | None = None, consistency: ConsistencyCheck | None = None,
                 sleep=asyncio.sleep, checkpointer: Any = None, worker_id: str | None = None,
                 mcp: McpLookup | None = None):
        self.pool = pool
        self.settings = settings
        self.tokens = tokens
        self.business = business
        self.instructions = instructions
        self.tool_schemas = tool_schemas or active_research_tool_schemas(settings)
        self.review_tool_schemas = followup_tool_schemas() if settings.followup_enabled else []
        self.worker_id = worker_id or settings.worker_id
        self.models = ModelGateway(pool, chat, settings)
        self.delegation = DelegationService(pool, settings)
        self.tools = ToolGateway(
            pool,
            executor or BusinessToolExecutor(business, mcp, self.delegation, settings),
            settings,
            input_schemas or INPUT_SCHEMAS)
        self.subagents = SubAgentRunner(pool, self.models, self.tools, business=business)
        self.finisher = Finisher(pool, business, self.heartbeat, settings, sleep)
        self.consistency = consistency
        self.checkpointer = checkpointer
        self.terminal_sync = TerminalSync(pool, business, settings)
        self._last_sync_scan = float("-inf")

    async def heartbeat(self, lease: leases.Lease) -> str:
        return await leases.heartbeat(self.pool, lease, self.settings.lease_seconds, self.tokens)

    async def claim(self) -> leases.Lease | None:
        return await leases.claim(self.pool, self.worker_id, self.settings.lease_seconds, self.tokens)

    async def run_once(self) -> leases.Lease | None:
        """Claims and drives one run; returns its lease, or None when nothing was claimable."""
        lease = await self.claim()
        if lease is None:
            return None
        beat = asyncio.create_task(self._keep_alive(lease))
        try:
            await self.drive(lease)
        finally:
            beat.cancel()
        try:
            await self.terminal_sync.sync_run(lease.merchant_id, lease.run_id)
        except Exception:  # left unsynced; the scan reports it
            LOG.exception("platform_terminal_sync_error run=%s", lease.run_id)
        return lease

    async def scan_terminal(self, force: bool = False) -> int:
        """The compensating terminal-sync scan, at most every ``terminal_sync_interval`` seconds."""
        now = asyncio.get_running_loop().time()
        if not force and now - self._last_sync_scan < self.settings.terminal_sync_interval:
            return 0
        self._last_sync_scan = now
        return await self.terminal_sync.sync_due()

    async def drive(self, lease: leases.Lease) -> str:
        if lease.status == "FINISHING":
            return await self.finisher.write_back(lease)
        graph = ResearchGraph(self.pool, lease, self.models, self.tools, self.business, self.finisher, self.settings,
                              self.instructions, self.tool_schemas, self.consistency, self.checkpointer,
                              review_tool_schemas=self.review_tool_schemas, subagents=self.subagents,
                              delegation=self.delegation)
        state = await graph.run()
        return state.get("outcome") or "STOPPED"

    async def run_forever(self, stop: asyncio.Event, idle_seconds: float = 1.0) -> None:
        while not stop.is_set():
            try:
                claimed = await self.run_once()
            except Exception:  # keep the loop alive; the lease lapses and the run is recovered
                LOG.exception("platform_worker_error")
                claimed = None
            try:
                await self.scan_terminal()
            except Exception:  # the next scan retries; unsynced runs stay marked in the Agent DB
                LOG.exception("platform_terminal_sync_error")
            if claimed is None:
                try:
                    await asyncio.wait_for(stop.wait(), idle_seconds)
                except asyncio.TimeoutError:
                    pass

    async def _keep_alive(self, lease: leases.Lease) -> None:
        interval = max(1.0, self.settings.lease_seconds / 3)
        while True:
            await asyncio.sleep(interval)
            try:
                await self.heartbeat(lease)
            except LeaseLost as lost:
                lease.stopped = lost.code
                LOG.info("platform_heartbeat_lost run=%s epoch=%d code=%s", lease.run_id, lease.epoch, lost.code)
                return
