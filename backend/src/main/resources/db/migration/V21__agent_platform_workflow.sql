-- U4-3: workflow agent-platform. The research run is owned by the Python agent platform (agent-platform/), which keeps
-- its own lease, budget, model and tool ledgers and calls back through the BusinessPort HTTP routes. The business side
-- keeps a passive agent_run pointer under the same id (no lease) so run tokens, reports and decisions refer to it;
-- the Java RunWorker never claims these runs. The default workflow stays launch-research-r3.
INSERT INTO workflow_release (id, version, schema_version, content_hash, graph_json) VALUES
('agent-platform', '1', 'ap-wf-1', 'sha256:agent-platform-v1',
 '{"nodes":[{"id":"research","type":"agent_platform"},{"id":"finishing","type":"writeback"}],"edges":[{"from":"research","to":"finishing"}]}'::jsonb);
