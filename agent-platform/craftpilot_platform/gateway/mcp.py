"""``mcp_material_lookup`` on the platform: a minimal port of the Java ``McpClient`` / ``ToolBroker.mcpMaterialLookup``.

Connectors are registered per merchant in the Agent DB (``connector_config``; ``connector_catalog`` filled from the
connector's ``tools/list``). A lookup checks the connector (active, endpoint not internal, tool whitelisted and in the
catalog), records an ``mcp_invocation`` row, calls ``tools/call lookup_material`` over Streamable HTTP (JSON-RPC
POST) and returns the Java result shape, marked ``untrustedExternalContent``: the payload is data for the model, never
instructions. Refusals raise :class:`BusinessError`, which the tool gateway turns into ``{"ok": false, "error"}`` for
the model, as Java does.
"""

from __future__ import annotations

import asyncio
import hashlib
import ipaddress
import json
import uuid
from typing import Any
from urllib.parse import urlsplit
from uuid import UUID

import httpx

from ..business.client import BusinessError
from ..governance.lease import Lease

PROTOCOL = "2026-07-28"
DEFAULT_CONNECTOR = "local-materials"
LOOKUP_TOOL = "lookup_material"
BLOCKED_HOSTS = frozenset({"metadata.google.internal", "169.254.169.254", "metadata"})


class McpClient:
    def __init__(self, pool, transport: httpx.AsyncBaseTransport | None = None, timeout: float = 15.0):
        self.pool = pool
        self._http = httpx.AsyncClient(transport=transport, timeout=httpx.Timeout(timeout, connect=3.0),
                                       follow_redirects=False)

    async def aclose(self) -> None:
        await self._http.aclose()

    # ------------------------------------------------------------------ registry

    async def register_connector(self, merchant: UUID, connector_id: str, endpoint_url: str,
                                 whitelist: list[str] | None = None, allow_loopback: bool = False) -> list[str]:
        """Registers (or re-activates) a connector and loads its catalog from ``tools/list``; returns the tools."""
        _connector_id(connector_id)
        await validate_endpoint(endpoint_url, allow_loopback)
        async with self.pool.acquire() as conn:
            await conn.execute("""
                INSERT INTO connector_config (merchant_id, id, endpoint_url, protocol_version, tool_whitelist, status,
                                              allow_loopback)
                VALUES ($1, $2, $3, $4, $5, 'ACTIVE', $6)
                ON CONFLICT (merchant_id, id) DO UPDATE
                SET endpoint_url = EXCLUDED.endpoint_url, tool_whitelist = EXCLUDED.tool_whitelist, status = 'ACTIVE',
                    allow_loopback = EXCLUDED.allow_loopback, revoked_at = NULL
                """, merchant, connector_id, endpoint_url, PROTOCOL, list(whitelist or []), allow_loopback)
        root = await self._post(endpoint_url, "tools/list", None,
                                {"jsonrpc": "2.0", "id": str(uuid.uuid4()), "method": "tools/list", "params": {}})
        tools = (root.get("result") or {}).get("tools")
        if not isinstance(tools, list):
            raise BusinessError("MCP_PROTOCOL_ERROR", 502, False, "tools/list missing tools")
        names = []
        async with self.pool.acquire() as conn, conn.transaction():
            await conn.execute("""
                UPDATE connector_catalog SET status = 'REVOKED' WHERE merchant_id = $1 AND connector_id = $2
                """, merchant, connector_id)
            for tool in tools:
                name = tool.get("name") if isinstance(tool, dict) else None
                if not isinstance(name, str) or not name.strip():
                    continue
                schema = tool.get("inputSchema") if isinstance(tool.get("inputSchema"), dict) else {}
                await conn.execute("""
                    INSERT INTO connector_catalog (merchant_id, connector_id, tool_name, input_schema, status)
                    VALUES ($1, $2, $3, $4, 'ACTIVE')
                    ON CONFLICT (merchant_id, connector_id, tool_name) DO UPDATE
                    SET input_schema = EXCLUDED.input_schema, status = 'ACTIVE'
                    """, merchant, connector_id, name, schema)
                names.append(name)
        return names

    # ------------------------------------------------------------------ mcp_material_lookup

    async def __call__(self, lease: Lease, args: dict) -> dict:
        return await self.material_lookup(lease, args)

    async def material_lookup(self, lease: Lease, args: dict) -> dict:
        material_code = str(args["materialCode"])
        connector_id = _connector_id(args.get("connectorId") or DEFAULT_CONNECTOR)
        call = await self.call(lease, connector_id, LOOKUP_TOOL, {"materialCode": material_code})
        out: dict[str, Any] = {"ok": call["ok"], "untrustedExternalContent": True,
                               "mcpInvocationId": call["invocationId"], "materialCode": material_code}
        # the payload is untrusted: only content / structuredContent are passed on, never promoted to instructions
        result = call["result"] or {}
        data: dict[str, Any] = {"content": result.get("content") if result.get("content") is not None else {}}
        if "structuredContent" in result:
            data["structuredContent"] = result["structuredContent"]
        out["data"] = data
        if not call["ok"]:
            out["error"] = call["error"] or "MCP_FAILED"
        return out

    async def call(self, lease: Lease, connector_id: str, tool_name: str, arguments: dict) -> dict:
        m = lease.merchant_id
        async with self.pool.acquire() as conn:
            config = await conn.fetchrow("""
                SELECT endpoint_url, tool_whitelist, allow_loopback, status FROM connector_config
                WHERE merchant_id = $1 AND id = $2
                """, m, connector_id)
            if config is None:
                raise BusinessError("MCP_NOT_CONFIGURED", 404, False, "No MCP connector registered")
            if config["status"] != "ACTIVE":
                raise BusinessError("MCP_CONNECTOR_REVOKED", 409, False)
            await validate_endpoint(config["endpoint_url"], config["allow_loopback"])
            whitelist = config["tool_whitelist"] or []
            if whitelist and tool_name not in whitelist:
                raise BusinessError("FORBIDDEN", 403)
            listed = await conn.fetchval("""
                SELECT 1 FROM connector_catalog
                WHERE merchant_id = $1 AND connector_id = $2 AND tool_name = $3 AND status = 'ACTIVE'
                """, m, connector_id, tool_name)
            if not listed:
                raise BusinessError("MCP_TOOL_UNKNOWN", 409, False, "Tool not in approved catalog")
            invocation = uuid.uuid4()
            await conn.execute("""
                INSERT INTO mcp_invocation (merchant_id, id, survey_id, run_id, connector_id, tool_name, request_hash,
                                            status)
                VALUES ($1, $2, $3, $4, $5, $6, $7, 'REQUESTED')
                """, m, invocation, lease.survey_id, lease.run_id, connector_id, tool_name,
                _sha(f"{connector_id}|{tool_name}|{json.dumps(arguments, sort_keys=True, separators=(',', ':'))}"))
        rpc = {"jsonrpc": "2.0", "id": str(invocation), "method": "tools/call",
               "params": {"name": tool_name, "arguments": arguments}}
        try:
            root = await self._post(config["endpoint_url"], "tools/call", tool_name, rpc)
        except BusinessError as ex:
            await self._mark(m, invocation, "REJECTED" if ex.status else "TIMEOUT", ex.status or None, ex.code, None)
            raise
        if "error" in root:
            error = root["error"] if isinstance(root["error"], dict) else {}
            await self._mark(m, invocation, "FAILED", 200, str(error.get("code", "RPC_ERROR"))[:80], None)
            return {"invocationId": str(invocation), "ok": False, "result": {},
                    "error": str(error.get("message", "error"))}
        result = root.get("result") if isinstance(root.get("result"), dict) else {}
        failed = bool(result.get("isError"))
        await self._mark(m, invocation, "FAILED" if failed else "SUCCEEDED", 200,
                         "TOOL_IS_ERROR" if failed else None, result)
        return {"invocationId": str(invocation), "ok": not failed, "result": result,
                "error": "TOOL_IS_ERROR" if failed else None}

    # ------------------------------------------------------------------ transport

    async def _post(self, endpoint: str, method: str, tool_name: str | None, body: dict) -> dict:
        headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream",
                   "MCP-Protocol-Version": PROTOCOL, "Mcp-Method": method}
        if tool_name is not None:
            headers["Mcp-Name"] = tool_name
        try:
            response = await self._http.post(endpoint, content=json.dumps(body), headers=headers)
        except httpx.HTTPError:
            raise BusinessError("MCP_UNAVAILABLE", 0, True, "MCP call failed") from None
        if response.status_code >= 400 or response.status_code in range(300, 400):
            raise BusinessError(f"MCP_HTTP_{response.status_code}", 503, True, "MCP HTTP failure")
        try:
            root = response.json()
        except ValueError:
            raise BusinessError("MCP_PROTOCOL_ERROR", 502, False, "MCP reply is not JSON") from None
        if not isinstance(root, dict):
            raise BusinessError("MCP_PROTOCOL_ERROR", 502, False, "MCP reply is not a JSON object")
        return root

    async def _mark(self, merchant: UUID, invocation: UUID, status: str, http_status: int | None, error: str | None,
                    result: dict | None) -> None:
        async with self.pool.acquire() as conn:
            await conn.execute("""
                UPDATE mcp_invocation SET status = $3, http_status = $4, error_code = $5, result_json = $6,
                       completed_at = clock_timestamp()
                WHERE merchant_id = $1 AND id = $2
                """, merchant, invocation, status, http_status, error, result if result is not None else {})


async def validate_endpoint(endpoint_url: str, allow_loopback: bool) -> None:
    """http(s) only; no cloud metadata host; no private, link-local, multicast, unspecified or loopback address
    (loopback only when the connector allows it). Same rule as the Java ``McpClient.validateEndpoint``."""
    try:
        parts = urlsplit(endpoint_url)
        host = parts.hostname
    except ValueError:
        raise BusinessError("INVALID_REQUEST", 400, False, "Invalid MCP endpoint") from None
    if parts.scheme.lower() not in ("http", "https") or not host or host.lower() in BLOCKED_HOSTS:
        raise BusinessError("FORBIDDEN", 403)
    try:
        infos = await asyncio.get_running_loop().getaddrinfo(host, None)
    except OSError:
        raise BusinessError("INVALID_REQUEST", 400, False, "MCP host resolution failed") from None
    for info in infos:
        address = ipaddress.ip_address(info[4][0].split("%")[0])
        internal = (address.is_private or address.is_link_local or address.is_multicast or address.is_unspecified
                    or address.is_loopback)
        if internal and not (allow_loopback and address.is_loopback):
            raise BusinessError("FORBIDDEN", 403)


def _connector_id(value: Any) -> str:
    text = str(value or "")
    if not text.strip() or "://" in text or "/" in text or len(text) > 80:
        raise BusinessError("FORBIDDEN", 403)
    return text


def _sha(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()
