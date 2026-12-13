"""The Java ``BusinessPort`` over HTTP (U3-3, ``/internal/v1/business/**`` on the management port).

Every call carries the service credential (``Authorization: Bearer``) and the run token (``X-Run-Token``); the scope
(merchant, survey, ticket, revisions) comes from the token only. Failures surface as :class:`BusinessError` with the
contract code; the caller branches on ``code``.
"""

from __future__ import annotations

from typing import Any
from uuid import UUID

import httpx

PREFIX = "/internal/v1/business"


class BusinessError(Exception):
    def __init__(self, code: str, status: int = 0, retryable: bool = False, message: str = ""):
        super().__init__(message or code)
        self.code = code
        self.status = status
        self.retryable = retryable


class BusinessClient:
    def __init__(self, base_url: str, worker_secret: str, transport: httpx.AsyncBaseTransport | None = None,
                 timeout: float = 30.0):
        self._http = httpx.AsyncClient(base_url=base_url.rstrip("/"), transport=transport, timeout=timeout)
        self._secret = worker_secret

    async def aclose(self) -> None:
        await self._http.aclose()

    # ------------------------------------------------------------------ reads (tools)

    async def sample_snapshot(self, token: str, revision_id: str) -> dict:
        return await self._post("/sample:snapshot", token, {"revisionId": revision_id})

    async def survey_stats(self, token: str, revision_id: str, stats_version: str | None = None) -> dict:
        return await self._post("/survey:stats", token, {"revisionId": revision_id, "statsVersion": stats_version})

    async def search_evidence(self, token: str, revision_id: str, query: str, top_k: int = 5) -> dict:
        return await self._post("/evidence:search", token, {"revisionId": revision_id, "query": query, "topK": top_k})

    async def verify_evidence(self, token: str, evidence_ids: list[str]) -> dict:
        return await self._post("/evidence:verify", token, {"evidenceIds": [str(e) for e in evidence_ids]})

    async def vision_comparison(self, token: str, comparison_id: str) -> dict:
        return await self._post("/vision:comparison", token, {"comparisonId": comparison_id})

    async def find_vision_comparison(self, token: str, left_revision_id: str, right_revision_id: str) -> dict:
        """Resolve a seeded/stored comparison by the two authorized revision ids (either order)."""
        return await self._post("/vision:find-comparison", token, {
            "leftRevisionId": left_revision_id, "rightRevisionId": right_revision_id})

    async def list_memory(self, token: str) -> list[dict]:
        return (await self._post("/memory:list", token, {})).get("items") or []

    async def research_counts(self, token: str) -> dict:
        """``activeEvidence`` and ``openIssues`` of the run's survey, for the task message."""
        return await self._post("/survey:counts", token, {})

    async def freeze_research_scope(self, token: str) -> dict:
        """U5-1: CAS-set / return ``evidenceWatermark`` + authorized ``revisionIds`` + survey status."""
        return await self._post("/research:freeze-scope", token, {})

    async def submit_followup(self, token: str, question: str, options: list[str] | None, revision_id: str | None,
                              operation_key: str) -> dict:
        return await self._post("/followups", token, {"question": question, "options": options,
                                                      "revisionId": revision_id, "operationKey": operation_key})

    async def list_evidence_since(self, token: str, since: str) -> dict:
        return await self._post("/evidence:since", token, {"since": since})

    async def research_window(self, token: str, survey_id: str) -> dict:
        return await self._send("GET", f"{PREFIX}/surveys/{survey_id}/window", token, None)

    # ------------------------------------------------------------------ write-backs

    async def publish_report(self, token: str, content: dict, evidence_ids: list[str]) -> dict:
        return await self._post("/reports", token, {"content": content, "evidenceIds": [str(e) for e in evidence_ids]})

    async def request_decision(self, token: str, report_id: str, revision_id: str, recommendation: str) -> dict:
        return await self._post("/decisions", token, {"reportId": str(report_id), "revisionId": str(revision_id),
                                                      "recommendation": recommendation})

    # ------------------------------------------------------------------ outside a run token (service credential only)

    async def research_spec(self) -> dict:
        """``{specId, version, contentHash, instructions}`` as the Java ``AgentSpecResolver`` resolves them."""
        return await self._send("GET", "/internal/v1/agent-specs/research", None, None)

    async def tool_release(self) -> dict:
        """``{contentHash, tools}`` for research-enabled ``tool_release`` rows (Java ``ToolBroker``)."""
        return await self._send("GET", "/internal/v1/tool-release", None, None)

    async def report_terminal(self, merchant: UUID, run: UUID, status: str, terminal_reason: str | None,
                              final_output: dict | None) -> dict:
        """Applies the run's terminal state to the business pointer; idempotent for the same status."""
        return await self._send("POST", f"/internal/v1/runs/{run}:terminal", None, {
            "merchantId": merchant, "status": status, "terminalReason": terminal_reason,
            "finalOutput": final_output})

    # ------------------------------------------------------------------ transport

    async def _post(self, path: str, token: str, body: dict[str, Any]) -> dict:
        return await self._send("POST", PREFIX + path, token, body)

    async def _send(self, method: str, path: str, token: str | None, body: dict[str, Any] | None) -> dict:
        headers = {"Authorization": f"Bearer {self._secret}"}
        if token is not None:
            headers["X-Run-Token"] = token
        try:
            response = await self._http.request(method, path, json=None if body is None else _plain(body),
                                                headers=headers)
        except httpx.HTTPError as ex:
            raise BusinessError("UNAVAILABLE", 0, True, type(ex).__name__) from None
        if response.status_code >= 400:
            try:
                payload = response.json()
            except ValueError:
                payload = {}
            code = payload.get("code") or ("UNAVAILABLE" if response.status_code >= 500 else "HTTP_" +
                                           str(response.status_code))
            retryable = bool(payload.get("retryable")) or response.status_code >= 500
            raise BusinessError(code, response.status_code, retryable, payload.get("message", ""))
        return response.json() if response.content else {}


def _plain(value: Any) -> Any:
    if isinstance(value, dict):
        return {k: _plain(v) for k, v in value.items() if v is not None}
    if isinstance(value, list):
        return [_plain(v) for v in value]
    if isinstance(value, UUID):
        return str(value)
    return value
