# Design: exporting records to an external store

Status: **adopted as D-89 (2026-12-19).** It is drafted from the owner's
answers of 2026-12-18 and 2026-12-19 (section 3). Section 14 is the decision and
SPEC text as recorded. The owner put the code after #210 (D-88), which was merged
on 2026-12-19; the webhook kind reuses its HTTP delivery.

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
approved what. That is why request changes are exported as their own category.

**What already leaves Jenkins:**

- CSV exports: pulled on demand by a `BatchControl/ViewHistory` holder.
- D-88 notifications: pushed, request events only. They are lossy by design: a
  bounded in-memory queue, at most two retries, and a retry only when nothing
  was sent (R3).

**The gap:** nothing keeps a continuous, lossless copy outside
`$JENKINS_HOME`. SPEC item 14 names external integration (a REST API, Audit
Log events) on the roadmap, but not this.

**Prior art in Jenkins plugins:**

- Pipeline Maven Integration writes to a database directly. It owns its tables
  and their migrations, and takes the driver from a separate plugin (MySQL or
  PostgreSQL). This design follows it.
- The Notification and Statistics Gatherer plugins post JSON to a URL and leave
  the receiving side to the user. The webhook kind below is that pattern.
- No plugin was found that ships its own receiving server.

## 3. The decisions that shape it

The owner's answers (AskUserQuestion, four rounds, and follow-ups):

| Question | Answer |
|---|---|
| Purpose | An external audit copy that an administrator cannot rewrite by editing files, and retention longer than Jenkins keeps. Not analytics, not multi-controller aggregation. |
| Data | All four categories can be exported: run records, change records, request state changes, and the other entities. Each target chooses which ones it receives. |
| Sink | **A PostgreSQL database, written by Jenkins directly** (changed on 2026-12-19 from "a webhook first", after the owner asked how the receiver would be provided). A generic webhook stays as a second kind of target for other sinks. |
| Loss | None. Delivery is at-least-once, and the tables ignore duplicates. |
| Capture point | The `Store` boundary, not service-layer events. |
| Event shape | The entity after the change, plus the status transition (for example `PENDING→APPROVED`). |
| First connection | Everything still retained is sent, and an administrator can resend a period later. |
| Start point of a new target | Chosen when the target is created: everything retained (the default), from a month, or from now. Open entities are always sent (section 9). |
| Retention deletes | Not exported. The existing `RETENTION` change record says which month went. |
| Relation to D-88 | A separate "record export" target. The webhook kind shares only the HTTP code. |
| Target down, retention due | Retention waits for unsent records and Manage Jenkins shows a warning. |
| Config diffs | Chosen per target, off by default. |
| Order of work | This design and the decision now; code after #210 is merged. |
| Signing secret (webhook) | Required. |
| A category added to an existing target | Sent from then on. Resend fills the past. |
| A target gone for good | No "skip to now" action. Removing the target releases its retention hold. |
| Transport | Encrypted only: `https` for a webhook (round 4), and the same rule as TLS for a database. Plain text only to a loopback address. |
| Recording a resend | `CONFIG_CHANGE`, naming the target and the month. |
| Order across streams | Exact within a stream, best effort across streams (merged by `at`). |
| A lost cursor | Sends again from the oldest retained month, never applies the start point again, and warns. |
| A reused position | The `eventId` includes a hash of the line, so a different line is never taken for a duplicate. |
| Retry now | An administrator can send a failing target's pending batch without waiting for the backoff. |
| Tables | Fixed by the plugin, as Spring Batch fixes its job repository tables: a versioned DDL and the rules that turn events into rows (section 11). PostgreSQL first. |

**Fixed without asking:**

- Export never blocks, slows or fails a store write or the queue gate, beyond the
  one outbox append described in section 5.
- Exported text is the masked text the plugin already shows (D-72).
  `*.values.xml` and configuration snapshots are never exported.
- Only `Overall/Administer` configures targets.
- With no target, nothing is written and nothing is sent.
- Every event carries the Jenkins instance id.

## 4. Model

```
 Store write ──▶ runs/*.jsonl ────────┐                      ┌─ database target ──SQL (TLS)──▶ PostgreSQL bc_* tables
             ──▶ changes/*.jsonl ─────┼──▶ per-target writer ─┤   (one transaction per batch)
             ──▶ export/outbox/*.jsonl┘   (one cursor per     └─ webhook target ──POST (signed, https)──▶ user's receiver
                  (entities only)          stream; advances
                                           only on success)
```

- **Streams.** There are three:
  - `runs` and `changes` are the existing JSONL files.
  - `entities` is a new outbox journal, `export/outbox/YYYY-MM.jsonl`, written
    only while at least one target exists.
- **Target kinds.** A database target applies each batch to the tables of
  section 11 in one transaction. A webhook target posts the batch as JSON
  (section 6). Everything else in this design is the same for both.
- **Cursor.** Each target keeps one cursor per stream: the month and the byte
  offset of the next unread line. It is stored in
  `export/targets/<encoded name>.xml`, atomically, after each acknowledged
  batch, with the hash of the last acknowledged line of each stream. A crash
  after the acknowledgement but before the write sends that batch again, and
  the duplicates are ignored. A lost or mismatched cursor is section 9.
- **Stable positions.** A line never moves. The files are append-only, and only
  whole months are ever deleted, so `(stream, month, offset)` names a line for
  good. A position is reused only when a file is replaced from outside, for
  example by restoring a backup of `$JENKINS_HOME`. The hash in the `eventId`
  (section 6) keeps a different line at a reused position from passing for a
  duplicate.

## 5. Capture at the `Store` boundary

**One decorator.** `Store.get()` returns an `ExportingStore` that wraps
`FileStore`. Every `Store` method is classified in one table, as exported
(stream or outbox) or as never exported (`*.values.xml`, config snapshots, the
activation schema marker, case-matching helpers, reads). A test lists the
methods of `Store` by reflection and fails on one that is not in the table, so a
new write method cannot bypass export.

**Append-only streams** need nothing on the write path. The writer reads the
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
saving. When capture starts, because the first target is added or a target is
added again after a period with none, the map is set from the entity files as
they are then. So a `from` is always the status at the last captured change or
at the start of capture, never a status from before a period that was not
captured, and only a real creation has no `from` (spec-review-d89 SG-D89-07).
The start of capture is written to the outbox as a marker line,
`{"mark":"capture","at":"<instant>"}`, so that the startup rebuild forgets every
status read before it. The marker has no entity or key: it is not an event, no
target receives it, and it gets no event id, though it does take up an offset.
The append is forced to disk like the JSONL appends (#34).

**An outbox failure never fails the save.** If the append fails, the save still
succeeds. The entity key is queued for reconciliation and a warning is logged
(SG-D89-05).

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

Both kinds of target use the same events. A database target stores each one in
`bc_event.payload` and applies it to the other tables. A webhook target posts
them in this body:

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
      "key": "3f2b8c1e-7d4a-4e2b-9c61-0a5d2e8f4b17", "op": "UPSERT",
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

  Duplicates are recognised by `(source.instanceId, eventId)`.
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
- `data` holds the exported fields of the entity under their model names, in
  camelCase. The columns of section 11 are the same names in snake case.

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

**Size.** An event above 1 MiB has its diff cut and `diffTruncated: true` set,
then, if it is still too large, its console tail cut and `logTailTruncated:
true` set. `diffTruncated` also fills `bc_change.diff_truncated`;
`logTailTruncated` is in the event only (`bc_event.payload`). An incident's
outbox line is never written above 1 MiB: its console tail is cut in the line
itself. Another entity whose after-image alone exceeds 1 MiB (for example a run
request with very many long parameters) has nothing that can be cut; its line
is skipped like any other line above 1 MiB, logged and counted. A newer table version stopping a target shows on
the behind warning at once. The writer is a read path of SPEC 4: a stream or outbox line longer
than 1 MiB is skipped, as every reader skips it. The skip is logged as a
warning naming the stream, month and offset, and the target status counts the
lines skipped (SG-D89-09).

## 7. Delivery

**For every target:**

- **Thread.** Each target has one thread, separate from the D-88 channel
  threads. It reads the three streams from their cursors and merges them by
  `at`. Order within a stream is exact. Order across streams is best effort,
  and LIMITATIONS says so. An exact global order would need one sequence
  number across all writes.
- **Batch.** At most 100 events, or a 1 MiB body for a webhook.
- **Acknowledgement.** A batch counts as delivered only when the target
  confirms it (below). The cursors then move past the batch and are saved.
- **Retry.** Any other outcome sends the same batch again after a backoff of
  2 s, 10 s, 1 min, then every 5 min, without limit. Retry now (section 8) cuts
  the wait short. Unlike D-88 (R3), a retry may deliver a batch twice. That is
  the at-least-once contract, and duplicates are ignored.
- **Warning.** Manage Jenkins warns, naming the target, when:
  - three batches in a row have failed;
  - a batch has been failing for more than one hour, counted from the first
    failed attempt of the batch now being retried (kept in memory, so a restart
    counts again; SG-D89-10);
  - retention is held for the target (section 10);
  - the target lost its position (section 9).
- **Shutdown and start.** The thread stops, and the cursors reflect the last
  acknowledgement. Sending resumes at startup.
- **Isolation.** The writer reads files without taking store locks, as the
  History readers do. A target that is down costs the store and the queue gate
  nothing.

**A database target:**

- One connection per target, opened by the target's thread and opened again
  after a failure. Connect timeout 10 s; statement timeout 30 s.
- A batch is one transaction that applies the mapping rules of section 11. The
  commit is the acknowledgement. Any error rolls the transaction back.
- Only prepared statements are used. Table and schema names are fixed or
  validated identifiers (section 8); no event value is ever part of SQL text.
- At connect, the writer checks `bc_schema_version`. Missing tables are created
  and older ones migrated, when the role may do so (section 11). A version newer
  than the plugin knows stops the target with a status naming both versions.
  It stays stopped, without retrying, until Retry now, a configuration save or
  a restart (SG-D89-06).

**A webhook target:**

- D-88's poster is reused: the Jenkins proxy, no redirects, the same timeouts.
  A loopback URL is the one exception: export posts it directly, never through
  the proxy, so a batch to a local receiver never leaves the controller
  (security-42 S-42-06). D-88 channels keep the proxy for every URL.
- Headers: `X-Batch-Control-Event: export`, `X-Batch-Control-Delivery: <uuid>`,
  `X-Batch-Control-Timestamp` (Unix seconds), and
  `X-Batch-Control-Signature: sha256=<HMAC-SHA256(secret, timestamp + "." + body)>`.
  Every attempt is signed afresh, with a new timestamp and delivery id, so a
  receiver's replay window holds for retries; unlike D-88, a receiver
  deduplicates by `instanceId` and `eventId`, never by the delivery id.
- Any 2xx is the acknowledgement: the receiver promises that every event in the
  batch is stored. A 429 honours `Retry-After`, up to the backoff cap.
- What the receiver does with the events is up to it. A receiver that wants the
  same tables applies the rules of section 11.

## 8. Configuration

**Location:** an entry, "Record export", in the "Incidents and retention" group
of the Batch Control configuration, apart from the notification channels. The
configuration keeps its five groups (#18, owner decision 2026-10-15). Targets
are a list of blocks, one per target, like the D-88 channels. "Add target"
offers the kinds: Database (PostgreSQL), Database (MySQL / MariaDB) (section
11a) and Webhook.

**Every target has:**

- **Name:** unique regardless of letter case, 1 to 64 letters, digits, `.`, `-`
  or `_`, not starting with `.` and not a Windows device name (`CON`, `NUL`,
  `COM1`, ...). It names the cursor file (security-42 S-42-03).
- **Categories:** runs, changes, requests, other entities. All are on by
  default.
- **Include diffs and console tails:** off by default.
- **Start point:** everything retained (the default), from a month, or from now.
  It is set only when the target is created (section 9).
- **Enabled:** a paused target keeps its cursor and keeps holding retention.

**A database target also has:**

- **Host, port and database.** The plugin builds the JDBC URL itself. There is
  no free-form URL and no extra driver properties, because some PostgreSQL
  driver properties load classes or write files.
- **Schema:** default `batch_control`, a lower-case identifier.
- **TLS mode:** `verify-full` (default), `verify-ca` or `require`. `disable`, a
  connection without TLS, is accepted only to a loopback address. The two
  `verify` modes check the server certificate against the Java trust store of
  the Jenkins controller, as every other `https` connection of Jenkins does, not
  against a file in the home directory of the Jenkins user (the driver's own
  default). `require` encrypts without checking the certificate, and
  `verify-ca` checks the issuer but not the host name, so both belong only on
  a network the administrator trusts. A PostgreSQL target never sends the
  password in clear text, whatever the mode (security-42 S-42-02); a MySQL /
  MariaDB target sends it only inside TLS to a server whose identity was
  checked, or to a loopback address (section 11a).
- **Credential:** a Username with password credential.
- The kind is offered only while the PostgreSQL API plugin, which carries the
  driver, is installed. It is an optional dependency, as in Pipeline Maven
  Integration.

**A webhook target also has:**

- **URL:** a Secret text credential, as in D-88. It must be `https`; `http` is
  accepted only for a loopback address.
- **Signing secret:** a Secret text credential, **required**, unlike D-88. The
  copy is only an audit record if the receiver can tell that a request came from
  this Jenkins.

**Permissions.** `Overall/Administer` adds, changes, removes, tests, retries and
resends. A `BatchControl/Manage` holder sees the list read-only, as in D-88.

**Status.** A saved target's block starts with one status line:

- **Delivering:** the last successful delivery, nothing unsent.
- **Sending past records:** a backfill or resend in progress, with the month
  reached and the snapshot count.
- **Not delivered:** since when, how many batches in a row, the last failure
  (an HTTP status, an SQL state, or a fixed failure kind), how long the batch
  now being retried has been failing (section 7), and the months it holds from
  retention.
- **Paused:** with the months it holds, if any.

A new block says that nothing is sent until the configuration is saved. The
status never shows a password, a URL or a secret. Below "Retention period", a
line names the months retention keeps and the targets that hold them.

**Actions in a target's block** (all POST, `Overall/Administer`, crumb):

- **Test connection** (database): connects with the values in the block, saved
  or not, and reports the TLS mode, the table version, the rights the role
  lacks and the rights it should not have (section 11). It writes nothing.
- **Send test batch** (webhook): signs and sends a batch with no events, with
  `X-Batch-Control-Event: export-test`. It shows only the HTTP status or a fixed
  failure kind, as D-88's test button does.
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

- Changing the connection, the URL, a credential or the categories keeps the
  cursors.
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
  target would not know about a pending request or an active grant until it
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
3. Events the target already has are ignored.

A cursor that no longer matches its file is handled the same way, as SPEC item
14 states: the file is shorter than the offset, or the line before the offset
has another hash. That happens when `$JENKINS_HOME` is restored from a backup,
which can change older months too, so every stream starts again at the oldest
retained month.

**Resend from month M** (POST, `Overall/Administer`, crumb):

1. It rewinds every cursor of the target to M, or to the oldest retained month
   if that is later.
2. It runs a snapshot pass.
3. It is recorded as a `CONFIG_CHANGE` naming the target and M. No new
   `ChangeType` is added.

Events the target already has are ignored.

## 10. Retention

- **Months.** `RetentionPeriodicWork` skips a month while any target's `runs`,
  `changes` or outbox cursor is still at or before it. A skipped month gets no
  `RETENTION` record, and Manage Jenkins says which target holds it. A target
  never holds a month before its start point. A target that lost its cursor
  holds from the oldest retained month until it catches up.
- **Closed entities.** `deleteClosedEntitiesBefore` skips an entity whose last
  outbox line is beyond some target's cursor, that is, not yet exported. While a
  target's snapshot pass has not finished, it deletes no closed entity at all,
  since one the pass has not reached yet is owed only as a snapshot.
- **Incidents** are stored in their month and are deleted with it, so the two
  rules above apply to the month: a month is also held while it holds an
  incident whose last outbox line some target has not acknowledged, and while
  any target's snapshot pass has not finished, no month that holds an incident
  is deleted (SG-D89-02). Manage Jenkins names the target for every hold,
  including a closed entity held while no month is (SG-D89-11).
- **The outbox's own months** are deleted once every target has passed them and
  they are older than the retention period.
- **Releasing a hold.** Removing a target releases its hold at the next
  retention run. Pausing it does not.
- **What the target sees.** Deletes by retention are not exported. The
  `RETENTION` change record (a `CHANGE` event) names the month that went.
- **Disk.** Growth is bounded by how long the target stays down, and the
  warning is the control. There is no "skip to now" action: an administrator who
  accepts a gap removes the target, and reconnects later as a new target with a
  backfill.

## 11. The tables

The tables are part of the contract, as Spring Batch fixes the tables of its job
repository. A database target writes them. A webhook receiver that wants the
same tables applies the same rules.

**What is fixed:**

- **DDL.** PostgreSQL first. The plugin carries the scripts (core-dev's
  `ops/sql/` resources) and applies them; USER-GUIDE says where to find them
  (in the repository and inside the plugin) and how to apply them for a
  database administrator who creates the tables by hand, so the guide and the
  scripts cannot drift. Tested with PostgreSQL 15 (JUnit) and 17 (e2e-24). Another database gets its own
  scripts later, with the same tables and columns.
- **Version.** `bc_schema_version` holds the table version, starting at 1. Each
  change ships a migration script. Within event `schema` 1 a change only adds
  (a table, or a nullable column). A writer never uses tables of a version it
  does not know, and never migrates down.
- **Names.** Every table starts with `bc_`, and every column is the snake-case
  name of the exported field. Every table has `instance_id`, so one database
  can hold several controllers.

**Tables:**

| Table | Kind | One row per | Key |
|---|---|---|---|
| `bc_event` | raw, insert only | event written | `(instance_id, event_id)` |
| `bc_source` | current | controller | `instance_id` |
| `bc_run` | history | run record | `(instance_id, event_id)`; `(instance_id, run_id)` is indexed but not unique, since a job created again reuses its run ids (e2e-24 F-2) |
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
| `bc_event` | `event_id`, `stream`, `stream_month`, `stream_offset`, `category`, `entity`, `entity_key`, `op`, `transition_from`, `transition_to`, `recovered`, `at`, `payload jsonb`, `written_at` |
| `bc_source` | `root_url`, `first_seen_at`, `last_seen_at` |
| `bc_run` | `run_id`, `job_full_name`, `build_number`, `cause_type`, `result`, `started_at`, `duration_ms`, `started_by`, `parameters jsonb`, `aborted_by`, `run_request_id`, `appended_at`, `event_id` |
| `bc_change` | `change_id`, `change_type`, `target`, `changed_by`, `at`, `grant_id`, `detail`, `has_diff`, `diff` (only if the target includes diffs), `diff_truncated`, `event_id` |
| `bc_request_transition` | `event_id`, `request_kind` (`RUN`, `GRANT`, `ACTIVATION`), `request_id`, `from_status`, `to_status`, `actor`, `at`, `recovered` |
| `bc_incident_transition` | `incident_id`, `status`, `actor`, `at`, `comment` |
| `bc_run_request` | `id`, `job_full_name`, `requester`, `reason`, `parameters jsonb`, `approvers text[]`, `status`, `created_at`, `decided_by`, `decided_at`, `decision_comment`, `self_approved`, `approver_changes jsonb`, `incident_id`, `queued_at`, `executed_run_id`, `executed_at`, `invalidation_reason` |
| `bc_grant_request` | `id`, `scope_type`, `scope_full_name`, `item_kind`, `actions text[]`, `duration_minutes`, `create_name_pattern`, `requester`, `reason`, `approvers text[]`, `status`, `created_at`, `decided_by`, `decided_at`, `decision_comment`, `self_approved`, `approver_changes jsonb` |
| `bc_activation_request` | `id`, `job_full_name`, `action`, `requester`, `reason`, `approvers text[]`, `status`, `created_at`, `decided_by`, `decided_at`, `decision_comment`, `self_approved`, `approver_changes jsonb` |
| `bc_grant` | `id`, `grant_request_id`, `holder`, `scope_type`, `scope_full_name`, `item_kind`, `actions text[]`, `create_name_pattern`, `granted_at`, `expires_at`, `revoked_at`, `revoked_by`, `revoked_reason`, `created_items text[]`, `changed_items text[]` |
| `bc_activation_state` | `job_full_name`, `activated`, `activated_by`, `activated_at`, `request_id`, `deactivated_by`, `deactivated_at`, `previous_key` |
| `bc_incident` | `id`, `run_id`, `job_full_name`, `result`, `status`, `parameters jsonb`, `rerun_request_ids text[]`, `resolved_by_run_id`, `created_at`, `run_started_at`, `log_tail` (only if the target includes console tails) |

Every current table also has `last_event_id`, `last_event_at` and `deleted_at`.
Times are `timestamptz`. Parameters are the masked text the plugin shows.

**Exported and internal fields.** Fields the plugin keeps for its own
bookkeeping, such as `expiringNotified`, the expiry base and the item identity,
are not exported. The code keeps one table of every model field, as exported
(with its column, or, for an incident's transitions, as the rows of
`bc_incident_transition`) or internal, and a test fails on a field in neither,
as for the `Store` methods (section 5).

**Mapping rules.** They are applied in the same transaction as the `bc_event`
insert:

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
6. PostgreSQL `text` and `jsonb` cannot hold U+0000, so every U+0000 in a value
   is written as U+FFFD; the event id does not change. A receiver that writes
   these tables from webhook batches does the same (security-42 S-42-01).

Because of rule 3, writing the same events again, in any batch order and with
duplicates, leaves the same rows.

**Privileges.** The role Jenkins writes with needs `USAGE` on the schema,
`SELECT` on every `bc_*` table (the version check, the duplicate checks and the
newer-event comparison read stored rows), `INSERT` on every `bc_*` table except
`bc_schema_version`, and `UPDATE` on the current tables (e2e-24 F-4, F-5).
Test connection asks for exactly these rights and names each one missing. It never needs `DELETE` or `TRUNCATE`, nor
`UPDATE` on `bc_event` or the history tables; Test connection warns when the
role has any of these (security-42 S-42-05). Creating or migrating tables needs more; USER-GUIDE recommends
that a database administrator does that with a separate owner role, so the
writing role keeps only these rights. A reviewer who doubts a current row reads
the `bc_event` rows behind it.

## 11a. MySQL and MariaDB (D-89b, issue #220)

A third kind, **Database (MySQL / MariaDB)**, writes the same 13 tables, with
the same names, columns and mapping rules as section 11, to a MySQL or MariaDB
server. It shares everything before the SQL: capture, events, cursors,
delivery, retry, start points, resend, retention, monitors and the status line.
Only the SQL that differs lives behind a **dialect**: one for PostgreSQL (the
existing writer) and one for MySQL / MariaDB. A later database (SQL Server has
a driver plugin, `sqlserver-api`) is one more dialect and one more kind.

**Driver.** From the optional MariaDB API plugin (`mariadb-api`), which
carries MariaDB Connector/J. That driver supports MySQL servers too and has an
allow-list of authentication methods. The MySQL API plugin (`mysql-api`) is not
used: its Connector/J has open CVEs and only a deny-list. The plugin compiles
against the version the plugin BOM manages and checks the driver at run time:
below 4.0.0, which is the first version that checks certificates only against
the Java trust store, it makes no connection and says so in the status
(like pgjdbc below 42.7.11). Without the plugin the kind is not offered. Only
one class links `org.mariadb`.

**Connection.** The plugin builds `jdbc:mariadb://<host>:<port>/<database>`
itself; the database is a validated identifier (`[A-Za-z_][A-Za-z0-9_]{0,63}`),
since MySQL has no schemas: the database holds the tables. Driver properties
are fixed keys only:

| Property | Value |
|---|---|
| `sslMode` | `verify-full`, `verify-ca`, `trust` (our `require`) or `disable` (loopback only) |
| `fallbackToSystemTrustStore` | `true`: the Java trust store, as for PostgreSQL |
| `fallbackToSystemKeyStore` | `false`: never present a client certificate |
| `deferCertificateValidation` | `false`: a certificate the trust store rejects is refused at the handshake |
| `permitRedirect` | `false` |
| `restrictedAuth` | see below |
| `allowPublicKeyRetrieval` | `false` |
| `allowLocalInfile` | `false`: the server can never read a controller file |
| `allowMultiQueries`, `useServerPrepStmts`, `transactionReplay` | `false` |
| `useAffectedRows` | `true` (an `ON DUPLICATE KEY UPDATE` of `bc_source` that changes nothing counts 0 rows) |
| `connectTimeout` / `socketTimeout` | 10 s / 60 s; statements are limited to 30 s by the session |

No trust store, key store, socket factory, credential plugin, session variable
or initial SQL is ever set, and the URL carries no parameter (the driver lets a
URL parameter override a property).

**Passwords.** MySQL's default method, `caching_sha2_password`, sends the
password in clear text inside TLS when the server asks for its full
authentication, and a server can always ask. So `restrictedAuth` is
`mysql_native_password,client_ed25519,parsec` in every mode, plus
`caching_sha2_password` only in `verify-full` and to a loopback address. The
driver checks this list against the method the server names in its greeting,
before it learns the account's own method, and MySQL names
`caching_sha2_password` there for every account under its default
`authentication_policy` (e2e-24 F-10). So with `verify-ca` or `require` to a
host that is not a loopback address a MySQL server refuses every login, and
MySQL 9 has no other method to offer. For MySQL the mode to another host is
therefore `verify-full`; the field check warns about the other two, and Test
connection and the status say why a login was refused. MariaDB names
`mysql_native_password` in its greeting, so MariaDB accounts using it,
`ed25519` or `parsec` work in every mode. The list is not widened: in a mode
that does not check the host name, `caching_sha2_password` would let a server
in the middle ask for the password itself. Kerberos,
GSSAPI, PAM and Windows logins are never offered.

**SQL differences.** The dialect writes:

- `DATETIME(6)` in UTC for `timestamptz`, `JSON` for `jsonb` and for the list
  columns (MySQL has no arrays), `LONGTEXT` for long text. An instant is
  rounded to whole microseconds before it is bound, half up, as the PostgreSQL
  driver rounds it, so both kinds store the same sixth digit (MariaDB would
  cut and MySQL round the rest);
- text columns in a binary NO PAD collation (`utf8mb4_0900_bin` on MySQL,
  `utf8mb4_nopad_bin` on MariaDB), since the server defaults ignore case and
  trailing spaces;
- a key value that may exceed MySQL's key length (an event id or job name of a
  very long job path) keys on a SHA-256 column of that value, and the value
  keeps its own column, so no event is refused for its length;
- "a duplicate changes nothing" as a plain `INSERT` whose duplicate-key error
  (1062) means the row is already there: InnoDB undoes only that statement and
  the batch goes on, and every other error still fails the batch. Not
  `INSERT ... ON DUPLICATE KEY UPDATE`, which needs the UPDATE right the history
  tables must not grant, and never `INSERT IGNORE`, which hides errors;
- "write the current row only for a newer event" as an insert of a missing row,
  then an `UPDATE ... WHERE` the stored event is older, in one transaction
  (`READ COMMITTED`); a deadlock is retried like any failed batch;
- the session: strict SQL mode, time zone UTC, a 30 s statement limit
  (`max_execution_time` on MySQL, `max_statement_time` on MariaDB);
- U+0000 as U+FFFD, as for PostgreSQL, so both kinds give the same rows.

MySQL commits DDL at once, so creating or migrating the tables takes a named
lock, creates each missing table, and writes the version row last; a crash in
between is completed by the next connection. The scripts are
`ops/sql/mysql/V1__tables.sql`, with the flavour's collation filled in.

**Privileges.** The same rights as section 11 (`SELECT` on every table, `INSERT`
on every table but `bc_schema_version`, `UPDATE` on the current tables, never
`DELETE` or `UPDATE` on the history tables), granted per table or on the
database. Test connection checks them with `EXPLAIN` probes, which honour roles
and write nothing, and warns about the rights the role should not have.

**Servers.** Tested with MySQL 8.4 and MariaDB 11.4 in full (e2e), and MySQL
9.7, MariaDB 10.11 and 11.8 by a shorter run. The JUnit suite runs the dialect
against an embedded MariaDB (MariaDB4j) on Linux, macOS and Windows; MySQL
itself runs only in the Docker e2e.

**What stays the same.** PostgreSQL targets, their tables and rows do not
change. With no MySQL / MariaDB target, nothing is loaded from the driver and no
connection is made.

## 12. Points for the security review

- **Credentials.** The database password, the webhook URL and the signing
  secret are credentials. They are never logged, recorded or shown (as in
  D-88).
- **Who sees the data.** What a `ViewHistory` holder can see leaves Jenkins
  permissions entirely. Only `Overall/Administer` can set that up. Diffs and
  console tails, whose masking is best effort, are opt-in.
- **What the copy protects against.** Past rows cannot be changed through the
  writing role, since it has no `UPDATE` on `bc_event` or the history tables and
  no `DELETE` at all. A Jenkins administrator can read the credential, as with
  any credential, and so could add rows; the copy does not protect against
  that, and LIMITATIONS says so.
- **SQL.** Prepared statements only. The schema name is a validated
  identifier. No free-form JDBC URL or driver property.
- **SSRF.** The configuration is administrator-only. A webhook follows no
  redirects and uses the Jenkins proxy, as in D-88, except for a loopback URL,
  which is posted directly (section 7). A database connection goes
  only to the configured host and port.
- **Transport.** TLS for a database and `https` for a webhook, except to a
  loopback address. Every webhook request is signed.
- **Actions.** Test connection, Send test batch, Retry now and Resend are POST
  with `Overall/Administer` and a crumb.
- **Disk.** A retention hold can grow the disk. The warning names the target.
- **Store behaviour is unchanged.** The decorator never makes a save fail, roll
  back or wait on the network. The only addition to an entity save is one forced
  append, and only while a target exists.

## 13. Rejected alternatives

- **A database as the primary store** (D-11's second phase). The queue gate
  reads the store on every submission, so a database outage would either stop
  every batch or open the gate. Every `Store` method would have to be
  re-implemented with identical semantics.
- **An official receiving server** (the first version of this design, on
  2026-12-19): a webhook received by a program the plugin project ships, which
  writes the tables. No Jenkins plugin ships such a server, users would run,
  update and secure one more program, and it needs a distribution channel the
  update center does not offer. Writing the tables from Jenkins, as Pipeline
  Maven Integration does, removes all three.
- **A webhook only** (the owner's first answer, changed on 2026-12-19). It
  leaves every user to write a receiver and their own tables.
- **A free-form JDBC URL.** PostgreSQL driver properties can load classes or
  write files. The plugin builds the URL from host, port, database and TLS mode.
- **Tables left to each receiver.** Every installation would answer "who
  approved this" with different SQL, and nothing would test it.
- **The D-88 channels.** They are lossy on purpose (bounded queue, R3).
- **A log shipper tailing the JSONL files** (no code). It would make the
  internal file format a public contract, and it misses request decisions.
- **Service-layer domain events.** The names would be richer, but every new
  state path would have to remember to emit them. The `Store` boundary is
  enforced by a test.
- **Transitions without the after-image.** A target could not rebuild state
  after a gap.
- **Exporting retention deletes.** That contradicts the long-retention purpose.

## 14. Decision and SPEC text

**D-89 | Records can be exported without loss to a database whose tables the
plugin fixes, or to a webhook (owner decision, 2026-12-19)** |

- **Targets.** An administrator can add record export targets, separate from
  the D-88 notification channels, of two kinds:
  - a PostgreSQL database that Jenkins writes directly, over TLS (plain only to
    a loopback address), with a Username with password credential;
  - a webhook with an `https` URL (`http` only to a loopback address) and a
    required signing secret, both credentials.

  Each target has the categories it receives, whether diffs and console tails
  are included (off by default), and a start point chosen when it is created.
- **Capture.** Every store write is captured at the `Store` boundary:
  - append-only records through their own files;
  - entities through an outbox appended after each save, reconciled at startup.
- **Delivery.** A batch counts as delivered only when the database commits it or
  the webhook answers 2xx, and it is retried without limit otherwise, so
  delivery is at-least-once. An event id includes a hash of the record, so a
  reused position never makes a new record pass for a duplicate. An
  administrator can retry at once.
- **Lost position.** A target whose cursor is lost or no longer matches its
  files sends again from the oldest retained month. It never skips.
- **Backfill.** A new target receives everything retained by default. The
  administrator can instead start it from a month or from now when creating it;
  open entities are sent either way. An administrator can resend from a month
  later.
- **Retention.** Retention does not delete what a target has not received yet,
  and does not export its own deletes.
- **Tables.** The plugin fixes the tables: a versioned PostgreSQL DDL and the
  rules that turn events into rows.
- **No change by default.** With no target, nothing changes.

Rejected: section 13.

**SPEC item 14, new acceptance criteria:**

- **Completeness:**
  - With a target configured, every run record and change record, and every
    change of a run, grant or activation request, grant, activation state or
    incident, reaches the target as an event with a stable `eventId`. This
    holds across restarts and target outages.
  - Request decisions carry the status transition.
- **Nothing when off:** with no target, no outbox is written and no connection
  is made.
- **Start point:**
  - A new target receives every retained record by default.
  - With a later start point, it receives no record appended before that
    point, and still receives the current state of every open entity.
- **Delivery:**
  - A batch the database does not commit, or the webhook does not answer with
    2xx, is sent again.
  - A target that is down never delays or fails a store write or a queue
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
  - A database target without TLS to a host that is not a loopback address is
    refused. A webhook target without a signing secret, or with a URL that is
    neither `https` nor `http` to a loopback address, is refused.
  - Passwords, URLs and secrets never appear in logs, records or screens.
- **Lost position:**
  - A configured target whose cursor is missing or no longer matches its files
    sends again from the oldest retained month, skips nothing, holds retention
    meanwhile, and Manage Jenkins says so.
  - A different record at a position used before gets a different `eventId`.
- **Tables:** a database target creates the tables of the shipped DDL when they
  are missing and it may, refuses tables of a newer version, and, given the same
  events again in any batch order and with duplicates, leaves the same rows.

## 15. Work plan, once adopted

1. **test-author:** matrix rows and red tests, against a PostgreSQL the test
   starts from embedded binaries (no Docker, so the Windows CI agent runs them
   too) and a loopback webhook receiver. The tests cover:
   - restart through `JenkinsSessionRule`;
   - the `Store` method table and the model field table, by reflection;
   - the crash window, by failing the outbox append;
   - the retention hold;
   - masking, and the diff option;
   - the three start points, and a lost cursor;
   - the mapping rules, by writing the same events twice in another order;
   - no target means no files;
   - queue gate timing with a target that is down.
2. **core-dev:**
   - `ExportingStore`, the outbox and reconciliation;
   - the target model (both kinds) and JCasC;
   - the database writer, the DDL scripts and migrations;
   - the webhook writer on D-88's HTTP code;
   - the retention hold and the monitor.
3. **ui-dev:** the Record export entry and its blocks for both kinds, the status
   line, the Test connection, Send test batch, Retry now and Resend actions, the
   resend dialog, the remove confirmation, the retention line, the monitor
   messages, the read-only table for `BatchControl/Manage`, and the help.
4. **release-manager:** the optional dependency on the PostgreSQL API plugin;
   a USER-GUIDE section with the DDL, the roles and the tables; LIMITATIONS
   items (crash window, cross-stream order, best-effort diff masking, disk
   growth while held, a lost cursor sending again from the oldest retained
   month, what the copy does not protect against).
5. **e2e-tester:** a new unit, `e2e/compose.export.yml`: Jenkins and PostgreSQL
   with TLS, plus a small webhook receiver kept in `e2e/`. It checks the rows
   with SQL:
   - an approval gives a `bc_request_transition` row with its actor;
   - a database stopped and started again loses nothing and duplicates
     nothing;
   - Jenkins killed while writing loses nothing;
   - a role without `UPDATE` is reported by Test connection;
   - a wrong webhook signing secret is refused and retried;
   - each start point, and the diff option.
6. **security-reviewer and spec-guardian.**

Path ownership: the DDL scripts are resources under
`src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/`, which the
CLAUDE.md table gives to core-dev.

## 16. Open points

None. The fourth round settled the signing secret, a category added later, a
"skip to now" action, the URL scheme, how a resend is recorded, and the order
across streams. The follow-ups settled the start point, the fixed tables, the
lost cursor, the hash in the event id, Retry now, and, last, writing the
database from Jenkins instead of shipping a receiver.
