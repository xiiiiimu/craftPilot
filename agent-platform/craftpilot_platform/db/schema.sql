-- Agent DB (U4-1). Hand-written; applied by Alembic revision 0001 and by the test fixtures.
-- Every business row is keyed by merchant_id. Business tables (reports, evidence, surveys) are not here: the
-- platform reaches them only through the Java BusinessPort HTTP API. ticket / ticket_revision are authorization
-- snapshots written from the research request body, with no foreign key into the business database.

CREATE TABLE ticket (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    objective varchar(500) NOT NULL,
    deadline_at timestamptz,
    created_by uuid NOT NULL,
    source_type varchar(40) NOT NULL DEFAULT 'MANUAL',
    idempotency_key varchar(200) NOT NULL,
    request_hash varchar(64) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, survey_id, id),
    UNIQUE (merchant_id, idempotency_key)
);

CREATE TABLE ticket_revision (
    merchant_id uuid NOT NULL,
    ticket_id uuid NOT NULL,
    revision_id uuid NOT NULL,
    PRIMARY KEY (merchant_id, ticket_id, revision_id),
    FOREIGN KEY (merchant_id, ticket_id) REFERENCES ticket (merchant_id, id)
);

CREATE TABLE assignment (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    ticket_id uuid NOT NULL,
    status varchar(30) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    FOREIGN KEY (merchant_id, ticket_id) REFERENCES ticket (merchant_id, id),
    CHECK (status IN ('READY', 'CLAIMED', 'DONE', 'FAILED', 'CANCELLED'))
);

CREATE TABLE agent_run_attempt (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    ticket_id uuid NOT NULL,
    assignment_id uuid NOT NULL,
    attempt_no int NOT NULL CHECK (attempt_no >= 1),
    status varchar(30) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, ticket_id, attempt_no),
    FOREIGN KEY (merchant_id, assignment_id) REFERENCES assignment (merchant_id, id),
    CHECK (status IN ('PENDING', 'EXECUTING', 'SUCCEEDED', 'FAILED', 'CANCELLED'))
);

CREATE TABLE agent_run (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    ticket_id uuid NOT NULL,
    attempt_id uuid NOT NULL,
    workflow_id varchar(80) NOT NULL,
    status varchar(30) NOT NULL,
    version bigint NOT NULL DEFAULT 0,
    lease_owner varchar(80),
    lease_epoch bigint NOT NULL DEFAULT 0,
    lease_until timestamptz,
    started_at timestamptz,
    execution_deadline timestamptz NOT NULL,
    max_turns int NOT NULL DEFAULT 8,
    max_tool_calls int NOT NULL DEFAULT 16,
    token_budget int NOT NULL DEFAULT 24000,
    tokens_used int NOT NULL DEFAULT 0,
    turns_used int NOT NULL DEFAULT 0,
    tool_calls_used int NOT NULL DEFAULT 0,
    cost_budget_usd numeric(12, 6) NOT NULL DEFAULT 1.000000,
    cost_used_usd numeric(12, 6) NOT NULL DEFAULT 0,
    final_output jsonb,
    terminal_reason varchar(160),
    writeback_attempt int NOT NULL DEFAULT 0,
    report_id uuid,
    decision_id uuid,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, survey_id, id),
    FOREIGN KEY (merchant_id, ticket_id) REFERENCES ticket (merchant_id, id),
    FOREIGN KEY (merchant_id, attempt_id) REFERENCES agent_run_attempt (merchant_id, id),
    CHECK (status IN ('QUEUED', 'RUNNING', 'RECOVERING', 'CANCEL_REQUESTED', 'CANCELLED', 'FINISHING',
                      'SUCCEEDED', 'FAILED'))
);

CREATE INDEX agent_run_claim_idx ON agent_run (status, created_at);

CREATE TABLE agent_task (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    run_id uuid NOT NULL,
    logical_key varchar(120) NOT NULL,
    status varchar(30) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, run_id, logical_key),
    FOREIGN KEY (merchant_id, run_id) REFERENCES agent_run (merchant_id, id)
);

CREATE TABLE agent_turn (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    run_id uuid NOT NULL,
    task_id uuid NOT NULL,
    turn_no int NOT NULL CHECK (turn_no >= 1),
    status varchar(30) NOT NULL,
    lease_epoch bigint NOT NULL,
    request_summary varchar(500),
    response_summary varchar(1000),
    response_content text,
    tool_batch_json jsonb,
    consistency_feedback jsonb,
    model_call_id uuid,
    input_tokens int,
    output_tokens int,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, run_id, turn_no),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id),
    FOREIGN KEY (merchant_id, task_id) REFERENCES agent_task (merchant_id, id),
    CHECK (status IN ('REQUESTED', 'RESPONSE_COMMITTED', 'FAILED', 'ABANDONED'))
);

CREATE TABLE context_snapshot (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    run_id uuid NOT NULL,
    turn_id uuid NOT NULL,
    messages_json jsonb NOT NULL,
    token_estimate int NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    FOREIGN KEY (merchant_id, turn_id) REFERENCES agent_turn (merchant_id, id)
);

CREATE TABLE budget_reservation (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    run_id uuid NOT NULL,
    purpose varchar(40) NOT NULL,
    tokens_reserved int NOT NULL DEFAULT 0,
    cost_reserved_usd numeric(12, 6) NOT NULL DEFAULT 0,
    status varchar(30) NOT NULL,
    model_call_id uuid,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    settled_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id),
    CHECK (status IN ('HELD', 'SETTLED', 'RELEASED', 'UNKNOWN')),
    CHECK (purpose IN ('MODEL', 'TOOL', 'RUN'))
);

-- One row per model call attempt; call_key is the idempotency key (merchant, run, epoch, turn ordinal).
CREATE TABLE model_call (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    run_id uuid NOT NULL,
    turn_id uuid NOT NULL,
    call_key varchar(200) NOT NULL,
    reservation_id uuid NOT NULL,
    status varchar(30) NOT NULL,
    provider_request_id varchar(120),
    response_json jsonb,
    tokens_in int,
    tokens_out int,
    cost_usd numeric(12, 6),
    error_code varchar(80),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, call_key),
    FOREIGN KEY (merchant_id, run_id) REFERENCES agent_run (merchant_id, id),
    FOREIGN KEY (merchant_id, reservation_id) REFERENCES budget_reservation (merchant_id, id),
    CHECK (status IN ('REQUESTED', 'SUCCEEDED', 'FAILED'))
);

CREATE TABLE usage_ledger (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    run_id uuid NOT NULL,
    kind varchar(40) NOT NULL,
    provider_request_id varchar(120),
    tokens_in int,
    tokens_out int,
    cost_usd numeric(12, 6),
    accuracy varchar(20) NOT NULL,
    model_call_id uuid,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id),
    CHECK (accuracy IN ('EXACT', 'ESTIMATED', 'UNKNOWN')),
    CHECK (kind IN ('MODEL', 'TOOL', 'EMBEDDING', 'VISION'))
);

CREATE UNIQUE INDEX usage_ledger_provider_dedup_idx
    ON usage_ledger (merchant_id, kind, provider_request_id)
    WHERE provider_request_id IS NOT NULL;

CREATE UNIQUE INDEX usage_ledger_model_call_idx
    ON usage_ledger (merchant_id, model_call_id)
    WHERE model_call_id IS NOT NULL;

CREATE TABLE tool_invocation (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    run_id uuid NOT NULL,
    task_id uuid NOT NULL,
    turn_id uuid NOT NULL,
    ordinal int NOT NULL CHECK (ordinal >= 0),
    tool_name varchar(80) NOT NULL,
    arguments_json jsonb,
    arguments_text text NOT NULL,
    arguments_hash varchar(64) NOT NULL,
    operation_key varchar(400) NOT NULL,
    effect_class varchar(40) NOT NULL DEFAULT 'READ_ONLY',
    status varchar(40) NOT NULL,
    lease_epoch bigint NOT NULL,
    result_json jsonb,
    error_code varchar(80),
    dispatch_count int NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, run_id, turn_id, ordinal),
    UNIQUE (merchant_id, operation_key),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id),
    FOREIGN KEY (merchant_id, turn_id) REFERENCES agent_turn (merchant_id, id),
    CHECK (status IN ('DISPATCHING', 'SUCCEEDED', 'FAILED_FINAL', 'DENIED'))
);

CREATE TABLE runtime_event (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    run_id uuid NOT NULL,
    seq bigint NOT NULL CHECK (seq >= 1),
    event_type varchar(80) NOT NULL,
    payload_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, run_id, seq),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id)
);

-- Idempotent replies of research:cancel (research:create dedups on ticket.idempotency_key).
CREATE TABLE research_command (
    merchant_id uuid NOT NULL,
    kind varchar(40) NOT NULL,
    idempotency_key varchar(200) NOT NULL,
    request_hash varchar(64) NOT NULL,
    response_json jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, kind, idempotency_key)
);
