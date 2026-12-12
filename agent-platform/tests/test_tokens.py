"""Run tokens in the Java RunTokenService format, so Java's BusinessPort HTTP verifies what the platform issues."""

import base64
import hashlib
import hmac
import json
import time
import uuid

import pytest

from craftpilot_platform.errors import PlatformError
from craftpilot_platform.governance.tokens import RunTokenClaims, RunTokenService

KEY = "k" * 40


def claims(exp: int) -> RunTokenClaims:
    return RunTokenClaims(uuid.UUID(int=1), uuid.UUID(int=2), uuid.UUID(int=3), uuid.UUID(int=4), uuid.UUID(int=5),
                          7, "ap-1", exp, [uuid.UUID(int=6), uuid.UUID(int=7)])


def test_token_is_v1_payload_signature_with_java_field_order_and_hmac():
    exp = int(time.time() * 1000) + 60_000
    token = RunTokenService(KEY).issue(claims(exp))
    version, payload, sig = token.split(".")
    assert version == "v1"
    body = base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)).decode()
    assert body == ('{"merchantId":"00000000-0000-0000-0000-000000000001",'
                    '"runId":"00000000-0000-0000-0000-000000000002",'
                    '"surveyId":"00000000-0000-0000-0000-000000000003",'
                    '"ticketId":"00000000-0000-0000-0000-000000000004",'
                    '"taskId":"00000000-0000-0000-0000-000000000005",'
                    f'"leaseEpoch":7,"workerId":"ap-1","exp":{exp},'
                    '"revisionIds":["00000000-0000-0000-0000-000000000006","00000000-0000-0000-0000-000000000007"]}')
    expected = hmac.new(KEY.encode(), f"v1.{payload}".encode(), hashlib.sha256).digest()
    assert sig == base64.urlsafe_b64encode(expected).rstrip(b"=").decode()
    assert "=" not in token
    assert RunTokenService(KEY).verify(token) == claims(exp)


def test_tampered_expired_or_foreign_tokens_are_invalid():
    service = RunTokenService(KEY)
    good = service.issue(claims(int(time.time() * 1000) + 60_000))
    v, p, s = good.split(".")
    forged = json.loads(base64.urlsafe_b64decode(p + "=" * (-len(p) % 4)))
    forged["merchantId"] = str(uuid.UUID(int=99))
    forged_payload = base64.urlsafe_b64encode(json.dumps(forged).encode()).rstrip(b"=").decode()
    expired = service.issue(claims(int(time.time() * 1000) - 1))
    foreign = RunTokenService("x" * 40).issue(claims(int(time.time() * 1000) + 60_000))
    for token in (f"{v}.{forged_payload}.{s}", expired, foreign, "", "v2.a.b", "garbage"):
        with pytest.raises(PlatformError) as failure:
            service.verify(token)
        assert failure.value.code == "RUN_TOKEN_INVALID"
        assert failure.value.status == 401
