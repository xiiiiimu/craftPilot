-- Agent DB 0002: terminal-state sync to the business side, the research prompt fetched from it, and the MCP
-- connector registry used by mcp_material_lookup (a minimal port of the Java connector_config / connector_catalog /
-- mcp_invocation tables).

-- A terminal run (SUCCEEDED / FAILED / CANCELLED) is reported to the business side until terminal_synced_at is set.
-- terminal_sync_next_at is both the backoff and a short claim, so two workers do not report the same run at once.
ALTER TABLE agent_run
    ADD COLUMN terminal_synced_at timestamptz,
    ADD COLUMN terminal_sync_attempt int NOT NULL DEFAULT 0,
    ADD COLUMN terminal_sync_next_at timestamptz,
    ADD COLUMN terminal_sync_error varchar(80);

CREATE INDEX agent_run_terminal_sync_idx ON agent_run (terminal_sync_next_at)
    WHERE terminal_synced_at IS NULL AND status IN ('SUCCEEDED', 'FAILED', 'CANCELLED');

-- The agent spec the platform runs with, as the business side resolved it at startup (global, like agent_spec).
CREATE TABLE agent_spec_cache (
    spec_id varchar(80) NOT NULL,
    version varchar(40) NOT NULL,
    content_hash varchar(128) NOT NULL,
    instructions text NOT NULL,
    fetched_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (spec_id, version, content_hash)
);

CREATE TABLE connector_config (
    merchant_id uuid NOT NULL,
    id varchar(80) NOT NULL,
    endpoint_url text NOT NULL,
    protocol_version varchar(40) NOT NULL DEFAULT '2026-07-28',
    tool_whitelist jsonb NOT NULL DEFAULT '[]'::jsonb,
    status varchar(30) NOT NULL DEFAULT 'ACTIVE',
    allow_loopback boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    revoked_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    CHECK (status IN ('ACTIVE', 'REVOKED'))
);

CREATE TABLE connector_catalog (
    merchant_id uuid NOT NULL,
    connector_id varchar(80) NOT NULL,
    tool_name varchar(120) NOT NULL,
    input_schema jsonb NOT NULL DEFAULT '{}'::jsonb,
    status varchar(30) NOT NULL DEFAULT 'ACTIVE',
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, connector_id, tool_name),
    FOREIGN KEY (merchant_id, connector_id) REFERENCES connector_config (merchant_id, id),
    CHECK (status IN ('ACTIVE', 'REVOKED'))
);

CREATE TABLE mcp_invocation (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    run_id uuid NOT NULL,
    connector_id varchar(80) NOT NULL,
    tool_name varchar(120) NOT NULL,
    request_hash varchar(64) NOT NULL,
    status varchar(30) NOT NULL,
    http_status int,
    error_code varchar(80),
    result_json jsonb,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id),
    FOREIGN KEY (merchant_id, connector_id) REFERENCES connector_config (merchant_id, id),
    CHECK (status IN ('REQUESTED', 'SUCCEEDED', 'FAILED', 'REJECTED', 'TIMEOUT'))
);
