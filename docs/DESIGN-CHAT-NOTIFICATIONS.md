# Design: chat and webhook notifications for approvers

Status: **stage 1 adopted as D-88 (owner decision, 2026-12-18).** Section 11 is
recorded in `docs/DECISIONS.md` and SPEC item 13. Stage 2 is still a proposal.

## 1. What was asked

> When someone submits a request for review, the administrators should get a
> message through Slack and the like. Not only Slack: other channels too.

"Administrators" here means the people who decide requests: the global approver
list and, for each request, the approvers the requester designated (D-04, D-37).

## 2. What already exists, and the gap

Most of the work is done. SPEC item 13 and D-36 already give us:

- the extension point `ops.BatchControlNotifier`, which receives every request
  event (`REQUEST_CREATED`, `APPROVERS_CHANGED`, `APPROVED`, `REJECTED`,
  `EXPIRING`, `GRANT_EXPIRING`, and the D-54 end events `CANCELLED`, `EXPIRED`,
  `INVALIDATED`) for run, change and activation requests;
- `ops.Notification`, an immutable plain-text description of the request with
  the intended recipients and a link built from the configured Jenkins URL only;
- `ops.NotificationDispatcher`, which calls every notifier on one background
  thread with a bounded queue, after the state change is persisted, so a
  notifier can never fail or delay a request;
- `ops.MailNotifier`, the shipped e-mail channel (Mailer, optional, off by
  default).

D-36 said "other channels can be contributed by other plugins". Nobody will
write a Slack bridge for a new plugin, so that sentence leaves the feature
unused. What is missing is not the event plumbing but two things:

1. **Channels.** A way to deliver the existing events to Slack, Microsoft Teams,
   Google Chat and arbitrary HTTP receivers.
2. **Identity.** Mail resolves a Jenkins user to an address through Mailer. A chat
   platform has its own user ids, and Jenkins has no standard mapping to them.

The second problem is what splits this design into two stages.

### Prior art

Two plugins solve parts of this, and both reached the conclusions this design
reaches. We borrow their patterns, not their code, and take no dependency on
either (section 10).

- **Interactive CI** (`interactive-ci`, first released 2026-09): notifies
  pending pipeline input prompts through Slack, Teams and e-mail. One
  `NotificationChannel` `Describable` per platform with a `@Symbol`; webhook
  URLs as Secret text credentials; a credentials list box that checks
  permission first and otherwise returns only the stored value
  (`includeCurrentValue`), which is exactly what a Manage-only viewer of our
  page needs (section 5); `@POST` fill methods; a `WebhookPoster` on
  `ProxyConfiguration` that checks the scheme, discards the response body and
  never logs the URL; delivery off the calling thread; and Slack deliberately
  notify-only, with no app, buttons or inbound answers. Where this design goes
  further: Slack text in `plain_text` blocks (it sends unescaped `text`),
  Adaptive Cards for Teams Workflows webhooks (it sends the legacy
  MessageCard), retries, and the failure monitor.
- **Slack Notification** (`slack`): the de facto mapping from Jenkins users to
  Slack users. A `SlackUserIdResolver` extension point; `EmailSlackUserIdResolver`,
  which takes the address from `MailAddressResolver` and calls
  `users.lookupByEmail` with a bot token; and `SlackUserProperty`, which caches
  the resolved id on the user, lets the user override it, and lets the user opt
  out. Stage 2 follows this shape (section 4). Its advisory SECURITY-976
  (2019: a connection test without POST or a permission check let Overall/Read
  users send stored credentials to a URL of their choice) is why the test
  button rules in section 5 exist.

A code-level review of six notifier plugins at implementation start
(2026-12-18: Slack Notification, Office 365 Connector, Telegram Bot,
Mattermost, Google Chat Notification, Interactive CI) changed sections 7 and 8
in these points, each taken from a mistake one of them made:

- `ProxyConfiguration.newHttpClient()` follows redirects; Interactive CI uses
  it. We build from `newHttpClientBuilder()` and set `Redirect.NEVER` ourselves.
- Teams Workflows answers **202**. Office 365 Connector accepted only 200 and
  posted every message three times (its issue #356). Any 2xx is success.
- Teams Workflows turns a plain `<at>…</at>` in text into a real mention
  without any mention entities (Office 365 Connector issue #416, PR #418), so
  leaving out entities is not enough.
- The Slack plugin always sends `link_names: 1`, which turns a literal
  `@channel` into a ping; we never send `link_names` or `parse`.
- Logging: Google Chat Notification logs the raw webhook URL on failure,
  Mattermost logs the URL and the payload, Telegram's `toString()` returns the
  bot token. Office 365 Connector's habit of logging scheme and host only is
  the one to copy.
- Retries: Office 365 Connector retries three times at once and on 4xx too;
  the Slack, Mattermost and Google Chat plugins do not retry and post on the
  build thread.
- Test buttons that reflect `e.getMessage()` or the response body (Slack,
  Mattermost) are replaced by `HTTP <status>` or a fixed failure kind.
- Advisories in this family: SECURITY-976 (Slack) and SECURITY-985
  (Mattermost), test connection without POST or permission check;
  SECURITY-1628 (Mattermost), SECURITY-3294 (Telegram) and SECURITY-2056
  (build-notifications), secrets stored in plain text; SECURITY-3752 (Google
  Chat Notification), credentials looked up in the wrong context.

## 3. The decisions that shape it

| # | Decision | Recommendation |
|---|---|---|
| 1 | Post to a shared channel, or message each approver personally? | **Stage 1: a shared channel per incoming webhook, optionally mentioning a Slack user group.** Stage 2: personal delivery (Slack bot DM, per-user mentions). |
| 2 | Which platforms in stage 1? | **Slack, Microsoft Teams, Google Chat, and a generic signed JSON webhook.** The generic one covers everything else through a relay. |
| 3 | Build the HTTP delivery ourselves, or depend on the Slack plugin and its relatives? | **Ourselves**, one small HTTP poster through Jenkins' proxy configuration, borrowing the patterns of Interactive CI and the Slack plugin (section 2). |
| 4 | Where does the webhook URL live? | **A Jenkins credential (Secret text)** referenced by id. The URL is the secret. |
| 5 | Who may configure channels? | **`Overall/Administer` only**, although the rest of the Batch Control page needs only `BatchControl/Manage`. |
| 6 | What does a channel message contain? | Job or scope, requester, designated approvers, the decider, a link. **The reason only when the channel opts in.** |
| 7 | Approve and reject buttons in the chat? | **No.** The message links to the Jenkins decision page. |

The reasons follow.

## 4. Delivery model

### Stage 1 — channel webhooks

Every platform in scope offers an *incoming webhook*: a secret URL that posts
into one channel. Setting one up takes the administrator a minute, needs no
bot, no OAuth app and no user lookup, and works the same on all four targets.
The approvers of a team usually share a channel already, so "a message in the
approvers' channel" is what most installations want first.

A channel receives each subscribed event **once**, whoever the event's
recipients are. The message names the designated approvers in plain text
(`Approvers: alice, bob`) rather than mentioning them, because a webhook
cannot resolve a Jenkins user to a chat user (section 2, point 2). A message
that names a decider or canceller leaves the approvers out (D-88a).

To still ping someone, a Slack channel may name one **Slack user group**
(`mentionGroupId`, for example the group behind `@batch-approvers`), which the
message mentions as `<!subteam^ID>`. The group is maintained in Slack, so
Jenkins holds no per-user mapping at all. It pings every member rather than
only the designated approvers; that is acceptable because any one designated
approver decides (D-37) and their names are in the message. User groups need a
paid Slack plan; without one the field stays empty and nothing is mentioned.

Several channels may be configured, each with an optional **folder filter**,
so the payments team's requests go to the payments channel and nothing else
does. The filter matches the request's subject (job full name, or the change
request's scope) when it equals the folder or starts with `folder/`.

### Stage 2 — personal delivery (later, separate decision)

- **Slack app mode**: a bot token (Secret text credential) instead of a
  webhook. Users are mapped the way the Slack plugin maps them (section 2,
  prior art): the address from `MailAddressResolver.resolve(user)`, so LDAP
  and Active Directory resolvers apply, is looked up with
  `users.lookupByEmail`; the result is cached in a user property that the user
  may override or use to opt out. Two differences from the Slack plugin: the
  cached id expires and is resolved again (a Slack account can change), and the
  address is sent URL-encoded. The message goes to the approver as a DM or
  mentions them in the channel, and the bot can update its own message when
  the request is decided (`chat.update`: "Approved by bob"), which a webhook
  cannot. A wrong mapping misdirects a notification; it never grants a
  decision, which stays on the Jenkins page under the approver's own identity.
- **Teams mentions**: an Adaptive Card can mention a user by UPN, which is the
  e-mail address in most tenants; no lookup needed.
- More formatters on demand: Mattermost, Discord, and the Korean workplace
  messengers with incoming webhooks (JANDI, Dooray!).

Stage 2 is kept out of the first slice because it adds an outbound API with
scopes, rate limits and an identity mapping that can be wrong, and each of
those needs its own review. Stage 1 is useful without it.

## 5. Configuration

An entry **Chat and webhook notifications** in the "Notifications and
strategy" group of the Batch Control configuration page (the page keeps its
five group headings, T-UI-288), holding a list of channels. Channel names are
unique and not blank, because delivery threads and the failure monitor are
keyed by name. Each channel type is a
`Describable` with its own descriptor, so the list is a standard hetero list
and JCasC works without extra code.

| Field | Meaning | Default |
|---|---|---|
| `name` | Label used in logs, the test result and the failure monitor | required |
| `credentialsId` | Secret text credential holding the webhook URL | required |
| `folder` | Only requests under this folder (full name); empty = all | empty |
| `events` | Subscribed `NotificationEvent`s | all except `GRANT_EXPIRING` |
| `includeReason` | Put the request's reason text in the message | `false` |
| `mentionGroupId` | Slack only: a user group id (`S…`) mentioned in every message | empty |
| `signingCredentialsId` | Generic webhook only: Secret text for the HMAC signature | empty (unsigned) |

JCasC:

```yaml
unclassified:
  batchControl:
    notificationChannels:
      - slack:
          name: "ops-approvals"
          credentialsId: "slack-ops-approvals-webhook"
          folder: "payments"
          mentionGroupId: "S0614TZR7"
      - genericWebhook:
          name: "approval-system"
          credentialsId: "approval-system-url"
          signingCredentialsId: "approval-system-hmac"
          includeReason: true
```

**Upgrade changes nothing (D-12):** the list is empty by default, and an empty
list sends nothing and opens no connection. There is no separate on/off switch;
deleting the last channel is turning it off.

**Why a credential and not a `Secret` field.** The webhook URL *is* the
credential: anyone who has it can post into the channel as Jenkins. Keeping it
in the credentials store puts it where administrators already rotate and audit
secrets, keeps it out of Batch Control's own `config.xml`, and keeps it out of
the D-52 `CONFIG_CHANGE` record by construction (the record names the
credential id, never the value). It adds `credentials` and `plain-credentials`
as dependencies; both arrive with Jenkins' suggested plugins (Credentials
Binding depends on them), so most installations already have them.

**Why `Overall/Administer` and not `BatchControl/Manage`.** The configuration
page needs only `BatchControl/Manage` (SPEC item 1, D-52), which an organisation may give to
someone who is not a Jenkins administrator. Letting that person pick a system
credential and choose where it is sent would let them use any Secret text on
the instance as a delivery target. So:

- the channel list is shown read-only to a Manage holder without Administer, and
  a save by them keeps the stored list unchanged;
- `doFillCredentialsIdItems` checks `Overall/Administer` and lists only
  Secret text credentials of the system (global) store;
- the **Send test message** button is `@RequirePOST`, checks
  `Overall/Administer` first, sends a fixed sample message (no real request
  data), and reports only the HTTP status, never the response body, so the
  button cannot be used to read internal HTTP endpoints.

## 6. Events and content

A channel subscribes to events, not to recipients. The default subscription is
every event except `GRANT_EXPIRING`, which is a personal reminder to one window
holder and says nothing an approvers' channel needs. A channel whose subscription
is exactly the default stores none (`events` is absent from `config.xml` and from a
JCasC export), however it was saved, so an event added by a later version reaches
it; any other choice is kept exactly (UX follow-up, spec review m-3).

Channels use their own event titles, because a channel is read by several people
and configured by an administrator: `REQUEST_CREATED` is "New request awaiting a
decision" and `APPROVERS_CHANGED` is "Request routed to new approvers"; the other
titles are the mail's. The mail keeps its second-person titles ("New request
awaiting your decision", "Request routed to you").

`APPROVED`, `REJECTED` and the end events go to the requester by mail, but in a
shared channel they do a second job: under D-37 any one designated approver
decides and the first decision wins, so "approved by bob" in the channel stops
the other approvers from opening a request that is already decided.

Message content:

| Always | Only when `includeReason` |
|---|---|
| Event title, request kind and id (and `ACTIVATE`/`HOLD`) | The reason text |
| Job full name, or change request scope | The detail lines (change request actions, duration, name restriction; "Why it ended") |
| Requester; the decider or canceller when there is one, else the designated approvers (generic webhook: always both; D-88a) | |
| The D-38a notices (requester lacks Build, item moved) | |
| A link to the request page, when a Jenkins URL is configured | |

**Why the reason is opt-in.** A Jenkins page and a Jenkins mail reach only
people the plugin chose. A channel's membership is not governed by Jenkins
permissions at all: anyone in the channel reads the message. The reason is
free text written for the approver, and it may carry ticket numbers, customer
names or data that was never meant for a wider audience. The job name is
shown regardless, because a message without it cannot be triaged; this is
stated in `docs/LIMITATIONS.md` together with the advice to use a private
channel and the folder filter.

The `GRANT_EXPIRING` naming rule of D-75 (a moved item is named only if its
holder may read it) is unaffected: a channel receives the same `Notification`
the dispatcher already built, with the name already chosen.

### Additions to `Notification`

Two read-only getters, added in a source- and binary-compatible way:

- `getApprovers()`: the designated approver set, for every event (today only
  `REQUEST_CREATED`/`APPROVERS_CHANGED` carry it, as the recipients);
- `getActor()`: the user who caused the event (decider, canceller), or `null`
  for events nobody caused (expiry, invalidation).

User ids are rendered as the user's display name when the user exists. A
display name is user-controlled text, like the reason, and goes through the
same neutralisation (section 7).

## 7. Formats, and neutralising markup in user text

Every value in a `Notification` is plain text, and much of it is written by
users: the reason, the job name, the requester's display name. Every chat
platform interprets some markup in message text, including channel-wide pings
(`<!channel>` in Slack, `@everyone` in Discord) and links that can pose as the
Jenkins link. Each format therefore puts user text only into fields the
platform does not parse, and escapes where it must.

| Channel | Payload | Where user text goes | What stops injection |
|---|---|---|---|
| Slack | One attachment with a status colour that holds Block Kit blocks (layout below), an optional top-level `blocks` with the group mention, and a top-level `text` fallback for notifications | `plain_text` objects and the `text` elements of `rich_text` blocks | Neither is parsed for mentions or links (a `rich_text` mention or link is its own element type, which the plugin never sends); the fallback `text` escapes `&`, `<`, `>`; `link_names` and `parse` are never sent; the link is a button whose `url` is built from the configured Jenkins URL, with a fixed label |
| Microsoft Teams | Adaptive Card 1.4 in a `message` attachment (`contentUrl` sent as `null`, which Microsoft's webhook schema lists as required), for the Workflows template "Send webhook alerts to a channel" (formerly "Post to a channel when a webhook request is received"); layout below | `RichTextBlock` → `TextRun` | `TextRun` is not parsed as Markdown; no mention entities are sent, and every `<` in user text is followed by U+2060 WORD JOINER, because Workflows turns a plain `<at>…</at>` into a mention; the link is `Action.OpenUrl` |
| Google Chat | `cardsV2` with a header and `decoratedText` widgets; layout below | widget `text` | Card text accepts an HTML subset, so `&`, `<`, `>`, `"` are HTML-escaped and the only tags are the plugin's own `<b>`, `</b>` and `<br>`; the header title is plugin words (its formatting is undocumented), and there is no subtitle or label; no top-level `text` (where `<users/all>` would ping); `fallbackText`, which Google uses for mobile notifications, is `Batch Control: <channel title>`, plugin strings only; line breaks in card text are sent as `<br>`, after escaping; the link is an `openLink` button |
| Generic webhook | Fixed JSON document, schema version `1` | JSON string values | The receiver gets data, not markup; JSON encoding by the library, never by string concatenation |

### Slack message layout (owner decision, 2026-12-21)

The first Slack layout (a header, a two-column `fields` section, the reason as a
plain section and a small `Open request` link) was hard to scan in a real
channel: every line had the same weight, the job sat in the second column, the
36-character request id wrapped, nothing told a pending request from a decided
one, and the test message's link (to the Batch Control page) had the same
label as a real request's. The owner compared three drafts on the demo's real
messages and chose the status-colour card. Teams and Google Chat follow on
2026-12-22 (next subsection); the generic webhook is unchanged.

```json
{
  "text": "<fallback>",
  "blocks": [ { "type": "header", "…": "…" }, { "type": "section", "text": { "type": "mrkdwn", "text": "<!subteam^S…>" } } ],
  "attachments": [ { "color": "<status colour>", "blocks": [ "…in the order below…" ] } ],
  "unfurl_links": false,
  "unfurl_media": false
}
```

- **Top-level `blocks`** always holds the `header` (step 1 below) and, when a
  user group is configured, the mention section after it, outside the
  attachment so that the mention notifies. Top-level blocks must be present:
  without them Slack shows the fallback `text` as a message line above the
  attachment, which would repeat the header.
- **`text`** (the notification line): `<channel title>: <request kind> <first
  8 characters of the id>`, plugin words only, escaped as before (security
  review 41 keeps user text out of it; the owner kept that on 2026-12-21, so a
  notification does not name the job). The test message's is
  `Test message from Batch Control`.
- **Status colour and symbol** (a Unicode character in plugin text; `emoji`
  stays `false`, which only stops `:shortcode:` conversion):

  | Event | Colour | Symbol | Button | Button style |
  |---|---|---|---|---|
  | `REQUEST_CREATED`, `APPROVERS_CHANGED`, `EXPIRING` | `#ECB22E` | ⏳ U+23F3 | `Review request` | `primary` |
  | `APPROVED` | `#2EB67D` | ✅ U+2705 | `View request` | none |
  | `REJECTED` | `#E01E5A` | ⛔ U+26D4 | `View request` | none |
  | `GRANT_EXPIRING` | `#ECB22E` | ⏳ U+23F3 | `View request` | none |
  | `CANCELLED` | `#868686` | ⚪ U+26AA | `View request` | none |
  | `EXPIRED` | `#868686` | ⌛ U+231B | `View request` | none |
  | `INVALIDATED` | `#868686` | ⚠ U+26A0 | `View request` | none |
  | test message | `#868686` | 🧪 U+1F9EA | `Open Batch Control` | none |

- **Blocks, in order** (1 is the first top-level block; 2 to 7 are the
  attachment's blocks):
  1. `header`, `plain_text`: `<symbol> <channel title>: <job or scope>` (the
     test message: `🧪 Test message from Batch Control`), capped at 150.
  2. `rich_text` with one `rich_text_section`, the people line. With a decider
     or canceller it starts with `<actor label> ` (bold), `<actor>`, `\n`.
     Then `Requested by ` (bold), `<requester>`, and, only when there is no
     decider or canceller, `\n`, `Approvers ` (bold), `<approvers, joined
     with ", ">` (D-88a: after a decision the decider is what matters, and the
     pending messages already named the set). A part whose value is missing
     is left out with its separator. Each label and each value is its own
     `text` element; the actor labels are the ones the other formats use
     (`Approved by`, `Rejected by`, `Cancelled by`, `By`).
     Each pair is on its own line, so a narrow window or a phone wraps a long
     value inside its own line and never between a label and its value (owner
     decision, 2026-12-22, after comparing four layouts).
  3. `context` with the D-38a notices as `plain_text` elements, when there are any.
  4. With `includeReason` and a reason: `rich_text` with one
     `rich_text_quote`: `Reason: ` (bold), `<reason>`.
  5. With `includeReason` and detail lines: a `section` with the lines as
     `plain_text`, as before.
  6. When a Jenkins URL is configured: `actions` with one `button`
     (`text` `plain_text`, `url` the request page, or `<Jenkins URL>batch-control/`
     for the test message, `action_id` `batch-control-open`, `style` per the
     table).
  7. `context`, `plain_text`: `<request kind> <first 8 characters of the id>`
     (`Run request 47d93170`; the test message: `Run request TEST`). The
     request kind is the label the other formats use (`Run request`,
     `Change request`, `<ACTION> activation request`). The full id stays in
     the button's link.

User text in `rich_text` gets the same treatment as in `plain_text`:
neutralised (links and bidirectional controls, below), `<` followed by U+2060,
and capped with a visible `…` (2,000 characters per value, 3,000 for the reason).

### Teams and Google Chat layout (owner decision, 2026-12-22)

The first Teams and Google Chat cards had one labelled line per fact
(`Request: Run request <36-character id>`, `Job: …`, `Requester: …`) under a
fixed title, the same weight for every line and the same button for every
event. The owner compared two drafts per platform, asked for less on each
card, and chose a status band for Teams and the event in the header for
Google Chat. Both carry what the Slack card carries, in the same order: the
event with its symbol, the job, one line per role (D-88a decides whether the
approvers are among them), the notices, the reason and details with
`includeReason`, the button, and the short id. Symbols, button labels and the
pending state are the Slack table's; the platform's own colour words replace
the hex colours (pending and a window ending: `warning`; approved: `good`;
rejected: `attention`; the rest and the test message: grey).

Microsoft Teams (every text a `TextRun` inside a `RichTextBlock`, as before):

  1. A `Container` with `bleed` true and the status `style` (`warning`,
     `good`, `attention`, or `emphasis` for grey) holding a `RichTextBlock`
     with `<symbol> <channel title>` (`weight` `Bolder`, `color` the status
     word, `default` for grey) and, except on the test message, a second one
     with the job or scope (`Bolder`, `size` `Medium`).
  2. One `RichTextBlock` per role: `<label> ` (`Bolder`) and the value.
  3. One italic `RichTextBlock` per notice.
  4. With `includeReason` and a reason: a `Container` with `style`
     `emphasis` holding `Reason: ` (`Bolder`) and the reason.
  5. With `includeReason` and detail lines: one `RichTextBlock` with the lines.
  6. `<request kind> <first 8 characters of the id>`, `isSubtle` true, `size`
     `Small`.
  7. `actions`: one `Action.OpenUrl` titled with the status's button label,
     `style` `positive` while a decision is awaited, when a Jenkins URL is
     configured.

Google Chat (user text only in `decoratedText.text`, HTML-escaped, as before):

  1. `header.title`: `<symbol> <channel title>`; no subtitle, no image.
  2. Except on the test message, a `decoratedText` with `<b><job or
     scope></b>`.
  3. One `decoratedText` with the roles, each `<b><label></b> <value>`, joined
     with `<br>`.
  4. One `decoratedText` per notice; with `includeReason`, `<b>Reason:</b>
     <reason>` and the detail lines joined with `<br>`.
  5. When a Jenkins URL is configured, a `buttonList` with one button
     labelled with the status's button label.
  6. A `decoratedText` with `<request kind> <first 8 characters of the id>`.

  `fallbackText` stays `Batch Control: <channel title>`.

Fields that are not parsed for markup can still be auto-linked by a client: a
bare `https://…`, `www.…`, `name.example` or `a@b.example` in a display name
or reason would become clickable. For the three chat formats every
user-controlled string therefore gets U+2060 WORD JOINER inside `://`, after a
`.` between a letter or digit and a letter, and after an `@` between word
characters, and bidirectional control characters are removed (they could make
one name read as another). The cost: such text does not paste back exactly. The
generic webhook keeps the raw values (security review 41, S-41-01/02).

Lengths are capped to each platform's limits (Slack header 150 characters,
fields 2,000, section 3,000), with a visible `…` so a truncated reason is never
mistaken for the whole. Line breaks inside one-line fields are folded, as the
mail does.

Generic webhook document:

```json
{
  "schema": 1,
  "deliveryId": "6f0c…",
  "event": "REQUEST_CREATED",
  "title": "New request awaiting a decision",
  "kind": "RUN",
  "action": null,
  "requestId": "4b58b0bc-6d14-48ef-a402-664300e11d7d",
  "subject": "payments/nightly-settlement",
  "requester": "alice",
  "approvers": ["bob", "carol"],
  "actor": null,
  "notices": [],
  "url": "https://jenkins.example.com/batch-control/requests/4b58b0bc-6d14-48ef-a402-664300e11d7d/",
  "sentAt": "2026-12-17T01:15:00Z",
  "reason": "…",
  "details": ["…"]
}
```

`reason` and `details` are present only with `includeReason`. Headers:
`X-Batch-Control-Event`, `X-Batch-Control-Delivery` (the `deliveryId`, the
same on a retry so the receiver can drop duplicates), and, when a signing
credential is set, `X-Batch-Control-Timestamp` and
`X-Batch-Control-Signature: sha256=<hex HMAC-SHA256 of "<timestamp>.<body>">`.
Signing the timestamp lets a receiver refuse a replayed delivery.

The fixed schema is deliberate: no user-defined templates (section 10).

## 8. Delivery mechanics

- **Its own thread, per channel.** One `ChannelNotifier` extension registers
  with the existing dispatcher and only enqueues. Each channel has its own
  single-thread executor with a bounded queue (1,000, overflow dropped and
  logged, as D-36 does). A dead endpoint therefore never delays the e-mail or
  another channel, and one thread keeps each channel's messages in order. With
  retries sleeping on one shared thread, a single failing channel would hold
  every other channel up for over a minute per message. Shut down by a
  `@Terminator`, like the dispatcher.
- **HTTP.** Java's `HttpClient` from `ProxyConfiguration.newHttpClientBuilder()`
  with `followRedirects(Redirect.NEVER)` set explicitly, and requests from
  `ProxyConfiguration.newHttpRequestBuilder(uri)`, so the Jenkins proxy, its
  no-proxy hosts and the Jenkins User-Agent apply. Connect timeout 5 s, request
  timeout 10 s. Any 2xx is success; a 3xx is a failure. The response body is
  discarded unread. Timeouts and retry delays are system properties
  (`io.jenkins.plugins.batchcontrol.ops.WebhookPoster.*`), so tests and
  operators can shorten them.
- **Scheme.** `http://` and `https://` are accepted for every channel type, as
  Interactive CI does; any other scheme is refused. The real Slack, Teams and
  Google Chat URLs are HTTPS anyway, so an HTTPS-only rule for them would
  protect little, and `http://` keeps self-hosted relays and the tests' local
  receiver possible. (Changed at implementation start, 2026-12-18.) Google Chat
  turns an `http://` button link into `https://`, so its button works only
  when Jenkins answers over HTTPS.
- **Retries.** Up to two retries, after 2 s and 10 s, when nothing was sent (a
  refused connection, a connect timeout, an unknown host), on HTTP 429
  (honouring `Retry-After` given in seconds or as an HTTP-date, capped at 30 s)
  or 5xx. No retry on any other 4xx: the webhook is gone or the payload is
  wrong, and repeating it helps nobody. No retry either after a request timeout
  or another connection error once the request may have reached the receiver:
  chat webhooks have no idempotency key, so a retry could post the same card
  twice (SPEC 13: each subscribed event once). That message is lost and counts
  as a failed delivery. The retry-delay tunable uses at most two entries. While
  a channel is on the failure monitor, a delivery makes one attempt without
  retries. (Code review, 2026-12-18.)
- **A save retires what it changed.** A queued delivery is posted only when a
  channel with the same name and the same settings is still configured; a save
  that removes, renames or changes a channel drops its queued deliveries and
  clears its failure streak. A save that leaves a channel unchanged keeps both.
- **The URL is never logged.** It is the credential. Log lines name the
  channel, the event, the request id, the HTTP status and at most the URL's
  scheme and host; an exception is logged by class and a message from which
  the URL is removed (some `java.net` exceptions put the URI in their message).
  Payloads and response bodies are never logged.
- **Teams accepts before it renders.** Workflows answers 202 even when the
  card is later rejected; that failure shows only in the flow's run history.
  The test button therefore says "accepted by Teams", and LIMITATIONS says so.
- **Failures are visible.** An `AdministrativeMonitor` shows "Batch Control
  could not deliver to channel *name* since *time* (HTTP 404)" after three
  consecutive failed deliveries to a channel, and clears on the next success.
  The state is in memory only; a restart clears it. Without this, a revoked
  webhook silently stops approvers from hearing about requests, which is the
  failure this feature exists to prevent.
- **A credential that no longer exists** or has the wrong type counts as a
  failed delivery and feeds the same monitor.
- **Not an audit record.** Deliveries are not written to the change log, as
  mails are not.

## 9. Points for the security review

1. Configuration and test button: `Overall/Administer`, `@RequirePOST` on the
   test, permission check first (CLAUDE.md, HOSTING-CHECKLIST B).
2. Credential listing restricted to Administer and to Secret text in the system
   store; resolution at delivery time by id in the system context, with the
   reason for `ACL.SYSTEM2` in a comment (the delivery thread has no user).
3. No URL, token or HMAC secret in logs, in `CONFIG_CHANGE` records, in the
   test result or in exceptions shown to the user.
4. Every user-controlled value placed only in non-parsed fields, or escaped for
   that platform; one injection test per platform with the reason
   `<!channel> @everyone <users/all> <at>x</at> [link](https://evil) *bold*`
   and a display name containing the same.
5. No response body reflected anywhere (SSRF read).
6. No redirects followed.
7. A Manage-only save cannot change, add or remove a channel.
8. `mentionGroupId` is accepted only as `S` followed by uppercase letters and
   digits (at most 20 characters), so the one value placed into Slack markup
   unescaped cannot carry markup of its own.

## 10. Rejected alternatives

- **A dependency on the Slack plugin (or on the Office 365 Connector plugin
  for Teams).** The Slack plugin is well maintained (release 2026-12-10, about
  33,000 installations), so the objection is not its health. Rejected because:
  it brings 13 required plugin dependencies (among them `junit`,
  `token-macro`, `script-security` and `jackson2-api`) into every installation,
  including those that only use Teams; its Java classes are not a declared API
  (its contract is the `slackSend` step), so a refactoring there breaks us; and
  the properties this design rests on (no URL in logs, neutralised user text,
  permission checks) would depend on another plugin's code and advisories. What
  we need from it is one HTTP call and a mapping of a few dozen lines, which we
  write ourselves after its pattern (section 2). The same reasoning applies to
  the Office 365 Connector plugin. Reading the Slack plugin's
  `SlackUserProperty` through an optional dependency, so installations that
  already mapped their users reuse the mapping, is left to stage 2 and only if
  asked: the e-mail lookup gives the same result without it.
- **Linking accounts through Slack OAuth (a "Connect Slack" button).** Verified
  and spoof-proof, but no Jenkins plugin does it, it needs an OAuth callback
  (a GET, which our `@RequirePOST` rule would split into a confirmation page and
  a POST), and it protects something that is not a security boundary: a wrong
  mapping misdirects a notification and never grants a decision.
- **Approve and reject buttons in the chat message.** Tempting, and the most
  common follow-up request. Rejected for now: it needs an inbound endpoint that
  verifies each platform's request signatures, maps a chat user to a Jenkins
  user, and then makes a decision as that user without a Jenkins session,
  crumb or login. D-04's guarantee (the approver is checked against the list
  and holds `Approve` *at decision time*, under their own Jenkins identity)
  would rest on the mapping instead. The link to the decision page costs the
  approver one click and keeps every check where it is.
- **User-defined message templates** (Groovy, Token Macro, or `${…}`
  placeholders). Rejected: a template is code or markup written by a
  configuring user, and every template language reopens the escaping problem
  of section 7 per installation. The fixed formats are reviewed once.
- **Delivering on the dispatcher thread.** Simpler, but one hung endpoint
  would hold up every e-mail for up to the timeout times the retries, per
  event. A second thread costs a few lines.
- **A `Secret` field for the URL.** Works and needs no dependency, but puts a
  secret into Batch Control's own configuration and its change record path,
  outside the store administrators rotate. Kept as the fallback if the owner
  does not want the dependency.
- **Reason included by default.** Rejected for the reason in section 6.

## 11. Draft decision and SPEC text (for the owner to adopt or edit)

**D-88 | Approvers are notified in chat through channel webhooks (owner
decision, YYYY-MM-DD; extends D-36)** | The design in
`docs/DESIGN-CHAT-NOTIFICATIONS.md` (stage 1) is adopted. The plugin ships
channel notifiers for Slack, Microsoft Teams, Google Chat and a signed generic
JSON webhook, configured by an administrator as a list of channels, each with a
Secret text credential holding the webhook URL, an optional folder filter, an
event subscription, an opt-in for the reason text and, for Slack, an optional
user group to mention. Personal delivery (bot DMs, per-user mentions) is stage
2 and a separate decision. | Depend on the Slack and Office 365 Connector
plugins: rejected, they add their dependency trees to every installation and
their Java classes are not a declared API.
Approve/reject from chat: rejected, the decision must stay under the
approver's Jenkins identity (D-04). User templates: rejected, per-installation
escaping.

SPEC item 13, new acceptance criteria:

- Acceptance: the shipped channel notifiers post request events to incoming
  webhooks of Slack, Microsoft Teams (Workflows) and Google Chat, and to a
  generic JSON webhook with schema version 1. Channels are configured on the
  Batch Control page as a list; each has a name, a Secret text credential
  holding the URL, an optional folder filter, the subscribed events (default
  all but `GRANT_EXPIRING`), `includeReason` (default false) and, for Slack,
  an optional user group id to mention (`mentionGroupId`). The list is
  empty by default and an empty list opens no connection, so an upgrade
  changes nothing. (D-88)
- Acceptance: only `Overall/Administer` can add, change or remove a channel or
  list credentials for it; a save by a `BatchControl/Manage` holder without
  Administer leaves the list unchanged. The test button requires POST and
  Administer, sends a fixed sample, and shows only the HTTP status. (D-88)
- Acceptance: a channel receives each subscribed event once, whatever its
  recipients, when the request's job or scope is the filter folder or below it.
  The message names the job or scope, the requester, the designated approvers,
  the decider or canceller, the D-38a notices and the link; the reason and
  details only with `includeReason`. (D-88)
- Acceptance: user-controlled text (reason, item names, display names) cannot
  produce a mention, a link or formatting in any channel's rendering. (D-88)
- Acceptance: delivery runs on its own bounded background thread, never delays
  the request or the e-mail, follows no redirect, uses the Jenkins proxy,
  retries at most twice on connection failure, 429 or 5xx, and never logs or
  records the webhook URL or signing secret. After three consecutive failures
  a channel is shown on an administrative monitor until it succeeds. (D-88)

## 12. Work plan, once adopted

Following `slice-workflow`; one slice, owners per CLAUDE.md.

1. **Owner**: D-88 into `docs/DECISIONS.md`, the criteria into SPEC item 13,
   the package additions into `docs/ARCHITECTURE.md` (all in `ops/` and
   `config/`, no new package).
2. **test-author**: TEST-MATRIX rows and failing tests. The receiver is a JDK
   `com.sun.net.httpserver.HttpServer` in the test, capturing method, headers
   and body. Guards: empty list → zero connections; Manage-only save keeps the
   list; injection strings per platform; URL absent from the log and the change
   record; a receiver that sleeps past the timeout does not delay a mail; the
   HMAC verifies; 404 three times → monitor shown, success → cleared.
3. **core-dev**: `ops.ChannelNotifier`, `ops.NotificationChannel` and the four
   channel types with their descriptors, `ops.WebhookPoster`,
   `ops.ChannelFailureMonitor`, the two `Notification` getters, and the field
   in `BatchControlGlobalConfiguration` including the D-52 description.
4. **ui-dev**: the configuration section (hetero list, read-only for Manage),
   the test button, help files.
5. **release-manager**: `credentials` and `plain-credentials` in `pom.xml`;
   README, USER-GUIDE (a setup page per platform), LIMITATIONS (channel
   audience and job names).
6. **security-reviewer**: the section 9 list.
7. **e2e-tester**: a mock receiver in the e2e stack for the automated pass;
   one manual pass against real Slack, Teams and Google Chat workspaces with
   screenshots into `docs/images/`, since CI cannot hold those webhooks.

## 13. Left for later

- Stage 2 (section 4).
- An `INCIDENT_OPENED` event: SPEC item 13 also lists "an error occurred", and
  an operations channel is where that belongs. It is a new event with its own
  recipients rule, so it is a separate decision.
- A per-channel "mute until" for maintenance windows.
