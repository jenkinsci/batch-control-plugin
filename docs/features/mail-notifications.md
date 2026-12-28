# Mail notifications

> **Who uses it:** administrators (set up), requesters, approvers
> **Turned on by:** **Manage Jenkins** > **Batch Control** > **Notifications and strategy** > **Send e-mail notifications**

Batch Control can e-mail the people a request concerns: the designated approvers when a request waits
for them, and the requester when it is decided, about to expire or ended. Approvers do not have to watch
the **Batch Control** page to catch a request before it expires.

- Approvers get a mail when a request is routed to them, and when a pending request of theirs ends
  without a decision.
- Requesters get a mail when their request is approved or rejected, is about to expire, expires or is
  invalidated, and before their permission window closes.

E-mail is independent of the [chat and webhook channels](chat-and-webhook-notifications.md). Use either
or both.

## How it works

Mail goes through the [Mailer plugin](https://plugins.jenkins.io/mailer/), an optional dependency of
Batch Control. The option **Send e-mail notifications** exists only while Mailer is installed, and it is
off by default, so installing or upgrading Batch Control sends no mail by itself. Without Mailer, nothing
breaks: the option is not shown and every request works as before.

### Events and recipients

Each event is sent to the users the request names. A mail is personal: an approver reads "awaiting your
decision", and nobody else on the approver list receives it.

| Event | Subject title | Sent to | Sent when |
|---|---|---|---|
| `REQUEST_CREATED` | New request awaiting your decision | The designated approvers | A run, change, activation or hold request is created |
| `APPROVERS_CHANGED` | Request routed to you | The designated approvers after the change | The requester changes the approvers of a pending request |
| `APPROVED` | Request approved | The requester | An approver approves the request |
| `REJECTED` | Request rejected | The requester | An approver rejects the request |
| `EXPIRING` | Pending request expires soon | The requester | A pending request reaches its timeout within **Notify before expiry (minutes)** |
| `GRANT_EXPIRING` | Change window ends soon | The window holder | An active permission window ends within **Notify before expiry (minutes)** |
| `CANCELLED` | Request cancelled | The designated approvers of the pending request, and the requester only when someone else cancelled it | The request is withdrawn |
| `EXPIRED` | Request expired | The requester, and the designated approvers when the request was pending | A pending request times out, or an approved request is not run in time |
| `INVALIDATED` | Request invalidated | The requester, and the designated approvers when the request was pending | The request can no longer be used, for example because its job was renamed, moved or deleted |

Rules that apply to every event:

- **`EXPIRING` and `GRANT_EXPIRING` are sent once** per request or window, **Notify before expiry
  (minutes)** (default 10) before the expiry. The request remembers that it was sent, so a restart does
  not send it again. An approved request that is not run in time gets `EXPIRED` without an `EXPIRING`
  first.
- **Nobody is mailed about their own cancel.** The user who cancels is left out of the recipients.
- **A user without an e-mail address is skipped.** The address is the one Jenkins knows for the user
  through the Mailer plugin (the **E-mail address** of the user's account settings).
- **A mail never delays or fails the request.** Mails are sent after the change is saved, on a
  background thread that holds at most 1,000 waiting notifications. A failure is logged and changes
  nothing else.

### What a mail says

Every mail is plain text (`text/plain; charset=UTF-8`). The subject is:

```text
[Batch Control] <title>: <request kind> <request id> (<job or scope>)
```

The body lists, in this order and each only when it applies:

| Line | Content |
|---|---|
| Title | The event's title, for example `New request awaiting your decision` |
| `Request:` | The request id and its kind: `run request`, `change request`, or `ACTIVATE activation request` / `HOLD activation request` |
| `Job:` or `Scope:` | The job's full name, or a change request's scope |
| `Action:` | `ACTIVATE` or `HOLD`, for an activation or hold request |
| Detail lines | For a change request: `Item kind:`, `Actions:`, `Duration:` and `Name restriction (Create):`. For a request that ended without a decision: `Why it ended:` with the reason, first |
| `Requester:` | The requester's user id |
| Notices | Fixed sentences from the plugin, for example `The requester does not have Build permission on this job.` on a run request whose requester lacks `Job/Build` on the job |
| `Link:` | The request's page, only when a Jenkins URL is configured |
| `Reason:` | The reason the requester typed, every line prefixed with `> ` |

The link is built only from the Jenkins URL set under **Manage Jenkins** > **System** > **Jenkins
Location**, never from the address the request came in on. Without a configured URL the mail has no
`Link:` line ([Limitations](../LIMITATIONS.md#notifications-and-computed-folders) item 38).

The reason comes last, and each of its lines starts with `> `, so a reason written over several lines
cannot pose as another field, such as a forged `Link:` line.

An example for an approver:

```text
New request awaiting your decision

Request: 4b58b0bc-6d14-48ef-a402-664300e11d7d (run request)
Job: payments/nightly-settlement
Requester: alice
The requester does not have Build permission on this job.
Link: https://jenkins.example.com/batch-control/requests/4b58b0bc-6d14-48ef-a402-664300e11d7d/
Reason:
> Vendor file came late.
> Rerun for 2026-12-16.
```

An example for a requester whose change request was approved:

```text
Request approved

Request: 9d1e0c7a-2b44-4f1e-8a63-0c5d7e2b1f90 (change request)
Scope: team/etl
Item kind: Folder
Actions: CONFIGURE
Duration: 30 minutes
Requester: alice
Link: https://jenkins.example.com/batch-control/grants/9d1e0c7a-2b44-4f1e-8a63-0c5d7e2b1f90/
Reason:
> Raise the retry count of the extract job.
```

A `GRANT_EXPIRING` mail names the window's item by its current full name. When an administrator moved
the item to a place the holder cannot read, the mail names the approved name instead and adds the notice
`The window's item was moved; its new location is not visible to you.`

The sender is the **System Admin e-mail address** of **Jenkins Location**, and the reply-to address is
Mailer's **Reply-To Address**, as for Jenkins' own mails.

## Prerequisites

- `BatchControl/Manage` (or `Overall/Administer`) to turn the option on, from the Batch Control
  configuration page or the Batch Control section of **Manage Jenkins** > **System**. For the System
  page, you also need Jenkins' own permission to open **Manage Jenkins** > **System**.
- The [Mailer plugin](https://plugins.jenkins.io/mailer/), installed and configured with an SMTP server
  under **Manage Jenkins** > **System** > **E-mail Notification**.
- A Jenkins URL under **Manage Jenkins** > **System** > **Jenkins Location**, for the link in each mail.
- An e-mail address for every approver and requester who should receive mail.

## Set up mail notifications

To set up mail notifications:

1. Go to **Manage Jenkins** > **System**, then check that **E-mail Notification** names your SMTP server
   and that **Jenkins Location** has a **Jenkins URL** and a **System Admin e-mail address**.
1. Go to **Manage Jenkins** > **Batch Control**. A holder of `BatchControl/Manage` without access to
   Manage Jenkins opens **Batch Control** > **Configuration** instead.
1. Under **Notifications and strategy**, select **Send e-mail notifications**.
1. Optional: under **Permission windows**, set **Notify before expiry (minutes)**.
1. Select **Save**.

The next request event sends mail to the users it concerns.

### Verify the setup

Submit a run request on a job that requires approval and designate an approver who has an e-mail
address. The approver receives a mail titled `[Batch Control] New request awaiting your decision: run
request <id> (<job>)` with a link to the request.

## Use mail notifications

### As an approver

Each mail about a request routed to you links to the request's page. Open the link, then approve or
reject there, under your own Jenkins account. The mail itself carries no decision.

When the requester cancels a pending request, or it expires or is invalidated, you receive a mail so that
your inbox does not point at a request that is gone.

### As a requester

You receive a mail when your request is approved or rejected, once shortly before a pending request
expires, and when it expires or is invalidated, with the reason. If you hold a permission window, you
receive one mail before it closes.

## Settings

Both settings are global, on the Batch Control configuration page.

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Send e-mail notifications** | `emailNotifications` | `false` | Optional. Shown only while the Mailer plugin is installed. While off, no mail is sent. |
| **Notify before expiry (minutes)** | `notifyBeforeExpiryMinutes` | `10` | Optional. At least 1. How long before a pending request expires, or before an active permission window closes, the requester or holder is notified once. Also sets when chat and webhook channels receive `EXPIRING` and `GRANT_EXPIRING`. |

Every save that changes either value writes one `CONFIG_CHANGE` record naming the user and the value
before and after the change.

## What is recorded

Mails are not audit records: no mail appears in **History** or the CSV exports. The request events they
report are recorded as usual. A mail that cannot be sent is logged at `WARNING` by the logger
`io.jenkins.plugins.batchcontrol.ops.MailNotifier`, naming the event, the request id and the user.

## Configuration as Code

The option and the lead time are part of the Batch Control global configuration, under
`unclassified: batchControl:`. This slice is taken from the end-to-end test configuration; the Mailer
and Jenkins Location keys are those plugins' own:

```yaml
unclassified:
  location:
    url: "https://jenkins.example.com/"
    adminAddress: "Batch Control <jenkins@example.com>"
  mailer:
    smtpHost: "smtp.example.com"
    smtpPort: "25"
  batchControl:
    notifyBeforeExpiryMinutes: 10
    emailNotifications: true
```

A user's address can come from the same file, through the Mailer user property:

```yaml
jenkins:
  securityRealm:
    local:
      users:
        - id: approver-1
          name: Approver One
          password: "${APPROVER_1_PASSWORD}"
          properties:
            - mailer:
                emailAddress: approver-1@example.com
```

See [Configuration as Code reference](reference/casc.md) for the full schema.

## Limitations

### A mail links to the request only when the Jenkins URL is configured

Without a Jenkins URL, a mail still names the request id, the job and the reason, but has no link.
Approvers find the request on the **Batch Control** page, under **Run Requests**, **Grants** or
**Activations**. See
[Limitations](../LIMITATIONS.md#notifications-and-computed-folders) item 38.

### Waiting mails do not survive a restart

Mails waiting on the background thread are dropped when Jenkins shuts down, and are not sent after the
restart. The requests are not affected.

### There is no rate limit

A user who files and withdraws requests in a loop causes a mail to the approvers each time. Every
request is attributable in the history, and removing `BatchControl/Request` from the user stops it
([Limitations](../LIMITATIONS.md#records-and-screens) item 31).

## Troubleshooting

When working with mail notifications, you might encounter the following issues.

### **Send e-mail notifications** is not on the configuration page

This issue occurs when the Mailer plugin is not installed or not enabled.
To resolve it, install the Mailer plugin from **Manage Jenkins** > **Plugins**, then open the
configuration page again.

### No mail arrives

This issue occurs when **Send e-mail notifications** is off, when the recipient has no e-mail address in
Jenkins, or when the SMTP server refuses the mail.
To resolve it, check the option, check the recipient's **E-mail address**, and look in the Jenkins log
for `Could not send the <EVENT> e-mail for request <id> to user '<user>'`, which carries the SMTP error.

### The mail has no `Link:` line

This issue occurs when no Jenkins URL is configured.
To resolve it, set **Jenkins URL** under **Manage Jenkins** > **System** > **Jenkins Location**.

### The requester got no mail about a cancel

This issue occurs when the requester cancelled the request themselves. Nobody is mailed about their own
cancel; the approvers of the pending request are.

### No "expires soon" mail for an approved request

This issue occurs by design: `EXPIRING` is sent only for pending requests. An approved request that is
not run in time sends `EXPIRED` to the requester.

## Related topics

- [Chat and webhook notifications](chat-and-webhook-notifications.md)
- [Run approval](run-approval.md)
- [Change control](change-control.md)
- [Approver sets](approver-sets.md)
- [Global settings](global-settings.md)
- [REST API and external integration](rest-api.md)
