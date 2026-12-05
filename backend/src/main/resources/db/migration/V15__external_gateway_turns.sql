-- S1-3: model gateway for external workers (contract 4.2, 4.3). A gateway turn keeps the worker's
-- Idempotency-Key and the hash of the messages it sent (a retry with the same key replays the stored turn
-- without calling the model or charging again; a different body under the same key is refused), the full reply
-- (response_summary stays truncated to 900 characters; the final-answer check reads response_content) and the
-- provider's finish_reason, so a replay returns what the first call returned. All nullable: Java-loop turns
-- leave them empty.
ALTER TABLE agent_turn
    ADD COLUMN idempotency_key varchar(200),
    ADD COLUMN request_hash varchar(64),
    ADD COLUMN response_content text,
    ADD COLUMN finish_reason varchar(30);

CREATE UNIQUE INDEX agent_turn_idempotency_uq ON agent_turn (merchant_id, run_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
