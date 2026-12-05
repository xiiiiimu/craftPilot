-- S0-3: record which prompt versions output the structured fields the final consistency check reads
-- (pollReadings and concerns). With craftpilot.runtime.final-consistency-check on and a research prompt that does
-- not output them (the default v2), every answer of a run that saw a poll would be judged inconsistent, so the
-- application refuses to start in that combination (FinalConsistencyStartupCheck).
--
-- Only research-agent-r3 4, 4.1 and 4.2 (V10-V12) output both fields; 1, 2 and 3a-3c do not. A version missing from
-- agent_spec_revision counts as not supporting them.
ALTER TABLE agent_spec_revision ADD COLUMN supports_final_fields boolean NOT NULL DEFAULT false;

UPDATE agent_spec_revision SET supports_final_fields = true
WHERE agent_spec_id = 'research-agent-r3' AND version IN ('4', '4.1', '4.2');
