# Chat and webhook notifications

> **Who uses it:** administrators (set up), approvers, requesters
> **Turned on by:** adding a channel under **Manage Jenkins** > **Batch Control** > **Notifications and strategy** > **Chat and webhook notifications**

Batch Control can post request events into a chat channel, so approvers hear about a request where they
already work. It supports Slack, Microsoft Teams (through a Workflows webhook), Google Chat, and a generic
JSON webhook for any other receiver, such as a relay to another chat tool or a ticket system.

Each channel is an *incoming webhook*: a secret URL that posts into one channel. No bot token, sign-in or
mapping of Jenkins users to chat users is involved.

- Approvers see each request they may have to decide in a shared channel, with a button to the request.
- Everyone in the channel sees when a request is decided, so the other approvers know it is closed.
- A receiver of the generic webhook gets every event as signed JSON.

## How it works

- **Off until an administrator adds a channel.** The list is empty by default, and an empty list sends
  nothing and opens no connection, so installing or upgrading the plugin changes nothing. There is no
  separate switch: removing the last channel turns the feature off. It does not depend on
  [mail notifications](mail-notifications.md).
- **One message per event per channel.** A channel subscribes to events, not to recipients: it receives
  each subscribed event once, whoever the event is addressed to, when the request's job or scope is the
  channel's folder or below it.
- **The decision stays in Jenkins.** A message has no Approve or Reject button. It links to the request's
  page, where the approver decides under their own account with every check in place. The link is
  included only when a Jenkins URL is set under **Manage Jenkins** > **System** > **Jenkins Location**.
- **Nobody is mentioned personally.** A webhook cannot map a Jenkins user to a chat user, so a message
  names users but does not mention them. A Slack channel can mention one user group instead.

### Events

The channel's check boxes and its messages use these titles. Two of them differ from the e-mail titles,
because a channel is read by several people.

| Event (check box) | JCasC name | Posted when | Subscribed by default |
|---|---|---|---|
| New request awaiting a decision | `REQUEST_CREATED` | A run, change, activation or hold request is created | Yes |
| Request routed to new approvers | `APPROVERS_CHANGED` | The requester changes the approvers of a pending request | Yes |
| Request approved | `APPROVED` | An approver approves the request | Yes |
| Request rejected | `REJECTED` | An approver rejects the request | Yes |
| Pending request expires soon | `EXPIRING` | A pending request reaches its timeout within **Notify before expiry (minutes)** | Yes |
| Change window ends soon | `GRANT_EXPIRING` | An active permission window ends within **Notify before expiry (minutes)** | No: a personal reminder to its holder |
| Request cancelled | `CANCELLED` | The request is withdrawn | Yes |
| Request expired | `EXPIRED` | The request times out, pending or approved but not run | Yes |
| Request invalidated | `INVALIDATED` | The request can no longer be used, for example because its job was renamed or deleted | Yes |

A channel left at the default subscription keeps following it: when a later version of Batch Control adds
an event to the default, the channel receives it too. Any other choice is kept exactly as checked. With
no box checked the channel receives nothing.

### What a message says

The three chat platforms carry the same content, in this order:

1. The event's symbol and title, and the job or the change request's scope.
1. One line per role, with a bold label:
   - **Approved by**, **Rejected by** or **Cancelled by**, for `APPROVED`, `REJECTED` and `CANCELLED`;
   - **Requested by**, always;
   - **Approvers**, the designated approvers, only on events that name nobody as decider or canceller.
     After a decision the decider is what matters, and the pending messages already named the set. An
     expired or invalidated request still names the set, so the channel sees who did not act.
1. The plugin's notices, for example `The requester does not have Build permission on this job.`
1. Only with **Include the request's reason and details**: the reason and the detail lines (a change
   request's item kind, actions, duration and name restriction; why a request ended).
1. A button to the request's page, when a Jenkins URL is configured.
1. The request kind and the first 8 characters of its id, for example `Run request 4b58b0bc`. The full id
   is in the button's link.

The generic JSON webhook carries the same facts as data, and keeps the designated approvers on every
event ([Webhook payloads](reference/webhook-payloads.md#notification-body-schema-1)).

Each event has a status, which sets the symbol, the colour and the button:

| Event | Symbol | Colour | Button |
|---|---|---|---|
| `REQUEST_CREATED`, `APPROVERS_CHANGED`, `EXPIRING` | ⏳ | Yellow | **Review request**, highlighted on Slack and Teams |
| `GRANT_EXPIRING` | ⏳ | Yellow | **View request** |
| `APPROVED` | ✅ | Green | **View request** |
| `REJECTED` | ⛔ | Red | **View request** |
| `CANCELLED` | ⚪ | Grey | **View request** |
| `EXPIRED` | ⌛ | Grey | **View request** |
| `INVALIDATED` | ⚠ | Grey | **View request** |
| Test message | 🧪 | Grey | **Open Batch Control** |

Chat messages show users by their display names; the generic webhook sends user ids. Text that users
control (the reason, display names, job names) is posted so that it cannot mention anyone, add formatting
or form a link: bidirectional control characters are removed from it, and an invisible character is put
into web addresses, domain names and e-mail addresses. Long values are shortened with a visible `…`.

## Prerequisites

- `Overall/Administer`, to add, change or remove a channel and to send a test message. A
  `BatchControl/Manage` holder without it sees the channels as a read-only table.
- An incoming webhook URL from the chat platform, or an endpoint of your own for the generic webhook
  ([Integrations](#integrations)).
- A Jenkins URL under **Manage Jenkins** > **System** > **Jenkins Location**, for the button.

> [!WARNING]
> Everyone in a chat channel reads its messages, whatever their Jenkins permissions. Every message names
> the job or scope and the users involved. Post to a private channel whose members may read these names,
> use the folder filter so that a team's channel receives only that team's jobs, and turn on **Include the
> request's reason and details** only where the channel's members may read the reasons
> ([Limitations](../LIMITATIONS.md#chat-and-webhook-notifications) item 59).

## Set up a channel

Setting up a channel has four steps: get the webhook URL from the platform (see the platform's section
under [Integrations](#integrations)), store it as a credential, add the channel, and send a test message.
Every URL must start with `https://` or `http://`.

### Store the webhook URL as a credential

The URL is the secret: anyone who has it can post into the channel as Jenkins. Batch Control stores only
a credential id and reads the URL from the credential store at each delivery. The URL is never shown,
logged, or written to the Batch Control configuration or its change records.

To store the URL from the channel form:

1. In the channel block, next to **Webhook URL credential**, select **Add**, then **Global** under the
   heading **System**. This **Global** is the system store's domain, not the credential's scope.
1. In the dialog, select the kind **Secret text**, then **Next**.
1. Set **Scope** to **System (Jenkins and nodes only)**. The dialog starts at Global.
1. Paste the URL as the **Secret**, enter an id, then select **Create**.
1. Select the credential you created in the **Webhook URL credential** list. The dialog does not select it.

You can also add the credential beforehand under **Manage Jenkins** > **Credentials**, in the system
store, with the same kind and scope. Use scope **System** for a generic webhook's signing secret too.

> [!CAUTION]
> With scope Global, any job can read the credential: anyone who may configure a job could post a fake
> "New request awaiting a decision" into the approvers' channel or, with a signing secret, sign forged
> deliveries. The field warns as soon as you choose a Global credential.

The field also warns when no Secret text credential of the system store has the id, or when the
credential is of another kind. The list offers only the system store's Secret text credentials, each by
its id followed by its description; a saved id it cannot offer is shown first as `<id> (not found)`.

To rotate a URL, change the credential's secret. The next delivery uses the changed value.

### Add the channel

To add a channel:

1. Go to **Manage Jenkins** > **Batch Control**.
1. Under **Notifications and strategy** > **Chat and webhook notifications**, select **Add channel**,
   then the type: **Slack**, **Microsoft Teams (Workflows)**, **Google Chat** or **Generic JSON webhook**.
1. Enter a **Name**, for example `ops-approvals`.
1. In **Webhook URL credential**, select the credential that holds the URL.
1. Optional: in **Folder**, enter the full name of the folder whose requests the channel receives, for
   example `payments` or `payments/nightly`.
1. Optional: under **Events**, clear the events the channel should not receive.
1. Optional: select **Include the request's reason and details**.
1. Optional, Slack only: in **User group to mention**, enter a Slack user group id.
1. Optional, generic webhook only: in **Signing secret credential**, select a Secret text credential that
   signs every delivery.
1. Select **Save**.

The channel receives the next subscribed event. Every change to the list is recorded as a
`CONFIG_CHANGE` naming each channel's type, name, credential ids, folder, events and reason setting,
never a URL.

A save is refused, with what you entered shown again and the reason at the top, when a channel has no
name, two channels have the same name, a channel has no **Webhook URL credential**, or a Slack
**User group to mention** is not a user group id. For a duplicate name the message names both positions,
counted from 1, for example `Chat and webhook notifications: channels 2 and 7 are both named
'ops-approvals'. Each channel needs a name of its own.` While you edit, each block whose name another
block also has shows `Another channel in this list has the same name.` under its **Name** field.

### Send a test message

To test a channel:

1. In the channel block, select **Send test message**.

The plugin posts a fixed sample through the credential chosen on the form, saved or not: the title "Test
message from Batch Control", the request id `TEST`, the job `example/sample-job`, the requester
`sample-requester` and the approver `sample-approver`. It makes one attempt without retries, does not
count toward the failure warning, and shows only the HTTP status or why nothing was sent, never the
platform's response.

![A Slack channel in the Chat and webhook notifications list as an administrator sees it: Name r31-slack; Webhook URL credential, a list showing the credential by its id and description, r31-slack-url (e2e-31 r31-slack-url), with an Add button beside it; User group to mention S0614TZR7; Folder r31-pay; the nine Events checkboxes, all checked except Change window ends soon; and Include the request's reason and details, unchecked. One frame surrounds the chosen credential; another surrounds the result shown next to the Send test message button: HTTP 200: the test message was delivered.](../images/chat-channel.png)

### Verify the setup

**Send test message** answers `HTTP 200: the test message was delivered.` (Teams: `HTTP 202: the test
message was accepted by Teams. ...`), and the sample appears in the channel titled `🧪 Test message from
Batch Control`, with an **Open Batch Control** button when a Jenkins URL is configured.

## Integrations

### Slack

**Get the webhook URL.** In Slack's app settings (<https://api.slack.com/apps>), create an app for your
workspace with **Create New App**, or open an existing one. Under **Incoming Webhooks**, switch on
**Activate Incoming Webhooks**, choose **Add New Webhook to Workspace**, pick the channel and choose
**Authorize**. The URL starts with `https://hooks.slack.com/`. Slack changes its menus from time to time;
its own documentation is the authority.

**The message** is a status-colour card:

- The header reads `<symbol> <title>: <job>`, for example `⏳ New request awaiting a decision:
  payments/nightly-settlement`.
- Below it, in a bar of the status colour (yellow `#ECB22E`, green `#2EB67D`, red `#E01E5A`, grey
  `#868686`): the roles, one per line; the notices; the reason as a quote, with **Include the request's
  reason and details**; the detail lines; the button; and the short id.
- The notification text, which Slack shows in pop-ups and previews, is `<title>: <request kind> <short
  id>`, for example `Request approved: Run request 4b58b0bc`. It never names the job.
- Link previews are off.

**Mention a user group.** In **User group to mention**, enter the group's id: `S` followed by 1 to 19
uppercase letters and digits, for example `S0614TZR7`. Every message then mentions the group, so its
members are notified. The group's handle (`@ops-approvers`) does not work here. To find the id, open the
group in Slack and copy its id from the group's menu, or list the ids with Slack's `usergroups.list` API
method. User groups need a paid Slack plan. Mentioning the whole channel or a single person is not
offered.

Values are capped to Slack's limits: 150 characters for the header, 2,000 for each role value and notice,
3,000 for the reason.

### Microsoft Teams

**Get the webhook URL.** Open **More options (…)** next to the channel, choose **Workflows**, and pick the
template that posts webhook requests to a channel. Microsoft's documentation calls it **Send webhook
alerts to a channel**; older Teams versions offer **Post to a channel when a webhook request is
received**. Batch Control sends no sign-in token, so take the variant that does not restrict who may
post, not "from specific people" or "from people in an org". Choose the team and channel, save, and copy
the URL the workflow shows. The old Office 365 connector webhooks are not supported. A workflow belongs to
the person who created it; add a co-owner, so that the channel keeps receiving messages after that person
leaves.

**The message** is an Adaptive Card 1.4:

- A band tinted by the status (Teams' `warning`, `good` and `attention` styles; grey events use the
  `emphasis` style) holds `<symbol> <title>` and the job or scope.
- Below it: one line per role, the notices in italics, the reason in a shaded box and the detail lines
  with **Include the request's reason and details**, and the short id in small grey text.
- The card's action is the button, highlighted while a decision is awaited.

Teams answers `202` as soon as it accepts a message, before the workflow posts the card. If the card is
then rejected, the error appears only in the flow's run history in Workflows. The test therefore says
"accepted by Teams" rather than "delivered"
([Limitations](../LIMITATIONS.md#chat-and-webhook-notifications) item 60).

### Google Chat

**Get the webhook URL.** In a web browser, open the space, select the arrow next to the space's name and
choose **Apps & integrations**, then **Add webhooks**. Enter a name, for example *Batch Control*, and
save; then copy the URL with **More** > **Copy link**. It starts with `https://chat.googleapis.com/`.
Incoming webhooks need a Google Workspace account, and an organisation can turn them off.

**The message** is a card:

- The header reads `<symbol> <title>`.
- Below it: the job or scope in bold; the roles, one per line; the notices; the reason and the detail
  lines with **Include the request's reason and details**, a reason keeping its line breaks; the button;
  and the short id.
- The mobile notification text is `Batch Control: <title>`.

Google Chat turns an `http://` button link into `https://`. With a Jenkins URL that starts with
`http://`, the button works only if Jenkins also answers over HTTPS at the same address
([Limitations](../LIMITATIONS.md#chat-and-webhook-notifications) item 72).

### Generic JSON webhook

**Get the URL.** Use the URL of an endpoint you run that accepts a `POST` of the document in
[Webhook payloads](reference/webhook-payloads.md#notification-body-schema-1). It must start with
`https://` or `http://`.

**The message** is a fixed JSON document, schema version `1`, with user ids rather than display names and
values exactly as stored. It always includes the designated approvers. With a **Signing secret
credential**, every delivery carries `X-Batch-Control-Timestamp` and `X-Batch-Control-Signature`, an
HMAC-SHA256 of the timestamp and the body; see [Signing](reference/webhook-payloads.md#signing). A
receiver should answer `2xx` within 10 seconds and do slow work afterwards, and drop duplicates by
`deliveryId`. The test message is the event `TEST`.

## Use chat notifications

### As an approver

1. When a ⏳ message names you under **Approvers**, select **Review request**.
1. On the request's page in Jenkins, approve or reject the request.

The channel then shows **Request approved** or **Request rejected** with your name, which tells the other
approvers that the request is closed: the first decision wins
([Approver sets](approver-sets.md)).

### As a requester

Follow your request in the channel: the decision, an expiry or an invalidation appears there with a
**View request** button. Change your approvers on the request's page; the channel then shows **Request
routed to new approvers**.

## Settings

The channels are part of the global Batch Control configuration. Each channel has these settings:

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Name** | `name` | none | Required. A label for the channel, unique in the list. Spaces around it are ignored; letter case counts. Shown in the Jenkins log, the test result and the failure warning. |
| **Webhook URL credential** | `credentialsId` | none | Required. The id of a Secret text credential of the system store holding the webhook URL. |
| **User group to mention** | `mentionGroupId` | empty | Optional, Slack only. A user group id, `S` followed by 1 to 19 uppercase letters and digits. Empty mentions nobody. |
| **Signing secret credential** | `signingCredentialsId` | empty | Optional, generic webhook only. A Secret text credential whose value signs every delivery. Empty sends unsigned. |
| **Folder** | `folder` | empty | Optional. The full name of a folder; only requests whose job or scope is the folder or below it are posted. Empty posts every request. Matched by name. |
| **Events** | `events` | every event except `GRANT_EXPIRING` | Optional. The subscribed events. Leave `events` out in JCasC for the default. |
| **Include the request's reason and details** | `includeReason` | `false` | Optional. Adds the reason and the detail lines to each message, and `reason` and `details` to the generic webhook's body. |

The JCasC type symbols are `slack`, `teams`, `googleChat` and `genericWebhook`.

The global setting **Notify before expiry (minutes)** (`notifyBeforeExpiryMinutes`, default 10) sets when
`EXPIRING` and `GRANT_EXPIRING` are posted ([Mail notifications](mail-notifications.md#settings)).

Saving a change to a channel takes effect with the next event. Removing or renaming a channel, or saving
a change to any of its settings, drops the messages still queued for it and clears its failure warning; a
message already being sent finishes. Saving the page without changing a channel leaves its queue and its
warning alone.

## Retries and failure handling

- **Each channel sends on its own background thread**, in order, so a slow or failing endpoint never
  delays a request, the e-mail or another channel. Each channel's queue holds at most 1,000 messages.
- **Any `2xx` answer counts as delivered.** Redirects are not followed: a `3xx` is a failure.
- **A delivery is retried at most twice**, after 2 and 10 seconds, and only when the message cannot have
  been posted yet or the receiver asks for it again: a refused connection, a connection not made within 5
  seconds, a host name that cannot be resolved, a `429` (its `Retry-After` is honoured up to 30 seconds)
  or a `5xx`.
- **A delivery that may have reached the receiver is not retried.** No answer within 10 seconds, or a
  connection that drops after the request was sent, means the platform may already have posted the
  message, so it is not sent again: it is lost and counts as a failed delivery
  ([Limitations](../LIMITATIONS.md#chat-and-webhook-notifications) item 71).
- **Deliveries use the proxy configured in Jenkins**, its no-proxy hosts included, for every URL.
- **Nothing logs the URL or the secret.** Each failure is logged at `WARNING` (logger
  `io.jenkins.plugins.batchcontrol.ops`) with the channel, the event, the request id, the HTTP status or
  failure kind, and at most the URL's scheme and host.

After three failed deliveries in a row to a channel (a delivery is one message with its retries),
**Manage Jenkins** shows administrators a warning naming the channel, when the failures began, how many
deliveries failed and the last failure, with a **Review channels** button. While the channel is listed,
each message gets one attempt without retries. The channel's next successful delivery clears the warning.
A missing credential, a credential that is not Secret text or is empty, and a URL that is not `http` or
`https` count as failed deliveries.

![The warning on Manage Jenkins: Batch Control: these chat and webhook channels failed their last deliveries, so approvers may not hear about requests through them. Each stays listed until a message to it is delivered again. A frame surrounds the channel's line: Channel r31-fail: not delivered since 2026-12-18 11:31:01 KST (3 deliveries in a row). Last failure: HTTP 500. Below it: Check that the channel's credential still exists, is Secret text and holds the current webhook URL, then use Send test message on the channel. A Review channels button and a close button (×) are on the right.](../images/chat-channel-warning.png)

The timeouts and retry delays are system properties that apply to every channel:

| System property | Default | Description |
|---|---|---|
| `io.jenkins.plugins.batchcontrol.ops.WebhookPoster.connectTimeoutSeconds` | `5` | Seconds to make the connection |
| `io.jenkins.plugins.batchcontrol.ops.WebhookPoster.requestTimeoutSeconds` | `10` | Seconds to wait for the answer after the request was sent |
| `io.jenkins.plugins.batchcontrol.ops.WebhookPoster.retryDelaysMillis` | `2000,10000` | The delays of the two retries. Entries after the second are ignored, with one `WARNING` naming the property |
| `io.jenkins.plugins.batchcontrol.ops.WebhookPoster.retryAfterCapSeconds` | `30` | The longest `Retry-After` honoured |

## What is recorded

Deliveries are not audit records: like e-mails, they do not appear in **History** or the CSV exports. The
change records of the configuration name each channel's settings and credential ids, never a URL or a
secret.

A `BatchControl/Manage` holder without `Overall/Administer` sees the channels as a read-only table with
the columns **Name**, **Type**, **Webhook URL credential**, **Folder**, **Events** and **Reason in
messages**, under the note "Only a Jenkins administrator (Overall/Administer) can add, change or remove
channels." Saving the page as that user leaves the channels as they are.

![The Chat and webhook notifications entry as a BatchControl/Manage holder without Overall/Administer sees it: a table with the columns Name, Type, Webhook URL credential, Folder, Events and Reason in messages. It lists six channels: a Slack channel marked Mentions user group S0614TZR7, a Microsoft Teams (Workflows) channel, a Google Chat channel, and three Generic JSON webhook channels, one marked Signed with credential r31-generic-sig and two marked Unsigned. Each row gives the credential id, the folder, the subscribed event titles, and Included or Not included. A frame surrounds the note below the table: Only a Jenkins administrator (Overall/Administer) can add, change or remove channels.](../images/chat-channels-read-only.png)

## Configuration as Code

The channels round-trip through JCasC under `unclassified: batchControl: notificationChannels:`, one
entry per channel. This document is the one the plugin's JCasC test applies (test T-13-27):

```yaml
unclassified:
  batchControl:
    notificationChannels:
      - slack:
          name: "casc-slack"
          credentialsId: "casc-slack-hook"
          folder: "payments"
          events: [REQUEST_CREATED, APPROVED]
          includeReason: true
          mentionGroupId: "S0614TZR7"
      - teams:
          name: "casc-teams"
          credentialsId: "casc-teams-hook"
      - googleChat:
          name: "casc-chat"
          credentialsId: "casc-chat-hook"
          folder: "ops/nightly"
          events: [GRANT_EXPIRING]
      - genericWebhook:
          name: "casc-generic"
          credentialsId: "casc-generic-hook"
          signingCredentialsId: "casc-generic-hmac"
          includeReason: true
```

- The credentials must exist as Secret text credentials of the system store. If you declare them in the
  same JCasC file, note that `credentials: system: domainCredentials:` replaces every credential of the
  system store when it is applied.
- An `events` list that holds exactly the default events, in any order, is stored as the default, and an
  export leaves `events` out for such a channel.
- The form's checks apply to an import: it fails and leaves the list unchanged when a channel has no
  name, two channels have the same name, a channel has no `credentialsId`, or a Slack `mentionGroupId` is
  not a user group id. The error names the channel.

See [Configuration as Code reference](reference/casc.md) for the full schema.

## Limitations

### Everyone in a chat channel reads its messages

A chat channel's membership is managed in the chat tool, not in Jenkins. Use private channels and the
folder filter ([Limitations](../LIMITATIONS.md#chat-and-webhook-notifications) item 59).

### Microsoft Teams accepts a message before it renders it

A card that Workflows rejects after its `202` shows only in the flow's run history, not in Jenkins, and
does not raise the failure warning (item 60).

### Links, domains and e-mail addresses in user text do not paste back exactly

The invisible character that stops a chat client from making a link stays in copied text. Copy such
text from the request's page in Jenkins instead (item 63).

### Failure warnings and queued messages do not survive a restart

Both are kept in memory. Messages waiting in a channel's queue at shutdown are dropped and not sent after
the restart (items 64 and 65).

### A requester can flood a channel

Every request event is posted, and there is no rate limit. Removing `BatchControl/Request` from the user
stops it; clearing **Request cancelled** on a channel halves it there (item 67).

### The folder filter is matched by name

When the folder is renamed or moved, update the channel's **Folder** field (item 70).

### Channel names are compared case-sensitively

`Ops` and `ops` are two channels. Choose names that differ by more than case (item 69).

### A proxy that needs Basic authentication for HTTPS may block deliveries

The JDK disables Basic authentication for tunnelling HTTPS by default (item 68).

### Rendering on the real platforms is not tested in CI

The build checks the JSON each type sends, but not how Slack, Teams and Google Chat display it (item 62).

## Troubleshooting

When working with chat and webhook notifications, you might encounter the following issues.

### `Could not send the test message: credential not found (credential id '<id>').`

This issue occurs when no Secret text credential of the system store has the chosen id, for example
because it was deleted or is kept in a folder.
To resolve it, choose another credential, or add a Secret text credential with scope **System**. The same
form of message names `not a Secret text credential`, `empty credential` and `unsupported URL` (a URL that
does not start with `http://` or `https://`).

### `Could not send the test message: connection failed.` or `... timed out.`

This issue occurs when Jenkins cannot reach the URL, or the receiver does not answer within 10 seconds.
To resolve it, check that the controller reaches the host, through the Jenkins proxy if one is set.

### `HTTP 404: the test message was not accepted.`

This issue occurs when the platform refused the message, for example because the webhook was deleted.
To resolve it, create a webhook again and store its URL in the credential.

### The test says "accepted by Teams" but nothing appears

This issue occurs when the workflow accepted the request and failed afterwards.
To resolve it, open the flow's run history in Workflows, which names the error.

### The Slack button shows a warning icon when selected

This issue occurs because an incoming webhook app has no interactivity URL, so Slack has nothing to
report the selection to. The link still opens the request's page.

### A message has no button

This issue occurs when no Jenkins URL is configured.
To resolve it, set **Jenkins URL** under **Manage Jenkins** > **System** > **Jenkins Location**
([Limitations](../LIMITATIONS.md#chat-and-webhook-notifications) item 61).

### The Google Chat button opens a page that does not load

This issue occurs when the Jenkins URL starts with `http://` and Jenkins does not answer over HTTPS.
To resolve it, serve Jenkins over HTTPS, or open the request from the **Batch Control** page.

### A channel stops receiving a team's requests

This issue occurs when the channel's folder was renamed or moved.
To resolve it, update the channel's **Folder** field.

### `Batch Control: these chat and webhook channels failed their last deliveries ...` on Manage Jenkins

This issue occurs after three failed deliveries in a row to a channel.
To resolve it, check that the channel's credential exists, is Secret text and holds the current URL, then
select **Send test message**. The warning clears with the channel's next successful delivery.

## Related topics

- [Webhook payloads](reference/webhook-payloads.md)
- [Mail notifications](mail-notifications.md)
- [Approver sets](approver-sets.md)
- [Run approval](run-approval.md)
- [Change control](change-control.md)
- [Global settings](global-settings.md)
- [Configuration as Code reference](reference/casc.md)
