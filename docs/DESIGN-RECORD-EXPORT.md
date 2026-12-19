# Design: exporting records to an external store

Status: **adopted as D-89 (2026-12-19).** It is drafted from the owner's
answers of 2026-12-18 and 2026-12-19 (section 3). Section 14 is the decision and
SPEC text as recorded. The decision number D-89 assumes that #210
records D-88 first. Code waits for #210, because it reuses #210's HTTP delivery.

## 1. What was asked

> How about an option that also saves the records to a database?

The owner then described it as "a kind of CDC": every change the plugin stores
also becomes an event that leaves Jenkins and lands in a store the owner
controls.

## 2. What exists, and the gap

**Storage.** D-11 keeps everything as files in `$JENKINS_HOME/batch-control/`,
split by month, behind the `Store` interface "so a database implementation can
be added later". D-44 made every caller use `Store.get()`, which is the one line
that names `FileStore`.

**Two kinds of data.** They need different capture.

| Kind | What | On disk | CDC view |
|---|---|---|---|
| Append-only records | run records, change records | `runs/YYYY-MM.jsonl`, `changes/YYYY-MM.jsonl` (+ `changes/diff/<id>.patch`) | The log already exists. A reader that keeps a byte offset per file is log-based CDC. |
| Mutable entities | run, grant and activation requests; grants; activation states; incidents | `<id>.xml`, rewritten whole on every change | There is no log. A change has to be written to an outbox when it happens. |

**Request decisions are not change records.** None of the 19 `ChangeType`
values is an approval, a rejection, an expiry or an execution. Those facts live
only in the request file (`status`, `decidedBy`, `decidedAt`,
`approverChanges`). A copy of the two JSONL streams alone would not say who
approved what.

**What already leaves Jenkins:**

- CSV exports: pulled on demand by a `BatchControl/ViewHistory` holder.
- D-88 notifications: pushed, request events only. They are lossy by design: a
  bounded in-memory queue, at most two retries, and a retry only when nothing
  was sent (R3).

**The gap:** nothing keeps a continuous, lossless copy outside
`$JENKINS_HOME`. SPEC item 14 names external integration (a REST API, Audit
Log events) on the roadmap, but not this.

## 3. The decisions that shape it

The owner's answers (AskUserQuestion, four rounds, and three follow-ups):

| Question | Answer |
|---|---|
| Purpose | An external audit copy that an administrator cannot rewrite by editing files, and retention longer than Jenkins keeps. Not analytics, not multi-controller aggregation. |
| Data | All four categories can be exported: run records, change records, request state changes, and the other entities. Each target chooses which ones it receives. |
| Sink | A webhook first. A JDBC target is not part of this proposal. |
| Loss | None. Delivery is at-least-once and receivers deduplicate. |
| Capture point | The `Store` boundary, not service-layer events. |
| Event shape | The entity after the change, plus the status transition (for example `PENDING→APPROVED`). |
| First connection | Everything still retained is sent, and an administrator can resend a period later. |
| Start point of a new target | Added after the owner asked whether past records can be left out, and confirmed on 2026-12-19. Chosen when the target is created: everything retained (the default), from a month, or from now. Open entities are always sent (section 9). |
| Retention deletes | Not exported. The existing `RETENTION` change record tells the receiver. |
| Relation to D-88 | A separate "record export" target. Only the HTTP code is shared. |
| Receiver down, retention due | Retention waits for unsent records and Manage Jenkins shows a warning. |
| Config diffs | Chosen per target, off by default. |
| Order of work | This design and the decision proposal now; code after #210 is merged. |
| Signing secret | Required. |
| A category added to an existing target | Sent from then on. Resend fills the past. |
| A receiver gone for good | No "skip to now" action. Removing the target releases its retention hold. |
| URL scheme | `https` only. `http` is accepted only for a loopback address. |
| Recording a resend | `CONFIG_CHANGE`, naming the target and the month. |
| Order across streams | Exact within a stream, best effort across streams (merged by `at`). |
| A lost cursor | Sends again from the oldest retained month, never applies the start point again, and warns. |
| A reused position | The `eventId` includes a hash of the line, so a different line is never taken for a duplicate. |
| Retry now | An administrator can send a failing target's pending batch without waiting for the backoff. |
| Receiving tables | Fixed by the plugin project, as Spring Batch fixes its job repository tables: a versioned DDL, the rules from events to rows, and an official receiver (section 11). PostgreSQL first. |

**Fixed without asking:**

- Export never blocks, slows or fails a store write or the queue gate, beyond the
  one outbox append described in section 5.
- Exported text is the masked text the plugin already shows (D-72).
  `*.values.xml` and configuration snapshots are never exported.
- Only `Overall/Administer` configures targets.
- With no target, nothing is written and nothing is sent.
- Every request carries the Jenkins instance id.

## 4. Model

```
 Store write ──▶ runs/*.jsonl ────────┐
             ──▶ changes/*.jsonl ─────┼──▶ per-target sender ──POST (signed)──▶ receiver ──▶ DB
             ──▶ export/outbox/*.jsonl┘    (one cursor per stream;              (commits, then 2xx)
                  (entities only)          advances only on 2xx)
```

- **Streams.** There are three:
  - `runs` and `changes` are the existing JSONL files.
  - `entities` is a new outbox journal, `export/outbox/YYYY-MM.jsonl`, written
    only while at least one target exists.
- **Cursor.** Each target keeps one cursor per stream: the month and the byte
  offset of the next unread line. It is stored in
  `export/targets/<encoded name>.xml`, atomically, after each acknowledged
  batch, with the hash of the last acknowledged line of each stream. A crash
  after the acknowledgement but before the write resends that batch, and the
  receiver drops the duplicates. A lost or mismatched cursor is section 9.
- **Stable positions.** A line never moves. The files are append-only, and only whole
  months are ever deleted, so `(stream, month, offset)` names a line for good.
  A position is reused only when a file is replaced from outside, for example
  by restoring a backup of `$JENKINS_HOME`. The hash in the `eventId` (section
  6) keeps a different line at a reused position from passing for a duplicate.

## 5. Capture at the `Store` boundary

**One decorator.** `Store.get()` returns an `ExportingStore` that wraps
`FileStore`. Every `Store` method is classified in one table, as exported
(stream or outbox) or as never exported (`*.values.xml`, config snapshots, the
activation schema marker, case-matching helpers, reads). A test lists the
methods of `Store` by reflection and fails on one that is not in the table, so a
new write method cannot bypass export.

**Append-only streams** need nothing on the write path. The sender reads the
files, and only lines that end with a line break count as complete.

**Entities.** After the delegate's save has returned, so the file is already in
place, the decorator appends one line to the outbox under the same file-stripe
lock. The line holds:

- the entity and its key;
- `op`;
- the transition, from the last exported status to the new one;
- the time;
- the masked after-image, and a hash of it.

The last exported status and hash of each entity are kept in memory, rebuilt at
startup from the outbox, so the decorator does not read the old file before
saving. The append is forced to disk like the JSONL appends (#34).

**An outbox failure never fails the save.** If the append fails, the save still
succeeds. The entity key is queued for reconciliation, a warning is logged, and
the target status shows it.

**Crash window.** A crash between the entity file move and the outbox append
loses that one event. Reconciliation closes it:

1. It runs at startup, and after an append failure.
2. It looks at the entities whose files changed after the last outbox line.
3. It compares the hash of each one's masked after-image with the in-memory
   map.
4. On a difference, it appends an event with `recovered: true` and the
   transition from the last exported status.

Only one intermediate state can be missed: an entity that changed twice inside
a single crash window, which is one write. LIMITATIONS states it.

**Deletions that are domain changes** are exported:

- the activation state of a deleted job is `op: DELETE`;
- a rename or move is a `DELETE` of the old key and an `UPSERT` of the new one,
  with `previousKey`.

Deletions by retention are not exported (section 10).

## 6. Events

**Request body:**

```json
{
  "schema": 1,
  "source": { "instanceId": "<legacy instance id>", "rootUrl": "https://jenkins.example.com/" },
  "target": "audit-copy",
  "events": [
    { "eventId": "runs/2026-12/000000048211-3f9a1c2e", "category": "RUN", "entity": "runRecord",
      "key": "etl/nightly#42", "op": "APPEND", "at": "2026-12-19T01:02:03Z",
      "data": { "...": "the run record, parameters masked" } },
    { "eventId": "entities/2026-12/000000009120-7b02d4e1", "category": "REQUEST", "entity": "runRequest",
      "key": "20261219-010000-ab12cd", "op": "UPSERT",
      "transition": { "from": "PENDING", "to": "APPROVED" },
      "at": "2026-12-19T01:00:41Z", "data": { "...": "the request after the change" } }
  ]
}
```

**Fields:**

- `eventId` is stable across resends:
  - `<stream>/<YYYY-MM>/<offset>-<hash>` for stream and outbox lines. The
    offset is zero-padded to 12 digits. The hash is the first 8 hex digits of
    the SHA-256 of the line. The same line always gets the same id, and a
    different line at a reused position gets another.
  - `snapshot/<entity>/<key>/<hash>` for snapshot events (section 9).

  A receiver keys on `(source.instanceId, eventId)`.
- `category` is what a target selects: `RUN`, `CHANGE`, `REQUEST` (run, grant
  and activation requests) or `ENTITY` (grants, activation states, incidents).
- `op` is one of:
  - `APPEND`: a stream record;
  - `UPSERT`: an entity after a change;
  - `DELETE`: an entity removed by a domain change;
  - `SNAPSHOT`: the current state, sent by a backfill or a resend.
- `transition` is set for entities with a status, and `null` otherwise.
- `recovered` is present and `true` only on events made by reconciliation.
- `position` is `{ "stream": "entities", "month": "2026-12", "offset": 9120 }`
  for stream and outbox events, and `null` for snapshots. With `at` it gives
  the total order that the tables need (section 11). A snapshot's `at` is the
  time the entity was read.

**Masking.** `data` uses the textual forms that the plugin already shows:

- run records and incidents with masked parameters;
- requests with the masked `parameters` map (D-72), never the typed values.

**Diffs and console tails** are off by default and enabled per target with
"Include diffs and console tails":

- **Off:** a change record carries `hasDiff: true` and no diff, and an incident
  carries no `logTail`.
- **On:** the same masked diff and log tail the History screens show.

Their masking is best effort (LIMITATIONS 15, and a new item for diffs). That is
why turning them on is the administrator's choice.

**Size.** An event above 1 MiB has its diff cut and `diffTruncated: true` set.
Nothing else in an event can grow that large.

## 7. Delivery

- **Thread.** Each target has one thread, separate from the D-88 channel
  threads. It reads the three streams from their cursors and merges them by
  `at`. Order within a stream is exact. Order across streams is best effort,
  and LIMITATIONS says so. An exact global order would need one sequence
  number across all writes.
- **Batch.** At most 100 events or a 1 MiB body.
- **HTTP.** D-88's poster is reused:
  - the Jenkins proxy, no redirects, the same timeouts;
  - `X-Batch-Control-Event: export`, `X-Batch-Control-Delivery: <uuid>`;
  - `X-Batch-Control-Timestamp` and `X-Batch-Control-Signature: sha256=<HMAC-SHA256(secret, timestamp + "." + body)>`.
- **Acknowledgement.** Any 2xx means that every event in the batch is stored.
  The cursors move past the batch and are saved.
- **Retry.** Anything else (connection error, timeout, 3xx, 4xx, 5xx) sends the
  same batch again after a backoff of 2 s, 10 s, 1 min, then every 5 min,
  without limit. A 429 honours `Retry-After`, up to that cap. Retry now
  (section 8) cuts the wait short.
  - Unlike D-88 (R3), a retry may deliver a batch twice. That is the
    at-least-once contract.
- **Warning.** Manage Jenkins warns, naming the target, when:
  - three batches in a row have failed;
  - the oldest unsent event is older than one hour;
  - retention is held for the target (section 10).
- **Shutdown and start.** The thread stops, and the cursors reflect the last
  acknowledgement. Sending resumes at startup.
- **Isolation.** The sender reads files without taking store locks, as the
  History readers do. A dead receiver costs the store and the queue gate
  nothing.

## 8. Configuration

**Location:** an entry, "Record export", in the "Incidents and retention" group
of the Batch Control configuration, apart from the notification channels. The
configuration keeps its five groups (#18, owner decision 2026-10-15). Targets
are a list of blocks, one per target, like the D-88 channels.

**A target has:**

- **Name:** unique, ASCII. It names the cursor file.
- **URL:** a Secret text credential, as in D-88. It must be `https`; `http` is
  accepted only for a loopback address. The events carry requesters, approvers
  and parameters, so they are not sent in the clear.
- **Signing secret:** a Secret text credential, **required**, unlike D-88. The
  copy is only an audit record if the receiver can tell that a request came from
  this Jenkins.
- **Categories:** runs, changes, requests, other entities. All are on by
  default.
- **Include diffs and console tails:** off by default.
- **Start point:** everything retained (the default), from a month, or from now.
  It is set only when the target is created (section 9).
- **Enabled:** a paused target keeps its cursor and keeps holding retention.

**Permissions.** `Overall/Administer` adds, changes, removes and resends. A
`BatchControl/Manage` holder sees the list read-only, as in D-88.

**Status.** A saved target's block starts with one status line:

- **Delivering:** the last successful delivery, nothing unsent.
- **Sending past records:** a backfill or resend in progress, with the month
  reached and the snapshot count.
- **Not delivered:** since when, how many batches in a row, the last failure
  (an HTTP status or a fixed failure kind), the age of the oldest unsent event,
  and the months it holds from retention.
- **Paused:** with the months it holds, if any.

A new block says that nothing is sent until the configuration is saved. The
status never shows the URL or a secret. Below "Retention period", a line names
the months retention keeps and the targets that hold them.

**Actions in a target's block** (all POST, `Overall/Administer`, crumb):

- **Send test batch:** signs and sends a batch with no events, with
  `X-Batch-Control-Event: export-test`, using the credentials chosen in the
  block, saved or not. It shows only the HTTP status or a fixed failure kind, as
  D-88's test button does. The official receiver answers 2xx and stores nothing.
- **Retry now:** shown while the target is not delivering. It sends the
  pending batch at once instead of waiting for the backoff. It changes nothing
  else and is not recorded.
- **Resend…:** a dialog that offers the retained months (section 9). It acts on
  the saved target, so a block not saved yet has none.

**Removing a target** that has unsent events or holds retention asks first,
naming the months whose hold is released and saying that unsent events will not
be sent.

**Recording.** Configuration round-trips through JCasC. A save that changes a
target writes `CONFIG_CHANGE` (D-52) with field names only.

**Changing an existing target:**

- Changing the URL, the secret or the categories keeps the cursors.
- A newly selected category starts at the target's current position. Resend
  fills the past.

## 9. Backfill and resend

**A new target** starts at its start point, chosen when it is created:

| Start point | `runs` and `changes` cursors | Snapshot pass sends |
|---|---|---|
| Everything retained (default) | the beginning of the oldest retained month | every stored entity |
| From month M | the beginning of M, or of the oldest retained month if that is later | open entities, and closed entities whose last activity is in M or later |
| From now | the current end of each file | open entities |

- **Open entities are always sent.** Open means a pending request, a grant that
  has not ended, any activation state, or an open incident. Without them the
  receiver would not know about a pending request or an active grant until it
  next changed. "Last activity" is the time retention already uses: a request's
  last activity, a grant's end.
- **Entities:** the snapshot pass sends a `SNAPSHOT` event for each entity in
  the table. The outbox cursor starts where the outbox stood when the target
  was created, so changes made during the pass follow it.
- **Recording.** The `CONFIG_CHANGE` that records the new target names its
  start point.
- **Fixed afterwards.** The start point cannot be changed later. Moving it back
  is a resend (below). Moving it forward would be the "skip to now" action that
  section 10 rejects.
- **Applied once.** The start point is applied by the save that adds the target,
  from the screen or from JCasC, and that save writes the first cursor. A save
  that keeps an existing target, a JCasC apply at startup among them, never
  applies it again.
- **History before the target existed:** older transitions are not replayed one
  by one, because no outbox existed then. The snapshot carries what each entity
  keeps about itself: `createdAt`, `decidedAt`, `decidedBy`, `approverChanges`,
  and incident transitions.

**A lost cursor.** A configured target whose cursor is missing or unreadable at
any other time has lost its position. It is never treated as new, because its
start point (for example "from now") could then skip records it has not sent.

1. Its cursors go to the beginning of the oldest retained month, and a snapshot
   pass runs, as for a resend from that month.
2. Manage Jenkins warns, naming the target and the month it sends from again,
   and the plugin logs it. No change record is written, since no one changed
   the configuration.
3. The receiver drops what it already has.

A cursor that no longer matches its file is handled the same way, for that
stream only, from the beginning of the cursor's month: the file is shorter than
the offset, or the line before the offset has another hash. That happens when
`$JENKINS_HOME` is restored from a backup.

**Resend from month M** (POST, `Overall/Administer`, crumb):

1. It rewinds every cursor of the target to M, or to the oldest retained month
   if that is later.
2. It runs a snapshot pass.
3. It is recorded as a `CONFIG_CHANGE` naming the target and M. No new
   `ChangeType` is added.

The receiver drops what it already has.

## 10. Retention

- **Months.** `RetentionPeriodicWork` skips a month while any target's `runs`,
  `changes` or outbox cursor is still at or before it. A skipped month gets no
  `RETENTION` record, and Manage Jenkins says which target holds it. A target
  never holds a month before its start point. A target that lost its cursor
  holds from the oldest retained month until it catches up.
- **Closed entities.** `deleteClosedEntitiesBefore` skips an entity whose last
  outbox line is beyond some target's cursor, that is, not yet exported.
- **The outbox's own months** are deleted once every target has passed them and
  they are older than the retention period.
- **Releasing a hold.** Removing a target releases its hold at the next
  retention run. Pausing it does not.
- **What the receiver sees.** Deletes by retention are not exported. The
  `RETENTION` change record (a `CHANGE` event) names the month that went.
- **Disk.** Growth is bounded by how long the receiver stays down, and the
  warning is the control. There is no "skip to now" action: an administrator who
  accepts a gap removes the target, and reconnects later as a new target with a
  backfill.

## 11. The tables and the official receiver

The tables are part of the contract, as Spring Batch fixes the tables of its job
repository. The plugin project ships the DDL, the rules that turn events into
rows, and a receiver that applies them. Other receivers (a Logstash or Vector
HTTP input, a cloud function) still work as long as 2xx means "stored", but the
tables below mean the same thing wherever they exist.

**What is fixed:**

- **DDL.** PostgreSQL first, in `receiver/sql/schema-postgresql.sql`. Another
  database gets its own script later, with the same tables and columns.
- **Version.** `bc_schema_version` holds the table version, starting at 1. Each
  change ships a migration script. Within event `schema` 1 a change only adds
  (a table, or a nullable column). The receiver refuses to start against a
  version it does not know.
- **Names.** Every table starts with `bc_`, and every column is the snake-case
  name of the exported field. Every table has `instance_id`, so one database
  can hold several controllers.

**Tables:**

| Table | Kind | One row per | Key |
|---|---|---|---|
| `bc_event` | raw, insert only | event received | `(instance_id, event_id)` |
| `bc_source` | current | controller | `instance_id` |
| `bc_run` | history | run record | `(instance_id, run_id)` |
| `bc_change` | history | change record | `(instance_id, change_id)` |
| `bc_request_transition` | history | request status change | `(instance_id, event_id)` |
| `bc_incident_transition` | history | incident status change | `(instance_id, incident_id, at, status)` |
| `bc_run_request` | current | run request | `(instance_id, id)` |
| `bc_grant_request` | current | grant request | `(instance_id, id)` |
| `bc_activation_request` | current | activation request | `(instance_id, id)` |
| `bc_grant` | current | grant | `(instance_id, id)` |
| `bc_activation_state` | current | job | `(instance_id, job_full_name)` |
| `bc_incident` | current | incident | `(instance_id, id)` |
| `bc_schema_version` | meta | applied version | `version` |

**Columns** (besides `instance_id`):

| Table | Columns |
|---|---|
| `bc_event` | `event_id`, `stream`, `stream_month`, `stream_offset`, `category`, `entity`, `entity_key`, `op`, `transition_from`, `transition_to`, `recovered`, `at`, `payload jsonb`, `received_at` |
| `bc_source` | `root_url`, `first_seen_at`, `last_seen_at` |
| `bc_run` | `run_id`, `job_full_name`, `build_number`, `cause_type`, `result`, `started_at`, `duration_ms`, `started_by`, `parameters jsonb`, `aborted_by`, `run_request_id`, `appended_at`, `event_id` |
| `bc_change` | `change_id`, `change_type`, `target`, `changed_by`, `at`, `grant_id`, `detail`, `has_diff`, `diff` (only if the target sends diffs), `diff_truncated`, `event_id` |
| `bc_request_transition` | `event_id`, `request_kind` (`RUN`, `GRANT`, `ACTIVATION`), `request_id`, `from_status`, `to_status`, `actor`, `at`, `recovered` |
| `bc_incident_transition` | `incident_id`, `status`, `actor`, `at`, `comment` |
| `bc_run_request` | `id`, `job_full_name`, `requester`, `reason`, `parameters jsonb`, `approvers text[]`, `status`, `created_at`, `decided_by`, `decided_at`, `decision_comment`, `self_approved`, `approver_changes jsonb`, `incident_id`, `queued_at`, `executed_run_id`, `executed_at`, `invalidation_reason` |
| `bc_grant_request` | `id`, `scope_type`, `scope_full_name`, `item_kind`, `actions text[]`, `duration_minutes`, `create_name_pattern`, `requester`, `reason`, `approvers text[]`, `status`, `created_at`, `decided_by`, `decided_at`, `decision_comment`, `self_approved`, `approver_changes jsonb` |
| `bc_activation_request` | `id`, `job_full_name`, `action`, `requester`, `reason`, `approvers text[]`, `status`, `created_at`, `decided_by`, `decided_at`, `decision_comment`, `self_approved`, `approver_changes jsonb` |
| `bc_grant` | `id`, `grant_request_id`, `holder`, `scope_type`, `scope_full_name`, `item_kind`, `actions text[]`, `create_name_pattern`, `granted_at`, `expires_at`, `revoked_at`, `revoked_by`, `revoked_reason`, `created_items text[]`, `changed_items text[]` |
| `bc_activation_state` | `job_full_name`, `activated`, `activated_by`, `activated_at`, `request_id`, `deactivated_by`, `deactivated_at`, `previous_key` |
| `bc_incident` | `id`, `run_id`, `job_full_name`, `result`, `status`, `parameters jsonb`, `rerun_request_ids text[]`, `resolved_by_run_id`, `created_at`, `run_started_at`, `log_tail` (only if the target sends console tails) |

Every current table also has `last_event_id`, `last_event_at` and `deleted_at`.
Times are `timestamptz`. Parameters are the masked text the plugin shows.

**Exported and internal fields.** Fields the plugin keeps for its own
bookkeeping, such as `expiringNotified`, the expiry base and the item identity,
are not exported. The code keeps one table of every model field, as exported
(with its column) or internal, and a test fails on a field in neither, as for
the `Store` methods (section 5).

**Mapping rules.** The receiver applies them in the same transaction as the
`bc_event` insert:

1. A duplicate `(instance_id, event_id)` changes nothing.
2. `APPEND` inserts a `bc_run` or `bc_change` row.
3. `UPSERT` and `SNAPSHOT` write the current row only when the event is newer
   than the row's last event: a later `at`, then a later stream position.
   - A request event with a transition also inserts a `bc_request_transition`
     row. `actor` is the user the request records for that change (the
     requester on creation, `decidedBy` on a decision), and null when it
     records none, as for an expiry.
   - An incident event inserts the transitions that `bc_incident_transition`
     does not have yet.
4. `DELETE` sets `deleted_at` and keeps the row. A rename or move also writes
   the new key, with `previous_key`.
5. Nothing is ever deleted. Retention in Jenkins shows up only as a `RETENTION`
   row in `bc_change`.

Because of rule 3, replaying the same events, in any batch order and with
duplicates, leaves the same rows.

**Privileges.** The receiver's role has `INSERT` on `bc_event` and the history
tables, and `INSERT` and `UPDATE` on the current tables. No role used by the
receiver has `DELETE`. A reviewer who doubts a current row reads the `bc_event`
rows behind it.

**The official receiver** is a small Java program in this repository
(`receiver/`), not part of the `.hpi`. For each request it:

1. verifies the signature, and refuses a timestamp more than five minutes old;
2. applies the batch in one transaction, by the mapping rules;
3. answers 2xx only after the commit, and anything else otherwise, so Jenkins
   retries.

It checks `bc_schema_version` at startup. The e2e unit runs it against a
PostgreSQL container, so what is shipped is what is tested.

**Later: a JDBC target.** With the tables fixed, a JDBC target (section 13)
would write the same tables from Jenkins directly, as Spring Batch's job
repository does.

## 12. Points for the security review

- **Credentials.** The URL and the signing secret are credentials. They are
  never logged, recorded or shown (as in D-88).
- **Who sees the data.** What a `ViewHistory` holder can see leaves Jenkins
  permissions entirely. Only `Overall/Administer` can set that up. Diffs and
  console tails, whose masking is best effort, are opt-in.
- **SSRF.** The configuration is administrator-only, redirects are never
  followed, and the Jenkins proxy is used, as in D-88.
- **Transport.** Only `https` URLs are accepted, except for a loopback address,
  and every request is signed.
- **Resend** is a POST with `Overall/Administer` and a crumb.
- **Disk.** A retention hold can grow the disk. The warning names the target.
- **Store behaviour is unchanged.** The decorator never makes a save fail, roll
  back or wait on the network. The only addition to an entity save is one forced
  append, and only while a target exists.

## 13. Rejected alternatives

- **A database as the primary store** (D-11's second phase). The queue gate
  reads the store on every submission, so a database outage would either stop
  every batch or open the gate. Every `Store` method would have to be
  re-implemented with identical semantics.
- **A JDBC target now.** Jenkins would hold database credentials, and each
  database family needs a driver plugin. It is deferred: the same streams,
  outbox and cursors, and the same tables, can feed a JDBC target later.
- **Tables left to each receiver** (one raw event table as a mere example).
  Every installation would answer "who approved this" with different SQL, and
  nothing would test it. The owner chose fixed tables.
- **The D-88 channels.** They are lossy on purpose (bounded queue, R3).
- **A log shipper tailing the JSONL files** (no code). It would make the
  internal file format a public contract, and it misses request decisions.
- **Service-layer domain events.** The names would be richer, but every new
  state path would have to remember to emit them. The `Store` boundary is
  enforced by a test.
- **Transitions without the after-image.** A receiver could not rebuild state
  after a gap.
- **Exporting retention deletes.** That contradicts the long-retention purpose.

## 14. Decision and SPEC text

**D-89 | Records can be exported to an external receiver without loss (owner
decision, 2026-12-19)** |

- **Targets.** An administrator can add record export targets, separate from the
  D-88 notification channels. Each target has:
  - an `https` URL (`http` only for a loopback address) and a required signing
    secret, both credentials;
  - the categories it receives (run records, change records, request state
    changes, other entities);
  - whether diffs and console tails are included (off by default).
- **Capture.** Every store write is captured at the `Store` boundary:
  - append-only records through their own files;
  - entities through an outbox appended after each save, reconciled at startup.
- **Delivery.** Events go out in signed batches. A batch counts as delivered only
  on a 2xx, and it is retried without limit otherwise, so delivery is
  at-least-once with stable event ids. An event id includes a hash of the
  record, so a reused position never makes a new record pass for a duplicate.
  An administrator can retry at once.
- **Lost position.** A target whose cursor is lost or no longer matches its
  files sends again from the oldest retained month. It never skips.
- **Backfill.** A new target receives everything retained by default. The
  administrator can instead start it from a month or from now when creating it;
  open entities are sent either way. An administrator can resend from a month
  later.
- **Retention.** Retention does not delete what a target has not received yet,
  and does not export its own deletes.
- **Tables.** The plugin project fixes the receiving tables: a versioned
  PostgreSQL DDL, the rules that turn events into rows, and an official
  receiver that applies them.
- **No change by default.** With no target, nothing changes.

Rejected: section 13.

**SPEC item 14, new acceptance criteria:**

- **Completeness:**
  - With a target configured, every run record and change record, and every
    change of a run, grant or activation request, grant, activation state or
    incident, reaches the receiver as an event with a stable `eventId`. This
    holds across restarts and receiver outages.
  - Request decisions carry the status transition.
- **Nothing when off:** with no target, no outbox is written and no connection
  is made.
- **Start point:**
  - A new target receives every retained record by default.
  - With a later start point, it receives no record appended before that
    point, and still receives the current state of every open entity.
- **Delivery:**
  - A receiver that answers anything but 2xx gets the same events again.
  - A receiver that is down never delays or fails a store write or a queue
    decision.
- **Content:**
  - No exported event contains a typed parameter value, a configuration
    snapshot or an unmasked sensitive value.
  - A diff or console tail is exported only when the target enables it.
- **Retention:** retention does not delete a month or a closed entity that a
  target has not acknowledged, and Manage Jenkins names the target that holds
  it.
- **Administration:**
  - Only `Overall/Administer` adds, changes, removes, tests, retries or
    resends a target.
  - A target without a signing secret, or with a URL that is neither `https`
    nor `http` to a loopback address, is refused.
  - The URL and secrets never appear in logs, records or screens.
- **Lost position:**
  - A configured target whose cursor is missing or no longer matches its files
    sends again from the oldest retained month, skips nothing, holds retention
    meanwhile, and Manage Jenkins says so.
  - A different record at a position used before gets a different `eventId`.
- **Tables:** the official receiver, given the same events again, in any batch
  order and with duplicates, leaves the same rows in the tables of section 11.

## 15. Work plan, once adopted

The code starts after #210 is merged.

1. **test-author:** matrix rows and red tests. They use a loopback receiver and
   cover:
   - restart through `JenkinsSessionRule`;
   - the `Store` method table by reflection;
   - the crash window, by failing the outbox append;
   - the retention hold;
   - masking, and the diff option;
   - the three start points;
   - no target means no files;
   - queue gate timing with a dead receiver.
2. **core-dev:**
   - `ExportingStore`, the outbox and reconciliation;
   - the target model and JCasC;
   - the sender on D-88's HTTP code;
   - the retention hold and the monitor.
3. **ui-dev:** the Record export entry and its blocks, the status line, the
   Send test batch and Resend actions, the resend dialog, the remove
   confirmation, the retention line, the two monitor messages, the read-only
   table for `BatchControl/Manage`, and the help.
4. **The receiver and the DDL** (`receiver/**`, a path with no owner yet:
   `Request: CLAUDE.md` path table). The DDL, the migration rule, the official
   receiver and its tests.
5. **release-manager:** a USER-GUIDE section with the receiver and the tables,
   and LIMITATIONS items (crash window, cross-stream order, best-effort diff
   masking, disk growth while held, a lost cursor sending again from the
   oldest retained month).
6. **e2e-tester:** a new unit, `e2e/compose.export.yml`: Jenkins, the official
   receiver and PostgreSQL. It checks the rows with SQL:
   - an approval gives a `bc_request_transition` row with its actor;
   - a receiver stopped and started again loses nothing and duplicates
     nothing;
   - Jenkins killed while sending loses nothing;
   - a wrong signing secret is refused and retried;
   - each start point, and the diff option.
7. **security-reviewer and spec-guardian.**

## 16. Open points

None. The fourth round (section 3) settled the six points the first draft
left open: the signing secret, a category added later, a "skip to now"
action, the URL scheme, how a resend is recorded, and the order across
streams. The start point of a new target (section 9) and fixed receiving
tables (section 11), and the lost cursor, the hash in the event id and Retry
now (sections 6, 8 and 9) were decided after it.
