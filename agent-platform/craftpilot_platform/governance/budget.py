"""Budget reservations, settlement and the usage ledger (Java ``BudgetService``). Callers own the transaction."""

from __future__ import annotations

import uuid
from decimal import Decimal
from uuid import UUID

from ..errors import BudgetStop, PlatformError

NOT_SPENDING = ("CANCELLED", "CANCEL_REQUESTED", "SUCCEEDED", "FAILED", "FINISHING")


async def reserve_turn(conn, merchant: UUID, survey: UUID, run: UUID, tokens: int, cost: Decimal) -> UUID:
    """Consumes one turn and reserves the model spend for it; a refused reservation does not count the turn."""
    row = await conn.fetchrow("""
        SELECT status, token_budget, tokens_used, cost_budget_usd, cost_used_usd, max_turns, turns_used
        FROM agent_run WHERE merchant_id = $1 AND id = $2 FOR UPDATE
        """, merchant, run)
    if row is None:
        raise PlatformError("NOT_FOUND", status=404)
    if row["status"] in NOT_SPENDING:
        raise PlatformError("RUN_TERMINAL", "Run is not accepting new spend")
    if row["turns_used"] >= row["max_turns"]:
        raise BudgetStop("MAX_TURNS_EXCEEDED", "Max turns exceeded")
    if row["tokens_used"] + tokens > row["token_budget"]:
        raise BudgetStop("TOKEN_BUDGET_EXCEEDED", "Token budget exceeded")
    if row["cost_used_usd"] + cost > row["cost_budget_usd"]:
        raise BudgetStop("COST_BUDGET_EXCEEDED", "Cost budget exceeded")
    reservation = uuid.uuid4()
    await conn.execute("""
        INSERT INTO budget_reservation
        (merchant_id, id, survey_id, run_id, purpose, tokens_reserved, cost_reserved_usd, status)
        VALUES ($1, $2, $3, $4, 'MODEL', $5, $6, 'HELD')
        """, merchant, reservation, survey, run, tokens, cost)
    await conn.execute("""
        UPDATE agent_run SET tokens_used = tokens_used + $3, cost_used_usd = cost_used_usd + $4,
               turns_used = turns_used + 1, updated_at = clock_timestamp()
        WHERE merchant_id = $1 AND id = $2
        """, merchant, run, tokens, cost)
    return reservation


async def settle_model(conn, merchant: UUID, reservation: UUID, run: UUID, model_call: UUID,
                       tokens_in: int | None, tokens_out: int | None, actual_cost: Decimal | None,
                       accuracy: str, provider_request_id: str | None) -> bool:
    """HELD: the normal case. UNKNOWN: recovered while in flight, so it settles late and is charged in full.
    Returns False when the reservation was already settled or released (an idempotent repeat)."""
    held = await conn.fetchrow("""
        SELECT tokens_reserved, cost_reserved_usd, survey_id, status FROM budget_reservation
        WHERE merchant_id = $1 AND id = $2 AND status IN ('HELD', 'UNKNOWN') FOR UPDATE
        """, merchant, reservation)
    if held is None:
        return False
    late = held["status"] == "UNKNOWN"
    reserved_tokens = 0 if late else held["tokens_reserved"]
    reserved_cost = Decimal(0) if late else held["cost_reserved_usd"]
    actual_tokens = (tokens_in or 0) + (tokens_out or 0)
    actual = held["cost_reserved_usd"] if actual_cost is None else actual_cost
    await conn.execute("SELECT 1 FROM agent_run WHERE merchant_id = $1 AND id = $2 FOR UPDATE", merchant, run)
    delta_tokens, delta_cost = actual_tokens - reserved_tokens, actual - reserved_cost
    if delta_tokens or delta_cost:
        await conn.execute("""
            UPDATE agent_run SET tokens_used = GREATEST(0, tokens_used + $3),
                   cost_used_usd = GREATEST(0, cost_used_usd + $4), updated_at = clock_timestamp()
            WHERE merchant_id = $1 AND id = $2
            """, merchant, run, delta_tokens, delta_cost)
    await conn.execute("""
        UPDATE budget_reservation SET status = 'SETTLED', settled_at = clock_timestamp(), model_call_id = $3
        WHERE merchant_id = $1 AND id = $2
        """, merchant, reservation, model_call)
    await conn.execute("""
        INSERT INTO usage_ledger
        (merchant_id, id, survey_id, run_id, kind, provider_request_id, tokens_in, tokens_out, cost_usd, accuracy,
         model_call_id)
        VALUES ($1, $2, $3, $4, 'MODEL', $5, $6, $7, $8, $9, $10)
        ON CONFLICT DO NOTHING
        """, merchant, uuid.uuid4(), held["survey_id"], run, provider_request_id, tokens_in, tokens_out, actual,
        accuracy, model_call)
    return True


async def release(conn, merchant: UUID, reservation: UUID, run: UUID) -> bool:
    held = await conn.fetchrow("""
        SELECT tokens_reserved, cost_reserved_usd FROM budget_reservation
        WHERE merchant_id = $1 AND id = $2 AND status = 'HELD' FOR UPDATE
        """, merchant, reservation)
    if held is None:
        return False
    await conn.execute("""
        UPDATE agent_run SET tokens_used = GREATEST(0, tokens_used - $3),
               cost_used_usd = GREATEST(0, cost_used_usd - $4), updated_at = clock_timestamp()
        WHERE merchant_id = $1 AND id = $2
        """, merchant, run, held["tokens_reserved"], held["cost_reserved_usd"])
    await conn.execute("""
        UPDATE budget_reservation SET status = 'RELEASED', settled_at = clock_timestamp()
        WHERE merchant_id = $1 AND id = $2
        """, merchant, reservation)
    return True


async def consume_tool_slot(conn, merchant: UUID, run: UUID) -> None:
    updated = await conn.fetchval("""
        WITH slot AS (
            UPDATE agent_run SET tool_calls_used = tool_calls_used + 1, updated_at = clock_timestamp()
            WHERE merchant_id = $1 AND id = $2 AND tool_calls_used < max_tool_calls
              AND status IN ('RUNNING', 'RECOVERING')
            RETURNING 1
        )
        SELECT COUNT(*) FROM slot
        """, merchant, run)
    if not updated:
        raise BudgetStop("MAX_TOOL_CALLS_EXCEEDED", "Tool call budget exceeded")


def estimate_tokens(serialized: str, messages: int) -> int:
    """Java ``TokenEstimator``: ASCII at 4 per token, any other code point one token, 4 per message."""
    ascii_count = sum(1 for ch in serialized if ord(ch) < 0x80)
    other = len(serialized) - ascii_count
    text = 0 if not serialized else max(1, (ascii_count + 3) // 4 + other)
    return text + 4 * messages


def estimate_cost(tokens_in: int, tokens_out: int, in_per_mtok: Decimal, out_per_mtok: Decimal) -> Decimal:
    cost = (Decimal(tokens_in) * in_per_mtok + Decimal(tokens_out) * out_per_mtok) / Decimal(1_000_000)
    return cost.quantize(Decimal("0.000001"))
