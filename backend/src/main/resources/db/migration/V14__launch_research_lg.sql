-- S1-2: workflow launch-research-lg. The research reasoning runs in an external worker (LangGraph) that claims the
-- run from the management port; the Java runtime keeps leases, budget, tools and final-answer validation
-- (docs/architecture/external-worker-contract.md). Tickets may use it only when craftpilot.internal.enabled is on;
-- the default workflow stays launch-research-r3. The Java RunWorker never claims these runs except to finish a
-- cancellation (CANCEL_REQUESTED).
INSERT INTO workflow_release (id, version, schema_version, content_hash, graph_json) VALUES
('launch-research-lg', '1', 'lg-wf-1', 'sha256:launch-research-lg-v1',
 '{"nodes":[{"id":"research","type":"external_agent"},{"id":"validate","type":"validate"},{"id":"publish","type":"publish"}],"edges":[{"from":"research","to":"validate"},{"from":"validate","to":"publish"}]}'::jsonb);
