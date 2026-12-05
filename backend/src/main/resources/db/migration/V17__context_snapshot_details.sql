-- S4 (round4-todo 5): context_snapshot records what was actually sent. instruction_version now holds the real prompt
-- version (spec id@version, or skill id@version for Supervisor workers) instead of the constant 'r3-ctx-1';
-- evidence_refs_json the evidence IDs present in the messages; omitted_reason which turns were left out and why.
-- New: the model name and max_tokens of the call, and (S4-4) the context layout and its per-layer token estimates.
-- All nullable: rows written before this migration keep NULL.
ALTER TABLE context_snapshot
    ADD COLUMN model_name varchar(80),
    ADD COLUMN max_output_tokens int,
    ADD COLUMN context_mode varchar(20),
    ADD COLUMN layers_json jsonb;
