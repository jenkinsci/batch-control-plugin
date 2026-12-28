# Security Review 41

Scope: the D-88 slice (chat and webhook notifications, issue #207), `git diff a05f81ef..HEAD -- src/main pom.xml`
(commits d1f1ca27, 2447563f, 65e3c839), branch `YongGoose/alert` at `65e3c839`. Standards:
HOSTING-CHECKLIST section B, the CLAUDE.md rules, SPEC item 13's five "(D-88)" criteria, and
`docs/DESIGN-CHAT-NOTIFICATIONS.md` sections 2 and 5–9.

Method: I read every changed file in full and ran the checklist greps over the slice. I also ran
these probes:
- a json-lib probe against the `2.4-jenkins-15` jar that Jenkins 2.568.3 uses;
- `javap` of configuration-as-code `2121.v86fe99d4b_b_a_b_` and jenkins-core `2.568.3`, for the
  permission facts quoted below;
- `mvn -q -o -DskipTests verify`, to refresh SpotBugs.

I did not run the test suite, and nothing was tried against a live Slack, Teams or Google Chat
workspace. The checklist items this slice does not touch (the delegating strategy, the
state-transition locking, the Item/Discover dashboard) are out of scope; security-40 last reviewed
them.

## Summary: BLOCKER 0 / HIGH 0 / MEDIUM 1 / LOW 3 / INFO 6

BLOCKER here is CRITICAL in the delegation's terms.

## BLOCKER (grounds for hosting rejection)

None.

## HIGH

None.

## MEDIUM

- [S-41-01] `ops/SlackChannel.java:154-160,181-183` (`plainText`, `breakAngles`),
  `ops/TeamsChannel.java:116-132` (`run`, `neutralise`) and `ops/GoogleChatChannel.java:106-122`
  (`decoratedText`, `escape`). The user text comes from `ops/ChannelMessage.java:119-138` (subject,
  and the display names of the requester, the approvers and the actor) and `:151-169` (reason and
  details).
  **A bare URL or domain in user-controlled text reaches the three chat formats unchanged. A client
  that auto-links plain text then turns it into a clickable link inside the plugin's own
  message.** The formats only break `<` or HTML-escape. Nothing touches `://`, `www.`, a bare
  `name.tld` or `user@host`.
  - Basis: SPEC item 13, D-88 criterion 4 ("user-controlled text ... cannot produce a mention, a
    link or formatting in any channel's rendering"); HOSTING-CHECKLIST B (escaping user input in
    output); design section 9.4.
  - Failure scenario: any user who may file a request sets their own Jenkins full name (on their
    account page) to `Approve here: https://evil.example/batch-control/requests/x`, then files a
    request. The requester's display name is in every message, and `includeReason` off does not
    change that. Approvers then see the attacker's URL next to the real "Open request" link. If the
    client linkifies the field, it is a working phishing link inside a trusted bot message. With
    `includeReason` on, the reason carries the same text.
  - Item names cannot carry `://`, because `Jenkins.checkGoodName` refuses `:` and `/` inside a
    name. A folder path can still spell a bare domain (`evil.example/login`).
  - Neither core-dev nor I verified whether each client linkifies these particular fields
    (Slack `plain_text`, Teams `TextRun`, Google Chat `decoratedText`). Slack documents URL
    auto-conversion only for `mrkdwn` with `verbatim: false`. Teams and Google Chat document no
    switch for card text.
  - Severity: MEDIUM (missing escaping), because the criterion is a stated guarantee and the code
    does nothing towards it. If the live pass (S-41-10) shows that no platform linkifies these
    fields, the finding can be closed as verified rather than fixed.
  - Fix direction (core-dev): one shared `ChannelMessage.defang(String)`. It runs after `oneLine`
    and before each format's own escaping. Slack, Teams and Google Chat use it. The generic webhook
    does not, because it carries data, not markup. It makes three changes:
    1. `://` becomes `:` + U+2060 + `//`. This breaks every scheme URL. It also fails when pasted
       into a browser: the WHATWG parser reads the joiner as the host, and UTS #46 maps it to an
       empty host.
    2. U+2060 goes after every `.` that has a letter or digit before it and a letter after it.
       This covers `evil.example`, `www.evil.example` and `evil.co.uk`, and leaves `1.2` alone.
    3. U+2060 goes after an `@` that sits between word characters. Clients turn e-mail addresses
       into `mailto:` links.
  - Cost of the fix:
    - Copied text carries invisible characters. A URL, domain, e-mail address or file name
      (`report.csv`) copied from a message no longer pastes back exactly. For links that is the
      point; for file names it is a nuisance.
    - Chat search may not match such a token.
    - Each break adds one character, which counts against the truncation limits.
    - The injection tests must compare with the joiner.
    - Rendering costs nothing: U+2060 is zero-width and default-ignorable, and the formats already
      rely on it.
  - Cheaper alternative: breaking only `://` (the example in the brief) touches far fewer tokens.
    It still leaves bare domains linkable wherever a client linkifies them, so on its own it does
    not meet the criterion.
  - If the owner would rather not alter the text, the other route is to amend criterion 4 (a human
    decision in DECISIONS) and add a LIMITATIONS line.
  - Proposed regression test:
    - Given a Slack, a Teams and a Google Chat channel with `includeReason`, a requester whose full
      name is `DN https://evil.example/a www.evil.example mail@evil.example`, and the reason
      `see evil.example/login`,
    - When REQUEST_CREATED is delivered,
    - Then no string value in the three payloads, apart from the plugin's own link, holds any of
      these without U+2060 inside: `://`, a `[A-Za-z0-9]\.[A-Za-z]` pair, or `\w@\w`. The Slack
      link section, the Teams `Action.OpenUrl` and the Google Chat `openLink` still hold the
      configured Jenkins URL unchanged.

## LOW

- [S-41-02] `ops/ChannelMessage.java:225-227` (`oneLine` folds line breaks only), at the same
  three render points as S-41-01.
  **Unicode bidirectional controls in a display name, a job name or the reason are passed to the
  chat platforms, so user text can visually reorder itself and the text after it.**
  - Basis: SPEC D-88 criterion 4 ("formatting"); spoofing who asked.
  - Failure scenario: a requester whose full name is `U+202E` + `nimda` shows as
    `Requester: admin`. An override in a reason flips the words that follow it.
  - Severity: LOW. It affects display only. The real requester id is still on the request page and
    in the audit history. Whether each client honours the controls is unverified (S-41-10).
  - Fix direction (core-dev): in the same shared helper, remove U+202A–U+202E, U+2066–U+2069,
    U+200E, U+200F, U+061C, and the C0/C1 controls other than the line breaks `oneLine` folds, from
    user text in the three chat formats. Right-to-left scripts still render correctly through the
    implicit bidi algorithm, so ordinary text costs nothing.
  - Proposed regression test:
    - Given a requester whose full name is `X` U+202E `Y` U+2066 `Z`,
    - When the Slack, Teams and Google Chat bodies are built,
    - Then no string in them contains a code point from those ranges.

- [S-41-03] `config/BatchControlGlobalConfiguration.java:749-779` (`validateChannels` requires a
  name but not a unique one), `:688-699` (`setNotificationChannels`, the JCasC path, checks
  nothing), `ops/WebhookPoster.java:88,101-105` (one executor per name),
  `ops/ChannelFailureMonitor.java:73-92` (one streak per name), `ops/ChannelNotifier.java:53` (a
  channel without a name is skipped silently).
  **Two channels with the same name share one delivery thread and one failure streak. A channel
  without a name never delivers and is never reported.**
  - Basis: D-88 criterion 5 (shown on the monitor after three failures) and design section 8 (a
    dead endpoint never delays another channel).
  - Failure scenario: an administrator names both a Slack channel and a Teams channel
    `approvals`, and the Teams workflow is then deleted (404).
    - Every Slack success clears the shared streak, so the Teams failure never reaches the
      monitor.
    - Teams' retries hold up Slack's messages on the shared thread.
    - The help text (`NotificationChannel/help-name.html`) asks for distinct names, but nothing
      enforces it, neither on the form nor through JCasC.
  - Severity: LOW. It needs an administrator's misconfiguration, but its failure mode is the
    silent outage the monitor exists to catch.
  - Fix direction (core-dev):
    - In `validateChannels`, refuse a duplicate name (compared after trimming, without regard to
      case) and a blank one, naming the field.
    - In `setNotificationChannels`, log a WARNING that names a duplicate or blank entry, or drop
      it, so JCasC cannot produce the state either.
    - Keying executors and streaks by list position instead would also fix it, but the monitor
      could then no longer say which channel is meant.
  - Proposed regression tests:
    - Given an administrator's form with two channels named `ops`, When it is saved, Then a
      FormException names `name` and the stored list is unchanged.
    - Given a JCasC file with two `ops` channels, When it is applied, Then a WARNING names `ops`.

- [S-41-04] `ops/NotificationChannel.java:289-308` (`secretTextItems` lists every Secret text
  credential in the root store, Global and System scope alike), `ops/ChannelCredentials.java:47-50`.
  There is no `doCheckCredentialsId` or `doCheckSigningCredentialsId`.
  **Nothing warns when the webhook URL or the HMAC signing secret is a Global-scoped credential.
  Any job can bind and read a Global credential, which means anyone with Item/Configure on any
  job.**
  - The credentials plugin's Add dialog defaults to Global.
  - Failure scenario, webhook URL readable: a job configurer can post a fake "awaiting your
    decision" message with their own link into the approvers' channel, as Jenkins.
  - Failure scenario, signing secret readable: they can forge correctly signed deliveries (for
    example an `APPROVED` event) to the generic receiver. That defeats the purpose of the
    signature.
  - Only `help-credentialsId.html` recommends System scope.
  - Severity: LOW. It needs the administrator's choice, and no Batch Control path exposes the
    value.
  - Fix direction (core-dev):
    - Add `@POST` `doCheckCredentialsId` and `doCheckSigningCredentialsId`. The permission test
      comes first, and anyone without Administer gets `FormValidation.ok()`.
    - Return a WARNING when the resolved credential's scope is not `SYSTEM`: "Jobs can read a
      Global credential; use scope System."
    - `f:select field=...` picks these methods up without a view change.
    - Restricting the list to System scope would be stronger, but it would break existing setups
      and JCasC files that name a Global id. A warning is the proportionate step.
  - Proposed regression test:
    - Given a Global-scoped Secret text `g` and a System-scoped one `s`,
    - When an administrator POSTs the check with `g`, Then it answers WARNING; with `s`, Then OK;
    - When a Manage-only user POSTs it, Then it answers OK with no message.

## INFO

- [S-41-05] `ops/WebhookPoster.java:88,101-121`, `ops/ChannelNotifier.java:58`. A channel that is
  removed or renamed keeps its executor, and its queued deliveries still go out. Each queued item
  captured the old channel object and resolves the credential when it is sent. An administrator
  who removes a channel because its webhook leaked, or because the channel's audience changed,
  expects no more posts to it. Up to the queued backlog, normally empty, unless the endpoint is
  slow, still goes out.
  - The executors map is only cleared at `@Terminator`. Idle threads exit after 60 s, so the leak
    is objects only, and only administrators create names.
  - Fix: on a save that changes the list, `shutdownNow()` the executors of names no longer
    configured and log the dropped count. Alternatively, `deliver` can recheck that a channel with
    that name and credential id is still configured.
  - Test: Given a stalled receiver with five queued events, When the administrator removes the
    channel, Then the receiver gets at most the one in flight.

- [S-41-06] `ops/ChannelMessage.java:66-73,213-222`. The test button's "fixed sample" resolves the
  ids `requester` and `approver` through `User.getById`. If real users with those ids exist, their
  user-chosen display names go into the administrator's test post. These are neutralised like all
  user text, but it is not the fixed sample criterion 2 describes.
  - Fix: skip display-name resolution for the sample.
  - Test: Given a user `requester` with the full name `X-REAL`, When the test button runs, Then
    the posted body does not contain `X-REAL`.

- [S-41-07] `ops/SlackChannel.java:146-150`. The Slack payload does not set `unfurl_links` or
  `unfurl_media`. For app and webhook messages Slack unfurls media by default. If a client
  linkifies a user URL (S-41-01), Slack would then fetch it and show an attacker-chosen preview
  image in the approvers' channel.
  - Fix: set both to `false`. It costs nothing: a preview of a Jenkins page needs a login anyway.

- [S-41-08] `ops/ChannelNotifier.java:52-63`, `ops/SlackChannel.java:103-105`. Every request event
  is posted and, with `mentionGroupId`, pings the whole Slack user group. A user who files and
  withdraws requests in a loop can flood the channel and its members, and can fill the per-channel
  queue (1,000). Legitimate events are then dropped, though each drop is logged. E-mail has the
  same exposure today, and every request is attributable in the audit history.
  - If wanted: a per-channel rate limit or coalescing, or a LIMITATIONS line.

- [S-41-09] `ops/GoogleChatChannel.java:109`. The value is truncated after HTML escaping, so the
  cut can split an entity (`&am…`). This is cosmetic: `<` is escaped first, so no markup can form.
  - Fix: truncate first, then escape, with a limit that leaves room for the escapes.

- [S-41-10] Platform behaviour that only a live pass can settle; none of it has been verified:
  - Teams Workflows keeps U+2060. A flow step that strips format characters would re-form `<at>`.
  - Workflows does not turn an entity-encoded `&lt;at&gt;x&lt;/at&gt;` in user text into a
    mention.
  - Whether Slack's client linkifies URLs and domains in `plain_text`, and whether Google Chat and
    Teams linkify them in `decoratedText` and `TextRun`.
  - Whether the three clients honour bidi controls.

  These belong in the manual pass against real workspaces (design section 12, step 7). The
  results decide S-41-01 and S-41-02.

## Checked and found to be fine

- Web methods in the slice (10, from the grep):
  - The four `doTestChannel` (`SlackChannel.java:240-251`, `TeamsChannel.java:159-163`,
    `GoogleChatChannel.java:149-153`, `GenericWebhookChannel.java:172-179`) have `@RequirePOST`,
    and `Jenkins.get().checkPermission(Jenkins.ADMINISTER)` is their first statement (CLAUDE.md
    rule; SECURITY-976/-985 pattern absent).
  - The five `doFill*Items` (Slack:210, Teams:149, GoogleChat:139, Generic:154 and 162) and
    `doCheckMentionGroupId` (Slack:218) have `@POST` and a `hasPermission(ADMINISTER)` test first.
  - The configuration is global only, so no job-scoped permission is involved.
- Credential list for anyone without Administer: `secretTextItems(false, current)` echoes only the
  submitted id (`NotificationChannel.java:292-297`). Nothing is enumerated, and `includeMatchingAs`
  is reached only after the Administer test.
- A Manage-only holder cannot add, change, reorder, remove or re-point a channel:
  - `configure` removes `notificationChannels` from the form before any `bindJSON`. It replaces the
    list only when `mayConfigureChannels()` (Administer) is true
    (`BatchControlGlobalConfiguration.java:211-219`, `:255-262`). No other form key binds to
    `setNotificationChannels`.
  - The gate sits inside `configure`, so it holds on both entry points: the plugin page
    (`BatchControlConfigurationLink.doConfigSubmit`, `@RequirePOST` + `BatchControl/Manage`,
    `:118-127`) and core's `manage/configure`.
  - `draftOf` (`:113-131`) binds submitted channels only for Administer, and only onto a candidate
    copy that is never saved (`save()` returns early for a candidate).
  - Batch Control has no path to change a credential's value. That needs the credentials plugin's
    own Credentials/Update on the system store.
- JCasC (javap of configuration-as-code 2121): `doApply`, `doReplace`, `doConfigure` and
  `doCheckNewSource` require ADMINISTER. `doReload` requires MANAGE but only re-reads the source
  that an administrator chose. Export, schema and reference need SYSTEM_READ and carry credential
  ids only.
- Credential lookup context (SECURITY-3752):
  - Delivery and the test button both resolve by id, in the root context, as SYSTEM2
    (`ChannelCredentials.java:47-50`). That is the same store the fill method lists
    (`NotificationChannel.java:302-303`).
  - Channels exist only at global level, so no item context is bypassed. Folder stores are not
    consulted at root, so a folder administrator cannot shadow an id.
  - Both SYSTEM2 points carry a reason comment, and they run after the Administer check (test) or
    for ids an administrator configured (delivery).
- Plain-text secrets (SECURITY-1628/-3294/-2056 pattern absent):
  - The channel classes hold credential ids only, with no `Secret` and no URL field.
  - `toString()` and `describe()` (`NotificationChannel.java:189-212`) and the D-52 record
    (`describeChannels`, `BatchControlGlobalConfiguration.java:460,790`) carry ids, names, folders
    and events.
  - The global `config.xml` holds the same.
- Secrets kept out of logs and exceptions. I checked every `LOGGER`, `FormValidation` and `throw`
  in the slice (grep list):
  - Log lines name the channel, the event and the request id; the URL appears only as `where(uri)`
    (scheme and host); an exception appears as its class name, or as a message passed through
    `redact` at FINE.
  - `DeliveryFailure` holds a fixed kind plus a credential id, with suppression and the stack trace
    disabled (`DeliveryFailure.java:34`).
  - The `URISyntaxException` message is dropped (`ChannelCredentials.java:70-72`), and the HMAC
    failure keeps only the class name (`GenericWebhookChannel.java:135`).
- Test button reflection: it returns `HTTP <status>`, or a fixed kind plus a credential id, through
  `FormValidation.ok/error(String)`, which escape. The response body is closed unread before the
  status is used (`WebhookPoster.java:244-247`), so it cannot be used to read internal endpoints.
- Redirects, scheme and proxy:
  - The client is built with `newHttpClientBuilder().followRedirects(NEVER)`
    (`WebhookPoster.java:184-188`) and requests with `newHttpRequestBuilder(uri)`.
  - Only `http` and `https` with a host are accepted; opaque URIs are refused
    (`ChannelCredentials.java:74-77`).
  - TLS verification is the default: there is no TrustManager or HostnameVerifier in `src/main`.
- Failure monitor: `AdministrativeMonitor.getRequiredPermission()` defaults to ADMINISTER (javap,
  core 2.568.3). The message holds the name, the time and `HTTP n` or a fixed kind. The view is
  escape-by-default.
- Jelly:
  - All six changed views declare `escape-by-default='true'`, and there is no `escapeXml="false"`
    or `<j:out` (grep #2).
  - Administrator-entered values appear only in text nodes. `f:entry` titles are fixed strings.
  - The read-only branch for Manage-only users renders no inputs, so no fill or test call is made.
  - `f:validateButton` POSTs with the crumb.
- Slack:
  - User text goes only into `plain_text`, with `emoji: false` and a U+2060 after every `<`.
  - The fallback `text` holds plugin words and the request id, with `&`, `<` and `>` escaped.
  - Neither `link_names` nor `parse` is sent (grep).
  - The only markup is the plugin's own: `<!subteam^ID>`, with the ID checked by
    `^S[A-Z0-9]{1,19}$` and `matches()` both in the setter and at render time, so a hand-edited XML
    cannot inject; and the link, whose target is escaped and whose `|` is encoded.
- Teams: every string goes through `run()` → `neutralise`. There is no `TextBlock` and no `msteams`
  entity. The only link is an `Action.OpenUrl` built from the Jenkins URL that an administrator
  configured. In core, that URL requires Administer, which is the Descriptor default.
- Google Chat: `decoratedText` text is HTML-escaped (`&`, `<`, `>`, `"`). The header title,
  subtitle, top labels and button text are fixed. There is no top-level `text`, so `<users/all>`
  cannot ping.
- Generic webhook and the json-lib quirk:
  - The probe against json-lib `2.4-jenkins-15` shows that `{"approved":true}`, `[1,2]`, `null`,
    `{a=1}` and `function(){ }, "evil": "1", "z": { }` all stay JSON strings. So none of the four
    payloads suffers type confusion, and none emits a function raw.
  - The headers are plugin-made (an event enum, a UUID, epoch seconds, hex).
- Resource limits:
  - Each channel's queue is bounded at 1,000 with `AbortPolicy`, and the drop is logged.
  - An idle thread exits after 60 s.
  - One delivery is bounded at most at three request timeouts plus the delays, with Retry-After
    capped at 30 s. A failing channel gets one attempt.
  - Each post's `HttpClient` is shut down in `finally`.
  - The `@Terminator` calls `shutdownNow` and waits 5 s, and an interrupt ends a retry sleep.
  - The dispatcher-side `notify` only enqueues; display names are resolved on the channel thread.
- Nothing changes while unconfigured (D-12):
  - With an empty list and no recipients, `dispatch` drops `ChannelNotifier` (`hasChannels()`) and
    returns before any executor runs.
  - `notify` returns at once, and no connection is opened.
  - The e-mail path still requires recipients, exactly as before.
- Folder filter: the subject must equal the folder or start with `folder/`, and `..` cannot be an
  item name. A null subject never matches a set filter.
- `includeReason`: the reason and details are withheld in all four formats unless it is set
  (`ChannelMessage.java:151-169`, `GenericWebhookChannel.java:95-100`).
- CSV (#6): a CONFIG_CHANGE cell starts with the field name, and the existing formula defence
  applies (`CsvWriter.java:34,119-128`).
- Paths (#5): no file path is built from user input in the slice (the grep is empty).
- XStream (#7): the channel classes are plain fields (`String`, `boolean`, `List<enum>`). An
  unknown type falls to core's robust converter.
- Information disclosure (#9): no new page or getter exposes channels below
  `BatchControl/Manage`. Manage-only holders and SystemRead holders see ids, names and folders,
  never values.
- Concurrency (#10): `notificationChannels` is volatile and replaced as a whole. The monitor uses
  `ConcurrentHashMap.merge`. A form save stays one transaction under the instance monitor.
- `@Restricted(NoExternalUse.class)` is on every internal class: `ChannelNotifier`,
  `WebhookPoster`, `ChannelMessage`, `ChannelCredentials`, `DeliveryFailure` and
  `ChannelFailureMonitor`.
- SpotBugs (#11): `mvn -q -o -DskipTests verify` exited 0. `target/spotbugsXml.xml` reports
  `total_bugs='0'` and lists the new classes, and no source file is newer than the analysed
  classes.

## Unconfirmed

- Live rendering on Slack, Teams and Google Chat (S-41-01, S-41-02, S-41-10).
- The D-88 test classes (`Channel*Test`): I did not run them. Only the SpotBugs build was run.
- Stapler routing to channel objects through `/descriptorByName/...` getters. By reading: a channel
  has no index view, is not `@ExportedBean`, and its `config.jelly` renders no field values outside
  the hetero list, because `instance` and `descriptor` are unset. I did not probe it.

## Request: src/main/java/io/jenkins/plugins/batchcontrol/ops/** (core-dev) the S-41-01 and S-41-02 helper in `ChannelMessage` used by the three chat formats; S-41-04 `doCheckCredentialsId`/`doCheckSigningCredentialsId`; S-41-05 executor pruning; S-41-06 sample without display-name resolution; S-41-07 Slack unfurl flags; S-41-09 truncate-then-escape
## Request: src/main/java/io/jenkins/plugins/batchcontrol/config/BatchControlGlobalConfiguration.java (core-dev) S-41-03 duplicate and blank channel names refused on save, warned on JCasC
## Request: src/test/**, docs/TEST-MATRIX.md (test-author) the regression tests proposed for S-41-01..06
## Request: e2e/** (e2e-tester) the S-41-10 items in the manual pass against real workspaces
## Request: docs/LIMITATIONS.md, docs/USER-GUIDE.md (release-manager) channel audience and always-shown job names; System scope for both the webhook URL and the signing secret; distinct channel names; Teams 202 before rendering; the S-41-01 residual if the owner accepts it instead of the fix
## Request: docs/DECISIONS.md (human) only if the owner chooses to amend D-88 criterion 4 rather than apply the S-41-01 fix
