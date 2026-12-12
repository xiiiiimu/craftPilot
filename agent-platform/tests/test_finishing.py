"""FINISHING write-back (design 7): report then decision, idempotent on the business natural keys, retried with
backoff up to the limit, then WRITEBACK_FAILED; a crash mid write-back is finished by the next owner."""

import pytest

from craftpilot_platform.business.client import BusinessError
from craftpilot_platform.governance import lease as leases
from craftpilot_platform.worker.finishing import Finisher
from support import (EV_1, MERCHANT, REV_A, Crash, FakeBusiness, after_commit, expire_lease, new_run, run_row,
                     settings, tokens, unavailable)

CFG = settings()
OUTPUT = {"recommendation": "PRODUCE", "summary": "Clear preference", "evidenceIds": [EV_1]}


class Sleeps(list):
    async def __call__(self, seconds):
        self.append(seconds)


async def finishing(pool, business, sleep=None, cfg=CFG, worker="ap-a"):
    lease = await leases.claim(pool, worker, cfg.lease_seconds, tokens())

    async def heartbeat(l):
        return await leases.heartbeat(pool, l, cfg.lease_seconds, tokens())

    finisher = Finisher(pool, business, heartbeat, cfg, sleep if sleep is not None else Sleeps())
    return lease, finisher


async def test_write_back_publishes_report_then_decision_then_succeeds(pool):
    await new_run(pool)
    business = FakeBusiness()
    lease, finisher = await finishing(pool, business)
    await finisher.enter_finishing(lease, dict(OUTPUT))
    assert (await run_row(pool, lease.run_id))["status"] == "FINISHING"
    assert await finisher.write_back(lease) == "SUCCEEDED"
    row = await run_row(pool, lease.run_id)
    assert row["status"] == "SUCCEEDED" and row["writeback_attempt"] == 0
    [report] = business.reports.values()
    assert report["content"] == {**OUTPUT, "promptVersion": CFG.prompt_version}
    [(key, decision)] = business.decisions.items()
    assert key == (report["reportId"], str(REV_A))  # first authorized revision in uuid order
    assert decision["recommendation"] == "PRODUCE"
    assert str(row["report_id"]) == report["reportId"] and str(row["decision_id"]) == decision["decisionId"]


async def test_transient_failures_are_retried_with_backoff(pool):
    await new_run(pool)
    business = FakeBusiness()
    business.fail_next("request_decision", unavailable(), unavailable())
    sleeps = Sleeps()
    lease, finisher = await finishing(pool, business, sleeps)
    await finisher.enter_finishing(lease, dict(OUTPUT))
    assert await finisher.write_back(lease) == "SUCCEEDED"
    assert sleeps == [1.0, 2.0]
    assert len(business.reports) == 1 and len(business.decisions) == 1
    assert [c[0] for c in business.calls].count("publish_report") == 1  # stored report id is reused
    assert (await run_row(pool, lease.run_id))["writeback_attempt"] == 2


async def test_write_back_gives_up_after_eight_attempts(pool):
    await new_run(pool)
    business = FakeBusiness()
    business.fail_next("publish_report", *[unavailable() for _ in range(20)])
    sleeps = Sleeps()
    lease, finisher = await finishing(pool, business, sleeps)
    await finisher.enter_finishing(lease, dict(OUTPUT))
    assert await finisher.write_back(lease) == "FAILED"
    row = await run_row(pool, lease.run_id)
    assert (row["status"], row["terminal_reason"], row["writeback_attempt"]) == ("FAILED", "WRITEBACK_FAILED", 8)
    assert [c[0] for c in business.calls].count("publish_report") == 8
    assert sleeps == [1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 60.0]


async def test_a_refusal_no_retry_can_fix_fails_at_once(pool):
    await new_run(pool)
    business = FakeBusiness()
    business.fail_next("publish_report", BusinessError("INVALID_REQUEST", 400, False))
    lease, finisher = await finishing(pool, business)
    await finisher.enter_finishing(lease, dict(OUTPUT))
    assert await finisher.write_back(lease) == "FAILED"
    assert len([c for c in business.calls if c[0] == "publish_report"]) == 1


async def test_a_crash_mid_write_back_is_finished_by_the_next_owner_without_duplicates(pool):
    await new_run(pool)
    business = FakeBusiness()
    # the report is created, then the process dies before it records the reply
    business.fail_next("publish_report", after_commit(Crash()))
    lease, finisher = await finishing(pool, business)
    await finisher.enter_finishing(lease, dict(OUTPUT))
    with pytest.raises(Crash):
        await finisher.write_back(lease)
    assert (await run_row(pool, lease.run_id))["report_id"] is None
    await expire_lease(pool, lease.run_id)

    successor, finisher2 = await finishing(pool, business, worker="ap-b")
    assert successor.status == "FINISHING" and successor.epoch == lease.epoch + 1
    assert await finisher2.write_back(successor) == "SUCCEEDED"
    assert await finisher.write_back(lease) == "SUCCEEDED"  # the old owner only reads the terminal state
    assert len(business.reports) == 1 and len(business.decisions) == 1
    publishes = [c for c in business.calls if c[0] == "publish_report"]
    assert len(publishes) == 2  # the retry hit the natural key and got the same report back
    async with pool.acquire() as conn:
        events = [r["event_type"] for r in await conn.fetch(
            "SELECT event_type FROM runtime_event WHERE merchant_id = $1 AND run_id = $2 ORDER BY seq",
            MERCHANT, lease.run_id)]
    assert events.count("RUN_SUCCEEDED") == 1


async def test_a_stale_owner_cannot_write_back(pool):
    await new_run(pool)
    business = FakeBusiness()
    lease, finisher = await finishing(pool, business)
    await finisher.enter_finishing(lease, dict(OUTPUT))
    await expire_lease(pool, lease.run_id)
    await leases.claim(pool, "ap-b", CFG.lease_seconds, tokens())
    assert await finisher.write_back(lease) == "STOPPED"
    assert business.reports == {}
