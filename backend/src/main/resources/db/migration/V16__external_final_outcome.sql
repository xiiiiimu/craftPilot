-- S1-5: the outcome of a final-answer submission by an external worker (contract 6), stored on the turn it was
-- submitted for, so submitting the same turn id again returns the first result instead of judging (and possibly
-- correcting or failing) the answer a second time. Null for every turn that was never submitted as final.
ALTER TABLE agent_turn ADD COLUMN final_outcome jsonb;
