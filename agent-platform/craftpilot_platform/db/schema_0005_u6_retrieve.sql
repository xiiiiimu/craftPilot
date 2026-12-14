-- Agent DB 0005 (U6): allow RETRIEVE handoff target_role for multi-agent retrieve.

ALTER TABLE handoff DROP CONSTRAINT IF EXISTS handoff_target_role_check;
ALTER TABLE handoff
    ADD CONSTRAINT handoff_target_role_check
    CHECK (target_role IN ('VISION', 'MATERIAL', 'RETRIEVE'));
