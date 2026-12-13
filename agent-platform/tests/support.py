"""Fakes and helpers shared by the platform tests: settings, a stub chat model, a fake BusinessPort and a recorder
tool executor. Nothing here talks to a network."""

from __future__ import annotations

import asyncio
import copy
import uuid
from dataclasses import replace
from typing import Any

from craftpilot_platform.business.client import BusinessError
from craftpilot_platform.config import Settings
from craftpilot_platform.governance.research import create_research_request
from craftpilot_platform.governance.tokens import RunTokenService

API_SECRET = "agent-api-secret-" + "a" * 32
WORKER_SECRET = "worker-secret-" + "b" * 32
TOKEN_KEY = "run-token-key-" + "c" * 32
INSTRUCTIONS = "You are CraftPilot research agent. Use only provided tools."

MERCHANT = uuid.UUID("00000000-0000-4000-8000-0000000000aa")
SURVEY = uuid.UUID("00000000-0000-4000-8000-0000000000bb")
ACTOR = uuid.UUID("00000000-0000-4000-8000-0000000000cc")
REV_A = uuid.UUID("10000000-0000-4000-8000-000000000001")
REV_B = uuid.UUID("20000000-0000-4000-8000-000000000002")
EV_1 = "e0000000-0000-4000-8000-000000000001"
EV_2 = "e0000000-0000-4000-8000-000000000002"


def settings(**overrides: Any) -> Settings:
    base = Settings(database_url="unused", api_secret=API_SECRET, worker_secret=WORKER_SECRET,
                    run_token_key=TOKEN_KEY, worker_id="ap-test")
    return replace(base, **overrides)


def tokens() -> RunTokenService:
    return RunTokenService(TOKEN_KEY)


async def new_run(pool, cfg: Settings | None = None, *, objective: str = "Decide whether to produce",
                  key: str | None = None, merchant: uuid.UUID = MERCHANT, revisions=(REV_B, REV_A)) -> dict:
    return await create_research_request(pool, {
        "merchantId": str(merchant), "surveyId": str(SURVEY), "objective": objective,
        "revisionIds": [str(r) for r in revisions], "createdBy": str(ACTOR),
        "idempotencyKey": key or f"test:{uuid.uuid4()}", "ticketId": str(uuid.uuid4())}, cfg or settings())


async def expire_lease(pool, run_id) -> None:
    async with pool.acquire() as conn:
        await conn.execute("""
            UPDATE agent_run SET lease_until = clock_timestamp() - interval '1 second'
            WHERE merchant_id = $1 AND id = $2
            """, MERCHANT, uuid.UUID(str(run_id)))


async def run_row(pool, run_id) -> dict:
    async with pool.acquire() as conn:
        return dict(await conn.fetchrow("SELECT * FROM agent_run WHERE merchant_id = $1 AND id = $2",
                                        MERCHANT, uuid.UUID(str(run_id))))


def reply(content: str | None = None, calls: list[tuple[str, str, str]] = (), usage=(100, 20),
          rid: str | None = None) -> dict:
    """An OpenAI-style chat completion."""
    message: dict[str, Any] = {"role": "assistant", "content": content}
    if calls:
        message["tool_calls"] = [{"id": i, "type": "function", "function": {"name": n, "arguments": a}}
                                 for i, n, a in calls]
    body: dict[str, Any] = {"id": rid or f"chatcmpl-{uuid.uuid4().hex[:12]}", "choices": [{"message": message}]}
    if usage is not None:
        body["usage"] = {"prompt_tokens": usage[0], "completion_tokens": usage[1]}
    return body


def final(recommendation: str = "PRODUCE", evidence=(EV_1,), summary: str = "Clear preference") -> str:
    import json
    return json.dumps({"recommendation": recommendation, "summary": summary, "evidenceIds": list(evidence)})


class StubModel:
    """Returns scripted replies in order and records every request. A script item may be a reply dict, an
    exception (raised) or an ``asyncio.Event`` pair ``("block", entered)`` that never returns."""

    def __init__(self, *script: Any):
        self.script = list(script)
        self.requests: list[dict] = []

    async def complete(self, *, messages, tools, tool_choice, response_format, max_tokens) -> dict:
        self.requests.append({"messages": copy.deepcopy(messages), "tools": tools, "tool_choice": tool_choice,
                              "response_format": response_format, "max_tokens": max_tokens})
        if not self.script:
            raise AssertionError("StubModel script exhausted")
        item = self.script.pop(0)
        if isinstance(item, tuple) and item[0] == "block":
            item[1].set()
            await asyncio.Event().wait()
        if isinstance(item, BaseException):
            raise item
        return item


class Crash(BaseException):
    """A process death: not an Exception, so no clean-up handler runs."""


class FakeBusiness:
    """In-memory BusinessPort with the natural-key idempotency of the Java side. Every call checks the run token's
    signature and expiry like the Java controller does."""

    def __init__(self, valid=(EV_1, EV_2), memory=None, counts=(3, 1), *,
                 watermark: int | None = None, survey_status: str = "ACTIVE",
                 invalid_revisions: set | None = None):
        self.tokens = tokens()
        self.valid = set(valid)
        self.memory = memory if memory is not None else []
        self.counts = counts
        self.watermark = watermark
        self.survey_status = survey_status
        self.invalid_revisions = set(invalid_revisions or ())
        self.reports: dict[str, dict] = {}     # run id -> report
        self.decisions: dict[tuple, dict] = {}  # (report, revision) -> decision
        self.followups: dict[str, dict] = {}    # operation_key -> followup
        self.calls: list[tuple[str, Any]] = []
        self.fail: dict[str, list[BaseException]] = {}
        self.terminal: dict[str, dict] = {}     # run id -> terminal state reported by the platform
        self.terminal_calls: list[tuple[str, str]] = []
        self.missing_comparisons: set[str] = set()
        self.vision_diffs: dict[str, list] = {}
        self.comparisons_by_pair: dict[tuple[str, str], dict] = {}

    def _check(self, name: str, token: str, payload: Any = None):
        claims = self.tokens.verify(token)
        self.calls.append((name, payload))
        queue = self.fail.get(name)
        if queue:
            error = queue.pop(0)
            if not isinstance(error, _AfterCommit):
                raise error
            return claims, error.error
        return claims, None

    async def list_memory(self, token):
        self._check("list_memory", token)
        return self.memory

    async def research_counts(self, token):
        self._check("research_counts", token)
        return {"activeEvidence": self.counts[0], "openIssues": self.counts[1]}

    async def freeze_research_scope(self, token):
        claims, after = self._check("freeze_research_scope", token)
        for rev in claims.revision_ids:
            if rev in self.invalid_revisions:
                raise BusinessError("NOT_FOUND", 404)
        created = self.watermark is None
        if created:
            self.watermark = 7
        result = {"evidenceWatermark": self.watermark, "revisionIds": [str(r) for r in claims.revision_ids],
                  "surveyStatus": self.survey_status, "created": created}
        if after is not None:
            raise after
        return result

    async def submit_followup(self, token, question, options, revision_id, operation_key):
        claims, after = self._check("submit_followup", token, operation_key)
        created = operation_key not in self.followups
        if created:
            self.followups[operation_key] = {"followupId": str(uuid.uuid4()), "status": "PENDING_APPROVAL",
                                            "question": question, "runId": str(claims.run_id)}
        if after is not None:
            raise after
        row = self.followups[operation_key]
        return {"followupId": row["followupId"], "status": row["status"], "created": created}

    async def list_evidence_since(self, token, since):
        self._check("list_evidence_since", token, since)
        return {"evidenceIds": []}

    async def research_window(self, token, survey_id):
        self._check("research_window", token, survey_id)
        return {"status": self.survey_status, "acceptsFollowup": True, "intakeOpen": True, "remainingIntakeMs": 60000}

    async def verify_evidence(self, token, ids):
        self._check("verify_evidence", token, list(ids))
        return {"validIds": [i for i in ids if i in self.valid], "invalidIds": [i for i in ids if i not in self.valid]}

    async def sample_snapshot(self, token, revision_id):
        self._check("sample_snapshot", token, revision_id)
        return {"revisionId": revision_id, "styleName": "Pouch", "bom": []}

    async def survey_stats(self, token, revision_id, stats_version=None):
        self._check("survey_stats", token, revision_id)
        return {"revisionId": revision_id, "openIssues": 1, "activeEvidence": 3,
                "polls": [{"pollId": "p1", "kind": "PREFERENCE", "totalVotes": 5,
                           "options": [{"label": "喜欢", "votes": 4}, {"label": "一般", "votes": 1}]}]}

    async def search_evidence(self, token, revision_id, query, top_k=5):
        self._check("search_evidence", token, query)
        return {"retrievalMode": "hybrid", "hits": [{"evidenceId": EV_1, "score": 0.5, "summary": "做工很好"}]}

    async def vision_comparison(self, token, comparison_id):
        self._check("vision_comparison", token, comparison_id)
        if comparison_id in self.missing_comparisons:
            raise BusinessError("NOT_FOUND", 404)
        # Grade-B vision evidence id (citeable); EV_2 stands in for the business-side evidence_ref.
        return {"comparisonId": comparison_id, "status": "SUCCEEDED", "evidenceId": str(EV_2),
                "visibleDifferences": self.vision_diffs.get(comparison_id, [
                    {"aspect": "strap", "observation": "left thicker", "certainty": "HIGH"}])}

    async def find_vision_comparison(self, token, left_revision_id, right_revision_id):
        self._check("find_vision_comparison", token, left_revision_id, right_revision_id)
        key = tuple(sorted((str(left_revision_id), str(right_revision_id))))
        found = self.comparisons_by_pair.get(key)
        if not found:
            raise BusinessError("NOT_FOUND", 404)
        return found

    async def publish_report(self, token, content, evidence_ids):
        claims, after = self._check("publish_report", token, content)
        key = str(claims.run_id)
        created = key not in self.reports
        if created:
            self.reports[key] = {"reportId": str(uuid.uuid4()), "content": content, "evidenceIds": list(evidence_ids)}
        if after is not None:
            raise after
        return {"reportId": self.reports[key]["reportId"], "created": created}

    async def request_decision(self, token, report_id, revision_id, recommendation):
        claims, after = self._check("request_decision", token, (report_id, revision_id, recommendation))
        key = (str(report_id), str(revision_id))
        created = key not in self.decisions
        if created:
            self.decisions[key] = {"decisionId": str(uuid.uuid4()), "recommendation": recommendation}
        if after is not None:
            raise after
        return {"decisionId": self.decisions[key]["decisionId"], "created": created}

    async def report_terminal(self, merchant, run, status, terminal_reason, final_output):
        """The Java pointer: the first status wins, the same one again is a no-op, another one is a conflict."""
        self.terminal_calls.append((str(run), status))
        queue = self.fail.get("report_terminal")
        if queue:
            raise queue.pop(0)
        current = self.terminal.get(str(run))
        if current is not None and current["status"] != status:
            raise BusinessError("RUN_TERMINAL_CONFLICT", 409)
        if current is None:
            self.terminal[str(run)] = {"merchantId": str(merchant), "status": status,
                                       "terminalReason": terminal_reason, "finalOutput": final_output}
        return {"runId": str(run), "status": status, "applied": current is None}

    def fail_next(self, name: str, *errors: BaseException) -> None:
        self.fail.setdefault(name, []).extend(errors)


class _AfterCommit:
    """The business call took effect, then ``error`` was raised (lost reply / crash after the write)."""

    def __init__(self, error: BaseException):
        self.error = error


def after_commit(error: BaseException) -> _AfterCommit:
    return _AfterCommit(error)


def unavailable() -> BusinessError:
    return BusinessError("UNAVAILABLE", 503, True)


class RecordingExecutor:
    """Tool executor that records executions and returns a fixed result per tool name."""

    def __init__(self, results: dict[str, Any] | None = None, delay: float = 0.0):
        self.results = results or {}
        self.delay = delay
        self.executed: list[tuple[str, dict]] = []
        self.active = 0
        self.max_active = 0

    async def execute(self, lease, name, args):
        self.executed.append((name, args))
        self.active += 1
        self.max_active = max(self.max_active, self.active)
        try:
            if self.delay:
                await asyncio.sleep(self.delay)
            result = self.results.get(name, {"tool": name, "ok": True})
            if isinstance(result, BaseException):
                raise result
            return result
        finally:
            self.active -= 1
