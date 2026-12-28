# Spec Review D-89 (record export to a PostgreSQL database or a webhook)

Scope: `78c88e66..b8d9337e` on `feat/record-export-sec`. This covers the design and the D-89 records (65c3429e..3cf68d72), `pom.xml` (ca4e169e), the rows T-14-01..75 with notes 408-411 (faee265e, bb978ed4, 1e97feaf, c48a5fcd), the store and export code (396d1ca8..d74a24e1), the screens (0e608e1d, 7f662006), the admin-only form methods (abec8562), the security-42 fixes (6684a197..7a616185), the help (c7a34e04) and the design amendments 3067a9a4, 7a5aecda and b8d9337e.

Baseline:
- SPEC item 14: the nine criteria ending "(D-89)" (SPEC.md:247-255), called "criterion 1" to "criterion 9" below.
- DECISIONS D-89, and ARCHITECTURE sections 2, 3 and 5.
- `docs/DESIGN-RECORD-EXPORT.md` sections 4-11 as amended.
- CLAUDE.md conventions.
- TEST-MATRIX rows T-14-01..75 and notes 408-411.
- For the changes outside D-89: SPEC items 4, 10 and 13 (D-88).

Reviewed 2026-12-21 by spec-guardian. Read-only; only this report was written.

Build evidence (this worktree, HEAD b8d9337e, macOS default file system, OpenJDK 25.0.4):
- Command: `mvn -ntp -o test -Dtest='Export*Test,ChannelDeliveryTest,ChannelSecretHygieneTest,RetentionClosedRequestsTest,RetentionGapTest,RecordingSwitchesOffTest,ConfigAuditTest' -Dspotbugs.skip=true`.
- Result: 111 tests, 0 failures, 0 errors, BUILD SUCCESS.
  - The 75 Export rows T-14-01..75 are all green.
  - The other 36 tests are D-88 delivery (17), D-88 secret hygiene (2), the recording switches (1), D-52 (9) and retention (7).
- Not run here: the full suite, JDK 21, Windows and SpotBugs. They are unconfirmed; GitHub Actions is the evidence.

## Verdict: BLOCKED

There is one blocker, SG-D89-01. The loopback proxy bypass of security-42 S-42-06 was put into `WebhookPoster`, which D-88 shares. A D-88 channel to a loopback URL no longer "uses the Jenkins proxy" (SPEC 13 criterion 5). This changes existing behaviour with no export target configured, and no SPEC or DECISIONS line covers it. The human can clear it with a one-line SPEC 13 amendment (text in section (e)); no code change is then needed.

Every D-89 criterion is implemented and has at least one row. With no target there is no `export/` directory, no outbox, no thread and no connection.

Two majors remain:
- SG-D89-02: incidents escape the retention hold. They are deleted with their month bucket, so criterion 6 is not met for an incident a target still owes.
- SG-D89-03: ARCHITECTURE does not yet describe D-89, its two new file formats included.

The minors are design statements that the code does not do, or does differently, and test gaps.

## BLOCKER (spec violation, must be fixed)

- **SG-D89-01 (blocker)** [`ops/WebhookPoster.java:236-241` (D-88 `post`) and `:309-317` (`newClient`); `ops/LoopbackHost.java:62-64`]
  - Criterion violated: SPEC 13 criterion 5 (SPEC.md:242), "delivery ... follows no redirect, uses the Jenkins proxy".
  - What changed: since 8ded325b, the D-88 path (`post`) and the export path (`postOnce`) share `newClient`. Both send a request whose host is `localhost`, `127.0.0.0/8` or `::1` with `HttpClient.Builder.NO_PROXY`. So take a Jenkins proxy with no no-proxy entry for the host. A D-88 channel whose URL credential names a loopback host was posted through that proxy before 8ded325b, and is now posted directly. D-88 channels accept `http` and `https` to any host (`ChannelCredentials.java:109-110`).
  - Not covered by any human-owned text:
    - SPEC 13 and DECISIONS D-88;
    - DESIGN-CHAT-NOTIFICATIONS section 8, "the Jenkins proxy, its no-proxy hosts ... apply";
    - DESIGN-RECORD-EXPORT section 7, "D-88's poster is reused: the Jenkins proxy", and section 12, "uses the Jenkins proxy, as in D-88".
  - Origin: security-42 S-42-06 asked for the change for record export ("for a loopback URI"), and its Request line named `WebhookPoster`. ui-dev then documented it for D-88 (`ops/GenericWebhookChannel/help.html`, c7a34e04).
  - No D-88 row measures it. T-13-71 puts `127.0.0.1` in the no-proxy list, so it passes either way. T-14-72 covers export only.
  - Ruling: under CLAUDE.md, a spec change needs a DECISIONS proposal before the code changes. Two ways to clear it:
    - (a) Recommended: the human amends SPEC 13 criterion 5, DESIGN-CHAT-NOTIFICATIONS section 8 and DESIGN-RECORD-EXPORT sections 7 and 12 (text in section (e)), and test-author adds a D-88 row. The reason holds for D-88 as much as for export: plain `http` would leave the controller in clear text, and the proxy's loopback is not the controller's.
    - (b) core-dev limits the bypass to `postOnce` (export only), and ui-dev removes the D-88 help paragraph.

## MAJOR (missing acceptance criteria)

- **SG-D89-02 (major)** Incidents and the retention hold.
  - Code: `store/ExportingStore.java:966-980, 1210-1215`, `ops/export/RecordExporter.java:1499-1517`, `store/FileStore.java` `deleteMonth` (it deletes incident files by their index month).
  - Criterion: criterion 6, "retention does not delete a month or a closed entity that a target has not acknowledged". Design 10, bullets "Months" and "Closed entities".
  - Mechanism:
    - `deleteClosedEntitiesBefore` handles run, grant and activation requests and grants. Incidents are deleted only with their month bucket. The closed-entity hold (`holdsOutboxLine`, `holdsEveryClosedEntity`) therefore never applies to an incident.
    - What holds a month:
      - the `runs` and `changes` cursors;
      - while a snapshot pass that is not "open only" is pending, only the months from `snapshotSince` on (`RecordExporter.java:1509-1515`);
      - the outbox cursor, which design 10 names, plays no part.
  - (i) A FROM_MONTH M target whose snapshot pass is pending, for example because its receiver is down:
    - An incident created in month B < M and resolved in M or later is owed as a snapshot (design 9 table).
    - Month B is not held: it is before `snapshotSince`, and the `runs` and `changes` bases are M.
    - When B passes the retention cutoff, retention deletes the incident. B passes the cutoff at the month turnover, or when another target that held B catches up. The pass then skips the incident (`RecordExporter.java:1290-1293`), and the target never receives it.
    - This contradicts design 10 ("While a target's snapshot pass has not finished, it deletes no closed entity at all") and criterion 6.
  - (ii) Any target, where a resolved incident's last outbox line is not acknowledged:
    - The incident is deleted with its month once that month's `runs` and `changes` lines are acknowledged.
    - The target still gets the event, because the outbox line carries the after-image. Criterion 6 still says retention does not delete it.
    - Design 10's month rule would not cover this case either: the outbox cursor is in a recent month, not in the incident's bucket month. So the design has a gap here too.
  - Rows: T-14-37 and T-14-63 use run requests only. No row has an incident.

- **SG-D89-03 (major)** `docs/ARCHITECTURE.md` sections 2, 3 and 5 describe nothing of D-89.
  - CLAUDE.md: "The storage format follows the storage section of `docs/ARCHITECTURE.md`. Do not invent new file formats on your own."
  - The two new formats are named by design section 4, which D-89 adopts:
    - `export/outbox/YYYY-MM.jsonl`;
    - `export/targets/<encoded name>.xml`.
  - They carry more than the design names:
    - The outbox has a marker line `{"mark":"capture","at":...}` for the first target (`ExportingStore.java:229-247`).
    - The cursor is hand-written XML with root `exportCursor` (`ExportCursor.java:108-131`), not XStream. It holds `createdAt`, `snapshot openOnly/since` and `positionLostFrom` besides the per-file offsets and hashes.
  - STATUS 2026-12-19 already lists this as a deferred request.
  - Section 2 has no row for the D-89 extension points. Section 3 does not name `ops.export`, `store.ExportingStore`, `store.ExportJson` or `ui.ExportScreens`.
  - The human must add these before the merge (text in section (e)).

## MINOR (defaults, naming, documentation)

- **SG-D89-04 (minor; outside D-89)** The run record storage changed for everyone.
  - Code: `listener/RunRecordListener.java:99-102`, through `ops/IncidentService.java:368-376`.
  - Since 6684a197, a run record stores its parameter text without the characters XML 1.0 cannot store: control characters other than tab, line feed and carriage return (U+0000 among them), U+FFFE and U+FFFF, and lone surrogates. Before, it kept them.
  - This applies whenever recording is on, with or without an export target. It shows in the stored line, the dashboard, History and `runs.csv`.
  - It matches the incident rule R1-01 (note 300) and is pinned by T-14-64. No SPEC, DECISIONS or design line states it for run records. SPEC 10 and D-72b (8) give run records the incident's masking rule, not its storability rule.
  - Needs the SPEC line proposed in section (e).

- **SG-D89-05 (minor)** An outbox failure is not shown in the target status.
  - Design 5: "the entity key is queued for reconciliation, a warning is logged, and the target status shows it."
  - Not implemented: `ExportStatus` has no field for it, and `ui/ExportScreens` and the views say nothing. The only trace is the WARNING (`ExportingStore.java:590-595`).
  - T-14-09 does not assert it.
  - Either core-dev and ui-dev add it (for example "N entity changes wait for the outbox"), or the human deletes the clause.

- **SG-D89-06 (minor)** A newer table version does not stop the target.
  - Code: `ops/export/DatabaseWriter.java:313-315`, `BatchWriter.java:11`, `RecordExporter.java:1146-1154, 1190-1203`.
  - Design 7: a version newer than the plugin knows "stops the target with a status naming both versions".
  - `deliver` returns `Result(..., fatal = true)`, but nothing reads `fatal`. The worker reconnects on the backoff (every 5 minutes) without limit, counts failures, and raises `ExportBehindMonitor` after three.
  - Criterion 9 ("refuses tables of a newer version") is met: it never writes (T-14-56).
  - The human chooses: core-dev honours `fatal` (no reconnect until the configuration changes or Jenkins restarts), or design 7 says "keeps refusing on the backoff".

- **SG-D89-07 (minor)** `transition.from` is missing or stale for some entities.
  - Code: `store/ExportingStore.java:229-247, 550-573, 648-708`, and `DatabaseWriter.java:565-577`.
  - Design 5: the line holds "the transition, from the last exported status to the new one". Criterion 1: "request decisions carry the status transition".
  - `from` comes from the in-memory map of outbox lines:
    - (i) Entities that existed before the first target have no entry, and a snapshot does not add one. The first decision on a request that was pending when the target was added therefore carries only `to`. An approver change of such a request writes a `bc_request_transition` row that reads like a creation: `from` null, `to` PENDING, actor the requester, at the change time.
    - (ii) The map survives the removal of the last target (`targetsApplied(false)` keeps it), and a restart rebuilds it from every outbox line, ignoring the capture markers. A change made while no target existed then yields a stale `from`. For example, an incident exported as OPEN, acknowledged with no target, and resolved after a new target was added is exported as OPEN→RESOLVED, a pair SPEC section 4 does not have. `bc_incident_transition` is unaffected, because it is built from `data.transitions`.
  - Fix direction:
    - core-dev: drop the map entries older than the newest capture marker, at load and in `targetsApplied(true)`. `from` is then absent, never wrong.
    - human: design 6 says `from` is absent when the previous status was not exported through the outbox.
    - test-author: a row for (i) and one for (ii).

- **SG-D89-08 (minor)** U+0000 at the database writer is not part of the table rules.
  - Code: `DatabaseWriter.java:54-57, 351, 408, 693-733`.
  - The writer turns U+0000 in every bound text, array element and JSON value into U+FFFD. The webhook still receives `\u0000` for an old line, under the same `eventId`.
  - Design 11 says the tables are part of the contract and that a webhook receiver applies the same rules. The mapping rules do not mention this, so such a receiver hits SQL state 22P05.
  - Pinned by T-14-65. Needs a design 11 rule (section (e)) and the USER-GUIDE note security-42 asked for.

- **SG-D89-09 (minor; needs a ruling)** The 1 MiB rules.
  - Code: `RecordExporter.java:685-723`, `ExportingStore.java:728-761`, `RecordExporter.fit` at `:943-958`.
  - SPEC 4 (SPEC.md:76): "A line longer than 1 MiB is skipped on every read path, including CSV exports". The export reader reads every complete line whole, with no cap, and exports it.
  - Design 6 says "Nothing else in an event can grow that large", and design 7 sets "a 1 MiB body for a webhook". `fit` cuts only `data.diff`. Two cases would give a one-event batch above 1 MiB:
    - a run record line with a very large parameter of a direct build;
    - an incident log tail with very long lines, on a target that includes tails.

    Whether core caps either is unconfirmed.
  - The human rules:
    - either the export is a read path of SPEC 4 (core-dev skips such a line, and the status says so);
    - or it is exempt (amend SPEC 4, text in section (e)). In that case design 6 should drop "Nothing else ... that large".

- **SG-D89-10 (minor)** The "oldest unsent event" age.
  - Code: `RecordExporter.java:1131-1134, 1558-1559, 493-506`.
  - Design 7 warns when "the oldest unsent event is older than one hour", and design 8's Not delivered line shows "the age of the oldest unsent event".
  - The code measures the time since the pending batch was first assembled in this session, and only while it fails:
    - after a restart the age starts at zero again;
    - a target that is behind without failing never warns.
  - Read literally, the design rule would warn on every backfill, since every record it sends is old. So the design must say which reading it means, and core-dev follows it. T-14-31 measures only the failing case.

- **SG-D89-11 (minor)** A held closed entity is not named.
  - Code: `ops/export/ExportRetentionHeldMonitor.java:32-37` and the line below "Retention period" (`config.jelly:72-89`). Both name months only.
  - A closed request or grant kept by `holdsOutboxLine` or `holdsEveryClosedEntity` is kept silently when no month beyond the period is held at the same time. Criterion 6: "and Manage Jenkins names the target that holds it".
  - Reachable only when the entity's last activity is older than the retention period while the target's `runs` and `changes` cursors have passed every such month. That is narrow, but no row covers it.
  - Owners: core-dev (count the holds per target), ui-dev (the monitor text), test-author.

- **SG-D89-12 (minor)** Design statements with no row. Owner test-author, P2 unless noted.
  - Design 6: an event above 1 MiB has its diff cut, with `diffTruncated` (note 408 says not covered).
  - Design 7:
    - a webhook body at most 1 MiB;
    - order exact within a stream;
    - one thread per target, separate from D-88's;
    - the default backoff 2 s, 10 s, 1 min, 5 min (every row overrides it);
    - a crash between the acknowledgement and the cursor write sends the batch again.
  - Design 5: a line without a line break (torn) is not read.
  - Design 8:
    - the entry sits in the "Incidents and retention" group;
    - "Nothing is sent until you save";
    - the line below "Retention period";
    - Retry now only while not delivering;
    - the remove confirmation;
    - the read-only table of a `BatchControl/Manage` holder (beyond T-14-45);
    - the database defaults by construction (verify-full, `batch_control`, 5432);
    - a changed connection, URL or credential keeps the cursors;
    - the SENDING_PAST status.
  - Design 10: outbox months are deleted once every target has passed them (`RecordExporter.pruneOutbox`) (P1).
  - Plus the rows of SG-D89-01, 02, 07 and 11.

- **SG-D89-13 (minor)** A stale comment: `ops/export/DatabaseExportTarget.java:344-347` (javadoc of `doTestConnection`) still says "whether the role may write". Design 8 as amended in b8d9337e and the code (`DatabaseWriter.java:787-865`) report the rights the role lacks and the rights it should not have. Owner core-dev.

- **SG-D89-14 (minor)** Design 15 step 4 is not done. release-manager owns:
  - LIMITATIONS: the crash window, the order across streams, best-effort diff masking, disk growth while held, a lost cursor sending again, and what the copy does not protect against;
  - USER-GUIDE: the DDL, the roles and the full list of rights;
  - security-42's requests: `\u0000` for a receiver that writes `jsonb`; `require` and `verify-ca` only on a trusted network; the loopback proxy behaviour.

  These must exist before release.

## INFO

- **SG-D89-15 (info)** `ExportTarget` implements `ExtensionPoint` (`ExportTarget.java:47`), but `RecordExporter.java:1176-1177` builds a writer for the two shipped kinds only. Another kind would end in "internal error" retries. The class is `@Restricted(NoExternalUse)`, and ARCHITECTURE records no export extension point. This is the same pattern as spec-review-d88 m-6. Either core-dev drops `ExtensionPoint`, or the human records the extension point.
- **SG-D89-16 (info)** Implementation details beyond the design. None needs action; they belong in the section (e) ARCHITECTURE text.
  - the outbox capture marker line, and the extra cursor fields (SG-D89-03);
  - `socketTimeout=60` next to the design's 10 s connect and 30 s statement timeouts (`DatabaseWriter.java:187-196`);
  - an APPROVED, not yet run, run request counts as open for the snapshot (`ExportingStore.java:344-366`; design 9 says "a pending request"; it sends more, never less);
  - a snapshot `eventId` hash of 16 hex digits (`RecordExporter.java:931`; design 6 fixes 8 only for stream lines);
  - the webhook batch bound of `MAX_BYTES - 4096`;
  - the global configuration XML gains an `exportTargets` element on its next save even when the list is empty, as D-88's `notificationChannels` does.
- **SG-D89-17 (info)** The in-memory map is rebuilt from the whole outbox under the global `outboxLock` (`ExportingStore.java:648-708`), once per session:
  - at startup, when a target exists;
  - in the save that adds the first target.

  Entity saves made meanwhile wait for it. Design 3 allows only "the one outbox append". The cost is bounded by the outbox, which retention prunes. The impact is not measured (unconfirmed).
- **SG-D89-18 (info; state machine)** No code path adds a status transition to any SPEC section 4 machine. Exported transition pairs can still lie outside section 4:
  - PENDING→PENDING on an approver change (`bc_request_transition` skips it, `DatabaseWriter.java:570`);
  - a state missed in the crash window (design 5, accepted, LIMITATIONS);
  - a stale `from` (SG-D89-07).

## Out-of-scope items

The security-42 additions, each against the design as amended:

| Addition | Code | Covered by | Ruling |
|---|---|---|---|
| `requireAuth=!password,!gss,!sspi`, `gssEncMode=disable`, and no connection with a driver that cannot enforce them | `DatabaseWriter.java:145-186`, `PostgresConnector.knows` | Design 8 as amended in 7a5aecda: "the plugin never sends the password in clear text, whatever the mode" | In scope. Refusing GSSAPI and SSPI, which would log in as the controller and not with the configured Username with password credential, and refusing an old driver are means to that sentence. T-14-66. A DECISIONS line is proposed (D-89a (2)). |
| Name rule: 1-64 of `[A-Za-z0-9._-]`, no leading `.`, no device name, unique without case; exact name in the cursor; case-only rename | `ExportTarget.java:56-65, 224-242`, `ExportCursor.java:202-207`, `RecordExporter.java:179-214` | Design 8 as amended in 7a5aecda | In scope. T-14-53, 67, 68. |
| Test connection names the missing rights and the excess ones (DELETE or TRUNCATE anywhere, UPDATE on `bc_event` or history tables) | `DatabaseWriter.java:787-865` | Design 8 and 11 as amended in b8d9337e | In scope. T-14-55, 70. |
| Scope Global warning on the database credential | `DatabaseExportTarget.java:319-342` | No design line. D-88 precedent (S-41-04, webhook kind) | In scope as a form hint; changes no behaviour. T-14-71. D-89a (3). |
| Loopback hosts bypass the Jenkins proxy, for export and D-88 | `WebhookPoster.java:309-317` | Not covered (design 7 and 12, SPEC 13) | SG-D89-01 |
| U+0000 at the source (run records) | `RunRecordListener.java:99-102` | Not covered | SG-D89-04 |
| U+0000 to U+FFFD at the database writer | `DatabaseWriter.java` | Not in design 11 | SG-D89-08 |
| CONFIG_CHANGE names fields, never values | `ExportTarget.java:291-341` | Design 8, "with field names only" (S-42-04 option (a)) | In scope. T-14-52, 69. |
| Resend and retry answer 400 or 404, never 500 | `BatchControlConfigurationLink.java:166-213` | Design 8: "It acts on the saved target, so a block not saved yet has none" | In scope. T-14-46, 47, 73. |
| The snapshot pass streams entities; retention-deleted entities are dropped from memory | `RecordExporter.java:1414-1428`, `ExportingStore.java:705-719, 982-995` | Implements design 5 and 9; no visible behaviour | In scope |
| Form fill and check methods answer administrators only, over POST | abec8562 | Criterion 8, the D-88 pattern | In scope. T-14-74, 75. |

Not found:
- a "skip to now" action;
- service-layer events;
- a free-form JDBC URL or driver properties;
- a receiving server;
- a new `ChangeType` (a resend is a `CONFIG_CHANGE`);
- export of retention deletes;
- a switch of its own (the empty target list is "off", as D-88's empty channel list).

## What was checked

1. **Criteria to code and rows (a).** Each criterion has an implementation and at least one green row:

   | Criterion | Code | Rows |
   |---|---|---|
   | 1, completeness | `ExportingStore` (`Store.get()`, `Store.java:41-43`); streams read from `runs/` and `changes/` | T-14-01..05, 07..12, 40, 57 |
   | 1, nothing when off | — | T-14-10, 11, 12 |
   | 2, kinds and refusals | `DatabaseExportTarget.typeProblem`, `WebhookExportTarget.typeProblem`, `WebhookWriter.allowed` (checked again before every POST) | T-14-06, 13..17, 66, 72 |
   | 3, start point | `RecordExporter.initialCursor` (`:728-760`), `selectsForSnapshot` | T-14-18..20 |
   | 4, sent again, never delays | The cursor moves only in `acknowledge`; one transaction per batch; any 2xx is success; the writer reads without store locks | T-14-25..28 |
   | 5, content | `ExportFields` (typed values internal), `logTail` dropped and `diff` added only with `includeDiffs` (`RecordExporter.java:874-876, 900-902, 925-927`) | T-14-33..35, 64, 65 |
   | 6, retention | `RetentionPeriodicWork.java:64-77`, `ExportingStore.deleteClosedEntitiesBefore`, `ExportRetentionHeldMonitor` | T-14-36..39, 63. Gaps: SG-D89-02, 11 |
   | 7, lost position | `Worker.loadCursor` (`:1081-1098`), `lostCursor` (start point not reused), `matchesFiles`, `ExportPositionLostMonitor`; the hash in `eventId` | T-14-21, 22, 41..44, 68 |
   | 8, administration and secrets | Administer only (`BatchControlGlobalConfiguration.configure` binds `exportTargets` only under `mayConfigureChannels()`), the four POST actions, fixed failure texts | T-14-45..53, 61, 69, 71, 74, 75 |
   | 9, tables | `V1__tables.sql`: the 13 tables and the columns of design 11. `DatabaseWriter.version` and `migrate`; rules 1-5 (`NEWER` guard on current rows; `ON CONFLICT DO NOTHING` on `bc_event`, history and transitions) | T-14-54..59 |

2. **Design sections 4-11 (a, c).** Everything is implemented, except:
   - design 5 status (SG-D89-05);
   - design 7 "stops the target" (SG-D89-06);
   - design 7 and 8 oldest-event age (SG-D89-10);
   - design 10 for incidents (SG-D89-02);
   - design 7 and 12 "the Jenkins proxy" (SG-D89-01).

   Statements implemented but without a row: SG-D89-12.

3. **Boundaries and ownership.**
   - `action/` gains one accessor, `exportScreens()` (`BatchControlRootAction.java:195-204`). It is not a getter, so it is no URL, and it holds no transition and no store write.
   - The state-changing endpoints are in `config/`, which core-dev owns. Each has `@RequirePOST`, with `Jenkins.get().checkPermission(Jenkins.ADMINISTER)` as its first statement:
     - `doExportRetry` (`BatchControlConfigurationLink.java:165-167`);
     - `doExportResend` (`:181-183`);
     - `doTestConnection` (`DatabaseExportTarget.java:349-353`);
     - `doSendTestBatch` (`WebhookExportTarget`).
   - The 13 read-only form methods are `@POST` and answer nothing useful without Administer.
   - One new `ACL.SYSTEM2` (`DatabaseExportTarget.java:252-257`) carries its reason and runs after the Administer check.
   - Every commit stays inside its owner's paths:
     - core-dev: Java under model, store, config, ops, policy and listener, plus `Messages.properties` and `ops/sql/**` (CLAUDE.md d851f337);
     - ui-dev: `action/`, `ui/` and resources;
     - test-author: `src/test` and TEST-MATRIX;
     - release-manager: `pom.xml`.
4. **Defaults.**
   - SPEC section 5 has no row for `exportTargets`. This follows the precedent of `emailNotifications` and `notificationChannels`.
   - The code matches the design:

     | Setting | Default in code | Where |
     |---|---|---|
     | target list | `[]` | `BatchControlGlobalConfiguration` |
     | categories | all four | `ExportTarget.java:68-73` |
     | `includeDiffs` | false | `ExportTarget.java:68-73` |
     | start point | `ALL_RETAINED` | `ExportTarget.java:68-73` |
     | enabled | true | `ExportTarget.java:68-73` |
     | schema | `batch_control` | `DatabaseExportTarget.java:48-55` |
     | TLS mode | `VERIFY_FULL` | `DatabaseExportTarget.java:48-55` |
     | port | 5432 (not in the design; PostgreSQL's own default) | `DatabaseExportTarget.java:48-55` |
     | backoff | 2000, 10000, 60000, 300000 ms | `RecordExporter.java:83-109` |
     | batch size | 100 | `RecordExporter.java:83-109` |
     | warning age | 60 min | `RecordExporter.java:83-109` |
     | event size | 1 MiB | `RecordExporter.java:67` |
5. **State machine.** No transition is added to the code (SG-D89-18).
6. **Storage.**
   - New files: `export/outbox/YYYY-MM.jsonl` (append-only, forced, a torn tail ended first) and `export/targets/<PathCodec name>.xml` (forced temporary file, then an atomic move). Temporary `cursor*.tmp` files exist only during a write.
   - The global configuration XML holds credential ids only.
   - No other new file. ARCHITECTURE section 5 does not list them yet: SG-D89-03.
7. **No change while off.**
   - With an empty list:
     - `ExportingStore.saveEntity` only delegates (`:505-511`);
     - `written()` does nothing;
     - `configurationLoaded` and `apply` create no directory and append no marker;
     - `syncWorkers` starts no thread;
     - `reconcileAtStartup` returns at once;
     - `heldMonths()` is empty;
     - `pruneOutbox` finds no directory;
     - the three monitors are inactive;
     - `save()` writes no `CONFIG_CHANGE` (`describeChanges` is empty).
   - Shown by T-14-10, 11 and 12 (green).
8. **Changes outside D-89 (d).** Behaviour with no target:

   | Change | With no target |
   |---|---|
   | `Store.get()` returns the decorator | Pass-through |
   | `FileStore.deleteMonth` and `deleteClosedEntitiesBefore` overloads | The public methods call them with "keep nothing" and a no-op consumer: same result |
   | `EntityIndex` | Visibility only |
   | `ActivationService` rename scope | A ThreadLocal, read only while capturing |
   | `RetentionPeriodicWork` | `heldMonths()` empty; `pruneOutbox` without a directory is a no-op |
   | `IncidentService` | Refactor, same incident text |
   | `BatchControlGlobalConfiguration.save()` | The early `BulkChange` return matches `Descriptor.save`'s own check; the D-89 hooks do nothing for an empty list |
   | `channelList.js` | Channel names keyed as before (`trimLikeJava`) |
   | D-88 tests | `ChannelDeliveryTest` (17) and `ChannelSecretHygieneTest` (2) green |
   | `RunRecordListener` | **Behaviour changes:** SG-D89-04 |
   | `WebhookPoster` | **Behaviour changes:** SG-D89-01 |

## (e) Proposed text for the human-only documents

- **SPEC 13, criterion 5 (SPEC.md:242), replace with:**
  "- Acceptance: delivery runs on its own bounded background thread, never delays the request or the e-mail, follows no redirect, uses the Jenkins proxy (a URL whose host is a loopback address, `localhost`, `127.0.0.0/8` or `::1`, is reached directly and never through the proxy), retries at most twice on connection failure, 429 or 5xx, and never logs or records the webhook URL or signing secret. After three consecutive failures a channel is shown on an administrative monitor until it succeeds. (D-88, D-89a)"
- **SPEC 10, new line:**
  "- Acceptance: a run record keeps the build's parameters as display text, masked as an incident's are (D-72b (8)), with the characters XML 1.0 cannot store removed and the rest of each value kept (R1-01). (security-42 S-42-01)"
- **SPEC 4, only if the human exempts record export (SG-D89-09):** in "A line longer than 1 MiB is skipped on every read path, including CSV exports", add after "CSV exports": "; record export (D-89) sends such a line whole".
- **DECISIONS, new line (proposal):**
  "**D-89a | Record export hardening after security-42 (owner decision, 2026-12-21; extends D-89 and D-88)** | (1) A target name is 1 to 64 ASCII letters, digits, `.`, `-` or `_`, does not start with `.`, is not a Windows device name, and is unique without letter case; it names the cursor file. (2) A database connection never sends the password in clear text and never logs in with the controller's own Kerberos or Windows identity: clear-text password, GSSAPI and SSPI authentication and GSSAPI encryption are refused whatever the TLS mode, and a driver that cannot refuse them is not used; `verify-ca` and `require` stay, for a network the administrator trusts. (3) Test connection reports the rights the role lacks and those it should not have (DELETE or TRUNCATE on any table, UPDATE on `bc_event` or a history table); both credential checks warn about scope Global. (4) A CONFIG_CHANGE about targets names the kind, the name, a new target's start point and the names of changed fields, never a value. (5) A webhook request, of a record export target or of a D-88 channel, to a loopback host is sent directly, never through the Jenkins proxy. (6) Run records store parameter text without the characters XML 1.0 cannot store, as incidents do (R1-01); a database target writes U+0000 found in older lines as U+FFFD and keeps the event id. | Dropping `verify-ca`: rejected, documented for trusted networks instead. Recording settings and credential ids in CONFIG_CHANGE (S-42-04 (b)): rejected, design 8 says field names only."
- **ARCHITECTURE section 2, new row:**
  "| Record export (D-89) | `store.ExportingStore`, the decorator `Store.get()` returns around `FileStore` (every `Store` method is classified as STREAM, OUTBOX or NOT_EXPORTED, checked by reflection); `ops.export.ExportTarget` `Describable`s with `@Symbol` (`DatabaseExportTarget` `database`, `WebhookExportTarget` `webhook`); `ops.export.RecordExporter` (`@Initializer(after = JOB_CONFIG_ADAPTED)`, `@Terminator`, one daemon thread per target); `ops.export.DatabaseWriter` through `ops.export.PostgresConnector`, the only class that links `org.postgresql` (optional PostgreSQL API plugin); `ops.export.WebhookWriter` on `ops.WebhookPoster` through `ops.ExportBridge`; `ExportBehindMonitor`, `ExportRetentionHeldMonitor`, `ExportPositionLostMonitor` (`AdministrativeMonitor`) | The target list is a field of the global configuration and holds credential ids only (Username with password for a database; Secret text for a webhook URL and its signing secret). The DDL is `ops/sql/postgresql/V<n>__tables.sql` under `src/main/resources/io/jenkins/plugins/batchcontrol/`. `RetentionPeriodicWork` asks `RecordExporter` which months and closed entities a target still holds. With no target nothing is written, started or connected |"
- **ARCHITECTURE section 3:**
  - `store/`: append "ExportingStore (D-89 capture point and outbox), ExportJson".
  - `ops/`: append "export/ (D-89: ExportTarget and its two kinds, RecordExporter, DatabaseWriter, WebhookWriter, PostgresConnector, ExportCursor, ExportFields, ExportStatus, the three export monitors), ExportBridge, LoopbackHost".
  - `ui/`: append "ExportScreens".
- **ARCHITECTURE section 5, add to the tree:**
  ```
  ├── export/outbox/YYYY-MM.jsonl         D-89 outbox: append-only month files (plugin clock's zone), each append forced,
  │                                       written only while at least one target exists. One line per exported entity
  │                                       change: entity, key, category, op (UPSERT|DELETE), transition {from?, to} or null,
  │                                       at, recovered?, previousKey?, hash, data (the masked after-image); plus a marker
  │                                       line {"mark":"capture","at"} when the first target is added
  └── export/targets/<encoded name>.xml   D-89 cursor of one target (root exportCursor, not XStream): target, createdAt;
                                          per stream (runs, changes, entities) its base month and, per month file read, the
                                          offset of the next unread line with the SHA-256 of the line before it; the snapshot
                                          pass still owed (openOnly, since); positionLostFrom. Written through a forced
                                          temporary file moved into place; deleted when the target is removed
  ```
  and a bullet: "Record export (D-89): nothing under `export/` is read by the screens. Retention keeps a month that a target's `runs` or `changes` cursor has not passed or that a pending snapshot pass owes, and a closed request or grant whose last outbox line a target has not read (none at all while a snapshot pass that is not 'open only' runs), and writes no RETENTION record for what it keeps; [the incident rule chosen for SG-D89-02]. An outbox month is deleted once every target has passed it and it is older than the retention period. A cursor that is missing, unreadable or no longer matches its files is replaced by one starting at the oldest retained month."
- **DESIGN-RECORD-EXPORT, amendments (human):**
  - Section 7, webhook bullet: "D-88's poster is reused: the Jenkins proxy (a loopback host directly), no redirects, the same timeouts."
  - Section 12, SSRF: "uses the Jenkins proxy, as in D-88, except for a loopback host".
  - Section 11, rule 6: "U+0000 in any text, array element or JSON value is written as U+FFFD; the event id is unchanged."
  - Section 10: how incidents, which go with their month, are held (SG-D89-02).
  - Section 6: `from` is absent when unknown (SG-D89-07).
  - Section 7: "stops" or "keeps refusing" (SG-D89-06), and which "oldest unsent event" is meant (SG-D89-10).
  - Section 5: keep or drop "the target status shows it" (SG-D89-05).
- **DESIGN-CHAT-NOTIFICATIONS, section 8, "HTTP":** add "A loopback host is reached directly, never through the proxy (D-89a)."

## Unconfirmed

- The full suite on JDK 21 and 25 and on Windows, and SpotBugs at b8d9337e. Only the 111 tests above were run.
- Design 15 step 5 (the e2e unit) has not run:
  - TLS with a real certificate;
  - `verify-ca` with a public CA;
  - a kill while writing;
  - a wrong signing secret at a receiver.
- Whether core caps a build parameter's size or a console line's length (SG-D89-09).
- The cost of SG-D89-17.
- Whether the owner approved the amendments 3067a9a4, 7a5aecda and b8d9337e. The caller named them as the baseline, and they conflict with no SPEC line.
- T-14-68 on a case-sensitive file system: here it ran on macOS's case-insensitive default.

## Request:
- `docs/SPEC.md` (human): SPEC 13 criterion 5 as in section (e) (SG-D89-01, clears the blocker); SPEC 10 run record line (SG-D89-04); rule on SPEC 4 and record export (SG-D89-09).
- `docs/DECISIONS.md` (human): D-89a as proposed in section (e).
- `docs/ARCHITECTURE.md` (human): section 2 row, section 3 lines, section 5 tree and bullet (SG-D89-03).
- `docs/DESIGN-RECORD-EXPORT.md`, `docs/DESIGN-CHAT-NOTIFICATIONS.md` (human): the amendments in section (e) (SG-D89-01, 02, 05, 06, 07, 08, 10).
- `src/main/java/io/jenkins/plugins/batchcontrol/ops/WebhookPoster.java` (core-dev): only if the human chooses SG-D89-01 (b), use the loopback bypass in `postOnce` only.
- `src/main/java/io/jenkins/plugins/batchcontrol/ops/export/RecordExporter.java`, `store/ExportingStore.java` (core-dev):
  - SG-D89-02: hold incident months owed to a pending snapshot pass (every stored month while a pass that is not "open only" runs) and incidents whose last outbox line is unread;
  - SG-D89-07: reset the outbox map at the newest capture marker;
  - SG-D89-11: count held closed entities per target;
  - SG-D89-10: per the human's reading;
  - SG-D89-09: per the ruling.
- `src/main/java/io/jenkins/plugins/batchcontrol/ops/export/DatabaseWriter.java`, `RecordExporter.java`, `BatchWriter.java` (core-dev): honour `fatal` or drop it (SG-D89-06). `ops/export/ExportStatus.java` with ui-dev's `ui/ExportScreens.java`: the outbox-failure line (SG-D89-05). `ops/export/DatabaseExportTarget.java:344-347`: javadoc (SG-D89-13). Optional: drop `implements ExtensionPoint` (SG-D89-15).
- `src/main/resources/io/jenkins/plugins/batchcontrol/ops/export/ExportRetentionHeldMonitor/message.jelly`, `ui/ExportScreens.java` (ui-dev): name held closed entities (SG-D89-11); the outbox-failure status (SG-D89-05). `ops/GenericWebhookChannel/help.html`: remove the loopback paragraph only under SG-D89-01 (b).
- `src/test/**`, `docs/TEST-MATRIX.md` (test-author):
  - a D-88 channel to a loopback URL with a Jenkins proxy and no no-proxy host (SG-D89-01);
  - incident rows for SG-D89-02 (i) and (ii);
  - rows for SG-D89-07 (i) and (ii) and SG-D89-11;
  - the gaps of SG-D89-12.
- `docs/LIMITATIONS.md`, `docs/USER-GUIDE.md` (release-manager): design 15 step 4 and security-42's requests (SG-D89-14).
