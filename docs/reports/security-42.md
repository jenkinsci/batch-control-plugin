# Security Review 42

Scope: the D-89 record export change, `git diff 78c88e66..abec8562` (detached worktree at
`abec8562`, "fix(export): answer the target form methods to administrators only, over POST").
Standards: HOSTING-CHECKLIST section B, the CLAUDE.md code conventions, and
`docs/DESIGN-RECORD-EXPORT.md` section 12, with sections 7–11 for the behaviour it refers to.

Method:
- I read every changed file under `src/main` and `pom.xml` in full, and ran the checklist greps
  over the slice (web methods, raw output, `ACL.SYSTEM2`, secrets, paths, XStream, `@Restricted`).
- I ran three probes from the scratchpad. None of them touched the worktree's sources.
  - pgjdbc 42.7.11, the version postgresql-api `42.7.11-94` bundles, against the embedded
    PostgreSQL 15.20 that the tests use:
    - URL parsing of a hostile database name;
    - `verify-full` and `require` against a server without TLS;
    - `\u0000` in a `jsonb` parameter and NUL in a `text` parameter.
  - The plugin's own compiled `ExportTarget.nameProblem`, `ExportTarget.isLoopback`,
    `ExportCursor.file` and an `ExportCursor` write-then-read round trip.
  - JDK 25 `InetAddress` literal parsing of the loopback edge cases.
- `mvn -q -o -DskipTests verify` refreshed SpotBugs. It exited 0 with 0 `BugInstance` in
  `target/spotbugsXml.xml`.
- `javap` checks of the built classes and of jenkins-core 2.568.3 (`ProxyConfiguration`), and a
  read of core's `app.js` (dialogs).

I did not run the test suite, and I tried nothing against a real PostgreSQL with TLS or a real
receiver. The checklist items that the slice does not touch (the delegating strategy, the
state-transition locking, the Item/Discover dashboard) were last reviewed in security-40.

## Summary: BLOCKER 0 / HIGH 1 / MEDIUM 0 / LOW 5 / INFO 3

BLOCKER is CRITICAL in the delegation's terms.

## BLOCKER (grounds for hosting rejection)

None.

## HIGH

- [S-42-01] `listener/RunRecordListener.java:99` (the run record's parameters are masked but not
  made storable). The failure surfaces in `ops/export/DatabaseWriter.java:346-375` (`insertEvent`,
  `payload ?::jsonb`) and `:608-662` (`bind`, `setText`). Nothing ever skips it:
  `ops/export/RecordExporter.java:1028-1053,1089-1102`.
  **One NUL character in a build parameter stops every database target for good.**
  - Failure scenario:
    1. Any user with Item/Build on a job that is not under run control and has a String or Text
       parameter POSTs `buildWithParameters?P=a%00b`. Recording is on while either switch is on,
       for every job (`RunRecordListener.java:46-48`).
    2. `ParameterDisplay.text` keeps the value. The `runs` JSONL stores it as `\u0000`, and
       `parseRunRecordLine` gives the NUL back.
    3. `ExportJson.write` turns it into `\u0000`, and PostgreSQL rejects that in `jsonb`.
       Measured on PostgreSQL 15.20 with pgjdbc 42.7.11:
       - SQL state `22P05`, "unsupported Unicode escape sequence";
       - a plain `text` value with NUL gets `22021`.
    4. The batch rolls back, and the worker sends the same `pending` batch again without end.
       Retry now, Resend and a restart all re-read the same line.
  - Consequences:
    - Every later run, change, request decision, grant and incident of every user stays out of the
      copy.
    - `heldMonths` holds every month from then on, so the controller's disk grows without bound.
    - The administrator's only way out is to remove the target and re-add it "from now". That
      leaves exactly the gap the attacker wanted.
    - Incidents (`IncidentService.storableParameters`) and every XML entity
      (`XmlChars.requireStorable`) already refuse or strip such characters. Only the run record
      path does not.
    - A webhook target is not affected by this (the JSON stays valid), but a receiver that applies
      section 11 into PostgreSQL is.
  - Basis:
    - SPEC item 14 D-89 criteria 1 and 4: every record reaches the target across outages, and a
      target that is down never fails a store write. Here a low-privileged user decides that a
      target stays down.
    - Design section 12, "What the copy protects against".
    - HOSTING-CHECKLIST B, user input validated before it reaches storage or another system.
  - Severity: HIGH. A Build-level user can switch off the external audit copy for everyone, keep it
    off, and fill the disk. The usual advisory label for DoS would be MEDIUM. I rate it higher
    because the copy is itself a security control, and it is the D-89 acceptance criterion.
  - Fix direction (core-dev):
    1. At the source: `RunRecordListener` stores `XmlChars.removeInvalid` names and values, as
       `IncidentService.storableParameters` already does (R1-01).
    2. At the writer, for lines already on disk and any other stream text: `DatabaseWriter` replaces
       U+0000 with U+FFFD in every bound text and array element, and in the JSON it binds
       (`payload`, `parameters`, `approver_changes`) before binding. The event's `eventId` stays the
       same, so a resend is still a duplicate.
    3. Optional: a batch refused with SQL state class `22` (data exception) names the offending
       event in the status. Today the status shows only "SQL state 22P05".
  - Proposed regression test (test-author, embedded PostgreSQL):
    - Given a database target and a job outside run control with a String parameter `P`,
    - When a build runs with `P` = `"a\u0000b"` and then a second build runs with `P` = `"ok"`,
    - Then both runs have a `bc_run` row and a `bc_event` row, the first value has no U+0000, and
      the target's status is Delivering.

## MEDIUM

None.

## LOW

- [S-42-02] `ops/export/TlsMode.java:15-18`, `ops/export/DatabaseWriter.java:144-153`,
  `DatabaseExportTarget/help-tlsMode.html`.
  **With `verify-ca` or `require`, someone in the middle can pose as the database and receive the
  writing role's password.**
  - `verify-ca`:
    - It uses `DefaultJavaSSLFactory`, so the chain is checked against the JVM's default trust
      store, which holds the public web CAs.
    - pgjdbc checks the host name only for `verify-full` (`MakeSSL.verifyPeerName`).
    - So any publicly trusted certificate for any domain passes, for example a free ACME
      certificate. libpq's `verify-ca` is meant for a private `root.crt`, where that is not true.
  - `require` accepts any certificate, as documented.
  - In both modes the impostor can ask for cleartext password authentication, and pgjdbc then sends
    the password. That is the credential of the audit copy.
  - The help text says only "the certificate is checked, but not the host name" and "a machine in
    the middle could pose as the server". An administrator reads that as a smaller risk than it is.
  - pgjdbc 42.7.11 has the fixed options that close the password part:
    - `requireAuth` ("`!password`" rejects cleartext);
    - `channelBinding`;
    - `gssEncMode` and `jaasLogin`. Today a server can make the driver try GSSAPI with the
      controller's Kerberos login.
  - Basis: design section 12 (Credentials, Transport); SPEC item 14 D-89 criterion 8 (passwords
    never appear).
  - Fix direction:
    - core-dev: add fixed `requireAuth=scram-sha-256` (or at least `!password,!md5`) and
      `gssEncMode=disable`. With them, no TLS mode can hand the password over in clear.
    - human (DECISIONS): either drop `verify-ca` (the JVM trust store makes it nearly `require`)
      or keep it.
    - ui-dev: if it stays, the help says that `verify-ca` accepts a certificate from any CA in the
      trust store for any name, and that `require` and `verify-ca` should be used only on a
      network you trust.
  - Test:
    - Given an embedded PostgreSQL whose `pg_hba.conf` asks for `password` (cleartext),
    - When Test connection runs with `require`,
    - Then it fails and the password never reaches the server.
    - Unit form: the connection properties built by `open` contain `requireAuth` without
      `password`.

- [S-42-03] `ops/export/ExportTarget.java:203-219` (`nameProblem`), `ops/export/ExportCursor.java:102-104,202-205,245-252`
  (`file`, the name check in `read`, `text().trim()`), `config/BatchControlGlobalConfiguration.java:343,362`
  with `ops/export/RecordExporter.java:189-213` (rename order).
  **Some accepted target names cannot keep a cursor. The target then loses its position on every
  start and sends records from before its start point.**
  - Leading or trailing space: `nameProblem(" audit")` and `nameProblem("audit ")` return `null`.
    The cursor is written with the space, but `read` trims the `<target>` text. Probe:
    `Unreadable: names another target` for both, `ok` for `audit`. The result:
    - every restart "loses its position";
    - sending restarts from the oldest retained month with a full snapshot, whatever start point
      was chosen;
    - retention stays held, and the Manage Jenkins warning stays on.
  - Case-only rename on a case-insensitive file system (Windows, default macOS). This is reasoned,
    not run.
    - `PathCodec.encode` keeps letters, so `Audit` and `audit` share one file.
    - The save writes `audit.xml` (`writeFirstCursors`, `:343`) and then deletes `Audit.xml` for
      the removed name (`apply`, `:362`). On such a system both are the same file.
    - The new target starts with a lost position and ignores its start point.
  - Windows device names: `NUL`, `CON`, `AUX`, `PRN`, `COM1`–`COM9` and `LPT1`–`LPT9` pass
    `nameProblem`, and `ExportCursor.file` gives `targets/NUL.xml`. Not verified on Windows.
  - Impact: records older than the chosen start point ("from now", "from month M") reach the
    receiver after all. The design keeps a start point so that past records do not reach a new
    receiver. Endless resends and retention holds follow too.
  - Basis: design section 9 ("Applied once", "Fixed afterwards"); HOSTING-CHECKLIST B, user input in
    file paths.
  - Fix direction (core-dev):
    - Refuse leading and trailing white space in `nameProblem`, and do not trim in `read`.
    - Name the cursor file after a case-folded, device-safe form, for example
      `t-` + `PathCodec.encode(name.toLowerCase(Locale.ROOT))`. Names are already unique without
      case.
    - In a save, delete the removed targets' cursors before the added targets' first cursors are
      written.
  - Test:
    - Given a target saved as `"audit "` with start point "From now" and a run record from before
      the save,
    - When the save is made (or the worker restarts),
    - Then either the name is refused, or no position-lost warning appears and the earlier run
      record is never sent.
    - The same check for a rename `Audit` to `audit`, with the case-insensitive part skipped where
      the file system is case-sensitive.

- [S-42-04] `ops/export/ExportTarget.java:256-267`, `ops/export/DatabaseExportTarget.java:167-171`,
  `config/BatchControlGlobalConfiguration.java:545`.
  **The CONFIG_CHANGE record holds more than the design allows.**
  - It carries `host`, `port`, `database`, `schema`, `tlsMode` and credential ids. Design section 8
    (`DESIGN-RECORD-EXPORT.md:372-373`) says a save that changes a target writes `CONFIG_CHANGE`
    "with field names only".
  - Every `ViewHistory` holder sees the audit database's address and the credential ids, and so
    does every export target (change records are exported) and `changes.csv`.
  - There is no secret in the record, and D-88 records channel credential ids the same way, so
    this is LOW.
  - Basis: design section 8, Recording; HOSTING-CHECKLIST B, information disclosure.
  - Fix direction: one of the two, decided by the human:
    - (a) core-dev records the kind, name and the names of the changed fields only. The start point
      of a new target stays, as section 9 requires.
    - (b) the design text is amended to "settings and credential ids, never a password, URL or
      secret", which the code comment at `:543-544` already says.
  - Test, for (a):
    - Given an administrator who adds a database target with host `audit-db.internal`,
    - When the configuration is saved,
    - Then the CONFIG_CHANGE detail names `host` but does not contain `audit-db.internal`.

- [S-42-05] `ops/export/DatabaseExportTarget.java:308-324` (`doCheckCredentialsId`),
  `ops/export/DatabaseWriter.java:728-739` (Test connection), `DatabaseExportTarget/help-credentialsId.html`.
  **Two checks the integrity of the copy relies on are missing.**
  1. A Global-scoped Username with password credential is accepted silently. The webhook kind warns
     with `GLOBAL_WARNING` (S-41-04). With Global scope, any job's author can read the writing
     role's password through `withCredentials`. The role has `INSERT` on `bc_event` and `UPDATE` on
     the current tables, so that author can add fake events and rewrite current rows.
  2. Test connection never says that the role has `DELETE`, or `UPDATE` on `bc_event` and the
     history tables. Design section 12 builds "past rows cannot be changed" on those rights being
     absent. The help even says it reports whether the role may "delete", but the code checks only
     `INSERT` and `INSERT, UPDATE`.
  - Basis: design section 12, "What the copy protects against"; HOSTING-CHECKLIST B, secrets.
  - Fix direction:
    - core-dev: return the same scope WARNING in `doCheckCredentialsId`.
    - core-dev: in `test`, warn when `has_table_privilege(..., 'DELETE')` holds on any `bc_*`
      table, or `'UPDATE'` holds on `bc_event` or a history table.
    - ui-dev: make the help match.
  - Test:
    - Given a Global-scoped credential `g` and a System-scoped `s`, When an administrator POSTs the
      check, Then `g` gives WARNING and `s` gives OK. A Manage-only user gets OK with no message.
    - Given a role granted `DELETE` on `bc_run`, When Test connection runs, Then the answer is a
      warning that names `DELETE`.

- [S-42-06] `ops/export/WebhookWriter.java:95-98` (`http` allowed to a loopback host),
  `ops/WebhookPoster.java:288-293` (`ProxyConfiguration.newHttpClientBuilder()`).
  **Plain `http` to a loopback receiver goes through the Jenkins proxy.**
  - Core 2.568.3's `JenkinsProxySelector` bypasses only the configured `noProxyHost` patterns. It
    has no built-in loopback rule (`javap` shows only `isExcluded(host, noProxyHost)`).
  - With a proxy configured and no `127.*|localhost|[::1]` exclusion, a target such as
    `http://127.0.0.1:9000/hook` sends every signed batch in clear text to the proxy. The proxy then
    delivers it to its own `127.0.0.1:9000`.
  - The SPEC exception ("`http` only to a loopback address") assumes that the traffic never leaves
    the controller.
  - Basis: SPEC item 14 D-89 criterion 2; design section 12, Transport.
  - Fix direction (core-dev): for a loopback URI, build the client with `HttpClient.Builder.proxy(
    HttpClient.Builder.NO_PROXY)`, or simply without the Jenkins proxy. The rule stays limited to
    loopback, so this cannot widen SSRF.
  - Test:
    - Given a recording proxy set as the Jenkins proxy with an empty `noProxyHost`, and a webhook
      target `http://127.0.0.1:<receiver>/hook`,
    - When a batch is sent,
    - Then the receiver gets it and the proxy sees no request.

## INFO

- [S-42-07] `ops/export/ExportTarget.java:222-251`. `isLoopback` trusts the name `localhost`
  without resolving it. On every supported platform the hosts file maps it to loopback, and
  pgjdbc and the HTTP client resolve it the same way. A system whose resolver sends `localhost` to
  DNS would send a `disable` connection, or an `http` batch, off the host.
  - If wanted, check at connect time that every resolved address is loopback.
  - All literal forms are handled conservatively; see the fine list.

- [S-42-08] `ops/export/RecordExporter.java:1167-1174,1304-1334` and
  `store/ExportingStore.java:192`. Memory grows with the store:
  - A snapshot pass (a new target, a lost position, every Resend) loads every stored entity, with
    incident log tails, into one list per target, and keeps it until the pass ends.
  - `State.last` keeps one entry per entity exported in the session. Entities that retention
    deletes are not dropped from it.
  - Only an administrator can start a pass, and the cost is in proportion to the store. If wanted,
    page the pass by id and prune `last` when retention deletes an entity.

- [S-42-09] `config/BatchControlConfigurationLink.java:181-191` with
  `ops/export/RecordExporter.java:404-416`.
  - `isSaved` is also true for an applied target whose worker has not started (before
    `@Initializer` `JOB_CONFIG_ADAPTED`).
  - `resend` then throws `IllegalArgumentException("Unknown record export target")`. That gives an
    administrator a 500 page with a stack trace.
  - There is no secret in it. Answering 404 or 503 would be tidier.

## Checked and found to be fine

Web methods and permissions:
- All 17 new web methods were reached by grep.
  - `doExportRetry` and `doExportResend` (`BatchControlConfigurationLink.java:165-167,180-182`),
    `doTestConnection` (`DatabaseExportTarget.java:331-335`) and `doSendTestBatch`
    (`WebhookExportTarget.java:189-192`) have `@RequirePOST`, and
    `Jenkins.get().checkPermission(Jenkins.ADMINISTER)` is their first statement.
  - The 13 `doFill*`/`doCheck*` methods (`ExportTarget.java:375-411`,
    `DatabaseExportTarget.java:208-324`, `WebhookExportTarget.java:133-181`) are `@POST` and test
    `hasPermission(ADMINISTER)` first. Without it they answer an empty list, OK, or only the
    submitted credential id, so nothing is enumerated.
  - The permission is global and no job scope is involved. The basis is CLAUDE.md and checklist B
    items 1–3.
- CSRF:
  - Core's `f:validateButton`, list-box fill and `c:select checkMethod="post"` all POST with the
    crumb.
  - `ui/exportTargets.js:109-126` builds its own form and calls `crumb.appendToForm`.
  - CrumbFilter enforces the crumb on every POST.
- A `BatchControl/Manage` holder cannot change targets.
  - `configure` removes `exportTargets` and the `exportTargetsShown` marker before any `bindJSON`.
    It replaces the list only under `mayConfigureChannels()` (Administer)
    (`BatchControlGlobalConfiguration.java:274-286`). `draftOf` follows the same rule.
  - The gate covers both the plugin page and core's `manage/configure`.
  - Hetero binding is limited to `ExportTarget.all()` descriptors.
- What a non-administrator sees:
  - The read-only table shows name, kind, a status label, held months, categories, the diffs flag,
    the start point and the last delivery. It has no host, credential or failure text
    (`config.jelly`, `ExportScreens.TargetView`).
  - The held-months line names targets, as designed.
  - The three administrative monitors keep core's default `getRequiredPermission()` = ADMINISTER.
  - `exportScreens()`, `exportStatus(String)` and the `Map`/`List` getters are not routable views.

SQL, the JDBC connection and TLS:
- SQL injection:
  - Every value is bound.
  - The schema matches `[a-z_][a-z0-9_]{0,62}` and is quoted (`DatabaseWriter.java:125-130`).
  - `qualified`/`identifier` check the schema again, along with every table and column name, which
    come from the fixed `ExportFields`/`CURRENT` tables (`:400-417`).
  - The DDL takes only the quoted schema and creates plain tables, with no functions, grants or
    `SECURITY DEFINER`.
  - No event value is ever part of SQL text.
- JDBC properties:
  - The URL is built from the regex-checked host, an `int` port and the URL-encoded database.
  - Probe: the database `x?socketFactory=evil.Factory&sslfactory=evil.Ssl&loggerFile=/tmp/x&options=-c search_path=evil`
    parses to `PGDBNAME` only, with no other property.
  - The properties are fixed keys (`user`, `password`, `sslmode`, `sslfactory` as a fixed class
    name, timeouts, `ApplicationName`). Nothing sets `socketFactory`, `sslpasswordcallback`,
    `authenticationPluginClassName`, `loggerFile` or `sslhostnameverifier`.
  - The driver is called directly, not through `DriverManager`.
- TLS:
  - `verify-full` and `require` against a server without TLS are refused with `08004` (probe;
    T-14-17). There is no fallback to plain.
  - `verify-full` checks the host name (pgjdbc `MakeSSL`).
- Loopback rule (probe of the real `isLoopback`):
  - `true` for `localhost`, `LOCALHOST`, `127.0.0.1`, `127.000.000.001` (JDK parses it as
    127.0.0.1), `::1`, `[::1]`, `::ffff:7f00:1` and `0:0:0:0:0:0:0:1`.
  - `false` for `localhost.`, `localhost.evil.com`, `127.0.0.1.nip.io`, `127.1`, `0x7f000001`,
    `2130706433`, `::ffff:127.0.0.1`, `fe80::1%lo0`, `[::1` and `localtest.me`.
  - No name lookup: the IPv6 branch takes only `[0-9a-f:]` strings, and the JDK refuses a bad
    literal without DNS.

Webhook and SSRF:
- The URL must be `https`, or `http` to a loopback host. It is checked at save and again before
  every POST (`WebhookWriter.java:80-82`), on the parsed host, so `http://127.0.0.1@evil.example/`
  is `evil.example`.
- No redirects are followed, the response body is discarded unread, and `Retry-After` is capped at
  the last backoff step (`RecordExporter.java:1097-1101`).
- Test connection and Send test batch work as a reachability probe, but only for administrators.

Secrets:
- The password goes only into the driver `Properties`.
- Failures are an SQL state, a fixed text, `HTTP n`, or D-88's kind plus a credential id
  (administrator-only screens and logs).
- `describe()`/`toString()` carry ids only.
- No `getPlainText`, URL or secret reaches a log, status, FormValidation, change record or event
  (grep of every `LOGGER`, `FormValidation` and `throw` in the slice).

Exported content:
- `data` is built from the `ExportFields` table, and internal fields map to `null`.
- Parameters are the masked text of D-72 (`RunRecordListener:99`, the `RunRequest.parameters`
  map).
- `saveNewRunRequest` captures the request, not the `values`.
- Configuration snapshots and `*.values.xml` are `NOT_EXPORTED`.
- Diffs (`ExtendedReadRedaction` via `FileStore.readDiff`) and `logTail` are sent only with
  `includeDiffs` (`RecordExporter.java:800-802,826-828,851-853`).

Files:
- The cursor path is `PathCodec.encode`, then `resolveUnder`. Probe: `a/../b` gives
  `a%2F%2E%2E%2Fb.xml`, and `..` gives `%2E%2E.xml`.
- Outbox and month files are named from a `YearMonth`.
- The cursor XML is parsed with `disallow-doctype-decl` and secure processing (no XXE).
- A crafted or mismatched cursor (wrong name, negative offset, bad hash, file too short) becomes a
  lost position and never a skip.
- Torn lines are never read, and the next append ends them first.

Plugin and build:
- Optional dependency:
  - Only `PostgresConnector` links `org/postgresql` (`javap` of every built class).
  - The manifest lists `postgresql-api…;resolution:=optional`.
  - `isDriverAvailable` gates every use, and the worker survives a `LinkageError`.
- XSS:
  - All 10 new or changed Jelly views are `escape-by-default='true'`.
  - There is no `<j:out`, `escapeXml="false"`, `innerHTML` or `*WithMarkup` in the slice (grep).
  - Target names, months and failure kinds appear as text or escaped attributes.
  - The JS uses `textContent`/form values, and core 2.568.3's dialogs set the title and message
    with `innerText` (`app.js`).
- `ACL.SYSTEM2`:
  - The new point is `DatabaseExportTarget.java:237-242`. It runs after the Administer check and
    has a reason comment.
  - The rest is D-88's `ChannelCredentials.find`: root context, by the configured id.
  - No new `ACL.as2`.
- `@Restricted(NoExternalUse.class)` is on every new public class. SpotBugs reports 0.
  `.github/workflows/jenkins-security-scan.yml` exists.
- XStream: `config.xml` gains `ExportTarget` POJOs and enums only. Nothing is `Serializable`, and
  `appliedExportTargets` is transient.
- CSV: the resend record's detail starts with fixed text, so a target name cannot start a cell.
- Threads:
  - Each target has one daemon thread. It is stopped on removal and at `@Terminator` (join 5 s).
  - Blocking JDBC I/O is bounded by `socketTimeout=60`.
  - The webhook client is created and shut down per POST.
- JCasC: `setExportTargets` runs the same `exportTargetsProblem` as the form, and only an
  administrator applies JCasC.

## Unconfirmed

- S-42-02: the `verify-ca` behaviour is reasoned from pgjdbc `MakeSSL` and JSSE defaults. It was
  not run with a public-CA certificate.
- S-42-03: the case-only rename and the Windows device names were not run on a case-insensitive
  or Windows file system.
- Stapler routing from `…/configuration/exportTargets/0/…` to a target object. I expect
  TypedFilter to refuse it. If it is allowed, `config.jelly` without `instance` shows no values.
- Whether `localhost` can resolve off-host on a supported platform (S-42-07).
- The full test suite was not run.

## Request: src/main/java/io/jenkins/plugins/batchcontrol/listener/RunRecordListener.java (core-dev) S-42-01: store run record parameters through `XmlChars.removeInvalid`, as incidents do
## Request: src/main/java/io/jenkins/plugins/batchcontrol/ops/export/** (core-dev) S-42-01 NUL neutralised in `DatabaseWriter` binds and JSON; S-42-02 fixed `requireAuth`/`gssEncMode` properties; S-42-03 name rule (no leading or trailing space), case-folded and device-safe cursor file name, no trim in `ExportCursor.read`; S-42-05 Global-scope warning and DELETE/UPDATE warning in Test connection; S-42-06 no proxy for loopback webhook URIs (in `ops/WebhookPoster.java`); S-42-09 404 or 503 instead of an exception
## Request: src/main/java/io/jenkins/plugins/batchcontrol/config/BatchControlGlobalConfiguration.java (core-dev) S-42-03 delete removed targets' cursors before writing added targets' first cursors; S-42-04 (a) if the human chooses it
## Request: src/main/resources/io/jenkins/plugins/batchcontrol/ops/export/DatabaseExportTarget/help-tlsMode.html, help-credentialsId.html, ExportTarget/help-name.html, WebhookExportTarget/help.html (ui-dev) S-42-02 wording on `verify-ca`/`require`; S-42-05 Test connection wording and System scope; S-42-03 name rule; S-42-06 proxy note if the fix is not taken
## Request: src/test/**, docs/TEST-MATRIX.md (test-author) the regression tests proposed for S-42-01 to S-42-06
## Request: docs/DECISIONS.md (human) S-42-02 keep or drop `verify-ca`; S-42-04 "field names only" (fix the code) or amend the design text
## Request: docs/LIMITATIONS.md, docs/USER-GUIDE.md (release-manager) a receiver that writes PostgreSQL `jsonb` must handle `\u0000`; `require`/`verify-ca` only on a trusted network; add loopback to the Jenkins proxy's no-proxy list until S-42-06 is fixed
