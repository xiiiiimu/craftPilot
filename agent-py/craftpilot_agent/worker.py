"""The worker process: claim a run, keep its lease alive, run the graph, repeat.

The heartbeat is its own asyncio task (contract 2.5 rule 7). It renews every ``leaseSeconds / 3`` while the graph
waits on the model or a tool, replaces the run token in :class:`Lease`, and on 401 / 409 sets the stop flag that the
graph checks before every request. On shutdown (Ctrl+C, SIGTERM) the worker abandons the run it holds, so another
worker can take it over at once instead of waiting for the lease to expire.
"""

from __future__ import annotations

import argparse
import asyncio
import logging
import os
import signal
import uuid
from dataclasses import dataclass

import httpx

from .client import InternalApi, Lease, McpSession, RunStopped, WorkerError
from .graph import ResearchAgent

LOG = logging.getLogger("craftpilot_agent")

SECRET_ENV = "CRAFTPILOT_INTERNAL_WORKER_SECRET"
BASE_URL_ENV = "CRAFTPILOT_INTERNAL_BASE_URL"
DEFAULT_BASE_URL = "http://127.0.0.1:18081"
MIN_SECRET_BYTES = 32


@dataclass(frozen=True)
class WorkerConfig:
    base_url: str
    secret: str
    worker_id: str
    poll_seconds: float = 1.0
    request_timeout: float = 120.0

    @staticmethod
    def from_env(env: dict | None = None, *, worker_id: str | None = None, poll_seconds: float = 1.0) -> "WorkerConfig":
        env = os.environ if env is None else env
        secret = (env.get(SECRET_ENV) or "").strip()
        # no default for credentials: refuse to start, like the Java side does
        if len(secret.encode("utf-8")) < MIN_SECRET_BYTES:
            raise SystemExit(f"{SECRET_ENV} must be set to the Java worker secret (at least {MIN_SECRET_BYTES} bytes)")
        base_url = (env.get(BASE_URL_ENV) or DEFAULT_BASE_URL).strip().rstrip("/")
        return WorkerConfig(base_url=base_url, secret=secret,
                            worker_id=worker_id or f"lg-{uuid.uuid4()}", poll_seconds=poll_seconds)

    def __repr__(self) -> str:  # never show the secret
        return f"WorkerConfig(base_url={self.base_url!r}, worker_id={self.worker_id!r})"


async def heartbeat(api: InternalApi, lease: Lease) -> None:
    """Renew the lease until the run stops; any refusal stops the run, a transport error is retried next tick."""
    interval = max(lease.lease_seconds / 3, 0.05)
    while not lease.stopped.is_set():
        try:
            await asyncio.wait_for(lease.stopped.wait(), timeout=interval)
            return
        except asyncio.TimeoutError:
            pass
        try:
            await api.heartbeat(lease)
        except RunStopped as stop:
            LOG.info("agent_heartbeat_stopped run=%s code=%s", lease.run_id, stop.code)
            return
        except (httpx.TransportError, WorkerError) as ex:
            # the old token keeps working until its exp; if renewals keep failing the next call gets 401 and stops
            LOG.info("agent_heartbeat_failed run=%s reason=%s", lease.run_id, type(ex).__name__)


async def run_claimed(http: httpx.AsyncClient, api: InternalApi, config: WorkerConfig, claim: dict) -> str:
    """Work on one claimed run until it ends or is no longer ours; returns how it ended (for logs and tests)."""
    lease = Lease(run_id=claim["runId"], epoch=int(claim["leaseEpoch"]), token=claim["runToken"],
                  lease_seconds=float(claim["limits"]["leaseSeconds"]))
    LOG.info("agent_claimed run=%s epoch=%d resumed=%s", lease.run_id, lease.epoch, bool(claim.get("resumed")))
    beat = asyncio.create_task(heartbeat(api, lease))
    try:
        agent = ResearchAgent(api, McpSession(http, config.secret, lease), lease, claim)
        state = await agent.run()
        outcome = (state.get("outcome") or {}).get("outcome", "UNKNOWN")
        LOG.info("agent_done run=%s outcome=%s", lease.run_id, outcome)
        return outcome
    except RunStopped as stop:
        LOG.info("agent_stopped run=%s code=%s", lease.run_id, stop.code)
        return f"STOPPED:{stop.code}"
    except asyncio.CancelledError:
        # shutting down: hand the run back now instead of letting the lease run out
        lease.stop("SHUTDOWN")
        await asyncio.shield(api.abandon(lease, "SHUTDOWN"))
        raise
    except (WorkerError, httpx.TransportError) as ex:
        # leave the run alone: the lease expires and another worker recovers it from the transcript
        LOG.warning("agent_error run=%s reason=%s", lease.run_id, ex)
        return "ERROR"
    finally:
        lease.stop(lease.stop_code or "DONE")
        beat.cancel()
        try:
            await beat
        except (asyncio.CancelledError, Exception):
            pass


async def serve(config: WorkerConfig, *, max_runs: int | None = None,
                transport: httpx.AsyncBaseTransport | None = None) -> int:
    """Claim and run until cancelled (or ``max_runs`` runs are done); returns the number of runs worked on."""
    done = 0
    async with httpx.AsyncClient(base_url=config.base_url, timeout=config.request_timeout,
                                 transport=transport) as http:
        api = InternalApi(http, config.secret)
        while max_runs is None or done < max_runs:
            try:
                claim = await api.claim(config.worker_id)
            except (WorkerError, httpx.TransportError) as ex:
                LOG.warning("agent_claim_failed reason=%s", ex)
                claim = None
            if claim is None:
                await asyncio.sleep(config.poll_seconds)
                continue
            await run_claimed(http, api, config, claim)
            done += 1
    return done


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(prog="craftpilot_agent", description=__doc__.splitlines()[0])
    parser.add_argument("--worker-id", help="lease owner id (default lg-<random uuid>)")
    parser.add_argument("--poll-seconds", type=float, default=1.0, help="wait between empty claims")
    parser.add_argument("--max-runs", type=int, help="exit after this many runs")
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    logging.getLogger("httpx").setLevel(logging.WARNING)  # its request lines carry nothing secret, but are noise
    config = WorkerConfig.from_env(worker_id=args.worker_id, poll_seconds=args.poll_seconds)
    LOG.info("agent_start worker=%s base_url=%s", config.worker_id, config.base_url)

    async def run() -> None:
        task = asyncio.current_task()
        loop = asyncio.get_running_loop()
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                loop.add_signal_handler(sig, task.cancel)
            except (NotImplementedError, RuntimeError):  # Windows: KeyboardInterrupt cancels the task instead
                pass
        try:
            await serve(config, max_runs=args.max_runs)
        except asyncio.CancelledError:
            LOG.info("agent_shutdown worker=%s", config.worker_id)

    try:
        asyncio.run(run())
    except KeyboardInterrupt:
        pass
