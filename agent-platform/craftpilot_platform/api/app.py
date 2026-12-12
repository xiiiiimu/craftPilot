"""Business -> platform HTTP (design 11.1): research create / cancel, the run event feed and MCP connector
registration behind ``CRAFTPILOT_AGENT_API_SECRET``, and a health check. Errors use the ApiFailure shape (``code``, ``message``, ``traceId``, ``retryable``), never a trace."""

from __future__ import annotations

import hmac
import logging
import uuid
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse

from ..business.client import BusinessError
from ..config import Settings
from ..db import create_pool
from ..errors import PlatformError
from ..governance.research import cancel_research_request, create_research_request

LOG = logging.getLogger("craftpilot_platform")


def _failure(code: str, message: str, status: int, retryable: bool = False) -> JSONResponse:
    return JSONResponse({"code": code, "message": message, "traceId": uuid.uuid4().hex, "retryable": retryable},
                        status_code=status)


def create_app(settings: Settings, pool=None, mcp=None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        owned = pool is None
        app.state.pool = pool if pool is not None else await create_pool(settings.database_url)
        try:
            yield
        finally:
            if owned:
                await app.state.pool.close()

    app = FastAPI(title="CraftPilot Agent platform", lifespan=lifespan, docs_url=None, redoc_url=None,
                  openapi_url=None)
    if pool is not None:
        app.state.pool = pool
    app.state.mcp = mcp
    secret = settings.api_secret.encode("utf-8")

    @app.middleware("http")
    async def authenticate(request: Request, call_next):
        if request.url.path.startswith("/v1/"):
            header = request.headers.get("authorization", "")
            presented = header[7:].strip().encode("utf-8") if header.startswith("Bearer ") else b""
            if not secret or not hmac.compare_digest(presented, secret):
                return _failure("UNAUTHENTICATED", "Missing or invalid service credential", 401)
        return await call_next(request)

    @app.exception_handler(PlatformError)
    async def platform_error(_: Request, ex: PlatformError):
        return _failure(ex.code, ex.message, ex.status, ex.retryable)

    @app.exception_handler(Exception)
    async def unexpected(_: Request, ex: Exception):
        LOG.exception("platform_api_error")
        return _failure("INTERNAL", "Internal error", 500, True)

    async def _body(request: Request) -> dict:
        try:
            body = await request.json()
        except ValueError:
            raise PlatformError("INVALID_REQUEST", "Body must be a JSON object", 400) from None
        if not isinstance(body, dict):
            raise PlatformError("INVALID_REQUEST", "Body must be a JSON object", 400)
        return body

    @app.post("/v1/research:create")
    async def create(request: Request):
        result = await create_research_request(request.app.state.pool, await _body(request), settings)
        return JSONResponse(result, status_code=201 if result["created"] else 200)

    @app.post("/v1/research:cancel")
    async def cancel(request: Request):
        return await cancel_research_request(request.app.state.pool, await _body(request))

    @app.get("/v1/runs/{run_id}/events")
    async def events(request: Request, run_id: str, merchantId: str = "", afterSeq: int = 0):
        """The run's ``runtime_event`` rows after ``afterSeq`` (seq, eventType, payload) and the run status; the
        business side proxies them to its run SSE stream."""
        try:
            merchant, run = uuid.UUID(merchantId), uuid.UUID(run_id)
        except ValueError:
            raise PlatformError("INVALID_REQUEST", "merchantId and runId must be UUIDs", 400) from None
        async with request.app.state.pool.acquire() as conn:
            status = await conn.fetchval("SELECT status FROM agent_run WHERE merchant_id = $1 AND id = $2",
                                         merchant, run)
            if status is None:
                raise PlatformError("NOT_FOUND", "Run not found", 404)
            rows = await conn.fetch("""
                SELECT seq, event_type, payload_json, created_at FROM runtime_event
                WHERE merchant_id = $1 AND run_id = $2 AND seq > $3
                ORDER BY seq LIMIT 500
                """, merchant, run, max(0, afterSeq))
        return {"runId": str(run), "status": status,
                "events": [{"seq": r["seq"], "eventType": r["event_type"], "payload": r["payload_json"],
                            "createdAt": r["created_at"].isoformat()} for r in rows]}

    @app.post("/v1/connectors:register")
    async def register_connector(request: Request):
        body = await _body(request)
        mcp = getattr(request.app.state, "mcp", None)
        if mcp is None:
            raise PlatformError("MCP_NOT_CONFIGURED", "MCP is not available on this platform", 503)
        try:
            merchant = uuid.UUID(str(body.get("merchantId")))
        except ValueError:
            raise PlatformError("INVALID_REQUEST", "Invalid merchantId", 400) from None
        whitelist = body.get("toolWhitelist") or []
        if not isinstance(whitelist, list) or not all(isinstance(t, str) for t in whitelist):
            raise PlatformError("INVALID_REQUEST", "toolWhitelist must be a list of tool names", 400)
        try:
            tools = await mcp.register_connector(merchant, str(body.get("connectorId") or ""),
                                                 str(body.get("endpointUrl") or ""), whitelist,
                                                 bool(body.get("allowLoopback", False)))
        except BusinessError as ex:
            raise PlatformError(ex.code, ex.code, ex.status or 503, ex.retryable) from None
        return {"connectorId": body.get("connectorId"), "tools": tools}

    @app.get("/health")
    async def health(request: Request):
        async with request.app.state.pool.acquire() as conn:
            await conn.fetchval("SELECT 1")
        return {"status": "UP"}

    return app
