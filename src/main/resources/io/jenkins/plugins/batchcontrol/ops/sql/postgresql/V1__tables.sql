-- Batch Control record export (D-89): the tables of version 1, docs/DESIGN-RECORD-EXPORT.md section 11.
-- ${schema} stands for the target's schema, a validated identifier ([a-z_][a-z0-9_]{0,62}) that the
-- plugin quotes. A database administrator who creates the tables by hand replaces it with the schema
-- name. Statements are separated by semicolons at the end of a line.
-- The writing role needs USAGE on the schema, SELECT on every bc_* table, INSERT on every bc_* table
-- except bc_schema_version, and UPDATE on the current tables (bc_source among them). It never needs
-- DELETE or TRUNCATE, nor UPDATE on bc_event or the history tables.

CREATE TABLE IF NOT EXISTS ${schema}.bc_schema_version (
    version integer PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_event (
    instance_id text NOT NULL,
    event_id text NOT NULL,
    stream text,
    stream_month text,
    stream_offset bigint,
    category text NOT NULL,
    entity text NOT NULL,
    entity_key text NOT NULL,
    op text NOT NULL,
    transition_from text,
    transition_to text,
    recovered boolean NOT NULL DEFAULT false,
    at timestamptz NOT NULL,
    payload jsonb NOT NULL,
    written_at timestamptz NOT NULL,
    PRIMARY KEY (instance_id, event_id)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_source (
    instance_id text PRIMARY KEY,
    root_url text,
    first_seen_at timestamptz NOT NULL,
    last_seen_at timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_run (
    instance_id text NOT NULL,
    run_id text NOT NULL,
    job_full_name text,
    build_number integer,
    cause_type text,
    result text,
    started_at timestamptz,
    duration_ms bigint,
    started_by text,
    parameters jsonb,
    aborted_by text,
    run_request_id text,
    appended_at timestamptz,
    event_id text NOT NULL,
    PRIMARY KEY (instance_id, event_id)
);

-- A job deleted and created again reuses its run ids, so run_id is indexed but not unique (e2e-24 F-2).
CREATE INDEX IF NOT EXISTS bc_run_run_id ON ${schema}.bc_run (instance_id, run_id);

CREATE TABLE IF NOT EXISTS ${schema}.bc_change (
    instance_id text NOT NULL,
    change_id text NOT NULL,
    change_type text,
    target text,
    changed_by text,
    at timestamptz,
    grant_id text,
    detail text,
    has_diff boolean NOT NULL DEFAULT false,
    diff text,
    diff_truncated boolean NOT NULL DEFAULT false,
    event_id text NOT NULL,
    PRIMARY KEY (instance_id, change_id)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_request_transition (
    instance_id text NOT NULL,
    event_id text NOT NULL,
    request_kind text NOT NULL,
    request_id text NOT NULL,
    from_status text,
    to_status text NOT NULL,
    actor text,
    at timestamptz NOT NULL,
    recovered boolean NOT NULL DEFAULT false,
    PRIMARY KEY (instance_id, event_id)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_incident_transition (
    instance_id text NOT NULL,
    incident_id text NOT NULL,
    status text NOT NULL,
    actor text,
    at timestamptz NOT NULL,
    comment text,
    PRIMARY KEY (instance_id, incident_id, at, status)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_run_request (
    instance_id text NOT NULL,
    id text NOT NULL,
    job_full_name text,
    requester text,
    reason text,
    parameters jsonb,
    approvers text[],
    status text,
    created_at timestamptz,
    decided_by text,
    decided_at timestamptz,
    decision_comment text,
    self_approved boolean,
    approver_changes jsonb,
    incident_id text,
    queued_at timestamptz,
    executed_run_id text,
    executed_at timestamptz,
    invalidation_reason text,
    last_event_id text NOT NULL,
    last_event_at timestamptz NOT NULL,
    deleted_at timestamptz,
    PRIMARY KEY (instance_id, id)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_grant_request (
    instance_id text NOT NULL,
    id text NOT NULL,
    scope_type text,
    scope_full_name text,
    item_kind text,
    actions text[],
    duration_minutes integer,
    create_name_pattern text,
    requester text,
    reason text,
    approvers text[],
    status text,
    created_at timestamptz,
    decided_by text,
    decided_at timestamptz,
    decision_comment text,
    self_approved boolean,
    approver_changes jsonb,
    last_event_id text NOT NULL,
    last_event_at timestamptz NOT NULL,
    deleted_at timestamptz,
    PRIMARY KEY (instance_id, id)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_activation_request (
    instance_id text NOT NULL,
    id text NOT NULL,
    job_full_name text,
    action text,
    requester text,
    reason text,
    approvers text[],
    status text,
    created_at timestamptz,
    decided_by text,
    decided_at timestamptz,
    decision_comment text,
    self_approved boolean,
    approver_changes jsonb,
    last_event_id text NOT NULL,
    last_event_at timestamptz NOT NULL,
    deleted_at timestamptz,
    PRIMARY KEY (instance_id, id)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_grant (
    instance_id text NOT NULL,
    id text NOT NULL,
    grant_request_id text,
    holder text,
    scope_type text,
    scope_full_name text,
    item_kind text,
    actions text[],
    create_name_pattern text,
    granted_at timestamptz,
    expires_at timestamptz,
    revoked_at timestamptz,
    revoked_by text,
    revoked_reason text,
    created_items text[],
    changed_items text[],
    last_event_id text NOT NULL,
    last_event_at timestamptz NOT NULL,
    deleted_at timestamptz,
    PRIMARY KEY (instance_id, id)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_activation_state (
    instance_id text NOT NULL,
    job_full_name text NOT NULL,
    activated boolean,
    activated_by text,
    activated_at timestamptz,
    request_id text,
    deactivated_by text,
    deactivated_at timestamptz,
    previous_key text,
    last_event_id text NOT NULL,
    last_event_at timestamptz NOT NULL,
    deleted_at timestamptz,
    PRIMARY KEY (instance_id, job_full_name)
);

CREATE TABLE IF NOT EXISTS ${schema}.bc_incident (
    instance_id text NOT NULL,
    id text NOT NULL,
    run_id text,
    job_full_name text,
    result text,
    status text,
    parameters jsonb,
    rerun_request_ids text[],
    resolved_by_run_id text,
    created_at timestamptz,
    run_started_at timestamptz,
    log_tail text,
    last_event_id text NOT NULL,
    last_event_at timestamptz NOT NULL,
    deleted_at timestamptz,
    PRIMARY KEY (instance_id, id)
);

INSERT INTO ${schema}.bc_schema_version (version) VALUES (1) ON CONFLICT (version) DO NOTHING;
