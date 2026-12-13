-- Agent DB 0004 (U5): handoff / join tables, parent_task_id, research scope freeze, follow-up HITL statuses.

ALTER TABLE agent_task
    ADD COLUMN IF NOT EXISTS parent_task_id uuid,
    ADD COLUMN IF NOT EXISTS survey_id uuid,
    ADD COLUMN IF NOT EXISTS result_json jsonb,
    ADD COLUMN IF NOT EXISTS started_at timestamptz,
    ADD COLUMN IF NOT EXISTS finished_at timestamptz;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'agent_task_parent_fk'
    ) THEN
        ALTER TABLE agent_task
            ADD CONSTRAINT agent_task_parent_fk
            FOREIGN KEY (merchant_id, parent_task_id) REFERENCES agent_task (merchant_id, id);
    END IF;
END $$;

ALTER TABLE agent_run DROP CONSTRAINT IF EXISTS agent_run_status_check;
ALTER TABLE agent_run
    ADD CONSTRAINT agent_run_status_check CHECK (status IN (
        'QUEUED', 'RUNNING', 'RECOVERING', 'CANCEL_REQUESTED', 'CANCELLED', 'FINISHING',
        'SUCCEEDED', 'FAILED', 'WAITING_APPROVAL', 'WAITING_FOLLOWUP'));

ALTER TABLE agent_run
    ADD COLUMN IF NOT EXISTS graph_entry varchar(40) NOT NULL DEFAULT 'START',
    ADD COLUMN IF NOT EXISTS followup_id uuid;

CREATE TABLE research_scope (
    merchant_id uuid NOT NULL,
    run_id uuid NOT NULL,
    survey_id uuid NOT NULL,
    evidence_watermark bigint,
    revision_ids jsonb NOT NULL,
    survey_status varchar(40),
    payload_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    frozen_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, run_id),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id)
);

CREATE TABLE handoff (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    run_id uuid NOT NULL,
    handoff_key varchar(160) NOT NULL,
    parent_task_id uuid NOT NULL,
    child_task_id uuid NOT NULL,
    target_role varchar(40) NOT NULL,
    skill_id varchar(80) NOT NULL DEFAULT '',
    skill_version varchar(40) NOT NULL DEFAULT '',
    objective text NOT NULL,
    evidence_scope_json jsonb NOT NULL DEFAULT '[]'::jsonb,
    token_budget int NOT NULL,
    tool_budget int NOT NULL,
    deadline_at timestamptz NOT NULL,
    status varchar(30) NOT NULL,
    result_json jsonb,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, run_id, handoff_key),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id),
    FOREIGN KEY (merchant_id, parent_task_id) REFERENCES agent_task (merchant_id, id),
    FOREIGN KEY (merchant_id, child_task_id) REFERENCES agent_task (merchant_id, id),
    CHECK (status IN ('SUBMITTED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'EXPIRED')),
    CHECK (target_role IN ('VISION', 'MATERIAL'))
);

CREATE TABLE task_join (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    survey_id uuid NOT NULL,
    run_id uuid NOT NULL,
    parent_task_id uuid NOT NULL,
    join_key varchar(160) NOT NULL,
    policy varchar(40) NOT NULL DEFAULT 'ALL_REQUIRED',
    deadline_at timestamptz NOT NULL,
    status varchar(30) NOT NULL,
    result_version bigint NOT NULL DEFAULT 0,
    result_json jsonb,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, run_id, join_key),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id),
    FOREIGN KEY (merchant_id, parent_task_id) REFERENCES agent_task (merchant_id, id),
    CHECK (policy IN ('ALL_REQUIRED', 'QUORUM', 'ANY_SUCCESS')),
    CHECK (status IN ('WAITING', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'))
);

CREATE TABLE task_join_member (
    merchant_id uuid NOT NULL,
    join_id uuid NOT NULL,
    child_task_id uuid NOT NULL,
    handoff_id uuid,
    required boolean NOT NULL DEFAULT false,
    status varchar(30) NOT NULL DEFAULT 'PENDING',
    result_json jsonb,
    completed_at timestamptz,
    result_epoch bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (merchant_id, join_id, child_task_id),
    FOREIGN KEY (merchant_id, join_id) REFERENCES task_join (merchant_id, id),
    FOREIGN KEY (merchant_id, child_task_id) REFERENCES agent_task (merchant_id, id),
    CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'SKIPPED', 'EXPIRED'))
);

CREATE TABLE resume_command (
    merchant_id uuid NOT NULL,
    run_id uuid NOT NULL,
    command_key varchar(200) NOT NULL,
    intent varchar(80) NOT NULL DEFAULT 'RESUME',
    payload_json jsonb NOT NULL DEFAULT '{}'::jsonb,
    applied_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, run_id, command_key),
    FOREIGN KEY (merchant_id, run_id) REFERENCES agent_run (merchant_id, id)
);

CREATE TABLE followup_request (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL,
    run_id uuid NOT NULL,
    survey_id uuid NOT NULL,
    operation_key varchar(200) NOT NULL,
    question text NOT NULL,
    status varchar(40) NOT NULL,
    business_followup_id uuid,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, operation_key),
    FOREIGN KEY (merchant_id, survey_id, run_id) REFERENCES agent_run (merchant_id, survey_id, id),
    CHECK (status IN ('PENDING_APPROVAL', 'APPROVED', 'REJECTED', 'PUBLISHED', 'EXPIRED', 'CANCELLED'))
);
