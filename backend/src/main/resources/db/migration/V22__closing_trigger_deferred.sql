-- U4-6 follow-up: SURVEY_CLOSING may defer when the agent platform is unreachable.
-- DEFERRED + reason AGENT_PLATFORM_UNAVAILABLE is retried until closing_deadline_at.
INSERT INTO trigger_disposition (code) VALUES ('DEFERRED')
ON CONFLICT (code) DO NOTHING;
