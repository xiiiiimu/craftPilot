"""Business -> platform HTTP: research create / cancel behind the API secret, idempotency, errors, health."""

import uuid

import httpx
import pytest

from craftpilot_platform.api import create_app
from craftpilot_platform.governance import lease as leases
from support import ACTOR, API_SECRET, MERCHANT, REV_A, REV_B, SURVEY, run_row, settings, tokens

AUTH = {"Authorization": f"Bearer {API_SECRET}"}


@pytest.fixture
async def client(pool):
    app = create_app(settings(), pool)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://platform") as http:
        yield http


def create_body(**overrides):
    body = {"merchantId": str(MERCHANT), "surveyId": str(SURVEY), "objective": "Decide whether to produce",
            "revisionIds": [str(REV_B), str(REV_A)], "createdBy": str(ACTOR), "ticketId": str(uuid.uuid4()),
            "idempotencyKey": "ticket:abc", "sourceType": "MANUAL", "workflowId": "agent-platform"}
    body.update(overrides)
    return body


async def test_research_endpoints_need_the_service_credential(client):
    for headers in ({}, {"Authorization": "Bearer wrong"}, {"Authorization": API_SECRET}):
        response = await client.post("/v1/research:create", json=create_body(), headers=headers)
        assert response.status_code == 401 and response.json()["code"] == "UNAUTHENTICATED"
        assert "traceId" in response.json()
    assert (await client.get("/health")).json() == {"status": "UP"}


async def test_create_writes_the_snapshot_and_replays_on_the_same_key(client, pool):
    body = create_body()
    first = await client.post("/v1/research:create", json=body, headers=AUTH)
    assert first.status_code == 201
    created = first.json()
    assert created["ticketId"] == body["ticketId"] and created["created"] is True and created["status"] == "QUEUED"
    again = await client.post("/v1/research:create", json=body, headers=AUTH)
    assert again.status_code == 200 and again.json() == {**created, "created": False}
    conflict = await client.post("/v1/research:create", json=create_body(objective="Other"), headers=AUTH)
    assert conflict.status_code == 409 and conflict.json()["code"] == "IDEMPOTENCY_CONFLICT"
    async with pool.acquire() as conn:
        revisions = await conn.fetch("SELECT revision_id FROM ticket_revision WHERE merchant_id = $1 "
                                     "ORDER BY revision_id", MERCHANT)
        run = await conn.fetchrow("SELECT workflow_id, status, token_budget, max_turns FROM agent_run "
                                  "WHERE merchant_id = $1", MERCHANT)
        created_by = await conn.fetchval("SELECT created_by FROM ticket WHERE merchant_id = $1", MERCHANT)
    assert [r["revision_id"] for r in revisions] == [REV_A, REV_B]
    assert tuple(run) == ("agent-platform", "QUEUED", 24000, 8)
    assert created_by == ACTOR


async def test_create_uses_the_business_run_id_when_given(client):
    run_id = str(uuid.uuid4())
    response = await client.post("/v1/research:create", json=create_body(runId=run_id), headers=AUTH)
    assert response.status_code == 201 and response.json()["runId"] == run_id


@pytest.mark.parametrize("overrides, code, status", [
    ({"workflowId": "launch-research-r3"}, "WORKFLOW_DISABLED", 400),
    ({"revisionIds": []}, "INVALID_REQUEST", 400),
    ({"merchantId": "nope"}, "INVALID_REQUEST", 400),
    ({"objective": ""}, "INVALID_REQUEST", 400),
    ({"idempotencyKey": None}, "INVALID_REQUEST", 400),
])
async def test_create_rejects_bad_requests(client, overrides, code, status):
    response = await client.post("/v1/research:create", json=create_body(**overrides), headers=AUTH)
    assert response.status_code == status and response.json()["code"] == code


async def test_cancel_requests_cancellation_and_fences_the_owner(client, pool):
    created = (await client.post("/v1/research:create", json=create_body(), headers=AUTH)).json()
    lease = await leases.claim(pool, "ap-a", 30, tokens())
    body = {"merchantId": str(MERCHANT), "ticketId": created["ticketId"], "reason": "merchant cancelled",
            "idempotencyKey": "cancel:1"}
    response = await client.post("/v1/research:cancel", json=body, headers=AUTH)
    assert response.status_code == 200 and response.json()["status"] == "CANCEL_REQUESTED"
    row = await run_row(pool, created["runId"])
    assert row["lease_epoch"] == lease.epoch + 1 and row["terminal_reason"] == "merchant cancelled"
    replay = await client.post("/v1/research:cancel", json=body, headers=AUTH)
    assert replay.json() == response.json()
    other_merchant = await client.post("/v1/research:cancel", json={**body, "merchantId": str(uuid.uuid4()),
                                                                     "idempotencyKey": "cancel:2"}, headers=AUTH)
    assert other_merchant.status_code == 404


async def test_events_are_served_after_a_sequence_for_the_runs_merchant(client, pool):
    created = (await client.post("/v1/research:create", json=create_body(), headers=AUTH)).json()
    await leases.claim(pool, "ap-a", 30, tokens())
    path = f"/v1/runs/{created['runId']}/events"
    everything = await client.get(path, params={"merchantId": str(MERCHANT)}, headers=AUTH)
    assert everything.status_code == 200 and everything.json()["status"] == "RUNNING"
    assert [(e["seq"], e["eventType"]) for e in everything.json()["events"]] == [(1, "RUN_QUEUED"),
                                                                                 (2, "RUN_CLAIMED")]
    resumed = (await client.get(path, params={"merchantId": str(MERCHANT), "afterSeq": 1}, headers=AUTH)).json()
    [claimed] = resumed["events"]
    assert claimed["seq"] == 2 and claimed["payload"]["workerId"] == "ap-a" and claimed["payload"]["leaseEpoch"] == 1
    other = await client.get(path, params={"merchantId": str(uuid.uuid4())}, headers=AUTH)
    assert other.status_code == 404
    assert (await client.get(path, params={"merchantId": str(MERCHANT)})).status_code == 401


async def test_cancel_checks_the_expected_version(client):
    created = (await client.post("/v1/research:create", json=create_body(), headers=AUTH)).json()
    response = await client.post("/v1/research:cancel", json={
        "merchantId": str(MERCHANT), "runId": created["runId"], "expectedVersion": 42, "reason": "x",
        "idempotencyKey": "cancel:v"}, headers=AUTH)
    assert response.status_code == 409 and response.json()["code"] == "VERSION_CONFLICT"
