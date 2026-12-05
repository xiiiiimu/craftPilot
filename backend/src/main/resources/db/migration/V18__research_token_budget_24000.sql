-- Research runs default to 24000 tokens, the budget the evaluations run with (docs/evaluation/s4-context.md: at
-- 8000 both contexts lost 13-14 points and 16-17 research runs failed). AssignmentService always writes the budget
-- explicitly; this keeps the column default in line. Existing runs keep the budget they were created with.
ALTER TABLE agent_run ALTER COLUMN token_budget SET DEFAULT 24000;
