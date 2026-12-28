# Configuration as Code

> **Who uses it:** administrators who manage Jenkins with the Configuration as Code (JCasC) plugin
> **Turned on by:** installing the Configuration as Code plugin. Batch Control itself changes nothing until a switch is on, whether you set it in YAML or on the configuration page.

Every Batch Control global setting, the two Batch Control authorization strategies, the chat and
webhook channels and the record export targets can be written in a JCasC YAML file. Applying the
file configures Batch Control exactly as saving the same values on the configuration page would,
and exporting the configuration writes them back out without any secret.

- An administrator keeps the switches, approvers, durations, channels and export targets in version
  control next to the rest of the controller configuration.
- An administrator installs the Batch Control variant of the matrix or role-based strategy, with its
  permissions, from YAML.
- An auditor reads the exported YAML to see the configuration in force.

This page shows how to write the YAML and what happens when it is applied. The
[Configuration as Code reference](reference/casc.md) lists every key with its type and default.

## How it works

### Where Batch Control appears in the YAML

| What | YAML path | Symbol |
|---|---|---|
| The global configuration: switches, approval, permission windows, incidents and retention, notifications | `unclassified:` | `batchControl:` |
| Chat and webhook channels | `unclassified: batchControl: notificationChannels:` | `slack`, `teams`, `googleChat`, `genericWebhook` |
| Record export targets | `unclassified: batchControl: exportTargets:` | `database`, `mysql`, `webhook` |
| The Batch Control matrix strategy | `jenkins: authorizationStrategy:` | `batchControlProjectMatrix:` |
| The Batch Control role-based strategy | `jenkins: authorizationStrategy:` | `batchControlRoleBased:` |

Batch Control's permissions are written `BatchControl/<Name>`: `BatchControl/Request`,
`BatchControl/Approve`, `BatchControl/RequestGrant`, `BatchControl/ViewHistory` and
`BatchControl/Manage` (decision D-41; test T-02-20). See [Permissions](reference/permissions.md).

### Applying the YAML

JCasC applies the file at every start, before jobs are loaded, and again when you reload it. What
Batch Control does on an apply:

- **Switches act at once.** Turning a switch on or off writes a `CONFIG_TOGGLE` change record, as
  the configuration page does (test T-01-12). Turning change control off revokes every open
  permission window, one `GRANT_REVOKE` record each (decisions D-42, D-63; test T-01-19), and
  closes the Grants screen; closing the screen is the current behaviour, the decision is open
  (P-15, see [Limitations](../LIMITATIONS.md#records-and-screens) item 29) and it may change.
  Turning recording on refreshes the configuration snapshots of every item, so the next diff starts
  from the configuration at that moment (test T-GAP-424).
- **A switch never stops the start.** If the configuration cannot be written to disk, the switch is
  still applied in memory, the failure is logged at SEVERE, and Jenkins starts (decision D-42;
  tests T-01-12, T-01-19).
- **Numbers that are not positive are ignored.** A timeout, duration or retention of `0` or less
  leaves the previous value in place.
- **Invalid list entries are dropped where the type allows it.** In the text form
  `grantDurationOptionsText`, an entry that is not a whole number is dropped (test T-GAP-252); the
  list form `grantDurationOptions` takes whole numbers only. In both forms, a duration of `0` or less is dropped and a list left empty
  keeps the previous value. An incident result other than `FAILURE`, `UNSTABLE` or `ABORTED` is
  dropped with a WARNING in the log, in the list form `incidentResults` and in the text form
  `incidentResultsText` alike (test T-11-36 applies the text form), and a list left empty keeps the
  previous value.
- **An invalid channel or export target fails the import.** A channel without a name or a
  `credentialsId`, two channels with the same name, a Slack `mentionGroupId` that is not a user
  group id, or an export target that breaks one of its rules makes the apply fail with a message
  naming the entry. The stored list is left unchanged (tests T-13-124, T-14-62).
- **An export target's start point applies once.** For a target whose name already exists, the
  stored start point is kept; only a target with a name not seen before starts from its
  `startPoint` ([Record export](record-export.md)).

> [!NOTE]
> The configuration page refuses an empty **Approvers** list while either switch is on. Write
> `approvers` in the same YAML that turns a switch on.

### Secrets stay in credentials

Channels and export targets hold credential ids only: the webhook URL, the database password and
the signing secret live in Jenkins credentials. The exported YAML holds the credential ids and no
URL, password or secret (tests T-13-27, T-14-62). Create the credentials first, with the Credentials
plugin's own JCasC support or on the Credentials page, and reference them by id. User passwords in
the security realm, as in the examples below, come from environment variables such as
`${BC_ADMIN_PASSWORD}`.

### Lists and their text forms

Three list settings also accept a single text value, the form the configuration page uses:

| List key | Text key | Text format |
|---|---|---|
| `approvers` | `approversText` | User ids separated by commas or line breaks. |
| `grantDurationOptions` | `grantDurationOptionsText` | Minutes separated by commas or line breaks. |
| `incidentResults` | `incidentResultsText` | Results separated by commas or line breaks. |

Use the list form, and one form per setting.

### Jobs

The Batch Control job property has the symbol `batchControl` too, inside a job. Set it on the job's
configure page, in its `config.xml`, or from a Pipeline with the `properties` step
([Pipeline properties step](pipeline-step.md)). The job property is not part of the global YAML.

## Prerequisites

- The Configuration as Code plugin.
- For `batchControlProjectMatrix`: the Matrix Authorization Strategy plugin. For
  `batchControlRoleBased`: the Role-based Authorization Strategy plugin
  ([Authorization strategies](authorization-strategies.md)).
- For channels and export targets: the credentials they reference.
- For `emailNotifications`: the Mailer plugin and a configured mail server
  ([Mail notifications](mail-notifications.md)).

## Set up Batch Control with JCasC

To set up Batch Control with JCasC:

1. Export the current configuration: go to **Manage Jenkins** > **Configuration as Code**, then
   select **View Configuration**. With Batch Control installed, the export contains
   `unclassified: batchControl:` with every global setting, and `batchControlProjectMatrix:` or
   `batchControlRoleBased:` if a Batch Control strategy is installed (tests T-02-20, T-02-21).
1. Copy the `batchControl:` block, and the strategy, into your YAML file.
1. Edit the values. Start with both switches set to `false`, the approvers, and the strategy.
1. Apply the file: restart Jenkins with `CASC_JENKINS_CONFIG` pointing to it, or go to
   **Manage Jenkins** > **Configuration as Code** and reload it.
1. When the strategy and the approvers are in place, set `runControlEnabled` or
   `changeControlEnabled` to `true` and apply again.

### Verify the setup

Go to **Manage Jenkins** > **System** and find the **Batch Control** section: it shows the values
from the YAML. On **Batch Control** > **Changes**, a `CONFIG_TOGGLE` record shows each switch that
the apply turned on.

> [!IMPORTANT]
> JCasC applies the file at every start. A setting changed on the configuration page is reset at
> the next start to the value in the YAML.

## Examples

Each example below is copied from a configuration that Batch Control's tests apply.

### Minimal: the matrix strategy and both switches

An excerpt of the end-to-end suite's configuration (`e2e/casc/jenkins.yaml`): an administrator, a
requester and an approver, and the global settings that both switches need.

```yaml
jenkins:
  authorizationStrategy:
    batchControlProjectMatrix:
      entries:
        - user:
            name: admin
            permissions:
              - Overall/Administer
        - user:
            name: requester
            permissions:
              - Overall/Read
              - Job/Read
              - View/Read
              - Job/Build
              - BatchControl/Request
              - BatchControl/RequestGrant
        - user:
            name: approver-1
            permissions:
              - Overall/Read
              - Job/Read
              - View/Read
              - BatchControl/Approve
              - BatchControl/ViewHistory
unclassified:
  batchControl:
    runControlEnabled: true
    changeControlEnabled: true
    approvers:
      - approver-1
      - approver-2
      - approver-disc
      - admin
```

### Complete global settings

Every global setting except the lists of channels and export targets, as the end-to-end suite sets
them (`e2e/casc/jenkins.yaml`). The suite uses short timeouts (`pendingTimeoutHours: 1`,
`approvedRunTimeoutMinutes: 1`, a 1-minute duration option, `notifyBeforeExpiryMinutes: 1`) to test
expiry; choose your own.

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

### The role-based strategy

An excerpt of the end-to-end suite's role-based profile (`e2e/casc/profile-role-naming-window.yaml`).
The schema is role-strategy's own `roleBased` schema under the symbol `batchControlRoleBased`.

```yaml
jenkins:
  authorizationStrategy:
    batchControlRoleBased:
      roles:
        global:
          - name: admin
            permissions:
              - Overall/Administer
            entries:
              - user: admin
          - name: bc-requester
            permissions:
              - Overall/Read
              - BatchControl/Request
              - BatchControl/RequestGrant
            entries:
              - user: requester
              - user: g27
          - name: bc-approver
            permissions:
              - Overall/Read
              - Job/Read
              - BatchControl/Approve
              - BatchControl/ViewHistory
            entries:
              - user: approver-1
        items:
          - name: team-all
            pattern: "team(/.*)?"
            permissions:
              - Job/Read
              - Job/Build
            entries:
              - user: requester
```

### Chat and webhook channels

One channel of each type, from the channel JCasC test (`ChannelCascTest`, test T-13-27). Each
`credentialsId` names a Secret text credential holding the webhook URL; `signingCredentialsId`
names a Secret text credential holding the signing secret.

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

Leave `events` out for the default subscription, every event except `GRANT_EXPIRING`. A list equal
to the default is stored as unset, so a later release's added default events reach the channel too
(test T-13-116). See [Chat and webhook notifications](chat-and-webhook-notifications.md).

### Record export targets

A PostgreSQL target and a webhook target, from the export JCasC test (`ExportCascTest`, test
T-14-62), with every field away from its default. The database `credentialsId` names a Username
with password credential; the webhook `credentialsId` names a Secret text credential holding the
URL, and `signingCredentialsId` one holding the signing secret.

```yaml
unclassified:
  batchControl:
    exportTargets:
      - database:
          name: audit-copy
          host: db.example.com
          port: 6543
          database: audit
          schema: bc_audit
          tlsMode: REQUIRE
          credentialsId: db
          categories: [RUN, CHANGE]
          includeDiffs: true
          startPoint: FROM_MONTH
          startMonth: "2026-01"
          enabled: false
      - webhook:
          name: siem
          credentialsId: hook
          signingCredentialsId: sig
          categories: [REQUEST, ENTITY]
          startPoint: NOW
          enabled: false
```

A MySQL or MariaDB target, from the MySQL administration test (`ExportMysqlAdministrationTest`):

```yaml
unclassified:
  batchControl:
    exportTargets:
      - mysql:
          name: audit-my
          host: db.example.com
          port: 3307
          database: Audit_DB
          tlsMode: REQUIRE
          credentialsId: my
          categories: [RUN, ENTITY]
          includeDiffs: true
          startPoint: FROM_MONTH
          startMonth: "2026-01"
          enabled: false
```

Both examples set `enabled: false`, which stores the target paused. Set it to `true`, or leave it
out, to deliver. See [Record export](record-export.md).

## What is recorded

| Record | Written when |
|---|---|
| `CONFIG_TOGGLE` | An apply turns a switch on or off. |
| `GRANT_REVOKE` | An apply turns change control off while windows are open; one per window. |

A save of the configuration page also writes a `CONFIG_CHANGE` record for every other changed field
([Change records](change-records.md#record-types)).

## Limitations

### The YAML wins at every start

A value changed on the configuration page lasts until the next start, when JCasC applies the file
again. Change the YAML, not the page.

### Edit the YAML, not the saved configuration file

When JCasC turns recording on as Jenkins starts, every item's snapshot is refreshed. When the saved
configuration file itself was edited to turn a switch on while Jenkins was stopped, Batch Control
cannot tell, and the first diff of an item may include older changes
([Limitations](../LIMITATIONS.md#records-and-screens) item 54).

### Plain projectMatrix installs the plain strategy

matrix-auth's own `projectMatrix:` symbol still installs the plain matrix-auth strategy, with which
permission windows confer nothing (test T-02-20). Use `batchControlProjectMatrix:` for change
control.

## Troubleshooting

When applying Batch Control YAML, you might encounter the following issues.

### `Chat and webhook notifications: channel <n> ('<name>') needs a credential holding the webhook URL.`

This issue occurs when a channel has no `credentialsId`. The import fails and the stored channels
are unchanged.
To resolve it, add the `credentialsId` of a Secret text credential holding the webhook URL.

### `'<value>' is not a Slack user group id. It starts with S followed by up to 19 uppercase letters and digits, for example S0614TZR7.`

This issue occurs when `mentionGroupId` is not a Slack user group id, for example `here`.
To resolve it, use the group id, which you find in the group's Slack URL or profile.

### `channels <a> and <b> are both named '<name>'. Each channel needs a name of its own.`

This issue occurs when two channels have the same `name`. Names are compared with case.
To resolve it, rename one of them.

### `Record export target '<name>': ...`

This issue occurs when an export target breaks a rule: a name that is not 1 to 64 letters, digits,
`.`, `-` or `_` (not starting with `.`), or that two targets share regardless of case; no category;
`startPoint: FROM_MONTH` without a `startMonth` written `YYYY-MM`; a missing host, database or
credential; a port outside 1 to 65535; a PostgreSQL `schema` that is not a lower-case identifier; or
`tlsMode: DISABLE` to a host that is not a loopback address. The message names the rule.
To resolve it, correct the entry and apply again. See the
[Configuration as Code reference](reference/casc.md#exporttargets).

### An approved permission window has no effect after the apply

This issue occurs when the YAML uses `projectMatrix:` or `roleBased:` instead of the Batch Control
symbol.
To resolve it, use `batchControlProjectMatrix:` or `batchControlRoleBased:`
([Authorization strategies](authorization-strategies.md)).

### A duration, timeout or retention value has no effect

This issue occurs when the value is `0` or negative, or a duration option is not a whole number.
Such values are ignored.
To resolve it, use positive whole numbers.

## Related topics

- [Configuration as Code reference](reference/casc.md)
- [Global settings](global-settings.md)
- [Authorization strategies](authorization-strategies.md)
- [Chat and webhook notifications](chat-and-webhook-notifications.md)
- [Record export](record-export.md)
- [Pipeline properties step](pipeline-step.md)
- [Permissions](reference/permissions.md)
