-- Batch Control record export (D-89, MySQL and MariaDB): the tables of version 1,
-- docs/DESIGN-RECORD-EXPORT.md sections 11 and 11a. The same 13 tables and columns as
-- postgresql/V1__tables.sql, with these differences:
--   * ${collation} stands for the binary NO PAD collation of the server: utf8mb4_0900_bin on MySQL,
--     utf8mb4_nopad_bin on MariaDB. A database administrator who creates the tables by hand replaces
--     it. Every text column uses it, so keys never ignore letter case or trailing spaces.
--   * timestamptz is DATETIME(6), always in UTC; jsonb and the text[] lists are JSON (a list is a
--     JSON array of strings); text is LONGTEXT, or VARCHAR where it is part of a key.
--   * A key value that may exceed the key length of InnoDB (an event id or the full name of a job
--     with a very long path) is keyed on key_sha256, the SHA-256 (lower-case hex) of its UTF-8 bytes,
--     and keeps its own column: bc_event (of event_id) and bc_activation_state (of job_full_name).
-- The tables are created in the database of the target's connection, so names are not qualified.
-- Statements are separated by semicolons. Every CREATE TABLE is IF NOT EXISTS, and the version row
-- comes last: running the script again after it completed stops at that last statement with a
-- duplicate key, which changes nothing.
-- The writing account needs SELECT on every bc_* table, INSERT on every bc_* table except
-- bc_schema_version, and UPDATE on the current tables (bc_source among them), granted per table or
-- on the database. It never needs DELETE or DROP, nor UPDATE on bc_event or the history tables.

CREATE TABLE IF NOT EXISTS `bc_schema_version` (
    `version` INT NOT NULL,
    PRIMARY KEY (`version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_event` (
    `instance_id` VARCHAR(64) NOT NULL,
    `key_sha256` CHAR(64) NOT NULL,
    `event_id` LONGTEXT NOT NULL,
    `stream` LONGTEXT,
    `stream_month` LONGTEXT,
    `stream_offset` BIGINT,
    `category` LONGTEXT NOT NULL,
    `entity` LONGTEXT NOT NULL,
    `entity_key` LONGTEXT NOT NULL,
    `op` LONGTEXT NOT NULL,
    `transition_from` LONGTEXT,
    `transition_to` LONGTEXT,
    `recovered` BOOLEAN NOT NULL DEFAULT FALSE,
    `at` DATETIME(6) NOT NULL,
    `payload` JSON NOT NULL,
    `written_at` DATETIME(6) NOT NULL,
    PRIMARY KEY (`instance_id`, `key_sha256`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_source` (
    `instance_id` VARCHAR(64) NOT NULL,
    `root_url` LONGTEXT,
    `first_seen_at` DATETIME(6) NOT NULL,
    `last_seen_at` DATETIME(6) NOT NULL,
    PRIMARY KEY (`instance_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

-- A job deleted and created again reuses its run ids, so run_id is indexed but not unique (e2e-24
-- F-2). The index covers the first 700 characters of a run id.
CREATE TABLE IF NOT EXISTS `bc_run` (
    `instance_id` VARCHAR(64) NOT NULL,
    `run_id` LONGTEXT NOT NULL,
    `job_full_name` LONGTEXT,
    `build_number` INT,
    `cause_type` LONGTEXT,
    `result` LONGTEXT,
    `started_at` DATETIME(6),
    `duration_ms` BIGINT,
    `started_by` LONGTEXT,
    `parameters` JSON,
    `aborted_by` LONGTEXT,
    `run_request_id` LONGTEXT,
    `appended_at` DATETIME(6),
    `event_id` VARCHAR(700) NOT NULL,
    PRIMARY KEY (`instance_id`, `event_id`),
    KEY `bc_run_run_id` (`instance_id`, `run_id`(700))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_change` (
    `instance_id` VARCHAR(64) NOT NULL,
    `change_id` VARCHAR(700) NOT NULL,
    `change_type` LONGTEXT,
    `target` LONGTEXT,
    `changed_by` LONGTEXT,
    `at` DATETIME(6),
    `grant_id` LONGTEXT,
    `detail` LONGTEXT,
    `has_diff` BOOLEAN NOT NULL DEFAULT FALSE,
    `diff` LONGTEXT,
    `diff_truncated` BOOLEAN NOT NULL DEFAULT FALSE,
    `event_id` LONGTEXT NOT NULL,
    PRIMARY KEY (`instance_id`, `change_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_request_transition` (
    `instance_id` VARCHAR(64) NOT NULL,
    `event_id` VARCHAR(700) NOT NULL,
    `request_kind` LONGTEXT NOT NULL,
    `request_id` LONGTEXT NOT NULL,
    `from_status` LONGTEXT,
    `to_status` LONGTEXT NOT NULL,
    `actor` LONGTEXT,
    `at` DATETIME(6) NOT NULL,
    `recovered` BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (`instance_id`, `event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_incident_transition` (
    `instance_id` VARCHAR(64) NOT NULL,
    `incident_id` VARCHAR(600) NOT NULL,
    `status` VARCHAR(64) NOT NULL,
    `actor` LONGTEXT,
    `at` DATETIME(6) NOT NULL,
    `comment` LONGTEXT,
    PRIMARY KEY (`instance_id`, `incident_id`, `at`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_run_request` (
    `instance_id` VARCHAR(64) NOT NULL,
    `id` VARCHAR(700) NOT NULL,
    `job_full_name` LONGTEXT,
    `requester` LONGTEXT,
    `reason` LONGTEXT,
    `parameters` JSON,
    `approvers` JSON,
    `status` LONGTEXT,
    `created_at` DATETIME(6),
    `decided_by` LONGTEXT,
    `decided_at` DATETIME(6),
    `decision_comment` LONGTEXT,
    `self_approved` BOOLEAN,
    `approver_changes` JSON,
    `incident_id` LONGTEXT,
    `queued_at` DATETIME(6),
    `executed_run_id` LONGTEXT,
    `executed_at` DATETIME(6),
    `invalidation_reason` LONGTEXT,
    `last_event_id` LONGTEXT NOT NULL,
    `last_event_at` DATETIME(6) NOT NULL,
    `deleted_at` DATETIME(6),
    PRIMARY KEY (`instance_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_grant_request` (
    `instance_id` VARCHAR(64) NOT NULL,
    `id` VARCHAR(700) NOT NULL,
    `scope_type` LONGTEXT,
    `scope_full_name` LONGTEXT,
    `item_kind` LONGTEXT,
    `actions` JSON,
    `duration_minutes` INT,
    `create_name_pattern` LONGTEXT,
    `requester` LONGTEXT,
    `reason` LONGTEXT,
    `approvers` JSON,
    `status` LONGTEXT,
    `created_at` DATETIME(6),
    `decided_by` LONGTEXT,
    `decided_at` DATETIME(6),
    `decision_comment` LONGTEXT,
    `self_approved` BOOLEAN,
    `approver_changes` JSON,
    `last_event_id` LONGTEXT NOT NULL,
    `last_event_at` DATETIME(6) NOT NULL,
    `deleted_at` DATETIME(6),
    PRIMARY KEY (`instance_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_activation_request` (
    `instance_id` VARCHAR(64) NOT NULL,
    `id` VARCHAR(700) NOT NULL,
    `job_full_name` LONGTEXT,
    `action` LONGTEXT,
    `requester` LONGTEXT,
    `reason` LONGTEXT,
    `approvers` JSON,
    `status` LONGTEXT,
    `created_at` DATETIME(6),
    `decided_by` LONGTEXT,
    `decided_at` DATETIME(6),
    `decision_comment` LONGTEXT,
    `self_approved` BOOLEAN,
    `approver_changes` JSON,
    `last_event_id` LONGTEXT NOT NULL,
    `last_event_at` DATETIME(6) NOT NULL,
    `deleted_at` DATETIME(6),
    PRIMARY KEY (`instance_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_grant` (
    `instance_id` VARCHAR(64) NOT NULL,
    `id` VARCHAR(700) NOT NULL,
    `grant_request_id` LONGTEXT,
    `holder` LONGTEXT,
    `scope_type` LONGTEXT,
    `scope_full_name` LONGTEXT,
    `item_kind` LONGTEXT,
    `actions` JSON,
    `create_name_pattern` LONGTEXT,
    `granted_at` DATETIME(6),
    `expires_at` DATETIME(6),
    `revoked_at` DATETIME(6),
    `revoked_by` LONGTEXT,
    `revoked_reason` LONGTEXT,
    `created_items` JSON,
    `changed_items` JSON,
    `last_event_id` LONGTEXT NOT NULL,
    `last_event_at` DATETIME(6) NOT NULL,
    `deleted_at` DATETIME(6),
    PRIMARY KEY (`instance_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_activation_state` (
    `instance_id` VARCHAR(64) NOT NULL,
    `key_sha256` CHAR(64) NOT NULL,
    `job_full_name` LONGTEXT NOT NULL,
    `activated` BOOLEAN,
    `activated_by` LONGTEXT,
    `activated_at` DATETIME(6),
    `request_id` LONGTEXT,
    `deactivated_by` LONGTEXT,
    `deactivated_at` DATETIME(6),
    `previous_key` LONGTEXT,
    `last_event_id` LONGTEXT NOT NULL,
    `last_event_at` DATETIME(6) NOT NULL,
    `deleted_at` DATETIME(6),
    PRIMARY KEY (`instance_id`, `key_sha256`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

CREATE TABLE IF NOT EXISTS `bc_incident` (
    `instance_id` VARCHAR(64) NOT NULL,
    `id` VARCHAR(700) NOT NULL,
    `run_id` LONGTEXT,
    `job_full_name` LONGTEXT,
    `result` LONGTEXT,
    `status` LONGTEXT,
    `parameters` JSON,
    `rerun_request_ids` JSON,
    `resolved_by_run_id` LONGTEXT,
    `created_at` DATETIME(6),
    `run_started_at` DATETIME(6),
    `log_tail` LONGTEXT,
    `last_event_id` LONGTEXT NOT NULL,
    `last_event_at` DATETIME(6) NOT NULL,
    `deleted_at` DATETIME(6),
    PRIMARY KEY (`instance_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=${collation} ROW_FORMAT=DYNAMIC;

INSERT INTO `bc_schema_version` (`version`) VALUES (1);
