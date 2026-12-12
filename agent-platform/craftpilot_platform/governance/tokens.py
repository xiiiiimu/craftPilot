"""Run tokens in the Java ``RunTokenService`` format: ``v1.<base64url payload>.<base64url HMAC-SHA256>``.

The platform issues them (design 5.2) with the key Java verifies with (``CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY``). The
signature only proves the token was issued here; epoch and owner are checked against the Agent DB.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import time
from dataclasses import dataclass, field
from uuid import UUID

from ..errors import PlatformError

VERSION = "v1"


def _b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64d(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


@dataclass(frozen=True)
class RunTokenClaims:
    merchant_id: UUID
    run_id: UUID
    survey_id: UUID
    ticket_id: UUID
    task_id: UUID
    lease_epoch: int
    worker_id: str
    exp: int
    revision_ids: list[UUID] = field(default_factory=list)


def _invalid() -> PlatformError:
    return PlatformError("RUN_TOKEN_INVALID", "Run token is invalid or expired", status=401)


class RunTokenService:
    def __init__(self, key: str):
        self._key = key.strip().encode("utf-8")

    def issue(self, claims: RunTokenClaims) -> str:
        # same field order and compact JSON as Jackson writes the Java LinkedHashMap
        payload = {
            "merchantId": str(claims.merchant_id),
            "runId": str(claims.run_id),
            "surveyId": str(claims.survey_id),
            "ticketId": str(claims.ticket_id),
            "taskId": str(claims.task_id),
            "leaseEpoch": int(claims.lease_epoch),
            "workerId": claims.worker_id,
            "exp": int(claims.exp),
            "revisionIds": [str(r) for r in claims.revision_ids],
        }
        body = VERSION + "." + _b64(json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8"))
        return body + "." + _b64(self._sign(body))

    def verify(self, token: str | None, now_ms: int | None = None) -> RunTokenClaims:
        if not token or not token.strip():
            raise _invalid()
        parts = token.strip().split(".")
        if len(parts) != 3 or parts[0] != VERSION:
            raise _invalid()
        body = parts[0] + "." + parts[1]
        try:
            presented = _b64d(parts[2])
        except ValueError:
            raise _invalid() from None
        if not hmac.compare_digest(self._sign(body), presented):
            raise _invalid()
        try:
            node = json.loads(_b64d(parts[1]))
            claims = RunTokenClaims(
                merchant_id=UUID(node["merchantId"]), run_id=UUID(node["runId"]),
                survey_id=UUID(node["surveyId"]), ticket_id=UUID(node["ticketId"]),
                task_id=UUID(node["taskId"]), lease_epoch=int(node["leaseEpoch"]),
                worker_id=str(node["workerId"]), exp=int(node["exp"]),
                revision_ids=[UUID(r) for r in node.get("revisionIds") or []])
        except (ValueError, KeyError, TypeError):
            raise _invalid() from None
        if claims.exp <= (now_ms if now_ms is not None else int(time.time() * 1000)):
            raise _invalid()
        return claims

    def _sign(self, body: str) -> bytes:
        if not self._key:
            raise _invalid()
        return hmac.new(self._key, body.encode("ascii"), hashlib.sha256).digest()
