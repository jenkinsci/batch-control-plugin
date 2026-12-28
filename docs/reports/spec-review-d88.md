# Spec Review D-88 (chat and webhook notifications, issue #207)

Scope: `a05f81ef..65e3c839` on `YongGoose/alert` (commits bb86ee21..65e3c839): the design document, D-88 with SPEC item 13 and ARCHITECTURE, `pom.xml` (d1f1ca27), the tests and TEST-MATRIX rows T-13-24..77 with note 383 (eb17dfc8), the backend (2447563f) and the views (65e3c839).
Baseline: SPEC item 13, the five criteria ending "(D-88)" (lines 238-242) and the D-36, D-54 and D-38a criteria above them; DECISIONS D-88; ARCHITECTURE section 2 (row "Chat and webhook notifications (D-88)"), section 3 (`ops/` line) and section 5; `docs/DESIGN-CHAT-NOTIFICATIONS.md` sections 4-9 with the amendments in section 2 "Prior art" and section 8 (7d58b1d6, 0c0ae48d).
Reviewed 2026-12-18 by spec-guardian. Read-only; only this report was written.

Build evidence (this worktree, HEAD 65e3c839, macOS, `mvn -q test -DforkCount=4`):
- Run 1: the nine `Channel*Test` classes (54 tests), `ConfigPagePolishTest`, `NotificationTest`, `EmailNotificationTest`, `EmailNotificationWithoutMailerTest`, `GrantMailContentTest`, `RequestEndStateTest`, `GlobalConfigDefaultsTest`, `ConfigAuditTest` and `OptionalDependencyWithoutAllOptionalTest`: 97 tests, 96 green, **1 error: T-02-86** (B-2).
- Run 2: 18 configuration-page, strategy and dependency classes (`ConfigPageRecordingNoteTest`, `ConfigurationValidationGapTest`, `ConfigUsabilityTest`, `IncidentResultsSettingTest`, `MatrixStrategyTest`, `MonitorDismissTest`, `OperatorTextReferenceTest`, `PermissionDescriptionTest`, `PermissionsTest`, `PolishMarkupTest`, `RevertPlacementTest`, `StrategyMigrationTest`, `StrategyMonitorPerItemTest`, `StrategyRoleSecurityPageGapTest`, `WindowStoreFaultGapTest`, `XssEscapingTest`, `OptionalDependencyWithoutConfigurationAsCodeTest` T-02-84, `OptionalDependencyWithoutRebuildTest` T-02-85): 57 tests, all green.
- The full suite was not run here. Whether it passes on JDK 21 and 25 and on Windows is unconfirmed; GitHub Actions is the evidence.

## Verdict: BLOCKED

There are two blockers. (B-1) Two channels can have the same name. Executors and the failure monitor are keyed by name, so a healthy channel clears a failing namesake from the monitor, and SPEC 13 criterion 5 is then not met. (B-2) T-02-86 is red because its fixture does not know the two new required plugins. Apart from these, every D-88 criterion is implemented as SPEC, D-88, ARCHITECTURE and the design say. Most clauses have a test that fails if the behaviour is removed. The exceptions are M-2 and M-3 for the chat platforms, and M-1, a clause of criterion 4 that is neither implemented nor tested (needs a human ruling). The D-36, D-54 and D-38a mail behaviour is unchanged, and with no channel configured nothing is sent and no connection is opened.

## BLOCKER (spec violation, must be fixed)

- **B-1** [`ops/WebhookPoster.java:104`, `ops/ChannelFailureMonitor.java:73-92`, `ops/ChannelNotifier.java:58,75,98-104`, `config/BatchControlGlobalConfiguration.java:749-777`] SPEC 13 criterion 5: "After three consecutive failures a channel is shown on an administrative monitor until it succeeds." Ruling on known item (c): this is a violation for a configuration that the product accepts.
  - Mechanism: `validateChannels` checks that a name is present, but not that it is unique, and `setNotificationChannels` (JCasC, scripts, `:689`) does not check either. The executor map (`WebhookPoster.EXECUTORS`) and the streak map (`ChannelFailureMonitor.streaks`) are keyed by `getName()`. Take two channels both called `approvals`, one for `payments` (webhook revoked) and one for `billing` (healthy). Every billing success calls `recordSuccess("approvals")` and resets the payments streak. The failing channel therefore never reaches three and is never shown, which is the silent failure that design section 8 says the monitor exists to prevent. The same key also lets a failing namesake put the healthy channel into one-attempt mode (`isFailing`). They share one thread, so the dead endpoint's retries delay the healthy channel, against design section 8 ("never delays ... another channel").
  - Realistic: per-team channels with a common label are the folder-filter use case of design section 4. The help text (`ops/NotificationChannel/help-name.html`: "Give every channel a different name") documents the hazard but does not prevent it.
  - Fix options for the owner of the code: refuse a duplicate name, trimmed (and preferably case-insensitive), both in `validateChannels` (a `FormException` on `name`) and in `setNotificationChannels` (JCasC reports the configurator error). Alternatively, key executors and streaks by a per-channel identity that cannot collide. The first is simpler and matches the help text. Neither needs a SPEC change: the name is "required" (design section 5), and uniqueness is the means of meeting criterion 5.
- **B-2** [`src/test/java/io/jenkins/plugins/batchcontrol/OptionalDependencyFixtures.java:66`] T-02-86 (dependency-01 M-3) is red at HEAD: `Failed to load: Batch Control ... Plugin is missing: credentials (1511.v2e3cb_0008ef0) / Plugin is missing: plain-credentials (199.v9f8e1f741799)`. The fixture's `REQUIRED = {"cloudbees-folder", "ionicons-api", "caffeine-api"}` omits every plugin outside that closure. d1f1ca27 made `credentials` and `plain-credentials` required dependencies (D-88, design section 5), so the boot omits them. The product is right and the fixture is stale. The precedent is 4d301381 ("caffeine-api is a required plugin in the T-02-86 fixture (R4-2)"). The `build` check fails until the fixture is fixed. The credentials manifest declares `configuration-as-code` optional, so T-02-84 is not affected (T-02-84 and T-02-85 green in run 2).

## MAJOR (missing acceptance criteria)

- **M-1** [`ops/SlackChannel.java:154-160,181-183`, `ops/TeamsChannel.java:116-132`, `ops/GoogleChatChannel.java:106-122`] SPEC 13 criterion 4: "user-controlled text ... cannot produce a mention, a link or formatting in any channel's rendering." Ruling on known item (b): the "link" clause is not met as written, and no test measures it.
  - The code follows design section 7. User text goes only into non-parsed fields (Slack `plain_text`, Teams `TextRun`) or is HTML-escaped (Google Chat), so markup links (`[x](https://evil)`, `<https://evil|Open request>`, `<a href>`) are inert. A bare `https://...` in a reason, display name or detail line is passed through unchanged. Whether Slack, Teams or Google Chat auto-link it in these fields is **unconfirmed** here: no live-platform pass has been run (design section 12 step 7). If any of them does, user text produces a link, and the criterion's literal text is violated.
  - T-13-57..60 carry `https://evil.example` inside the injection string but check only the structure: user text in the right fields, and the only `openLink`/`OpenUrl`/mrkdwn link being Jenkins'. They do not measure rendering (note 383 says rendering is untestable).
  - The design's stated threat (section 7) is "links that can pose as the Jenkins link". A bare URL displays its own target and cannot pose as another one. The criterion's wording is wider than the design's mechanism, and both are human-owned texts. The human needs to choose. (i) Narrow criterion 4 through a DECISIONS proposal, for example "cannot produce a mention, a link whose text differs from its target, or formatting; a platform may show a bare URL typed by a user as a link". LIMITATIONS would state this. This is my recommendation: neutralising bare URLs (for example a WORD JOINER after `://`) changes text that approvers copy, such as ticket links, and is not guaranteed against every platform's link detector. (ii) Keep the wording, in which case core-dev breaks auto-linking on the three chat platforms and test-author adds a row per platform with a bare URL in the reason and in a display name.
- **M-2** [`src/test/.../ChannelPayloadTest.java:328-336`] SPEC 13 criterion 3: "The message names ... the decider or canceller". For Slack, Teams and Google Chat, no test fails if the decider/canceller field is removed. T-13-51 asserts `actor` only on the generic webhook. On the chat platforms it checks only the APPROVED message, and only for `NAMES` = the job, `Una Requester`, `Alma Approver` and `Abel Approver`. The decider (a2) is also a designated approver, so his name is present without the "Approved by" field (`ChannelMessage.java:134-136`). REJECTED and CANCELLED are not checked on any chat platform. A row is needed that asserts the decider/canceller is named on each chat platform for APPROVED, REJECTED and CANCELLED. It should use a decider who is not among the names already present (for example the label "Approved by"/"Rejected by"/"Cancelled by" next to the name), or a Manage holder who cancels.
- **M-3** [`src/test/.../ChannelPayloadTest.java:344-358`] SPEC 13 criterion 3: "the D-38a notices". T-13-52 covers the generic webhook and Slack only. No test fails if the notices are removed from Teams (`TeamsChannel.java:61-65`) or Google Chat (`GoogleChatChannel.java:52-54`). Each also needs its negative twin.

## MINOR (defaults, naming, documentation)

- **m-1** (known item a) [`config/BatchControlGlobalConfiguration/config.jelly:78,98-101`] The channel list is an entry, "Chat and webhook notifications", inside the existing group "Notifications and strategy", not a heading of its own. Ruling: **compliant**. SPEC 13 says only "configured on the Batch Control page as a list". The five fixed headings are an owner decision (2026-10-15, T-UI-288, note 362 (10c)), and the D-88 design does not revoke it. Design section 5 says "A new section **Chat and webhook notifications**", which now reads differently from the page. Request to the human: reword design section 5 ("an entry in the fifth group, Notifications and strategy"). As a consequence, that group is now always rendered, also without Mailer and without an installed strategy. This adds no behaviour; it is the place where the feature is configured.
- **m-2** (known item d) [`ops/NotificationEvent.java:40-62`; `ops/*/config.jelly:25` and `:29`] The event checkboxes use the e-mail titles, for example "New request awaiting your decision" and "Request routed to you". The same titles head the channel messages, in the Slack header, the Teams first run, the Google Chat subtitle and the generic `title`. Ruling: **no spec violation**. Design section 7's generic example fixes `"title": "New request awaiting your decision"`, so reusing the titles in messages follows the design. The second person "you" reads oddly in a shared channel and in a channel's settings. This is UX wording: view-only labels for the checkboxes are ui-dev's. Different message titles for channels would need core-dev and a design change. Apply only when the owner asks.
- **m-3** (known item e) [`ops/NotificationChannel.java:236-245,108-121`; `ops/*/config.jelly` hidden `events` value] A channel saved through the form stores its subscription explicitly. A JCasC or API channel without `events` keeps `null` (the default). An administrator's unchanged save of the page converts every `null` into the explicit list of today's eight events. Ruling: **no current violation**. The stored set equals the SPEC default ("all but `GRANT_EXPIRING`"), T-13-42/43 show no `CONFIG_CHANGE` diff, and `describe()` uses `getEvents()`. It matters once an event is added, for example `INCIDENT_OPENED` (design section 13). That event would reach JCasC channels whose events are `null` but not form-saved ones, and whether a channel is form-saved is invisible to the administrator. Request to the human: settle it in the decision that adds the next event. Either core-dev stores `null` when the submitted set equals the default, which gives up "exactly these eight", or new events are documented as opt-in for every channel.
- **m-4** [`ops/NotificationDispatcher.java:437-446`] D-12 holds in effect, but one internal difference remains. `ChannelNotifier` is always registered, so the dispatcher's notifier list is never empty. An instance without Mailer that previously returned early (`notifiers.isEmpty()`) now queues a no-op task on the dispatcher thread for every event with recipients. No connection is opened, nothing is sent or shown, and no file changes. Optional tidy-up for core-dev: drop a `ChannelNotifier` without channels in both branches, not only when the recipient list is empty.
- **m-5** [`ops/ChannelNotifier.java:53`] A channel whose name is blank is skipped without a log line. The form refuses such a channel, but JCasC and scripts do not (`NotificationChannel.java:67` maps a blank name to `null`). It is then never delivered and never shown on the monitor, a silent failure that is closely related to B-1. core-dev: refuse it in `setNotificationChannels` together with B-1, or at least log a warning.
- **m-6** [`ops/NotificationChannel.java:46-47,163,166`] The class declares `implements ExtensionPoint`, but `typeSymbol()` and `body()` are package-private abstract methods, so no other plugin can implement a channel type. ARCHITECTURE section 2 names the four shipped types only. Either core-dev drops `ExtensionPoint`, or the human records a public channel extension point in ARCHITECTURE section 2. This publishes no new behaviour.
- **m-7** [`ops/ChannelNotifier.java:113-135`, `ops/DeliveryFailure.java:34`] SPEC 13 criterion 2 says the test button "shows only the HTTP status". Without an HTTP answer it shows a fixed failure kind, which design section 2 (amendment) allows. For credential failures it adds the credential id that the administrator chose ("credential not found (credential id 'x')"). This reveals no URL, body or exception (T-13-37/38), so no change is needed. `config/BatchControlGlobalConfiguration/help-notificationChannels.html` ("shows only the HTTP status it got back") understates this. ui-dev may add "or why it could not be sent".
- **m-8** [`docs/ARCHITECTURE.md` section 2 row D-88, section 3] Section 2 says "its own bounded single-thread executor" in the singular, while the code and design section 8 have one executor per channel. Section 3's `ops/` line does not name the package-private helpers `ChannelMessage`, `ChannelCredentials` and `DeliveryFailure`. Request to the human: make the row say "per channel", and optionally list the helpers.
- **m-9** Work plan step 5 (design section 12) is still open: README, USER-GUIDE and LIMITATIONS. LIMITATIONS has not been updated, although design sections 6 and 8 say it will state the channel audience, that job names are always shown, the advice to use a private channel and the folder filter, and that Teams answers 202 before it renders. The generic test sample's `event` value `TEST` is outside the nine schema-1 events. It is documented only in `ops/GenericWebhookChannel/help.html`. These are release-manager items, outside this slice's owners, and they must exist before release.
- **m-10** Coverage gaps for lesser clauses:
  - (a) "so an upgrade changes nothing": no row loads a pre-D-88 `io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration.xml`. T-13-24 is a fresh install. The code is null-safe (`channels()`, `BatchControlGlobalConfiguration.java:701-704`).
  - (b) "whatever its recipients" for an event with an empty recipient list. This is the dispatcher branch at `NotificationDispatcher.java:437-443`, and note 383 calls it unreachable. One case may be reachable, unconfirmed: an administrator who is allowed to designate himself cancels his own pending request. `endRecipients` (`:246-259`) then removes the canceller from {requester} and {approvers}.
  - (c) The length caps with a visible ellipsis (design section 7) have no row.
  - Owner: test-author, P2.
- **m-11** T-UI-288's row text lists group 5 as `_.emailNotifications` followed by the strategy entry. With a channel configured, the hetero list adds `_.name`, `_.credentialsId` and so on to that group. The row's fixture configures no channel, so it stays accurate (ConfigPagePolishTest is green at HEAD). Where the fields of a configured channel sit is not pinned by any row. This is informational only.

## Out-of-scope items

None of these needs to be removed. Each implements or supports a spec line:

- WORD JOINER after every `<` in Slack `plain_text` too (`SlackChannel.java:154-157,181-183`). This goes beyond design section 7, where `plain_text` is "never parsed". It is defence-in-depth for criterion 4 and required by note 383 assumption (a). Keep it.
- `@Extension(ordinal = 100)` on `ChannelNotifier`, so channel enqueueing runs before the mail on the dispatcher thread. The mail content and recipients are unchanged. Keep it.
- A generic channel whose signing credential cannot be resolved fails the delivery instead of sending unsigned (`GenericWebhookChannel.java:113-125`). The design does not say this. It is documented in help and is fail-closed. Keep it.
- A read-only summary table for a Manage holder (`config.jelly:103-171`). Design section 5 ("shown read-only"). In scope.
- `HttpClient.Version.HTTP_1_1` is forced (`WebhookPoster.java:186`). This is an implementation detail that is not visible.
- Not found: approve or reject from chat, templates, personal delivery or user mapping (stage 2), new events, new switches, new files.

## What was checked

1. **Criterion 1 (channels, defaults, empty list).**
   - Four `@Symbol` types: `slack`, `teams`, `googleChat`, `genericWebhook`.
   - Fields `name`, `credentialsId`, `folder`, `events`, `includeReason`, `mentionGroupId` (Slack) and `signingCredentialsId` (generic).
   - Defaults in code against SPEC and design section 5: list `[]`; folder empty; events = all but `GRANT_EXPIRING` (`NotificationChannel.java:52-53`); `includeReason` false; no group; unsigned.
   - An empty list returns at `ChannelNotifier.java:44-47` before any executor or client exists.
   - Generic schema 1 has exactly the 14 keys of design section 7, plus `reason`/`details` only with `includeReason`. The headers and the HMAC over `timestamp + "." + body` match.
   - Tests: T-13-24..32 and T-13-27 (JCasC path `unclassified: batchControl: notificationChannels`).
2. **Criterion 2 (Administer only).**
   - `configure` removes `notificationChannels` from the form and replaces the list only when `Jenkins.ADMINISTER` (`BatchControlGlobalConfiguration.java:214-219,719-722`). The re-display draft follows the same rule.
   - `doFillCredentialsIdItems`/`doFillSigningCredentialsIdItems` are `@POST` and give the current value only for non-administrators. For administrators they list the system store's Secret text credentials.
   - `doTestChannel` (three types) has `@RequirePOST`, and `checkPermission(ADMINISTER)` is its first line. It sends the fixed sample `ChannelMessage.sample()` with no request data.
   - Tests: T-13-33..45.
3. **Criterion 3 (routing and content).**
   - Folder match is equality or `folder/` prefix, trimmed, with a trailing `/` ignored. There is one delivery per subscribed event per channel.
   - `getApprovers()` is set for every event at all eight `Notification` constructions in the dispatcher. `getActor()` is the decider for APPROVED/REJECTED, the canceller for CANCELLED, and null otherwise (design section 6).
   - The content table of design section 6 is matched for all four formats. The link comes from `JenkinsLocationConfiguration` only.
   - Tests: T-13-46..56, gaps M-2 and M-3.
4. **Criterion 4 (injection).**
   - Fields per platform as in design section 7.
   - Slack: no `link_names`/`parse`, the fallback holds no user text and is escaped, `mentionGroupId` matches `^S[A-Z0-9]{1,19}$` on save, in the setter and before rendering.
   - Teams: WORD JOINER, no `msteams`, `Action.OpenUrl`.
   - Google Chat: escapes `& < > "`, fixed header and labels, no top-level `text`.
   - Generic: JSON by library.
   - Tests: T-13-57..60, gap M-1.
5. **Criterion 5 (delivery).**
   - One single-thread executor per channel with an `ArrayBlockingQueue(1000)`, overflow logged naming the channel, event and request id.
   - `@Terminator` shutdown.
   - The client is `newHttpClientBuilder()` with `Redirect.NEVER`, and requests are built with `newHttpRequestBuilder`. Defaults 5 s / 10 s / `2000,10000` / cap 30 s.
   - Any 2xx succeeds. Retries happen on IOException, timeout, 429 and 5xx only, and at most twice. One attempt while failing.
   - Logs carry scheme and host at most; exception messages are redacted.
   - Threshold 3, in memory, cleared on success. A missing or wrong-type credential and a refused scheme count as failures.
   - Tests: T-13-61..77, gap B-1.
6. **Unchanged behaviour (D-36, D-54, D-38a, e-mail).**
   - `MailNotifier` is not in the diff.
   - `Notification` keeps every existing constructor and getter. The new 12-argument constructor is additive.
   - Dispatcher: with recipients, the same notifiers as before plus `ChannelNotifier`. Without recipients, only a `ChannelNotifier` with channels, so the e-mail and third-party notifiers are still never called with an empty list.
   - `NotificationTest` (11), `EmailNotificationTest` (5), `EmailNotificationWithoutMailerTest` (1), `GrantMailContentTest` (2) and `RequestEndStateTest` (5) are green at HEAD.
7. **D-12 / switch off.** D-88 has no switch. The empty list is "off": no executor, HTTP client, monitor activation or file. m-4 is the only internal difference.
8. **Boundaries and ownership.**
   - No `action/` change, and no state transition or store write is added (SPEC section 4 untouched).
   - Each commit touches one owner's paths: docs (human/main), `pom.xml` (release-manager), `src/test` + TEST-MATRIX (test-author), `config/` + `ops/` Java (core-dev), `src/main/resources` (ui-dev).
   - The `ACL.SYSTEM2` uses carry their reason (`ChannelCredentials.java:41-46`, `NotificationChannel.java:299-301`), and the Administer check precedes them on the web paths.
9. **Storage (ARCHITECTURE section 5).**
   - The list is a field of the GlobalConfiguration XML. No new file under `$JENKINS_HOME/batch-control/`.
   - The XML holds credential ids only.
   - The D-52 record describes channels by `describe()` (ids, no values). Tests: T-13-43, T-13-77.
10. **Defaults table (SPEC section 5).** It has no `notificationChannels` row. This follows the precedent of `emailNotifications`, whose default lives in item 13. The code default matches the item 13 text.
11. **ARCHITECTURE section 2.** It names `ChannelNotifier`, the four `NotificationChannel` `Describable`s with `@Symbol`, `WebhookPoster` on `ProxyConfiguration` and `ChannelFailureMonitor`; all are present as described (wording: m-8).

Unconfirmed:
- Rendering on real Slack, Teams and Google Chat, and their acceptance of the payloads (design section 12 step 7 not done).
- Whether the platforms auto-link bare URLs (M-1).
- The full suite on JDK 21 and 25 and on Windows.
- Whether the post-adoption design amendments 7d58b1d6 and 0c0ae48d were approved by the owner. The caller named them as the baseline, and they conflict with no SPEC line.

## Request:
- `src/main/java/io/jenkins/plugins/batchcontrol/config/BatchControlGlobalConfiguration.java` (core-dev): refuse duplicate channel names (trimmed, case-insensitive) in `validateChannels` and in `setNotificationChannels`, and a blank name in the setter (B-1, m-5). Alternatively, key `WebhookPoster.EXECUTORS` and `ChannelFailureMonitor.streaks` by a per-channel identity in `ops/` (B-1).
- `src/test/java/io/jenkins/plugins/batchcontrol/OptionalDependencyFixtures.java` and `docs/TEST-MATRIX.md` (test-author): add `credentials` and `plain-credentials` to `REQUIRED` and to the T-02-86 row and class javadoc (B-2). Add rows: duplicate names refused on save and through JCasC, or two same-named channels tracked separately on the monitor (B-1); decider/canceller named on Slack, Teams and Google Chat for APPROVED, REJECTED and CANCELLED (M-2); D-38a notice on Teams and Google Chat with negative twins (M-3); pre-D-88 configuration file loads with an empty list (m-10 a); length caps (m-10 c).
- `docs/DECISIONS.md` and `docs/SPEC.md` (human): rule on M-1. Either narrow criterion 4's "a link" (proposal text in M-1), or keep it, which sends core-dev and test-author the code and rows of M-1 (ii). Settle m-3 in the decision that adds the next event.
- `docs/DESIGN-CHAT-NOTIFICATIONS.md` section 5 (human): "an entry in the Notifications and strategy group" instead of "a new section" (m-1).
- `docs/ARCHITECTURE.md` section 2 D-88 row (human): one executor per channel; optionally name the helpers in section 3 (m-8). Record or reject `NotificationChannel` as a public extension point (m-6).
- `src/main/java/io/jenkins/plugins/batchcontrol/ops/NotificationChannel.java` (core-dev, optional): drop `implements ExtensionPoint` if the human does not record it (m-6). `ops/NotificationDispatcher.java` (optional): skip a `ChannelNotifier` without channels in both branches (m-4).
- `src/main/resources/io/jenkins/plugins/batchcontrol/config/BatchControlGlobalConfiguration/help-notificationChannels.html` (ui-dev, optional): the test result is the HTTP status or why it could not be sent (m-7). Checkbox labels only on the owner's request (m-2).
- `docs/LIMITATIONS.md`, `docs/USER-GUIDE.md`, `README.md` (release-manager): work plan step 5 of the design: channel audience and job names, private channel and folder filter, Teams 202, the generic `TEST` sample event (m-9).
