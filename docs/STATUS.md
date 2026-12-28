# 진행 상태

메인 세션만 이 파일을 갱신한다. 최신 항목이 위.

형식:
```
## YYYY-MM-DD HH:MM — Phase N / 슬라이스 Sn
- 위임: <에이전트> ← <작업 한 줄>
- 결과: <산출물 경로>, <게이트 판정>
- 대기: <사람 확인 필요 사항 또는 없음>
- 미해결 요청: <경로> <내용> (있으면)
```

---

## 2026-12-23 — Issue queue, #166, per-feature docs and D-86 merged
- Issue queue of 2026-12-21 merged, each fork-green and admin-merged (owner rule of 2026-12-22):
  - #167 (#228), the e2e section P/N settle fix (#230), #169 (#229), #165 (#231), #168 (#232), #164 (#233), #107 (#234).
- claude-36: #227 (D-88a chat cards) merged and release 1936.ve64a_9a_de5564 cut from main e64a9ade; demo pinned to it (#238).
- #166 merged (#235): the role variant forwards role-strategy's principal search (T-02-220, T-02-221, note 427). Unreleased.
- Per-feature documentation merged (#236): `docs/features/`, 22 pages and an index.
  - Five writers, then three independent reviewers checked every page against the code; about 30 findings fixed.
  - Behaviour that is still an open decision (P-08, P-09, P-13/P-14, P-15, T-07-25, D-13 and the `ACTIVATED` records) is marked as current behaviour that may change.
  - `docs/features/` is not in the CLAUDE.md ownership table yet.
- D-86 Administrator checks merged (#239), no longer held: the October branch cherry-picked onto main plus the polish the owner approved then.
  - AdminChecksTest red 6/6 on the test-only commit, green with the implementation; e2e `r27-admin-checks` in "admin and role strategy".
  - The changed-under-a-window items are a table with 8-character window ids; four tests and four e2e scripts read table rows now (16 tests fail with the old selectors).
  - T-08-282 names its job `q'x'y` on Windows.
  - CI: the Windows record export job failed once with MariaDB not starting in 30 s; it passed on a rerun.
- Waiting for the owner (found while writing the docs):
  - SPEC/ARCHITECTURE text behind settled decisions: SPEC 10 (D-67), SPEC 5 and D-57 (D-38a), the ChangeRecord type list, ARCHITECTURE ID format (D-68), "JCasC later", windows matrix-only (D-35a).
  - SPEC 13 (incident notification), 14 (request API) and 15 (multi-step approval) promise more than their criteria; three unrelated criteria sit under item 15.
  - P-02 (permission implication) as documented in `docs/features/reference/permissions.md`.
- Open requests: USER-GUIDE and LIMITATIONS 59/72 predate D-88a; LIMITATIONS 32; help files for runControlEnabled, emailNotifications and channel events; TEST-MATRIX 407-408 (LIMITATIONS 93), T-06a-16, T-10-06.

## 2026-12-22 — Chat cards: Slack status card merged (#224); Teams and Google Chat slimmed, D-88a
- #224 merged (cd3041c6), owner decisions of 2026-12-21 and 2026-12-22:
  - the Slack status-colour card (design 7, T-13-134..140, note 419);
  - one role per line;
  - checked on the demo's real Slack workspace.
  - Its matrix note moved from 416 to 419 after #223 took 416..418.
- `feat/chat-cards-slim` (fork PR YongGoose/batch-control-plugin#84) carries:
  - the owner-approved SPEC 13 criterion 3 and D-88a (1909e192): chat messages name the designated approvers only until someone decides; the generic webhook keeps them;
  - Teams: a status band (`Container` style by state);
  - Google Chat: the event in the header, no subtitle, no labels;
  - all three: the short id and a button that says what to do (design 7, da00585a).
- Tests: T-13-141..144 and changed rows (note 424).
  - Red run: 13 of 36.
  - After the implementation all 13 `Channel*Test` classes pass, 121 tests.
  - e2e r31 updated.
  - The demo Slack shows an approved card without the approvers line.
- Not covered: Teams and Google Chat in a real client (payload tests only).
- Next: upstream PR and merge, then a release (owner approved), the demo back on the release, and the `demo/` pin bumped from 1545.

## 2026-12-21 — D-89 merged (#221); MySQL / MariaDB (#220) ready for review
- #221 merged on 78 of 78 green after the owner approved D-89a and the ARCHITECTURE text (e039cd6f). Its first run on that head failed two ways, and neither was a D-89 defect:
  - the e2e casc-db compare read the stream files before the rows, fixed in a47a7143;
  - `RequestBodyCapTest` T-05-64 failed on Windows, the second sighting of #107 (recorded there).
- README refresh merged (#222). Contributor PR #201 merged (#195 closed); #197 assigned to its contributor as promised.
- #220 on `feat/export-mysql`, merged with main:
  - JUnit T-14-97..129 green; Docker e2e 61 of 61 (e2e-24, MySQL 8.4/9.7, MariaDB 10.11/11.4/11.8);
  - USER-GUIDE steps run verbatim 39 of 39 (`r32/guide.py`, guide fixes e13cb8c6 and 5bd02ce3);
  - security-43: no blocker, both LOW fixed (S-43-01 with T-14-129, S-43-02);
  - F-10: MySQL needs verify-full to a remote host; MariaDB works in every mode.
- e2e section Y (491cfb5f): a MariaDB outage, a SIGKILL of Jenkins and a Resend with MySQL / MariaDB targets, 17 of 17. The duplicate-key path (1062) is now proved on real servers.
- Human-only texts in 01e9dde7, as approved by the owner: D-89b, SPEC 14 "PostgreSQL, MySQL or MariaDB", and ARCHITECTURE §3.
- Not covered: a graceful restart and JCasC with MySQL targets (the same cursor code as K and O); mysql_clear_password, Kerberos and GSSAPI; `record-export-read-only.png` still shows "Database".
- Next: fork PR, then the upstream PR. Afterwards the open issues one at a time (#170, #167, #165, #164, #168, #169, #180, #107), single agent.

## 2026-12-21 — D-89 ready for review; MySQL / MariaDB (#220) started
- test-author ← c6c6e52b: T-14-96 (note 415). One save that changes a database target's schema, TLS mode and credential keeps its cursors and sends nothing again. The run uses the embedded PostgreSQL with TLS. 96 `Export*Test` pass.
- Fork PR YongGoose/batch-control-plugin#74 on c6c6e52b: 63 of 63 checks green.
- Upstream PR jenkinsci/batch-control-plugin#221 is open (head YongGoose:feat/record-export).
- Waiting on the owner before the merge: D-89a in DECISIONS and the storage text in ARCHITECTURE §2, §3 and §5. The proposed text is in the session scratchpad, `human-proposals-d89.md`.
- #220: owner request "이거 진행하고 mysql등 다른 db에도 추출할 수 있게 하자". Branch `feat/export-mysql` is stacked on feat/record-export.
  - release-manager researched the MySQL and MariaDB drivers. Chosen: one kind, "Database (MySQL / MariaDB)", using MariaDB Connector/J from the optional `mariadb-api`. `mysql-api` is not used (its Connector/J has open CVEs and only a deny-list).
  - Design §11a (e3d4c1a3).
  - release-manager ← 0343d39d: `mariadb-api` at the BOM version (3.5.10). The driver is loaded by name and must be 4.0.0 or later at run time. Tests use driver 4.0.0 and MariaDB4j 11.4.5.
  - Proposed for the owner: D-89b, the SPEC line 248 wording, and ARCHITECTURE §3.
  - Next: test-author red rows (T-14-97..), then core-dev, ui-dev, e2e with MySQL 8.4 and MariaDB 11.4, reviews and the guide. SQL Server comes later as another dialect. Oracle is out (no driver plugin).

## 2026-12-21 — D-89 resumed: CI, e2e-24, security-42, spec-review-d89
- Owner said "계속 진행해" (2026-12-20): resume after the screens.
- core-dev ← abec8562: every export descriptor fill/check answers POST and Overall/Administer only (the open request above).
- CI: fork PR YongGoose/batch-control-plugin#74 (feat/record-export).
  - release-manager ← 3afa2af5: the `record export` shard group (`Export*Test`).
  - T-14-28 failed on both JDKs (5.7 s against 4 s). test-author measured it: the web layer's cold start, the same with no target. The fix (c48a5fcd) warms the web layer with an untimed page view and keeps the bound.
- e2e-tester ← 8705c215..cb53ce3d: unit `r32-export` (sections A to U, 141 checks; PostgreSQL 17 with TLS, six roles, a webhook receiver), report `docs/reports/e2e-24.md`, nine guide images.
  - abec8562: 129 pass, 12 fail.
  - 7a616185 (security-42): 138 pass, 3 fail.
  - main: red at the first D-89 check.
  - Defects F-2 (`bc_run` dropped a reused run id) and F-4/F-5 (the writer needs SELECT, which Test connection did not ask for). The design was amended (c2ac833c).
- security-reviewer ← security-42: no blocker, 1 high (a NUL in a build parameter stopped every database target), 5 low, 3 info.
  - Main session rulings: keep `verify-ca`; CONFIG_CHANGE names fields only; md5 stays accepted.
  - test-author ← 1e97feaf (T-14-64..75). core-dev ← 6684a197..7a616185. ui-dev ← c7a34e04 (help).
- spec-guardian ← spec-review-d89: BLOCKED on SG-D89-01 (the loopback proxy bypass also reached D-88 channels), 2 major, 11 minor.
  - Rulings, so that SPEC need not change: the bypass is export only; run records are stored as before; export skips lines above 1 MiB as SPEC 4 says.
  - Design amended in 2d09e8f7. test-author ← 6c683244 (T-13-133, T-14-76..95, note 412). core-dev fixing now.
- This work is on `feat/record-export-sec` (worktree `rv`) and is merged into `feat/record-export` once it is green.
- Waits for the human: D-89a in DECISIONS and ARCHITECTURE §2, §3, §5 (storage of `export/`), text proposed in scratchpad `human-proposals-d89.md` (from spec-review-d89 (e)).
- Open requests:
  - release-manager: USER-GUIDE "Record export" (with the e2e-24 images, GRANT SQL, scram-sha-256 roles), LIMITATIONS (crash window, cross-stream order, diff masking, disk growth while held, lost cursor resends, U+0000, driver 42.7.11, refused auth methods, lines above 1 MiB), README.
  - UX notes from e2e-24 and ui-dev wait for the owner.

## 2026-12-19 — D-89 implementation started (record export, both kinds)
- Owner request (after the design): build it, test it with Docker in many scenarios, and write a guide that makes it easy to use.
- Frozen names for every agent: scratchpad `export-contract.md` (packages `ops.export` and `store.ExportingStore`, form and JCasC fields, the four web methods, `RecordExporter`/`ExportStatus`, the DDL path `ops/sql/postgresql/V1__tables.sql`, timing properties). Matrix rows `T-14-01..`, notes from 408.
- Order, one writing agent at a time: release-manager (pom: optional `postgresql-api`, embedded PostgreSQL for tests) → test-author (red) → core-dev → ui-dev → gate → e2e-tester (`compose.export.yml`, PostgreSQL with TLS and a webhook receiver) → security-reviewer and spec-guardian → release-manager (USER-GUIDE, LIMITATIONS).
- Deferred request: ARCHITECTURE §5 (storage) should list `export/outbox/` and `export/targets/` (human-only file).
- Delegated so far:
  - release-manager ← ca4e169e: optional `postgresql-api` (42.7.11), embedded PostgreSQL 15.20 for tests (zonky 2.2.3, five platforms). The verify modes use the Java trust store (3cf68d72).
  - test-author ← faee265e: T-14-01..63, note 408; then bb978ed4, note 409: four premises core-dev reported, all accepted (recording needs a switch on per D-13; model fields by reflection only; a diff's ` </project>` context line; the resend's own change record).
  - core-dev ← 396d1ca8..d74a24e1: `ExportingStore`, the outbox and reconciliation, `ops.export` (targets, `RecordExporter`, database and webhook writers, `PostgresConnector`, `ExportFields`, three monitors), `V1__tables.sql`, the configuration and the retry/resend endpoints, the retention hold.
  - ui-dev ← 0e608e1d, 7f662006: the "Record export" entry, the two target blocks, status lines, Retry now / Resend dialog / remove confirmation, the held-months line, the three monitor messages, the read-only table, help for every field.
  - Main session: design refinements from note 408 (3067a9a4: a mismatched cursor restarts at the oldest retained month; no closed entity deleted during a snapshot pass), 17079080.
- Results (local, JDK 25, ASCII worktree): `Export*Test` 63/63; 282 tests in the export, channel, configuration, form, monitor and retention classes, 0 failures; `-DskipTests clean verify` and SpotBugs clean. The full suite has not run.
- Stopped after the screens on the owner's instruction (2026-12-20, "화면까지만 하고 멈춰"). Not done: the full gate, the Docker e2e (brief ready: unit `r32-export`, scenarios A–O), security-reviewer and spec-guardian, USER-GUIDE and LIMITATIONS, the PR.
- Follow-up (owner, 2026-12-20): #220, a MySQL / MariaDB target writing the same `bc_*` tables (driver from `mysql-api` or `mariadb-api`, a dialect seam in the writer).
- Open requests:
  - core-dev: a permission check (or an empty answer without Overall/Administer) on `doFillTlsModeItems`, `doFillStartPointItems`, `doCheckHost`, `doCheckSchema`, `doCheckTlsMode`, `doCheckName`, `doCheckStartMonth` (ui-dev).
  - ui.html differs from the screens in eight places (absolute times, no "added on" date, backfill without a range, the action row, the always-shown Enabled hint, no Database entry without the driver plugin, an extra lost-position line, Retry now only when not delivering); five UX notes wait for the owner.

## 2026-12-19 — D-89: record export to an external store (design only)
- Asked by the owner: keep a copy of the records in a database, "a kind of CDC". Designed with the owner over four AskUserQuestion rounds and two follow-ups: `docs/DESIGN-RECORD-EXPORT.md`.
- Recorded: D-89 in DECISIONS, nine acceptance criteria under SPEC item 14. Path ownership: the DDL resources `ops/sql/` to core-dev.
- Two kinds of target: a PostgreSQL database that Jenkins writes directly (as Pipeline Maven Integration does), into 13 fixed `bc_*` tables with a versioned DDL, as Spring Batch fixes its job repository tables; and a signed webhook. A first version with an official receiving server was dropped the same day.
- The code waited for #210 (D-88), whose HTTP delivery the webhook kind reuses. #210 was merged on 2026-12-19, so D-88 precedes D-89 in DECISIONS.

## 2026-12-19 — CI flakes: T-13-84's unsettled form (note 407) and def07's core page error
- Seen on fork PR #72 (head 0d0a05f8); a rerun of the same commit was green. Neither failure touches the payload change.
  - T-13-84, JDK 25 shard "chat and webhook channels": `fixture: manage/batch-control-configuration/ did not settle within 60 s: [a prototype container (.to-be-removed) is still in the form]`. This is its third CI failure (notes 402, 403).
  - E2E `def07` ("crawl and ui checks"): core's header.js breadcrumb page error (e2e-13 U-1) failed the "H console/HTTP>=400 on history pages" check. H1 tolerates U-1 for every other driver; def07 had its own filter without it.
- Delegated, in parallel (disjoint paths), branch `test/ci-flake-guards` from b57faec9:
  - test-author ← note 407, 08fdf094 (`ChannelFixtures`, TEST-MATRIX).
    - Cause found outside the plugin: an HtmlUnit 5.4.0 race. `ScriptElementSupport.isExecutionNeeded` answers "no" without a word while a background `innerHTML` (here the credentials plugin's `checkCredentialsId` fill) is being parsed. So core's deferred `jsbundles/app.js` is skipped and the hetero-list prototypes stay.
    - Reproduced unstaged once in 500 opens under load (4 forks, 15 busy cores), with the CI signature: "HtmlUnit never ran 1 of the 16 scripts of the served markup: [jsbundles/app.js (defer)]".
    - The fixture now names why a page did not settle: readyState, skipped scripts, the containers left, pending fills and jobs, and script errors and console output via a new `ScriptLog`.
    - It opens the page once more only when HtmlUnit skipped one of the served scripts, with a "[note 407]" line on stderr. A second unsettled open still fails. A page that ran every script and does not settle fails as before. No row assertion changed.
    - Local: `Channel*Test` 109/0. Opens under load: 150 + 500 + 1000, and 500 without load. There was one second open, which settled; no failures. Red proofs: the race staged on both opens and on the first only; app.js served empty or 404 (no second open); the page replaced in its window.
  - e2e-tester ← edd670ea (`r14/def07.py`, `ci/h1_rules.py`, `ci/selftest_h1.py`, `e2e/README.md`).
    - def07's two console checks tolerate exactly U-1, through the H1 rule's own `matches()` (message plus leading stack frames). The same message with another stack, and any other page error, still fail.
    - The selftest fails against main's def07 and passes on the new one, and runs in CI through `test_selftest_content.py`. `shard.py check` OK; selftest 340 PASS, 0 FAIL (checked again by the main session).
- Not covered / open:
  - Note 407's second open covers `settingsForm` only, not `submitSettings`, the re-shown refused page of T-13-107/108, or the other HtmlUnit page fixtures. A later occurrence may skip a script other than `app.js`.
  - The HtmlUnit defect is not reported upstream.
  - Note 403's unexplained guard 400 may be this same race (a page in this state sends the container's inputs as nameless channels), but that run kept no page state.
  - Four other e2e console filters (round3, r16 lib, r15/shard `r15_problems`, r27 titles_revert) tolerate the U-1 message without its stack. Making them exact is stricter, so it is left for a decision.
- Open requests: none.

## 2026-12-19 — D-88 payloads match the published formats (note 406)
- Owner request: check that Slack, Teams and Google Chat really get the data. With no account on those platforms yet, e2e-tester captured the eight real bodies (test message and REQUEST_CREATED per type) of 605ecde5 at a mock receiver and checked them against the Adaptive Card schema, the Chat API discovery document, Slack's Block Kit rules and the generic webhook docs (HMAC recomputed). Nothing a platform would reject. The Teams card rendered cleanly in the Adaptive Cards Designer (main session, Chrome).
- Contract PC-1..PC-4 (scratchpad payload-conformance-contract.md), from the gaps found:
  - PC-1: Teams `attachments[0].contentUrl` is sent as JSON null (Microsoft's webhook schema lists it as required).
  - PC-2: Google Chat gets `fallbackText` = `Batch Control: <channel title>`, plugin strings only; still no top-level `text`.
  - PC-3: Google Chat card text sends line breaks as `<br>`, after the HTML escaping.
  - PC-4: docs. Google Chat turns http button links into https; the generic example uses a UUID request id (D-68).
- Delegated:
  - test-author ← T-13-127..132, note 406. Red 6 of 6 on f9eae6dd (no implementation); green with the fix.
  - core-dev ← ab6afda3 (TeamsChannel, GoogleChatChannel).
  - release-manager ← USER-GUIDE and LIMITATIONS (62 updated, 72 new), ad7b94c4.
  - main session ← DESIGN-CHAT-NOTIFICATIONS (f9eae6dd).
- Results: `Channel*Test` 109/0, SpotBugs 0 (local, JDK 25); the full suite is left to CI.
- Not covered:
  - real rendering on the three platforms (needs accounts; a free Slack workspace is the next step);
  - whether Slack shows `&` and `>` in `plain_text` as typed (Slack's docs disagree);
  - U+2028/U+2029 in Google Chat card text.
- Merged upstream as #218 (b57faec9), 74 checks green; on the fork the first run hit the two flakes above and the rerun was green.
- Open requests: none.

## 2026-12-19 — T-RT-22 proves the recovery ran while the executor was held (note 405)
- The open item of note 395 (#215): T-RT-22 (#203) released its executor hold 2 s after startup whether or not the deferred restart recovery had run, so a late recovery made the row pass without testing the overlap it is about.
- Delegated: test-author ← the guard (branch `test/rt-22-recovery-guard`, 7b88bf20; merged with main and renumbered from 404 to 405 in 54a0b22d after #216 took 404). The hold now keeps the executor until startup has completed and note 395's sentinel request has been recovered, then 2 s more, and the row fails ("fixture (note 405)") unless the recovery acted while the executor was held. Every existing assertion is unchanged.
- Results:
  - Red proof: with core's Timer held 35 s the row fails at the new guard, on the branch and on 7674b35b (before the #203 fix); on 7674b35b without the hold it fails at "exactly one build" (2 builds); main's unguarded row passes on 7674b35b with a 4 s hold, which is the gap.
  - Local (JDK 25): nine restart and recovery classes 3 runs of 25/0; T-RT-22 alone 5 of 5; `mvn clean verify` 1624/0, SpotBugs 0 on 7b88bf20. The merged result is left to CI.
- Merged upstream as #217 (17122e13), every check green (E2E skipped by the changes filter: tests only).
- Open (note 405, Limits): the signal is the sentinel's recovery, not the row's own request; a recovery that waits for the starting executor before submitting anything would fail the guard although SPEC allows it.
- Open requests: none.

## 2026-12-19 — CONFIGURE diffs apply core's Extended Read redactions
- `SecretMasker` masks encrypted `Secret` values and elements named after its four keywords. It did not apply the `ExtendedReadRedaction` extensions that core uses for the Extended Read view of `config.xml`. The credentials plugin registers one for `SecretBytes`, so the uploaded keystore of a certificate credential (`<uploadedKeystoreBytes>`) was stored and shown as its `SecretBytes` value.
- Delegated:
  - test-author ← T-09-95 and T-09-96 (note 404): a new CONFIGURE record, and a diff stored as earlier releases wrote it, both viewed by a user with only Overall/Read and BatchControl/ViewHistory.
  - core-dev ← `ConfigSnapshotListener` applies `ExtendedReadRedaction.applyAll` to both sides before masking and diffing. `FileStore#attachDiff` redacts a stored diff when it is read. A redaction that throws leaves the record without a diff.
- Results (local, JDK 25):
  - Red on main dd8b4d5f with only the test: 2 of 2, on the value assertions.
  - Green on the branch: 21 change-record, config-audit and store classes (87 tests), SpotBugs 0.
  - JDK 21, Windows and the rest of the suite are left to CI.
- Waiting on the human: the release; the cd workflow is run by hand.

## 2026-12-18 — D-88 follow-up: UX items and code-review fixes (#207, PR #210)
- Owner request: apply the D-88 UX notes, and run `/code-review high` on the branch. PR #210 stays unmerged until the owner says so.
- Contract: UX-1..UX-9 (e2e-22 UX observations, spec-review m-2/m-3, ui-dev notes) and R1..R7 (10 review findings, 8 accepted). No SPEC change; e-mail wording unchanged.
  - Not applied:
    - a generic "active / wants events without recipients" hook on `BatchControlNotifier`: it changes the ARCHITECTURE extension point, so it is a proposal for the owner;
    - one reused HttpClient: after R3 a POST lost on a stale pooled connection would not be retried.
  - Not changed:
    - the credentials dialog's Global default scope (credentials plugin);
    - reason off by default (D-88 privacy);
    - delete without confirmation (core).
- Delegated:
  - test-author ← T-13-101..126, T-E2E-89..92, note 400; red on 441cb947 (686c53ca).
  - core-dev ← 1202e0b3:
    - channel titles ("New request awaiting a decision", "Request routed to new approvers");
    - the warning time in the plugin clock's zone;
    - both positions named for a duplicate name;
    - credential labels `<id> (<description>)` / `<id> (not found)` and not-found / not-Secret-text warnings;
    - a default subscription stored as none;
    - R1 a partial configSubmit keeps the channels;
    - R2 queued deliveries follow the current settings;
    - R3 retry only what was never sent;
    - R4 JCasC gets the form's checks;
    - R5 at most two retries;
    - R6 shared descriptor code;
    - R7 the canceller from the record.
  - ui-dev ← 773821ab, 0f2909b2:
    - channel titles on the forms and the table;
    - duplicate marks and Escape on the add menu (`ui/channelList.js`);
    - a no-wrap read-only table in a scroll box;
    - `c:select` with Add;
    - help.
  - release-manager ← USER-GUIDE, LIMITATIONS 71 (new) plus 65 and 69, the shard comment (12d2b236), and the image alt texts.
  - e2e-tester ← `r31-channels` updated and extended (sections K, M), three images retaken, e2e-23 (ff92a6e1, 7a9d1048, fcca34db).
  - Main session: design doc §6, §8 (441cb947, 1c931e37).
- Results:
  - Local `mvn clean verify` on 31 channel, configuration, notification, mail and dependency classes: 158/0, SpotBugs 0.
  - e2e `r31-channels`: 105/0 on 1202e0b3, 71/34 on dabfb1ca.
  - The full suite and the e2e groups run on the fork's CI.
- CI fixes on PR #210 (no assertion changed):
  - T-13-72 (JDK 21, Linux and Windows): the fixture's 180 s stall cap ran out on a slow runner. The receiver now holds until the test releases it (f4dcbe7b, note 402).
  - e2e `r31-channels` section D: a driver race with core's fade-out removal (9095dacc).
  - T-13-84 (JDK 25, Linux): the guard save answered 400, and the reason was not logged. Not reproduced in about 55 local saves, including a JVM slowed about 5x. note 402's credential-list await could never fail; it is replaced by a check before each submit that the page matches its markup as served, and a refused save now names its reason (7c7271e4, note 403). The cause is still open; a recurrence will name it.
  - Merged `main` (#203, #204): `STATUS.md` and `TEST-MATRIX.md` conflicted; both sides kept.
  - Merged `main` again (#212-#215, 0f4f3a3a): STATUS, TEST-MATRIX and the e2e group files conflicted; both sides kept, main's first. main took matrix notes 386-388 and 395, so the D-88 notes 387-394 became 396-403. `r31-channels` is now the tenth e2e group (`shard.py check`: 83 units in 10 groups).
  - T-07-04 (`RestartRecoveryTest`) failed once on JDK 21. It was a race of the restart tests with the deferred recovery (#200), not D-88; it passed on re-run, and #215 fixed it on main.
- Not covered:
  - real Slack, Teams and Google Chat (unchanged; a free Slack workspace would allow a Slack check);
  - R4, R5 and R7 have no e2e red check (JUnit only).
- Waiting, owner's view on:
  - the new UX notes (e2e-23, ui-dev):
    - a new credential not selected after Create;
    - "Global" meaning the domain and then the scope;
    - positions named on blocks without numbers;
    - R2 drops only logged at INFO;
    - the read-only table repeating the default titles;
    - the Events column min-width ui-dev added beyond the contract;
  - ARCHITECTURE §2 m-8;
  - the notifier-hook proposal.
- Open requests: none.

## 2026-12-18 — D-88: chat and webhook notifications for approvers (#207)
- Owner request: notify approvers in Slack and other channels when a request is created. Design `docs/DESIGN-CHAT-NOTIFICATIONS.md` (prior art: Slack, Office 365 Connector, Interactive CI, Telegram, Mattermost and Google Chat notifier plugins, borrowed as patterns, no dependency on them); D-88, five SPEC 13 criteria and the ARCHITECTURE §2 row approved by the owner as drafted. Stage 2 (Slack app, per-person delivery) and folder-level approvers are deferred.
- Delegated:
  - release-manager ← `credentials` and `plain-credentials` as required dependencies; README, README.ko, USER-GUIDE "Chat and webhook notifications", LIMITATIONS 59–70 (71 added in the follow-up); the `chat and webhook channels` test shard.
  - test-author ← T-13-24..77 (red first), then T-13-78..100 for the review findings, T-E2E-82..88; notes 396–399.
  - core-dev ← `ops.NotificationChannel` with Slack (Block Kit), Teams (Workflows, Adaptive Card 1.4), Google Chat (cardsV2) and a signed generic JSON webhook; per-channel bounded executors, no redirects, Jenkins proxy, retries with `Retry-After`, `ChannelFailureMonitor`; webhook URLs as Secret text credentials, configurable by Overall/Administer only.
  - ui-dev ← the channel list in "Notifications and strategy", a read-only view for Manage-only users, the test button, the failure warning, help.
  - spec-guardian (spec-review-d88: BLOCKED on duplicate names and a stale dependency fixture) and security-reviewer (security-41: 0 high, 1 medium, 3 low) → fixed: duplicate and blank names refused; user text in chat payloads has U+2060 in addresses, domains and e-mail addresses so it cannot become a link (SPEC criterion 4 kept as written); bidi controls removed; a warning for Global-scoped credentials; removed channels retired; literal test sample ids; Slack unfurl off; caps applied before escaping; `empty credential` failure kind.
  - e2e-tester ← unit `r31-channels` (e2e-22), a ninth e2e group.
- Results: local `mvn clean verify` on the channel, configuration, notification, mail and dependency classes green (206 tests before the main merge, 109 after it; SpotBugs 0). e2e `r31-channels` 66/0 on the branch, 11/37 on main a05f81ef. The full suite on JDK 21/25 and Windows and the e2e groups are left to the fork's CI.
- Not covered: rendering and link behaviour on real Slack, Teams and Google Chat (security-41 S-41-10); the platforms' current menu labels in the USER-GUIDE.
- Waiting: owner's view on the UX notes (event labels written for e-mail, `c:select` with an "Add" button, UTC time in the warning, the stored default subscription when a new event is added) and on ARCHITECTURE §2 still saying one executor (spec-review m-8).
- Open requests: none.

## 2026-12-18 — Restart tests wait for the deferred recovery (note 395)
- Found on PR #210's CI (run 50239050924, attempt 1, JDK 21 Linux): T-07-04 failed with "the recovered approval must be submitted normally ==> expected: <1> but was: <0>"; the re-run passed. Since #200 (811ab9ea) the restart recovery submits from a timer once startup completes, so a restarted session's `waitUntilNoActivity()` could return before it.
- Delegated: test-author ← the sweep and the fix (branch `fix/restart-recovery-wait`, 04921ae0). Each restarted session now waits for the recovery's observable effect before its assertions:
  - T-04-02, T-07-04, T-RT-21, T-05-130 and T-04-24, and the guards of T-05-82 and T-05-131;
  - T-GAP-125: a late recovery counted the timeout from the moved clock;
  - the "no duplicate" checks of T-RT-17, T-05-87, T-GAP-123 and T-GAP-124 could pass only because they looked too early. They now wait for a recovered sentinel request first.
- Results:
  - Red proof: keeping core's Timer busy for 4 s after startup fails 8 of 16 of these tests on dd8b4d5f, and none on the branch. With the same hold, the other 30 restarting classes pass (93/0).
  - Local `mvn clean verify` 1606/0, SpotBugs 0 (macOS, JDK 25). JDK 21 and Windows are left to CI.
- Open: T-RT-22 does not check that the recovery ran while its executor was held; that needs a guard in its hold, not a wait.
- Open requests: none.

## 2026-12-18 — #206: an invalidated approval's starting build is aborted before its first step
- **Problem:** a rename, move (D-21) or delete (#38) ended a request INVALIDATED while an executor was starting its run. The build ran anyway: rename and move ran it to SUCCESS. On delete the build fired `onStarted`, so the request was marked EXECUTED and the first step ran before core's interrupt took effect.
- **Decided by the human (2026-12-18, "proceed as you recommend"):** abort the starting run. Recorded on issue #206.
- **Delegated:**
  - test-author ← T-07-20..26, notes 387 and 388:
    - Red on dd8b4d5f: rename and move (SUCCESS, step ran), delete and folder delete (EXECUTED, first step ran).
    - Guards: a run past `onStarted` keeps running and stays EXECUTED; a queued run is cancelled; with both switches off nothing is stopped.
  - core-dev ← `StartingRunStopListener`:
    - Its `RunListener#setUpEnvironment` stops an `AbstractBuild` whose request is INVALIDATED, or whose job is being deleted per core's `ItemDeletion`, which is registered after every veto. This happens before the workspace, SCM and steps, with `RequestInvalidatedInterruption`, so the build ends ABORTED.
    - `onStarted` does not mark EXECUTED during a deletion.
    - No new state and no store change. Pipeline is not covered (no `workflow-api` dependency), so it behaves as before.
  - release-manager ← LIMITATIONS item 7 (the starting-build exception and the Pipeline gap) and a cross-reference in item 30.
- **Results** (local, JDK 25):
  - The class 7/7 on two runs.
  - 45 neighbouring invalidation, rename/move/delete, recovery, expiry and gate classes (222 tests) green.
  - `-DskipTests verify` clean. JDK 21 and Windows are left to CI.
- **Settled with this entry** (the human took the recommendations):
  - The `ItemListener#onLoaded()` proposal is not taken. #211 closed the correctness gap, and the remaining window only affects test timing.
  - The #205 startup pass is kept.
- **Open, for the human:**
  - Pipeline coverage of #206 would need `workflow-api` as an optional dependency.
  - Whether D-21 invalidation should apply while run control is off: T-07-25 shows the request INVALIDATED while its run completes, unchanged from before.
- **Requests deferred:** ARCHITECTURE §2 row for the new listener (human-only file).

## 2026-12-18 — e2e-21: every user-reachable method that no e2e scenario ran now has a check
- **Question:** "are there places e2e misses, and does everything really work?"
  - The starting point was the JaCoCo record of the whole CI e2e suite on `main` a05f81ef: 72 plugin methods of three or more lines that no scenario ran, plus known gap 1, the crash-recovery resubmission.
  - Sorted into 34 A (a user can reach it), 30 B (a user cannot, each with its reason and its `src/test` cover) and 8 C (dead code).
- **Delegated:** e2e-tester ← a check for every A item.
  - Seven drivers in `e2e/r30/` and six CI units, run in a ninth CI group, "recovery and gap checks".
  - `crash.py` reaches known gap 1 on a real Jenkins: a SIGKILL 0.93 s after the approval, then one resubmission after the start.
- **Results:**
  - The whole group, run locally on a fresh stack: 81 PASS, 3 FAIL, 0 BLOCKED. The three FAILs are `surfaces.py` AJ, which reproduces #205. This branch merges #212's fix, so CI runs AJ against it.
  - Suspected bug 1 became #205, now #212.
  - Bugs found while reading the recovery and expiry paths around this audit: #203, #204 (both in #211) and #206 (decision pending).
- **Recorded, not acted on:**
  - The 8 C items are unused but do nothing wrong; removing them is left for a human call.
  - The 8 UX observations wait for human judgement (UX fixes only on request).
  - Core leaves a request naming a build that a kill before `build.xml` removed. The plugin never ran it twice.
- **Requests from e2e-21:**
  - #205 decision: the newest property wins, as the issue states.
  - Matrix row and fix: #212.
  - The LIMITATIONS request lapsed with the fix; item 59 covers the upgrade.
- **Open requests:** the C-item cleanup, deferred as above.

## 2026-12-18 — #205: a Pipeline properties step leaves one Batch Control property, in force at once
- Found by the e2e coverage-gap audit (e2e-21; `e2e/r30/surfaces.py` AJ). On a job that already carried the property, which is every job created while run control is on, a `properties([batchControl(...)])` step added a second copy. The configure page showed the step's copy, and the plugin enforced the old one until the job's next build.
- Decided by the main session, as the issue states: the step has the effect of a configure-page save. The newest copy wins, its settings are in force from the next start, and activation is unchanged.
- Delegated:
  - test-author ← T-06-119..126 and T-06a-116..118 (note 386). Red on a05f81ef: the property count, the enforcement, the lock case, the CONFIGURE record diff and the two-copy start. Guards: the configure-page twins, a job without the property, a one-copy start.
  - core-dev ← `NewestJobPropertyListener`. A save listener that runs before the change recording and the D-58 guard keeps only the newest copy, within the same save. A startup pass does the same for jobs that already hold two copies.
  - release-manager ← USER-GUIDE "Configure jobs" (the step is a configure-page save) and LIMITATIONS item 59 (the upgrade keeps the newest copy, which can relax a job whose enforced copy was stricter).
- Results:
  - Locally (JDK 25): both #205 classes green (11 tests, twice).
  - 263 classes around the job property, activation, change control and the D-58 guard (1184 tests) green.
  - JDK 21 and Windows are left to CI.
- Decided without a DECISIONS entry, reported to the human: the startup pass for jobs that already hold two copies.
- Open requests: none.

## 2026-12-18 — #203, #204: a run that an executor is starting counts as taken
- Found in a code review of #202. Core's `Executor.run` creates the build under the queue lock but copies the item's actions, the approval marker among them, onto it only after the lock. In that gap the run is on no queue item and on no marked build.
  - #203: the startup recovery submitted such a run again.
  - #204 (found by core-dev while fixing #203): the approved-run timeout ended it, so the build ran while its request said EXPIRED.
- Delegated:
  - test-author ← the red tests:
    - T-RT-22, note 383: a test job type holds the restored item's executor in `getEstimatedDuration()` until Jenkins has completed its startup. Red 4 of 4 on main (two builds); green with the hold off.
    - T-07-19, note 385: the same hold, and the expiry runs while it holds. Red 3 of 3 (EXPIRED, an EXPIRED mail to the requester); green with the hold off.
  - core-dev ← the fixes. `RunRequestService.takenMarkerRequestIds` reads the queue and then every executor's current work unit, the one-off executors included. The recovery, the expiry, the invalidations and the release of a refused claim use it. A request found there is never submitted again, never expired, and its files are kept.
- Results (local, JDK 25):
  - T-RT-22 and T-07-19 green 3 of 3 each.
  - 67 restart, recovery, expiry, invalidation and queue-gate classes (355 tests) green.
  - JDK 21 and Windows are left to CI.
- Also from that review:
  - #206: a rename, move or delete still ends such a request INVALIDATED while its build runs. That needs a SPEC item 4 / D-21 decision.
  - The timer deferral findings: the pass holds the queue lock on a live Jenkins, the ten-minute give-up, and an approval racing the pass. The `ItemListener#onLoaded()` proposal below would remove them.
- Waiting on the human:
  - the decision on #206;
  - the decision on that proposal (an ARCHITECTURE §2 change).

## 2026-12-17 — Upstream jobs are entry points: tests and docs (community question)
- Asked on community.jenkins.io (topic 37730, post #2): is a person's run of an unprotected upstream Pipeline that calls a protected job told apart from the same upstream's timer run, including multi-hop chains? Measured: no. The gate judges the submission's own cause (D-47) and only the job directly above (D-16), plus activation (D-46); `getUpstreamCauses()` is not read. Existing behaviour, now pinned and documented; no code change.
- Delegated:
  - test-author ← an 8-scenario experiment, then T-06-115..118 (note 384): one and two hops started by a person or a timer, the allow list judging only the job directly above, an approval-required entry point. Each test first proves the gate refuses the person's own submission of the protected job. No red run: the rows pin existing behaviour.
  - release-manager ← USER-GUIDE "Upstream jobs are entry points", LIMITATIONS item 58 (with the audit gap), `UpstreamEntryPointTest` in the `run approval and mail` shard.
  - ui-dev ← one sentence each in the `blockUpstream` and `allowedUpstreamJobs` help.
- Results: `UpstreamEntryPointTest` 4 of 4 green locally (86 s); shard check OK (374 classes). The full suite is left to CI.
- Waiting: none. Possible follow-up, not started: record the upstream build and the person at the root of the chain on the run record (today an upstream run has cause `UPSTREAM` and no user); that changes the history format and needs a SPEC decision.
- Found, not changed: LIMITATIONS has two items numbered 51 (the stored-values item and the CSV BOM item).
- Open requests: none.

## 2026-12-15 — #200: a recovered approval runs once, whatever order the queue restore takes
- Found as a Windows flake of T-05-131 on #199's ci.jenkins.io build: one recovered approval, two builds. Core's `Queue.init` and the startup recovery share an initializer band; when recovery submitted first and the run started, core's restore entered it again from `queue.xml`.
- Delegated:
  - test-author ← the red test (T-RT-21, note 382): a test `hudson.init.InitReactorListener` holds core's queue restore until a build starts; red 3 of 3 on main, green 2 of 2 with the hold off.
  - core-dev ← the fix: the initializer only checks for work and hands the submissions to `jenkins.util.Timer`, which submits once Jenkins reaches `COMPLETED`, with the dedup unchanged and no manual `queue.load()`/`queue.save()`.
  - release-manager ← the LIMITATIONS paragraph for the ten-minute edge (no submission when the initialization does not complete).
- Results: T-RT-21 green 7 of 7 locally (JDK 25); 43 restart, expiry and queue-gate classes (137 tests) green, and two stress passes of 14 restart-heavy classes. JDK 21 and Windows are left to CI.
- Waiting: the human's decision on core-dev's proposal to run the recovery pass from `ItemListener#onLoaded()` instead of the timer (an ARCHITECTURE §2 change). It would remove the about 100 ms window in which restart tests expect the recovered run to be queued.
- Open requests: none.

## 2026-11-27 — Core window and run e2e checks (#183), #182 and #184 fixed, matrix rows (#188)
- The entries between 2026-11-06 and this one were not written here. The pull requests merged in that period are their record.
- Delegated:
  - e2e-tester ← an inventory of the core window and run scenarios, and CI checks for the weak and missing ones;
  - test-author ← the red tests for #182 and #184, and the matrix rows;
  - core-dev ← the #182 and #184 fixes;
  - ui-dev ← the #182 "Self-approved" row;
  - release-manager ← the LIMITATIONS 11 paragraph for #184.
- Results:
  - #183 (33e2941e): e2e-29, three units in a new eighth CI group, "core windows and runs".
    - `r29-windows`, `r29-runs` and `r29-restart` passed 28, 19 and 5 checks.
    - T9 and R7 run only locally, with libfaketime (`e2e/r29/faketime.sh`): 7 of 7, twice.
  - #185 (ee65fef1), fixes #182: an administrator's self-approval of a window is stored as `selfApproved` and shown on the request page.
    - T-02-208..214, note 378, `windows.py` Y.
  - #187 (2b7e4b1c), fixes #184: an approval whose window file cannot be written leaves its request exactly as before, PENDING.
    - T-02-215..219, note 379, `windows.py` F, LIMITATIONS 11.
    - The upstream e2e run hit HTTP 429 from Maven Central while fetching the JaCoCo agent. The two jobs were rerun and passed.
  - #188 (0d4ee913): T-E2E-63..81 and note 380 for the e2e-29 checks.
  - Each fix was red on main and green on its branch, in JenkinsRule and in e2e. Fork CI and upstream CI were green before each merge.
- Waiting on the human:
  - SPEC 3's data model does not list `selfApproved` for GrantRequest yet (#147).
  - #147: whether a POSTed duration that is not in the list but is within the maximum is refused.
- Not covered:
  - The undo's own write failure in #184.
  - A Jenkins stop between the two writes of an approval. It fails closed, and LIMITATIONS 11 says so.
  - The e2e-29 open points in note 380.
- Not done: #163 (fork PR open, no upstream PR), #164 onward and #180 are on hold until the human resumes them.

## 2026-11-06 — #31 stage three: legacy e2e drivers replaced by CI checks and JenkinsRule rows
- The entries between 2026-10-18 and this one were not written here. The pull requests merged in that period are its record.
- **Merged for #31, 2026-11-05 to 11-06.** Each guard went red with its defect put back in `src/main` before it was merged. The CI e2e guards ran green three times on the fork.
  - `e2e/scripts` and `e2e/r6`..`e2e/r11`:
    - #133: removed the drivers whose checks CI already asserted.
    - #134: JenkinsRule guards, note 369.
    - #140: CI e2e guards (`role/manage_edit`, `destructive` configuration page, `dark`, `grants-nowrap`, `tab-bar-narrow`).
    - #142: removed the last 28 drivers and 11 orphaned helpers. `r9/`..`r11/` are gone.
  - `e2e/legacy/`:
    - #137: removed 128 of 203 files.
    - #138 and #139: JenkinsRule guards, notes 370 and 371.
    - #141: CI e2e guards (`month-nav`, `role/manage_perms`, `detail-narrow`, `deploy` as the new unit `h3-deploy`, `request-dialog-cancel`).
    - #143: removed the rest. Only `legacy/extra/theme.mjs` (contrast, X-54) stays, until #123 is decided.
  - #135 (merged through #140, label bug): the grants pages' Approvers cell no longer splits an approver id at its hyphen. The new `grants-nowrap-word` rule found it. It is user-facing, so it is in the next release.
  - #136: LIMITATIONS item 12 says that the standing-permission monitor reads only controller-wide permissions (security-05 S-07, gap X-39).
  - #132 filed: the jelly `checkAnyPermission` finding.
- **Decided, without a row or a fix:**
  - X-20 and X-35: no meaningful assertion exists (notes 370 (2) and 371 (2)).
  - X-40 and X-55: obsolete by the owner's ruling.
  - X-54: the light-theme contrast of `.batch-control-run__result` (3.91:1, core's `--text-color-secondary`) is parked with #123. The guard is written but not merged.
- **Open for the human:**
  - **SPEC 8:** whether to say that the monitor does not see per-item grants (`SPEC.md:161`).
  - **Note 369 (13):** core Overall/Manage on the reviewed page needs a SPEC sentence.
  - **Note 370:** whether the save-failure answer should hide the file path and the I/O error (U-25), and the pending lists' oldest-first order, which SPEC leaves open.
  - **D-88:** quoted by T-05-204/205/212 but not in DECISIONS yet.
  - **`.claude/agents/e2e-tester.md`:** still points at `e2e/scripts/rest-*.sh`, which no longer exist. The crumb and cookie helpers are in `scripts/lib.sh`.
- **Request:** `.github/test-shards.txt`. The per-group time estimates in the header predate several new classes, and they need a timed Build run.

## 2026-10-18 02:30 — Wave D UI (D1–D3) and five bugs merged; D4 held; e2e split between local and CI
- **Merged since the last entry**, each with red tests first and an e2e unit:
  - UI (#18, #6):
    - #90: D1, request pages titled with their subject, and the strategy revert under Advanced.
    - #92: D2, readable statuses and results with colour badges, and dropdown History filters.
    - #94: D3, one Decision area, seven-column run tables with a Run cell, a subject-only breadcrumb and five setting groups. It fixes #6.
  - Bugs:
    - #95: a case-only rename keeps the activation (#32).
    - #96: large configuration diffs in linear memory (#35).
    - #97: no GRANT_REQUEST_BLOCKED record from a user without RequestGrant (#44).
    - #98: the #1 follow-ups, including D-88 (an identical pending run request is not created twice) (#1).
    - #99: incidentResults accepts only FAILURE, UNSTABLE and ABORTED. A stored SUCCESS or NOT_BUILT is dropped on load, with one warning (#91).
  - #89: README screenshots arranged by role and step.
- **Owner decisions (10-14 to 10-18):**
  - **D1–D3 layout:**
    - labels Success / Unstable / Failed / Not built / Aborted, with "In progress";
    - status badges;
    - Run cell order: icon, job, `#n`, label;
    - Run column minimum width 16em;
    - core's float `model-link` in the Run cell;
    - five configuration groups;
    - revert sentence for administrators only.
  - **Left as they are:**
    - the configuration group heading size;
    - the sideways scroll of History > Runs at 768 px;
    - U+FFFD in a kept refused comment;
    - "Aborted" shown twice (label and "Aborted by").
  - **Process:**
    - local e2e only writes the checks and proves red on main / green on the branch; repeat runs, the Linux run and the full groups are left to the fork's GitHub Actions (owner principle 10-17);
    - one task at a time to save tokens.
  - **Release plan:**
    - one release after D4 and the README screenshots;
    - #87, #88, #93 and D-89 go to the next release.
- **Issues:**
  - New: #91 (fixed by #99) and #93 (confirmation before Reject, enhancement).
  - Labelled "help wanted" on 10-17: #4, #5, #8, #9 and #10.
- **CI notes:**
  - Upstream runs saw three infrastructure failures, each passed on a re-run of the failed job:
    - an e2e job hung while starting its stack;
    - a Maven artifact was not resolved;
    - one Windows test failed, `RerunFallbackLinkTest.t_11_19`, which had passed on the fork. I record it under #88.
  - `r28-large-diff` timed out typing 4,000 lines on the slower upstream runner. Its driver now pastes the value; this was pushed to #96 with the owner's approval.
- **Held:** D4 (#7, D-86, Administrator checks), on the local branch `ui/d4-admin-checks`.
  - Implementation done: AdminChecksTest 6/6, and e2e `r27-admin-checks` 28/28 on the branch, with every D4 check red on main.
  - Owner-approved polish to do when it resumes: table spacing and the space before the display name, a title per monitor box, the Mark as reviewed list as a table with short ids, and the same button position as on Manage Jenkins.
- **Waiting for the owner:**
  - D-88 (#1.9, ruling of 10-10) and the D-89 proposal (the deleted-item note) to be written into `docs/DECISIONS.md` and SPEC. Drafts are in the session scratchpad.
  - The outside PR #58 (no answer since 10-09).
- **Open requests:** unchanged from 10-13 (`CLAUDE.md` line 49, `.claude/agents/release-manager.md` line 25, the core-only build wording).

## 2026-10-13 17:50 — two releases out; ci.jenkins.io runs the core tests only; work goes through the fork
- **Releases** (JEP-229 CD, manual `cd` dispatch):
  - `1124.vfe83a_6d946c3` on 2026-10-10, the first release.
  - `1244.ve130334a_a_2a_9` on 2026-10-13 (16:35Z on 10-12), from main `e130334`. All 60 checks on that commit were green, including `Jenkins`, Build, E2E and Windows tests. The update center lists it.
  - #66 had switched the version to `1.0.<count>.v<hash>`, which Jenkins orders below 1124. #86 went back to the default `<count>.v<hash>` before the second release.
- **Merged since the last entry:**
  - Second round of the bug-hunt issues, one PR per bug, each with a red test, the fix and an e2e unit: #69–#76 (10-10) and #82 (#36), #83 (#34), #84 (#33) (10-13).
  - #62 (Windows test premises), #64 and #67 (docs: TEST-MATRIX order, D-85, D-86), #65 (e2e dependency).
- **ci.jenkins.io:**
  - #61 and #63 moved the build to non-spot agents and split the tests across 33 parallel agents. On 10-10 about 40 pushed branches each started such a build. A ci.jenkins.io administrator cancelled them and opened #80.
  - #81: plain `buildPlugin` on spot agents, Linux JDK 25 and Windows JDK 21, only the tests tagged `core` (about 54 minutes). The whole suite runs on GitHub Actions: Build (Linux, JDK 21 and 25) and Windows tests (JDK 21).
  - Owner rule since 10-11: work branches are pushed only to the fork `YongGoose/batch-control-plugin`. A PR to jenkinsci is opened from there after a PR inside the fork is green, and jenkinsci keeps `main` only.
- **README (#85):** screenshots retaken with frames and the section arranged by role and step, on the fork branch `docs/readme-screenshots-by-role`. The owner approved it on 10-13; the fork-side checks are running before the upstream PR.
- **Housekeeping on 10-13:**
  - Issues #87 (flaky e2e unit `def07:def07-new`) and #88 (Windows tests on main: extension download, lost middle run).
  - The seven identical duplicate lines in TEST-MATRIX (notes 300, 302, 304, 305; rows T-05-90, T-05-144) are removed in the same change as this entry.
  - Merged branches and worktrees removed, on the fork and locally.
- **Unfinished, local only** (started 10-10, on no remote; the owner asked on 10-13 to finish them one after another, with thorough e2e):
  - UI (#18, #6, #7): d1 request page titles, ID row, revert inside Advanced; d2 status labels and History filter dropdowns; d3 one decision box and 7-column run tables (tests committed, implementation uncommitted); d4 administrator checks on the overview (tests only).
  - Bugs: #32 (assembled with its e2e unit), #35 and #44 (test and fix, no e2e unit yet), #1 follow-ups (14 commits).
- **Waiting:** the outside PR #58 (`tabs.jelly`, issue #9): changes requested on 10-09, no answer since.
- **Open requests:**
  - `CLAUDE.md` line 49 (human-only) still says the `Jenkinsfile` builds Linux on 21 and 25; it builds Linux 25 and Windows 21 since #81. The line "Agents only commit; the human pushes" also predates the fork rule.
  - `.claude/agents/release-manager.md` line 25 still prescribes the old `Jenkinsfile` configurations.
  - `pom.xml` and `CONTRIBUTING.md` say the core-only build fails when tests are lost; it fails only when no core test runs at all. TEST-MATRIX note 330, `Jenkinsfile` and `CONTRIBUTING.md` give three different numbers for the core test time (release-manager, test-author).

## 2026-10-10 02:15 — bug hunt merged; ci.jenkins.io moved to non-spot agents; first release waits for its check
- **Bug hunt** (owner request: find bugs in code, prove each with an e2e PoC, then fix): 26 candidates, 12 reproduced.
  - All 12 fixed, each with a red test, the fix and an e2e unit, one PR per bug: #47–#57.
  - Decisions D-80..D-84 (#46).
  - Low-severity findings filed as issues #32–#45.
- **Follow-ups merged:**
  - #60: a failed change record never breaks the operation it records. This is the R3-01 rule in four more places; its e2e unit has 30 checks and fails on R3-01.
  - #59: a pending lock retry never writes a deleted job back (TEST-MATRIX note 284 (c)). This was the flaky `FailClosedGapTest.t_gap_438`: 1 failure in 20 runs before, 60 of 60 passes after.
  - #56 also carries:
    - a test-fixture fix: `t_gap_113` rebuilt the job directory in place, and ext4 handed back the same inode;
    - the merge with #60 in `ActivationService.java`.
- **Windows** (merged earlier on 10-09):
  - #28: a manual Windows workflow;
  - #29: skip storage-fault fixtures Windows cannot build;
  - #30: store writes survive a concurrent open handle.
  - #27: ten feature groups per JDK; Build went from 22 to 13 minutes.
- **ci.jenkins.io** had never passed on main.
  - After #16 the remaining failures were "Agent was removed": the `maven-<jdk>` pods run on spot nodes, which were reclaimed during the ~2 h suite, and buildPlugin retries on spot.
  - #61 runs Linux on `maven-<jdk>-nonspot` (jenkins-infra/helpdesk#5171, jenkinsci/jenkins#26895). Its first run on `da1109c` scheduled on the nonspot labels.
- **CD:** `cd` skips the release while the `Jenkins` check on the main HEAD is not green. The owner's dispatch at 16:35Z skipped for that reason.
- **Repository:** all merged or contained remote branches were deleted; `main` is the only branch left.
- **Waiting:**
  - ci.jenkins.io on `da1109c`. Main stays frozen until it finishes; then the owner decides on running `cd`.
  - Review of the outside PR #58 (`tabs.jelly`, issue #9).
- **Prepared, to merge after the release:**
  - this TEST-MATRIX reorder (notes 294–305 and misplaced rows; content unchanged);
  - Dependabot alert 1 (`requests` 2.33.0 in the e2e harness).

## 2026-10-09 (later) — plugin page docs, old issue numbers, ci.jenkins.io, multi-approver defect
- Merged: #14 (required checks, e2e path filter, feature-named test jobs), #13 (CD on manual dispatch only), #12 into #11's branch (its base was `e2e/gap-audit`; #11 now carries both).
- Delegated: release-manager ← README shortened to 220 lines for plugins.jenkins.io, with the detail moved verbatim to the new `docs/USER-GUIDE.md`; the review findings M2–M11 and L1–L12 fixed (CONTRIBUTING, PR template with Testing done and a Releases section, LIMITATIONS); README.ko.md re-translated from the new README. e2e-tester ← five screenshots in `docs/images/` and `e2e/readme-screenshots/capture.py` to regenerate them. Main session ← CLAUDE.md brought up to date, with owners for `docs/USER-GUIDE.md` (release-manager) and `docs/images/**` (e2e-tester), approved by the owner.
- Old issue numbers (the owner chose new numbers where re-filed, otherwise none): #17 removes 161 citations from `src/main` comments (old #115 → #10). Tests, e2e, TEST-MATRIX and the reports keep the historical numbers, and CONTRIBUTING notes that they refer to the former repository.
- ci.jenkins.io is red on main and every PR: buildPlugin's 60-minute default cut linux-21 off after ~500–700 of ~1,300 tests, and failFast aborted the rest; windows-21 fails 16 tests. #16 raises the timeout to 180 and turns failFast off. test-author ← the CLI test helper exceeds the Windows command-line limit (CreateProcess error=206). The other Windows failures wait for #16's full report. The owner merges with the admin bypass while `Jenkins` is red, after `build` is green.
- Defect found by the screenshot pass, confirmed in the Stapler bytecode: the Request Run form posts multipart (D-72), Stapler keeps one value per multipart field name, so only the last ticked approver is stored (D-37). T-03-07 posts urlencoded and did not catch it. Delegated: test-author ← red test for the multipart form and the browser form; ui-dev ← fix.
- UI polish noticed by the screenshot pass: issue #18 (owner: record only).
- Waiting: owner decision on `EXPIRING` for approved requests (SPEC.md:228 vs the code, which notifies pending requests only); e2e job names by feature and `.github` old numbers after these PRs; the CONTRIBUTING sentence on the ci.jenkins.io timeout.

## 2026-10-09 — main protected by rulesets; CI cleanup after the move to jenkinsci
- Repository: jenkinsci/batch-control-plugin was created fresh on 2026-10-08, not transferred. Issues and PRs restart at #1, so old `#n` references in docs and code comments are dead (follow-up).
- Rulesets on `main` (owner decision; D1 of CI-PROPOSAL): `main: CI and history` (no deletion, no force push, PR required, required checks `build` (GitHub Actions) and `Jenkins` (ci.jenkins.io), branch up to date; Repository admin may bypass, for the owner's force push) and `main: one approval` (one approving review; admin may bypass on PRs, since the sole maintainer cannot approve their own PRs).
- PR #11 had no GitHub Actions runs: it conflicted with main because #11 and #118 both used `e2e/r19/`. Delegated: e2e-tester ← merge main into e2e/gap-audit (main's Reject-colour driver moved to `r21/`, TEST-MATRIX notes 286/287 of #11 renumbered 287/288) and merge the result into e2e/best-practice (#12, stacked on #11). Offline checks green; the Docker e2e run is left to CI.
- Delegated: release-manager ← CONTRIBUTING and workflow headers name both required checks; e2e.yml runs only when `src/main/**`, `pom.xml`, `.mvn/**`, `e2e/**` or its own file changes; unit-test jobs named by feature (6 groups × JDK 21/25). Shard safeguard green (277 classes); the real CI run is pending.
- Review: release-manager read-only review of the public markdown (README, README.ko, CONTRIBUTING, LICENSE, CLAUDE.md, PR template, CODEOWNERS, LIMITATIONS): 1 High (README.ko.md contradicts current behaviour), 12 Medium, 12 Low; LICENSE and CODEOWNERS fine. Fixes wait for the owner's decisions.
- Waiting: owner pushes e2e/gap-audit, e2e/best-practice and ci/required-checks-names; owner records D1 in DECISIONS.md; decisions on README.ko.md, README length, old issue numbers and CLAUDE.md.
- Open requests: e2e job names by feature once #12 is merged (e2e-tester `e2e/ci/shard.py`, release-manager `e2e.yml`); optional mention of the e2e paths filter in `e2e/README.md` "CI contract".

## 2026-10-07 — hosting review round 6 (mawinter69, #5338, comment 5986189363): PR #116
- Blockers fixed: ITEM scope (one-item windows, item kind shown; D-71..D-71c, D-74) and typed run parameters incl. file parameters (D-72..D-72b, D-74).
- Decisions: D-71, D-71a/b (replaced by D-74), D-71c, D-72, D-72a, D-72b, D-73, D-74, D-75 (followed names for readers only; D-71c (3) stands; SPEC 171/206 approved), D-76 (snapshot refresh at switch-on, creation-time saves, accepted storage residuals).
- Reviews: security-34..40 (security-40: 0 BLOCKER/HIGH/MEDIUM, 2 LOW documented in LIMITATIONS 32/55), spec-review-r6 (PASS WITH NOTES, resolved).
- Gates: mvn clean verify on 01a3a96 (src/main final): 1289 tests, 0 failures, SpotBugs 0, JDK 21 and 25; later test-only commits verified in PR CI (JDK 21/25 green).
- e2e: e2e-16, e2e-17, e2e-18 (final, 166/167 + rerun, supp 17/17, cifs 14/14, 0 plugin defects). CI e2e shard 5: one layout check (no h-scroll at 1280) fails in CI only.
- Coverage (JaCoCo unit+integration+e2e): 93.0% lines overall, 90.3% of the round's changed lines.
- Issues: #107 and #111 done; #108-#110, #112-#115 open. Replies posted on #5338 (6018970812, 6018971375).
- Follow-ups (LOW): S-40-01, S-40-02, lock retry vs deletion race (TEST-MATRIX note 284 (c)), orphan snapshots, switch-on by editing saved config, CI h-scroll check, README.ko lag.
- Waiting: mawinter69's re-review.

## 2026-10-04 — hosting review rounds 3 and 4 (mawinter69, #5338, 2026-10-03): all merged
- Decisions: D-35g (role-strategy 927 minimum, forward to its descriptor), D-63, D-64, D-65 (FOLDER_ONLY scope), D-66 (lists and dialogs), D-67 (badges only, dashboard 50), D-68 (UUID ids), D-69 (no pre-release migration code), D-70 (beta DialogEvent).
- PRs merged: #98 Java 25 build, caffeine cache, CI per JDK 21/25, UUID ids, migration code removed; #99 FOLDER_ONLY scope; #100 badges, core tab look, model-link, dashboard 50; #101 Pending/Active/Ended lists, revoke on detail, request dialogs, DEF-07 crumb fix; #102 role-strategy 927 forwarding; #103 UX-1 empty id cells (regression of the DEF-05 fix); #104 e2e-14 report; #105 DEF-08 activation page layout on the new job page. #97 (Dependabot 918) closed as superseded.
- Gates (mvn clean verify, JDK 21 and 25): main at b6c1693 788 tests, 0 failures, SpotBugs 0; GitHub CI 19/19 on every PR.
- e2e: e2e-11 (round 3), e2e-12 (exhaustive control crawl, DEF-07), e2e-13 (role-strategy 927, 8/8), e2e-14 (final main: 615 scripted checks, ~20k crawl checks, DEF-08), e2e-15 (multibranch activation page): 6/6 pass, no defect (seed fix: multibranch branch discovery).
- Reply posted on #5338 (2026-10-04).
- Waiting: mawinter69's re-review. UX review (30 items, UX-1 fixed) is held until the owner asks for UX work.

## 2026-10-03 — hosting review round 2 (mawinter69, #5338, 2026-10-02): six PRs opened
- Decisions: D-35e, D-35f, D-35f(a), D-38a, D-38b, D-59, D-59a, D-60, D-61 (PR #64, docs branch).
- PRs: #65 Move change-controlled (D-59/D-59a, security finding); #66 role-strategy 918 pin, legacy wrapper removed, role-strategy surface guard, #766 forward compatibility; #67 new job page compatibility and pre-filled Request Run (D-60); #68 UI polish; #69 run request without Item/Build, job-level Request (D-38a/D-38b); #70 tabs, badges, context menu (D-61, stacked on #68).
- Gates (final heads, mvn clean verify): #65 645, #66 645, #67 639, #68 635, #69 642, #70 644 tests, 0 failures, SpotBugs 0; merged integration build 707 tests green.
- Reviews: security-33 (0 high; MEDIUM fixed as D-59a), spec-review-S5 (BLOCKER fixed as D-38b), final verification PASS WITH NOTES.
- e2e: e2e-06 (E2E-1), e2e-07 (full regression), e2e-08 (targeted re-check) — all functional items pass.
- Merge order: #64, #65, #66, #67, #69, #68, #70; expected conflicts in TEST-MATRIX, LIMITATIONS, ApprovalRequiredFailure and the strategy monitor view.
- Deferred: issues #71-#91 (label backlog).
- Waiting: mawinter69's re-review on #5338.

## 2026-09-30 — final e2e check on 30e9252: DEF-39..41 fixed (part 7); #51 merged
- #51 merged (GitHub `build` passed 620 tests). Code-scanning alerts 31-33 are closed as fixed.
- The final check on 30e9252 passed: DEF-38 is closed, Mark as reviewed and replay marking work, and FD-14..16 and DD-05/06 are fixed.
- It found three low defects, all fixed here:
  - DEF-39: monitor and 403 texts now say that only Mark as reviewed ends the guard, and where to find it;
  - DEF-40: records for re-runs of a marked run give the true reason;
  - DEF-41: Rebuild is hidden on marked runs for non-administrators.
- security-32 found 0/0/0/1/3. The LOW and INFO items are in issue #52.
- Gate at ffbf5e7: 623 tests, 0 failures, SpotBugs 0.

## 2026-09-30 — DEF-38 per-item authorization guard and final e2e defects (part 6); #50 merged
- #50 merged (part 5; GitHub `build` passed 588 tests).
- The final re-verification on 80e5271 passed everything that had been open, except C-08, which failed on DEF-38 (High).
  - DEF-38: a Pipeline `properties` step running as any build identity could write a permanent self-grant for a Configure window holder.
  - The owner ruled per-item guarding over per-principal guarding (D-58, then D-58a).
  - security-27..30 closed the remaining gaps: descendants, Replay/Rebuild/Restart from Stage marking and explicit "Mark as reviewed" (D-58b); runs replayed under a grant stay untrusted, and their re-runs inherit the marker (D-58c).
  - The grant file gained an optional `changedItems` list (ARCHITECTURE 5).
- Also in this part:
  - Jenkins Security Scan alerts 31-33 (role form checks now require permission);
  - e2e-04 re-verification defects FD-14/15/16 and DD-05/06;
  - UX-18/19;
  - D-05, verified with a faked clock.
- Reviews:
  - security-27 (3 BLOCKER / 3 HIGH);
  - security-28 (3 BLOCKER);
  - security-29 (1 MEDIUM);
  - security-30 (1 BLOCKER / 1 MEDIUM) — all fixed;
  - security-31: 0/0/0/4/5. The LOW items are follow-ups.
- Gate at d0f243d: 620 tests, 0 failures, SpotBugs 0.

## 2026-09-30 — fresh-eyes e2e (e2e-04) defects fixed (part 5); #49 merged
- #49 merged (part 4, GitHub `build` 566 tests green).
- An independent fresh-eyes e2e pass (docs/reports/e2e-04.md, on main 99be699) found 13 defects FD-01..13 and 4 doc defects DD-01..04. The core flows held: an approved run executes once, activation, grant windows, and the self-grant refusal. Rulings D-52..D-57. Part 5 fixes:
  - FD-01: strategy actions are shown only to administrators.
  - FD-02 / D-52: CONFIG_CHANGE and STRATEGY_CHANGE records.
  - FD-03 / D-53: approver ids are validated, the input is kept, capped and de-duplicated.
  - FD-04 / D-54: mails for cancelled, expired and invalidated requests.
  - FD-05: expiry reasons.
  - FD-06 / D-55: a disabled job cannot be approved.
  - FD-07: a refusal after a hold gets its own record.
  - FD-08: the grant form comes first.
  - FD-09: approved runs carry the requester, but only for the request's own run.
  - FD-10 / D-57: the incident rerun needs ViewHistory, with guidance.
  - FD-11: History date messages.
  - FD-12/13 / D-56: no change, documented.
  - DD-01..04: documentation.
- Also fixed: security-24 items (the re-run budget after shutdown, retry warnings, a store test seam that works only in unit tests) and S-26-01 (an approved run is never folded into a waiting queue item).
- Reviews:
  - security-25: 0/0/1/2/6. S-25-01 was forged Rebuild attribution; fixed.
  - security-26: 0/0/0/1/4; all fixed.
- Gate at bb3d182: 588 tests, 0 failures, SpotBugs 0.

## 2026-09-30 — e2e re-verification defects fixed (part 4); #48 merged
- #48 merged (security-19/20 hardening, GitHub `build` 550 tests green).
- The e2e re-verification on the #46/#47 build (e2e-03 "Re-verification after #46/#47") found 50 re-audit FAIL rows -> 46 PASS / 4 FAIL, Section C 29/2/1, D 11 PASS and 2 blocked (D-05 month boundary, D-09 no released version). Part 4 fixes the open defects:
  - DEF-32: a person's refused re-run is recorded per attempt. The root cause was the hourly merge. See D-51/D-51a: a budget of 20 per user per 10 minutes, then a summary and a closing count, and records stay append-only.
  - DEF-36: the Rename check and the CLI create-job name the restriction.
  - DEF-37: while change control is on, one instance-wide warning appears when builds can run as SYSTEM or as an account with Configure. It is on the monitor and, for deciders and Manage holders, on the Configure request detail (D-50/D-50a/D-50b).
  - DD-14/15 and the rulings in D-49 are documented.
- Reviews:
  - security-21: 0/2/3/2/2. The per-job scan missed risks and leaked hidden jobs; ruled D-50a and D-51a.
  - security-22: 0/1/0/4/3. A service account with Configure; ruled D-50b.
  - security-23: 0/0/0/3/5. Wrong remedy text, a flush regression, root-only scope.
  - security-24: 0/0/0/1/4. Its items move to part 5.
- Gate at 8e2db39: 566 tests, 0 failures, SpotBugs 0.

## 2026-09-30 — security-19/20 follow-up (hardening of the part-3 fixes)
- #47 merged (GitHub `build` 546 tests green).
- security-19 0/0/0/3/3 and security-20 0/0/0/1/3 fixed on `fix/security-19`: a Retry skips the token step only with the clicking user's cause (S-19-01); a numeric `configVersion` is dropped only without attributes (S-19-02); the self-grant filter leaves POSTs unwrapped while change control is off, its fallback never fails, it is async-safe and its writer keeps `checkError()` without copying (S-19-03..05, S-20-01/02); both group caps of the monitor log a WARNING and truncated users are probed in full (S-19-06, S-20-03). S-20-04 (async output edges not reachable from a save path) is left as INFO.
- Rows T-06-76, T-09-23, T-01-16, T-02-50 (notes 154-157). Gate at d4bff88: 550 tests, 0 failures, SpotBugs 0.
- e2e re-verification on the #46/#47 build is running; the DEF-35 rows are re-run after this merges.

## 2026-09-30 — e2e-03 re-audit defects DEF-28..35 fixed (part 3); part-2 fixes merged (#46)
- #46 merged (DEF-08..27, DD-07..12; GitHub `build` 530 tests green).
- The rubric re-audit of 215 rows (run on the #45 build) found DEF-28..35; 30 of its new FAILs were part-2 defects already fixed in #46. Part 3 fixes: DEF-28 no "Back to" links on refusal pages; DEF-29 the standing-holder monitor lists each user only for their own entries and each group once (also under role-strategy groups, S-18-01); DEF-30 plugin-version and numeric `configVersion` re-serialisation is not a change; DEF-31 build pages carry the approval notice (only while approval is required, S-18-06); DEF-32 a user-clicked Retry is recorded as that user; DEF-33/34 a refused token run answers 403 with a plain message; DEF-35 the self-grant guard answers 403 and tells the user (D-48, SPEC item 2); DEF-06 activation crumbs read `<item> > Activation`.
- Tests: rows T-UI-23/24, T-08-53/56, T-09-21/22, T-06-71..75, T-02-47..49, T-01-15, notes 140-153; T-02-35 and T-08-47 updated to D-48. Gate at d5863e5: 546 tests, 0 failures, SpotBugs 0.
- Reviews: security-18 0/0/1/2/3 (all fixed in this branch), security-19 0/0/0/3/3 (S-19-01..03 LOW and the INFO items go into a follow-up PR; red rows ready).
- Next: follow-up PR for security-19, then redeploy the hpi from main, re-verify every FAIL row and every DEF, then e2e part 3 (C, D) and the independent pass.

## 2026-09-30 — final e2e (e2e-03) in progress; part-1 fixes merged (#45), part-2 fixes ready
- e2e-03 part 1 (pre-flight, reviewer items, plugin precedence) and part 2 (Section B, 21 groups) done; the gate held on every path; defects were about what users are told and what is recorded. Part-1 defects DEF-01..07 merged in #45 (security-16 0/0/0/1).
- Part-2 defects DEF-08..27 and DD-07..12 fixed on `fix/e2e-run3-part2` (usability acceptance line added to SPEC section 6). Rulings: core Build Now, Pipeline Replay and naginator Retry links cannot be hidden by a plugin, so they stay visible and a click is refused with an explanation (LIMITATIONS); Rebuild is hidden via RebuildValidator; a Discover-only user is not offered the rerun form.
- Owner: strict five-criterion e2e rubric; a re-audit of pre-rubric rows is running and has found DEF-28..33 (next fix batch). Owner approved the #5338 reply and the Discussion draft (docs/hosting-reply) for posting after the remaining steps.

## 2026-09-29 (evening) — p1 round complete: PRs #41, #42, #43 merged; #15 ready
- **Lanes (owner-approved partial parallelism):** lane B #41 (#19, #24, #26; security-09 0/0/1/1, D-42) and lane A #42 (#13, #17, #18, #25; security-10 0/1/2/8 → D-43 removed legacy file-name compatibility; security-11 re-review 0/0/2/0). A real defect was found in lane A and pinned (T-04-15: saving a long-named job deleted another job's baseline). SPEC section 6 measured: dashboard median 101 ms, history 79 ms (target 2 s).
- **#43** (#21 TRIGGER_BLOCKED records and job-page lock notice, #22 one run-link rule D-44, shared paging, Store seam, security-11 N-01/N-02): security-12 0/0/0/1.
- **#15 activation approval:** SPEC 6a, D-39, D-45 (a job created with run control off counts as activated). Three review rounds: security-13 **1/2/3/5** (clearing approvalRequired, SCM/unclassified causes and computed folders all bypassed activation → D-46 covers every unattended start path, computed folders carry activation); security-14 **1/1/0/1** (an automatic retry inherited a human cause → D-47 classifies by the submission itself); security-15 0/0/1/0 (a user cause submitted as SYSTEM → human only when the submitter is not SYSTEM; anonymous Build Now unchanged). Gate: **488 tests, 0 failures, SpotBugs 0.**
- **Process notes:** machine sleep and swap exhaustion from parallel forks stalled agents repeatedly (fixed: caffeinate on AC power, `-DforkCount=2` for concurrent builds); one test I specified (10,001 jobs) would have run for hours and was rewritten with a configurable bound.
- **e2e:** checklist `e2e/CHECKLIST.md` (~300 rows, branch `e2e/checklist`) and environment WIP (branch `e2e/run-1`) ready; runs only when the owner says start. Reply to the hosting reviewer after e2e.

## 2026-09-29 — PR 4 (#32, #33, #35, #23, #11) ready
- PR 3 merged as #39.
- D-37 several approvers (any one decides, first decision wins), D-36 notifications (`ops.BatchControlNotifier` extension point, optional Mailer e-mail, off by default), D-40 CREATE name restriction (exact name or `/regex/`, enforced before the item exists on every creation path).
- security-08: **BLOCKER 1 / HIGH 2 / MEDIUM 1 / LOW 9**: rename bypass of the name restriction, name taken from the wrong parameter, ReDoS in user regex, attacker-chosen host in the mail link, plus the pre-existing #23. Rulings D-40a; all fixed except S-07 (computed-folder children, documented) and S-13 (not reachable, excluded with a reason). Regression rows T-SEC-35..51.
- GitHub Actions `build` workflow (#11) added: `mvn clean verify` on pull requests and main, read-only token, no secrets. Branch protection deliberately not enabled until after the jenkinsci fork (owner).
- Gate: 369 tests, 0 failures, SpotBugs 0, 6 min. One earlier run had two timing failures under parallel forks (a 1 s bound in T-SEC-37, a RealJenkinsRule start in T-02-42); stabilising them without weakening them.
- Next (owner-approved): two parallel lanes, A storage (#13, #17, #18, #25) and B policy (#24, #26, #19); then #21/#22, #15, and the final detailed e2e.

## 2026-09-28 (night) — PR 3 (#20, #34, #36) ready
- PR 2 (#30) merged as #38.
- #36: nine plugin-interaction test classes (customize-build-now, rebuild, parameterized-trigger, build-token-root, naginator, lockable-resources, throttle-concurrents, authorize-project, jobConfigHistory). 29 of 30 held on the existing gate; the naginator automatic retry of an approved run was the gap. Ruling in SPEC item 6: a retry is judged by the causes of the build it retries. Fixed in the queue gate.
- #34: customize-build-now does not bypass the gate and the job page still offers Request Run. No code change was needed beyond the tests.
- #20: configuration comparison ignores `plugin="…@version"` and the root `<actions>`, and computed-folder children are not recorded as CONFIGURE. The snapshot lock is striped.
- Gate: 300 tests, 0 failures, SpotBugs 0, but **1 h 13 min** (was 22 min). Every JenkinsRule now loads the nine extra plugins. Parallel forks go into the next PR, whose gate validates them.
- security-07 (0 blocker / 0 high / 2 medium / 2 low): same-job UpstreamCause no longer unwrapped as a retry, `plugin` stripped only as a real attribute, computed-child saves skipped only on the parent's own indexing thread. Regression rows T-SEC-32..34. Parallel forks (`forkCount=1C`) added here. Final gate: **303 tests, 0 failures, SpotBugs 0, 7 min 53 s**.

## 2026-09-28 (evening) — PR 2 (#30 per-strategy subclasses) ready
- PR 1 (#31) merged as #37 after security-04 (0 blocker / 0 high).
- #30: D-35a (option A from PoC-5) implemented: `BatchControlMatrixAuthorizationStrategy`, `BatchControlRoleBasedAuthorizationStrategy`, converters, JCasC configurators, legacy wrapper load shim, `batch-control-strategy` monitor with migrate/revert, D-35b self-grant guard, D-35c created-item Configure. matrix-auth, role-strategy and JCasC are optional dependencies.
- security-05 on the first implementation: **BLOCKER 3 / HIGH 1 / MEDIUM 1 / LOW 4** (inherited-grant guard bypass, SYSTEM builds, class linking without one of the two plugins, global-matrix conversion widening, stale guard baseline). Rulings recorded as D-35d; all fixed except S-02, which is accepted and documented (LIMITATIONS 35, plus a monitor warning when no build authenticator is configured). security-06 re-review: no BLOCKER/HIGH remains.
- Gate: `mvn clean verify` 270 tests, 0 failures, 2 errors in the two RealJenkinsRule optional-dependency tests (fixture referenced `JenkinsRule$DummySecurityRealm`); fixture fixed in test code only and both classes re-run green. SpotBugs 0.
- Next: #34 + #36 (customize-build-now and plugin interaction tests).

## 2026-09-28 — Hosting review round: PR 1 (#31 cleanup) gate green; #30 PoC chose option A
- **Scope of this round** (owner, 2026-09-28): the hosting reviewer's feedback on jenkins-infra/repository-permissions-updater#5338 first, then every open p1 issue, then a detailed per-feature e2e pass. New issues #30..#36 (label `hosting-review`); the config-diff remark went to #20.
- **Owner decisions D-35..D-41** recorded (authorization mechanism by PoC, notifications via extension point + Mailer, several approvers / any one decides, run requests need Item/Build, activation approval per job reusing Request, CREATE requests may restrict the job name, stable permission group id). SPEC item 2 gained the absent-action rule: no Batch Control permission at all means 404 at the action and everything beneath it; a partial holder still gets 403 from a section.
- **PR 1 (#31)**: test-author red tests (T-02-06..09, T-SEC-11/15, T-12-01) → core-dev (permission group id, GrantService singleton, `getAllPermissionEntries`, id-free messages) → ui-dev (root/job actions return null URL, `doIndex` removed with `l:layout permissions`, `l:adminMonitor`, `jenkins-select`/`f:checkbox`, ionicons symbols, app bars, no back-links) → six older tests moved from 403 to 404 under the new SPEC line (contract change, guards kept). `mvn clean verify`: **238 tests, 0 failures, SpotBugs 0**.
- **#30 PoC-5** (`docs/POC-RESULTS.md` on the PoC branch, 30 tests): the current wrapper silently drops per-item matrix properties and breaks role-strategy's UI. Option B (native entries) fails D-35's second criterion (an entry can outlive its window after a crash or a stale admin form). **Chosen: option A**, a Batch Control subclass per supported strategy, plus D-35b (revert an item's matrix property edited by a grant holder) and D-35c (a Create grant covers Configure on items created in its window). Recorded on the #30 branch.
- Next: merge PR 1 after CI and review → #30.

## 2026-09-26 — Phase 5 CLOSED, seven owner decisions landed, hosting prep done
- **Phase 5 gate met.** e2e-01 found four failures; e2e-02 re-ran them on a rebuilt plugin and all four are fixed (reports `docs/reports/e2e-01.md`, `e2e-02.md`). The visual pass was done in a browser by the main session, not inferred from HTTP.
- **E2E-D1 was the find of the phase**: an approved CONFIGURE grant let the requester *save* a job config but the configure screen returned 403, so nobody could actually use the feature. 159 integration tests passed throughout — the positive path was asserted only on the POST. Root cause was `Item.EXTENDED_READ`, which core ships disabled and resolves through `impliedBy`; the resolution happened inside the delegate ACL where the grant is invisible (P-11, `GrantConfigureAccessTest`).
- **Owner decisions D-24..D-33** recorded, with SPEC criteria: no separate hold state (the toggles are the off switch); no standing-approval model — single consumption applies to human-submitted requests while cron keeps passing, verified live (an approvalRequired job produced three timer builds in the observation window); delegation lines stay out of MVP; no control change may interrupt a running build; rejection shows the requester reason, approver and time; only the designated approver may decide; marker re-use lands in the audit history; new jobs start controlled except computed children; expiry guidance lives on the grants screen.
- **P0 coverage is now complete**: T-SEC-07, the last empty row, is filled under the P-03 ruling (masking kept, the limitation documented). Suite 156 → **197 tests**, matrix 135 → **174 rows / 117 P0**. The suite migrated to JUnit 5 with the per-class counts unchanged, and `ban-junit4-imports.skip` is back to `false`.
- **Hosting preparation**: 65-item checklist now 56 PASS / 0 FAIL (the four CD rows are N/A after the owner chose manual releases). LICENSE, CODEOWNERS, dependabot, README rewritten as a plugin document with `docs/LIMITATIONS.md` behind it, CONTRIBUTING, a PR template, `docs/HOSTING-REQUEST.md` as the run book, and the agent toolkit translated to English so a fork can use it. Remaining owner items: the commit-permission GitHub handle and the submission's "how it differs" wording.
- **Pre-merge review `security-03`: BLOCKER 0 / HIGH 1 / MEDIUM 2 / LOW 7 — no merge blockers.** S-14 was afterwards **reproduced live**: on a job with an auth token, a user who gets 403 on the build screen started a build by adding `?token=`, because `Cause.RemoteCause` falls through the gate's unclassified branch. The findings go to a dedicated issue and a follow-up PR.

## 2026-09-23 (later) — Phase 4 CLOSED (gate met) → Phase 5 is next
- security-02 re-review done (commit 16666a2): **BLOCKER 0 / HIGH 0 — Phase 4 gate MET**. S-01/S-03/S-05/S-06/S-07/S-10/S-11 all verified FIXED with file:line evidence; S-02, S-04/P-06, S-08, S-09 deferred by pending human decisions. The new ACL.SYSTEM2 block in IncidentItem.doRerun was scrutinised and cleared (existence lookup only; permission decision outside the context).
- Coverage gap closed (commit 5937ab1): T-SEC-15 asserts the run-request submit POST is refused (403, no request, no build) without BatchControl/Request — previously only the GET form was asserted. Matrix now 135 rows / 84 P0; suite 156 tests.
- New LOW findings from the re-review: S-12 (history/CSV surfaces are deliberately outside the P-09 visibility boundary — documentation item, added to issue #6) and S-13 (residue from the S-03 fix — stale comment, an advertised root-level Item/Create that no longer exists, no scope re-validation on approve; cleanup in progress).
- Also noted: regression test s_05 is shallow (would pass with the monitor cache removed) — strengthening queued.
- Issue #1 closed. Next: issue #2 (Phase 5 E2E), then #3 (overall cross-review + red-team second pass).

## 2026-09-23 — HANDOFF checkpoint (Phase 4 nearly done; security-02 pending)
- Done since last entry: security-01 (BLOCKER 0 / HIGH 1 / MEDIUM 4 / LOW 6) → all routable findings fixed (S-01 P-09 visibility model, S-03, S-05 incl. SpotBugs restructure, S-06, S-07, S-10, S-11) + SecurityRegressionTest (7 methods, T-SEC-08..14; matrix now 134 rows) + jenkins-security-scan workflow. Final verify at `6f37f2d`: 155/155 tests, SpotBugs 0.
- NOT done: security-02 re-review (the Phase 4 closing gate check) — the reviewer agent was killed by an API session limit before starting. Everything else queued behind it: Phase 5 E2E, overall cross-review, Phase 6, Phase 7.
- Handoff artifacts: docs/HANDOFF.md (environment, position, next steps), GitHub issues #1..#7 (remaining work, human decisions), draft PR with the continuation plan. All branches pushed to origin.
- Deferred by pending human decisions: S-02, S-04/P-06, T-SEC-07 (P-03), P-09 ratification, P-01..P-08.

## 2026-09-21 (afternoon) — Phase 3 CLOSED → Phase 4 started
- S4 result: tests f87d8f0 + impl f49dbad + review fixes (resolve() requires ACKNOWLEDGED; dead HistoryService/CsvSupport deleted; FileStore month bucketing unified on BatchClock zone) + new XssEscapingTest (T-RT-10). spec-review-S4 = PASS WITH NOTES, BLOCKER 0.
- Final verify: 148/148 tests green, SpotBugs 0 (9m12s).
- Phase 3 closing gate: P0 non-e2e 76/77 (98.7%) — sole gap T-SEC-07, blocked on human P-03 decision (carried as release-blocking follow-up); P1 non-e2e 35/35 after T-RT-10 landed (was 34/35); P2 5/6 (T-RT-18 deferred per D-22); 9 e2e rows → Phase 5 by design. Gate judged CLOSED with the T-SEC-07 carry.
- New proposal P-08 (summary counting semantics). Human-pending pile: P-01..P-08, T-SEC-07/P-03, CLAUDE.md ownership row for src/main/webapp/help/**, retroactive approvals for two mechanical test edits (CLICommandInvoker imports, (Cause) null cast).
- phase-3-impl merged to main, pushed.
- Environment: Docker Desktop 29.8.0 + Compose v5.5.1 now installed and running (user action) — Phase 5 can run the designed docker-compose flow; browser automation via connected Chrome replaces Playwright MCP.
- Delegating: security-reviewer ← Phase 4 full src/main review (HOSTING-CHECKLIST section B) → docs/reports/security-01.md

## 2026-09-21 01:05 — Phase 3 S3 done → S4 started
- S3 result: commits f1f4793 (tests) + e3bbc3f (impl) + 4f89602 (monitor banners). Full verify green twice (core-dev run and orchestrator run, 119/119, SpotBugs 0). spec-review-S3.md = PASS WITH NOTES, BLOCKER 0.
- MAJOR (getACL(IComputer) delegation gap) + MINOR (root-scope "" consistency) routed to core-dev for immediate fix.
- All 5 documented core-dev deviations accepted by spec-guardian (SaveableListener CONFIGURE recording, Grant.id==requestId, P-06 pending, masked-note diffs, folder-rename MOVE records).
- New proposals: P-06 (RequestGrant HTTP-layer-only enforcement), P-07 (GrantRequest approver-change model conflict). Pending human: CLAUDE.md ownership row for src/main/webapp/help/** (assigned to ui-dev by orchestrator), Grants-link switch-independence judgment, P-01..P-07.
- Session-limit interruptions: S3 core-dev/ui-dev were killed once by the API session limit and resumed cleanly (no disk state lost).
- Delegating: test-author ← S4 tests (SPEC 10, 11, 12) — in progress; spec-guardian S3 and orchestrator verify ran in parallel.

## 2026-09-20 21:00 — Phase 3 S2 done → S3 started (standing instruction: proceed when no BLOCKER)
- S2 result: commits c56872e (tests) + 752c38b (impl). Full `mvn clean verify`: 79/79 tests green, SpotBugs 0, 4m26s. spec-review-S2.md = PASS WITH NOTES, BLOCKER 0.
- MAJOR fixed by main session: DECISIONS.md P-02/P-03 fusion restored; new proposals P-04 (marker re-use record location) and P-05 (SPEC §3 model field sync) registered.
- MINOR routing: expiry/queue-snapshot race + guidance link → core-dev (carried into S3 delegation); T-RT-02 wording + T-RT-07 file column → test-author (carried into S3 delegation); test-import one-line fixes (CLICommandInvoker) noted for retroactive human approval; root-action icon visibility = informational.
- Language policy: from now on all written artifacts are in English (user instruction; CLAUDE.md updated, commit 3e27580).
- GitHub: public repo https://github.com/YongGoose/batch-control-plugin created; main + all phase branches pushed; push on every phase gate from now on.
- Delegating: test-author ← S3 tests (SPEC 8, 9 + T-SEC-06 remainder + carried fixes)

## 2026-09-20 19:40 — Phase 3 S1 완료 → S2 시작 (사람 사전 지시: BLOCKER 없으면 직행)
- S1 결과: 커밋 ea742d3. 테스트 16/16 녹색, SpotBugs 0, hpi 패키징 성공. spec-review-S1.md = PASS WITH NOTES, BLOCKER 0.
- T-02-02 판정 기록: 실패 원인은 matrix-auth 3.3 카드 UI(그룹 제목이 접힌 DOM에 렌더링)로, 기능은 정상. 오케스트레이터 판정 후 **test-author가** 단언을 raw DOM 기준으로 수정(사유 주석 + 매트릭스 병기). spec-review의 MAJOR(테스트 수정 소급 승인 건)는 수정 주체가 core-dev가 아닌 test-author 위임이었음을 명시해 종결 — 사람이 이의 있으면 재론.
- MINOR 2건(권한 함의 구조·스코프 표기) → DECISIONS 제안 P-02 등재.
- 위임: test-author ← S2(SPEC 3,5,6,7 + 이월 T-02-03/04·T-04-02/04 + T-RT-01/02/03/14/15/16/17/19 + T-SEC-01/02/05/06) 테스트 작성

## 2026-09-20 18:10 — Phase 2 게이트 통과 🧑✓ → Phase 3 S1 시작
- 사람 결정: 매트릭스 승인. R-1~R-8 권고안 그대로 채택(R-1·3·4·5·6·8 채택, R-2 경량, R-7 크기 상한만). SPEC 수정 위임 허가(이번 건 한정).
- 반영: SPEC 5·6·7·8·11·12·비기능에 수용 기준 8건 추가, 상태 머신·데이터 모델에 INVALIDATED 추가. DECISIONS 확정 D-16~D-23 기록. test-author가 e2e 4행 추가(T-E2E-05~08, P1) → 최종 127행, P0 80 / P1 40 / P2 7, e2e 9.
- RT-08 → README "Known limitations" 항목으로 release-manager에 전달 예정(Phase 7).
- phase-2-matrix → main 머지, phase-3-impl 브랜치 생성.
- 위임: test-author ← S1(SPEC 1,2,4 + T-CFG + T-SEC-04) 테스트 작성 (src/main 읽기 금지)

## 2026-09-20 17:40 — Phase 2 완료, 게이트 대기 🧑
- 위임 결과: test-author 1차(107행) + red-team-01.md(20 시나리오) + 병합 2차(T-RT 16행 추가, 4건 제외 사유 기록). release-manager: pom에 pipeline-build-step·job-dsl·role-strategy·workflow-multibranch test 의존성 추가(전부 BOM 관리, verify 녹색).
- 최종 매트릭스: 총 123행, P0 80 / P1 36 / P2 7, integration 116 / unit 2 / e2e 5.
- 대기: 사람이 TEST-MATRIX 직접 읽고 승인 🧑 + red-team 제안 R-1~R-8 판정(T-RT 12개 행이 SPEC 보강 결정에 종속).
- 미해결 요청: README에 다계정 자가 결재 한계 명시(RT-08, release-manager Phase 7에서) / core-dev에 Clock 교체 API·PeriodicWork 수동 실행·idempotency 키 설계(Phase 3 위임 시 전달).

## 2026-09-20 17:00 — Phase 1 게이트 통과 🧑✓ → Phase 2 시작
- 사람 결정: 설계 유지, Phase 2 진행. ARCHITECTURE 갱신 승인(전 getACL 오버로드 위임 / 차단 시 사용자 유래 Cause는 Failure throw·무인 Cause는 false+로그 / BuildUpstreamCause instanceof 분류 / 제약 2건 추가). SPEC 8에 Role Strategy 미지원 안내 수용 기준 추가. C-2=(a), DECISIONS 제안 P-01 등록. pipeline-build-step 테스트 의존성 추가 승인(release-manager, Phase 2와 병렬).
- phase-1-poc → main 머지 완료.
- 위임: test-author ← SPEC 수용 기준 전부를 TEST-MATRIX 행으로 변환 / red-team ← docs/reports/red-team-01.md / release-manager ← pom.xml pipeline-build-step test 의존성 (3건 병렬)
- 대기: 매트릭스 완성 후 사람이 직접 읽고 승인 🧑

## 2026-09-20 16:50 — Phase 1 완료, 게이트 대기 🧑
- 위임: poc-engineer ← 가정 A~D 검증 (poc/ 모듈 + docs/POC-RESULTS.md, 브랜치 phase-1-poc)
- 결과: docs/POC-RESULTS.md, 커밋 eda272c. 판정 A 통과 / B 통과 / C 통과(Matrix)·조건부(Role Strategy) / D 조건부(WebClient 단언, 육안 확인은 Phase 5 이월). poc/ `mvn test` 22개 전부 녹색.
- 대기: 사람 확인 — ① 설계 유지 여부, ② ARCHITECTURE 4절(전 getACL 오버로드 위임)·2/6절(차단 시 Failure throw) 갱신 승인, ③ Role Strategy 지원 수준(C-2) 결정
- 미해결 요청: pom.xml에 `pipeline-build-step` test 의존성 추가 (release-manager, Phase 3 전) / ARCHITECTURE·DECISIONS 갱신 (사람)

## 2026-09-20 16:27 — Phase 0 완료
- 위임: 없음 (메인 세션 직접, WORKFLOW Phase 0)
- 결과: pom.xml(parent 6.2236.v12dd4c483242, jenkins.version 2.568.3, bom-2.568.x:7046.v43536164769c, 의존성 structs·cloudbees-folder + 테스트 스코프 workflow-job·workflow-cps·workflow-basic-steps·matrix-auth), Jenkinsfile(buildPlugin), src/main/resources/index.jelly, .gitignore, git init + 첫 커밋. `mvn clean verify` BUILD SUCCESS (JDK 21 Temurin, Maven 3.9.16).
- 비고: 아키타입 대신 pom 직접 작성(비대화식 환경). 빌드 도구는 로컬 설치: JDK 17/21(winget Temurin), Maven ~/tools/apache-maven-3.9.16.
- 대기: 없음
- 다음 작업: Phase 1 (poc-engineer 위임)
