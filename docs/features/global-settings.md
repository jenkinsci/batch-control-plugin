# Global settings

> **Who uses it:** administrators, Batch Control managers (`BatchControl/Manage`)
> **Opened from:** **Manage Jenkins** > **System** > **Batch Control**, or **Manage Jenkins** > **Batch Control**

The Batch Control global configuration holds the two switches that turn the plugin on, the list of
people who may approve, the time limits of requests and permission windows, the incident and retention
rules, and the lists of notification channels and record export targets. Every setting applies to the
whole Jenkins instance.

## How it works

### Two pages, one configuration

The same fields appear in two places, and both save the same configuration:

| Page | Needs | Notes |
|---|---|---|
| The **Batch Control** section of **Manage Jenkins** > **System** | Jenkins' own permission to open the System page, plus `BatchControl/Manage` | Saved together with the rest of the System page. |
| **Batch Control configuration**, at `/batch-control-configuration/` | `BatchControl/Manage` | Listed as **Batch Control** on **Manage Jenkins**, and opened with the **Configuration** button on the Batch Control page. A user who holds `BatchControl/Manage` but cannot open **Manage Jenkins** uses this page. |

`BatchControl/Manage` is enough to open and save the Batch Control configuration (SPEC section 6).
`Overall/Administer` implies it.

### Saving is all or nothing

The form is checked before anything is stored. An invalid value, such as a timeout of `0` or an
approver ID that names no user, refuses the whole submission: nothing is saved and the reason is
shown. On the **Batch Control configuration** page, the reason appears above the form under
**Nothing was saved.**, and the values you typed stay in the form. When the configuration file cannot be written,
nothing is applied either, and the page says so (SPEC item 1, decision D-53).

A switch change takes effect only once the configuration is saved. The side effects of a switch, such
as the revocation of open permission windows when change control is turned off, run only after the saved
value is on disk.

### Every change is recorded

A save that changes something writes change records, visible on the **Changes** tab and in
`changes.csv` (decision D-52):

| What changed | Record type | Target | Detail |
|---|---|---|---|
| **Enable run control** | `CONFIG_TOGGLE` | `runControlEnabled` | The previous and resulting value, for example `false -> true` |
| **Enable change control** | `CONFIG_TOGGLE` | `changeControlEnabled` | The previous and resulting value |
| Any other field | `CONFIG_CHANGE` | `batch-control-configuration` | One record per save naming each changed field with its previous and resulting value |
| A strategy installed or reverted with Batch Control's buttons | `STRATEGY_CHANGE` | `authorization-strategy` | The strategy before and after |

A save that changes nothing writes nothing. For record export targets and chat channels the record
names what was added, changed or removed, never a URL, credential or other secret.

## Prerequisites

- To open either page: `BatchControl/Manage` (or `Overall/Administer`). For the System page, also
  Jenkins' own permission to open **Manage Jenkins** > **System**.
- To change chat and webhook channels, record export targets or the authorization strategy:
  `Overall/Administer`.
- Before you turn on a switch: at least one approver account that exists in Jenkins.

## Open the global configuration

To open the configuration as an administrator:

1. Go to **Manage Jenkins** > **System**.
1. Scroll to the **Batch Control** section.

To open the configuration as a `BatchControl/Manage` holder without access to **Manage Jenkins**:

1. Go to **Batch Control** (`/batch-control/` on your Jenkins URL).
1. Select **Configuration**.

The **Batch Control configuration** page opens. It has the same fields and a **Save** button.

## Turn on a control

> [!WARNING]
> Read [Concepts](concepts.md) and the section
> [Before you switch either control on](../LIMITATIONS.md#before-you-switch-either-control-on) first.
> While run control is on, every job created afterwards starts locked and does not run on its timer
> until it is activated ([Job activation](job-activation.md)).

To turn on run control, change control or both:

1. Open the global configuration.
1. Under **Approval**, in **Approvers**, enter the user ID of each approver, one per line.
1. Under **Switches**, select **Enable run control**, **Enable change control** or both.
1. Select **Save**.

The switches are on. Each switch you turned on is recorded as a `CONFIG_TOGGLE` change record, and the
approver list you entered as a `CONFIG_CHANGE` record written after them.

### Verify the setup

Go to **Batch Control** > **Changes**. The newest record is a `CONFIG_CHANGE` record naming you, with
the detail `Batch Control configuration changed: approvers: [] -> [<your approvers>]`. Just before it
are the `CONFIG_TOGGLE` records of the switches, with the detail `false -> true`.

## Settings

All settings are global. The configuration groups them under five headings.

### Switches

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Enable run control** | `runControlEnabled` | Off | Optional. Turns on the approval gate at queue entry, activation of jobs, and recording. See [Run approval](run-approval.md). |
| **Enable change control** | `changeControlEnabled` | Off | Optional. Turns on permission windows, the delete veto, the move and rename rules, the related administrative monitors, and recording. Turning it off revokes every open window. See [Change control](change-control.md). |

With both switches off, Jenkins behaves exactly as it did before the plugin was installed, and Batch
Control writes no records except `ACTIVATED` records.

> [!NOTE]
> Job activation bookkeeping runs whatever the switches. Each job that exists when the plugin is
> first installed gets one `ACTIVATED` record ("Activated by upgrade"), and each job created while
> run control is off gets one ("Activated at creation"). Whether these records should be written
> while both switches are off is an open decision, and this may change. See
> [Concepts](concepts.md#activation-of-the-controls).

### Approval

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Approvers** | `approvers` | Empty | Required while either switch is on. The user IDs that requesters may designate as approvers, one per line (commas are also accepted). Each ID must name an existing Jenkins user or one the security realm resolves. At most 100 IDs; duplicates are removed. Listing a user does not give them a permission: they also need `BatchControl/Approve` when they decide. A job can narrow this list with its own approver list, never widen it. |
| **Allow administrators to approve their own requests** | `allowAdminSelfApproval` | On | Optional. While selected, an `Overall/Administer` holder may designate themselves and approve their own request; the decision is recorded with `selfApproved=true`. Clear it to apply separation of duties to administrators too. Other users can never approve their own requests. |
| **Pending request timeout (hours)** | `pendingTimeoutHours` | `72` | Optional. A run, activation, hold or permission window request that nobody decides within this many hours after it was created ends as `EXPIRED`. A whole number of 1 or more. |
| **Approved-but-not-run timeout (minutes)** | `approvedRunTimeoutMinutes` | `60` | Optional. An approved run request whose run is not queued within this many minutes ends as `EXPIRED`, so an old approval cannot start a run later. After a restart the time is counted from the recovery. A whole number of 1 or more. |

### Permission windows

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Grant duration options (minutes, comma-separated)** | `grantDurationOptions` | `15, 30, 60` | Optional. The durations offered in the **Duration** list of the permission window request form. Each must be a whole number of minutes from 1 up to **Maximum grant duration (minutes)**. |
| **Maximum grant duration (minutes)** | `maxGrantMinutes` | `240` | Optional. The longest window a request may ask for, including a custom duration. A request for more is refused. |
| **Notify before expiry (minutes)** | `notifyBeforeExpiryMinutes` | `10` | Optional. How long before a pending request expires, or before an active permission window ends, the requester or holder is notified, once. The notice goes to every installed notifier; see [Mail notifications](mail-notifications.md) and [Chat and webhook notifications](chat-and-webhook-notifications.md). |

### Incidents and retention

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Results that open an incident (comma-separated)** | `incidentResults` | `FAILURE, UNSTABLE` | Optional. The build results that open an incident automatically, whatever started the build. Allowed values: `FAILURE`, `UNSTABLE`, `ABORTED`. See [Incidents](incidents.md). |
| **Retention period (months)** | `retentionMonths` | `24` | Optional. How many months of records to keep. A whole number of 1 or more. See [Retention](#retention). |
| **Record export** | `exportTargets` | Empty | Optional. The databases and webhooks that receive a copy of every record. Only `Overall/Administer` holders can add, change or remove a target; other users see a read-only table. See [Record export](record-export.md). |

### Notifications and strategy

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Send e-mail notifications** | `emailNotifications` | Off | Optional. Sends request notifications by e-mail through the Mailer plugin. Shown only while the Mailer plugin is installed. See [Mail notifications](mail-notifications.md). |
| **Chat and webhook notifications** | `notificationChannels` | Empty | Optional. The Slack, Microsoft Teams, Google Chat and generic webhook channels that receive request events. Only `Overall/Administer` holders can add, change or remove a channel; other users see a read-only table. See [Chat and webhook notifications](chat-and-webhook-notifications.md). |
| **Batch Control strategy** | None | Not a setting | Shown only while a Batch Control authorization strategy is installed. For an `Overall/Administer` holder, **Revert to the plain strategy** is under the **Advanced** button. Other users read "Only a Jenkins administrator can change the authorization strategy." See [Authorization strategies](authorization-strategies.md). |

### Retention

Once a day, the retention cleanup deletes the record months that are older than the retention period,
counted back from the current month, and records each deleted month as a `RETENTION` change record.
A month that a record export target has not received yet is kept. For what is deleted, what is held
and how to set the period, see [Audit history](audit-history.md#retention).

## What is recorded

| Event | Record |
|---|---|
| A switch is turned on or off | `CONFIG_TOGGLE`, with the user and the previous and resulting value |
| Any other field changes on save | `CONFIG_CHANGE`, one per save, naming each changed field |
| Change control turned off with open windows | One `GRANT_REVOKE` per window, naming the user who turned it off |
| A strategy is installed or reverted with Batch Control's buttons | `STRATEGY_CHANGE` |
| Retention deletes a month | `RETENTION` |

All of these appear on the **Changes** tab, the **History** screen and in `changes.csv` for holders of
`BatchControl/ViewHistory`. See [Change records](change-records.md).

## Configuration as Code

The global configuration is under `unclassified: batchControl:`. This slice is from the reference
configuration of the end-to-end suite (`e2e/casc/jenkins.yaml`):

```yaml
unclassified:
  batchControl:
    runControlEnabled: true
    changeControlEnabled: true
    approvers:
      - approver-1
      - approver-2
      - approver-disc
      - admin
    allowAdminSelfApproval: true
    pendingTimeoutHours: 1
    approvedRunTimeoutMinutes: 1
    grantDurationOptions:
      - 1
      - 15
      - 30
      - 60
    maxGrantMinutes: 240
    incidentResults:
      - FAILURE
      - UNSTABLE
    retentionMonths: 24
    notifyBeforeExpiryMinutes: 1
    emailNotifications: true
```

The suite uses short timeouts on purpose; keep the defaults in production unless you have a reason. For
`notificationChannels`, `exportTargets` and the authorization strategy, see
[Configuration as Code](configuration-as-code.md) and [CasC reference](reference/casc.md).

A switch set through Configuration as Code or the script console takes effect even if the
configuration file cannot be written; the failure is logged and does not stop Jenkins from starting
(decision D-42). The checks of the web form do not run on these paths: a number below 1 is ignored and
the previous value kept, and the approver IDs are not looked up.

## Limitations

### Turning change control off cuts off work in progress

Every open window is revoked at once, and a user part-way through a change needs another approved
window once the control is back on. While change control is off, no window can be requested or
approved. See [item 34](../LIMITATIONS.md#before-you-switch-either-control-on) and
[item 29](../LIMITATIONS.md#records-and-screens).

### A strategy change on the Security page is not recorded

Only Batch Control's own install and revert actions write a `STRATEGY_CHANGE` record. Selecting a
strategy on **Manage Jenkins** > **Security** writes no Batch Control record
([item 43](../LIMITATIONS.md#records-from-development-builds-and-strategy-changes)).

### Approver accounts must belong to real people

Batch Control compares user IDs only. One person with two accounts can request with one and approve
with the other ([item 25](../LIMITATIONS.md#visibility-and-permissions)).

## Troubleshooting

When working with the global settings, you might encounter the following issues.

### `Approvers: at least one approver is required while run control or change control is on.`

This issue occurs when you save with an empty **Approvers** list while a switch is on, or while you
turn one on.

To resolve it, enter at least one user ID in **Approvers** and save again.

### `Approvers: '<id>' is not a known Jenkins user. Enter existing user ids, one per line. Nothing was saved.`

This issue occurs when an ID names no Jenkins user and the security realm does not resolve it.

To resolve it, correct the ID. For an LDAP or Active Directory realm, check the spelling the realm
uses.

### `Approvers: '<id>' could not be checked against the security realm right now; make sure the ids are correct.`

This warning appears when the security realm could not be asked about the ID. The configuration is
saved with the ID.

To resolve it, check that the ID is correct.

### `<field>: '<value>' is not allowed; enter a whole number of 1 or more.`

This issue occurs when a timeout, duration or retention field holds `0`, a negative number or text.

To resolve it, enter a whole number of 1 or more.

### `Grant duration options: <n> minutes exceeds the maximum grant duration of <max> minutes. Lower the option or raise the maximum.`

This issue occurs when a duration option is longer than **Maximum grant duration (minutes)**.

To resolve it, lower the option or raise the maximum.

### `Results that open an incident: '<value>' cannot open an incident. Use FAILURE, UNSTABLE, ABORTED.`

This issue occurs when the list holds `SUCCESS` or `NOT_BUILT`. A value that is not a build result at
all gives `'<value>' is not a build result.`

To resolve it, use only `FAILURE`, `UNSTABLE` and `ABORTED`.

### The Batch Control section is missing from Manage Jenkins > System

This issue occurs when you hold `BatchControl/Manage` but not Jenkins' own permission to open the
System page, or when you can open the System page but do not hold `BatchControl/Manage`.

To resolve it, use **Batch Control** > **Configuration**, or ask an administrator for
`BatchControl/Manage`.

### The channel or record export list cannot be edited

This issue occurs when you hold `BatchControl/Manage` but not `Overall/Administer`. The lists are shown
read-only, and saving the page keeps them as they are.

To resolve it, ask a Jenkins administrator to make the change.

## Related topics

- [Concepts](concepts.md)
- [Getting started](getting-started.md)
- [Authorization strategies](authorization-strategies.md)
- [Permissions](reference/permissions.md)
- [Run approval](run-approval.md)
- [Change control](change-control.md)
- [Audit history](audit-history.md)
- [Configuration as Code](configuration-as-code.md)
