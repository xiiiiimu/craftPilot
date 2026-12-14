-- Agent DB 0006: context_snapshot.layers_json for research-memory injection meta.

ALTER TABLE context_snapshot
    ADD COLUMN IF NOT EXISTS layers_json jsonb;
