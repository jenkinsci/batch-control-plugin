# Configuration as Code reference

This page lists every key Batch Control accepts in a Configuration as Code (JCasC) YAML file, with
its type, whether it is required, its default and what it does. For how to apply the YAML, worked
examples and troubleshooting, see [Configuration as Code](../configuration-as-code.md).

Every key below is a property of a Batch Control class with a matching setter or constructor
parameter; each example is copied from a configuration that Batch Control's tests apply.

## Overview

```yaml
jenkins:
  authorizationStrategy:
    batchControlProjectMatrix:   # or batchControlRoleBased:
      ...
unclassified:
  batchControl:
    runControlEnabled: ...
    changeControlEnabled: ...
    # approval, permission windows, incidents and retention, notifications
    notificationChannels:
      - slack: ...               # or teams:, googleChat:, genericWebhook:
    exportTargets:
      - database: ...            # or mysql:, webhook:
```

## unclassified.batchControl

The Batch Control global configuration (symbol `batchControl`). Every key is optional; a key left
out keeps its current value, which on a fresh instance is the default below.

### Switches

| Key | Type | Default | UI label | Description |
|---|---|---|---|---|
| `runControlEnabled` | Boolean | `false` | **Enable run control** | Optional. Turns run approval, trigger blocking and the activation gate on. Turning it on or off writes a `CONFIG_TOGGLE` record. Run records, incidents and change records are written while either switch is on. |
| `changeControlEnabled` | Boolean | `false` | **Enable change control** | Optional. Turns permission windows and the delete veto on. Turning it off revokes every open window (decisions D-42, D-63). Turning it on or off writes a `CONFIG_TOGGLE` record. |

While change control is off, the Grants screen is closed and window requests are refused. This is
the current behaviour; the decision is open (P-15, see
[Limitations](../../LIMITATIONS.md#records-and-screens) item 29) and it may change.

Change records are written while either switch is on. Applying a switch never fails the apply: if
the configuration cannot be written to disk, the value is applied in memory and the failure is
logged (decision D-42).

### Approval

| Key | Type | Default | UI label | Description |
|---|---|---|---|---|
| `approvers` | List of user ids | empty | **Approvers** | Optional. The user ids that may be designated as approvers of run, change and activation requests. Duplicates are dropped. The configuration page refuses an empty list while either switch is on. |
| `approversText` | String | none | **Approvers** | Optional. The same list as text, separated by commas or line breaks. Use `approvers` or `approversText`, not both. |
| `allowAdminSelfApproval` | Boolean | `true` | **Allow administrators to approve their own requests** | Optional. When `false`, an administrator cannot approve their own request. |
| `pendingTimeoutHours` | Integer | `72` | **Pending request timeout (hours)** | Optional. A pending request with no decision expires after this many hours. Values of `0` or less are ignored. |
| `approvedRunTimeoutMinutes` | Integer | `60` | **Approved-but-not-run timeout (minutes)** | Optional. An approved run request whose run was never taken (not in the queue and not on an executor) after this many minutes expires. A run that was taken ends `EXECUTED` instead. Values of `0` or less are ignored. |

### Permission windows

| Key | Type | Default | UI label | Description |
|---|---|---|---|---|
| `grantDurationOptions` | List of integers (minutes) | `[15, 30, 60]` | **Grant duration options (minutes, comma-separated)** | Optional. The durations the request form offers. Values of `0` or less are dropped; a list left empty keeps the previous value. |
| `grantDurationOptionsText` | String | none | **Grant duration options (minutes, comma-separated)** | Optional. The same list as text. Entries that are not whole numbers are dropped (test T-GAP-252). |
| `maxGrantMinutes` | Integer | `240` | **Maximum grant duration (minutes)** | Optional. The longest duration a window request may ask for. Values of `0` or less are ignored. |
| `notifyBeforeExpiryMinutes` | Integer | `10` | **Notify before expiry (minutes)** | Optional. How long before expiry the `EXPIRING` and `GRANT_EXPIRING` notifications are sent. Values of `0` or less are ignored. |

### Incidents and retention

| Key | Type | Default | UI label | Description |
|---|---|---|---|---|
| `incidentResults` | List of build results | `[FAILURE, UNSTABLE]` | **Results that open an incident (comma-separated)** | Optional. The results that open an incident. Only `FAILURE`, `UNSTABLE` and `ABORTED` are accepted, in any letter case; other values are dropped with a WARNING in the log, and a list left empty keeps the previous value (test T-11-36). |
| `incidentResultsText` | String | none | **Results that open an incident (comma-separated)** | Optional. The same list as text. |
| `retentionMonths` | Integer | `24` | **Retention period (months)** | Optional. Records older than this many months are deleted, and each deletion is recorded as `RETENTION`. Values of `0` or less are ignored. |

### Notifications

| Key | Type | Default | UI label | Description |
|---|---|---|---|---|
| `emailNotifications` | Boolean | `false` | **Send e-mail notifications** | Optional. Sends notification e-mail through the Mailer plugin. The configuration page shows the option only while Mailer is installed. |
| `notificationChannels` | List of channels | empty | **Chat and webhook notifications** | Optional. See [notificationChannels](#notificationchannels). |
| `exportTargets` | List of export targets | empty | **Record export** | Optional. See [exportTargets](#exporttargets). |

### Example

From the end-to-end suite's configuration (`e2e/casc/jenkins.yaml`), which uses short timeouts to
test expiry:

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

The text forms, from `ConfigurationValidationGapTest` (test T-GAP-252) and `IncidentResultsSettingTest`
(test T-11-36):

```yaml
unclassified:
  batchControl:
    grantDurationOptionsText: "15, abc, 30"
```

```yaml
unclassified:
  batchControl:
    incidentResultsText: "FAILURE, ABORTED"
```

The first stores the duration options 15 and 30; `abc` is dropped.

## notificationChannels

A list of chat and webhook channels, each under its type symbol. The whole list is validated before
it is stored; an invalid entry fails the apply and leaves the stored list unchanged (test
T-13-124). Changing the list needs `Overall/Administer`.

| Symbol | Channel |
|---|---|
| `slack` | A Slack incoming webhook. |
| `teams` | A Microsoft Teams Workflows webhook. |
| `googleChat` | A Google Chat space webhook. |
| `genericWebhook` | A JSON POST to any `http` or `https` endpoint, signed when `signingCredentialsId` is set ([Webhook payloads](webhook-payloads.md)). |

### Keys of every channel

| Key | Type | Default | Description |
|---|---|---|---|
| `name` | String | none | Required. The channel's label in logs, the test result and the failure monitor. Unique among the channels, compared with case. |
| `credentialsId` | String | none | Required. The id of a Secret text credential holding the webhook URL. The URL never appears in the YAML, the configuration or a record. |
| `folder` | String | empty (every request) | Optional. The full name of a folder or job. The channel receives only requests for that item and the items below it. One trailing `/` is ignored. |
| `events` | List of events | every event except `GRANT_EXPIRING` | Optional. The subscribed events. An empty list subscribes to nothing. A list equal to the default is stored as unset (test T-13-116). |
| `includeReason` | Boolean | `false` | Optional. Puts the request's reason and detail lines into the message. |

The events are:

| Event | Sent when |
|---|---|
| `REQUEST_CREATED` | A run or change request was created and waits for a decision. |
| `APPROVERS_CHANGED` | The requester changed the designated approvers of a pending request. |
| `APPROVED` | A designated approver approved the request. |
| `REJECTED` | A designated approver rejected the request. |
| `EXPIRING` | A pending request reaches its pending timeout soon. |
| `GRANT_EXPIRING` | An open permission window ends soon. |
| `CANCELLED` | A pending request was cancelled. |
| `EXPIRED` | A request expired: pending past its timeout, or approved but not started in time. |
| `INVALIDATED` | A request was invalidated, for example because its job was renamed or deleted. |

### Keys of one channel type

| Symbol | Key | Type | Default | Description |
|---|---|---|---|---|
| `slack` | `mentionGroupId` | String | none | Optional. A Slack user group id to mention in every message: `S` followed by up to 19 uppercase letters and digits, for example `S0614TZR7`. Any other value fails the apply. |
| `genericWebhook` | `signingCredentialsId` | String | none (unsigned) | Optional. The id of a Secret text credential whose value signs each delivery. |

### Example

From `ChannelCascTest` (test T-13-27):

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

## exportTargets

A list of record export targets, each under its type symbol. The whole list is validated before it
is stored; an invalid entry fails the apply with a message starting `Record export target
'<name>':` and leaves the stored list unchanged (tests T-14-62, ExportMysqlAdministrationTest). See
[Record export](../record-export.md).

| Symbol | Target |
|---|---|
| `database` | A PostgreSQL database. |
| `mysql` | A MySQL or MariaDB database. |
| `webhook` | An endpoint that receives signed batches of records: `https`, or `http` to a loopback address only. |

### Keys of every target

| Key | Type | Default | Description |
|---|---|---|---|
| `name` | String | none | Required. 1 to 64 ASCII letters, digits, `.`, `-` or `_`, not starting with `.` and not a Windows device name (such as `CON` or `LPT1`). Unique among the targets regardless of letter case. |
| `categories` | List: `RUN`, `CHANGE`, `REQUEST`, `ENTITY` | all four | Optional. What the target receives: run records, change records, request changes (run, window and activation requests), and the other entities (windows, activation states, incidents). At least one is required. |
| `includeDiffs` | Boolean | `false` | Optional. Also sends the diffs of change records and the console tails of incidents. |
| `startPoint` | `ALL_RETAINED`, `FROM_MONTH` or `NOW` | `ALL_RETAINED` | Optional. Where the first delivery starts: everything still retained, the beginning of `startMonth`, or the current end of every file. Applied once, when a target of that name is first stored; later applies keep the stored start point. |
| `startMonth` | String `YYYY-MM` | none | Required when `startPoint` is `FROM_MONTH`; otherwise not used. |
| `enabled` | Boolean | `true` | Optional. `false` stores the target paused. |

### Keys of a database target

`database` (PostgreSQL) and `mysql` (MySQL or MariaDB) share these keys, except `schema`.

| Key | Type | Default | Description |
|---|---|---|---|
| `host` | String | none | Required. A host name or IP address. |
| `port` | Integer | `5432` (`database`), `3306` (`mysql`) | Optional. 1 to 65535. |
| `database` | String | none | Required. The database name. For `mysql`, an identifier: a letter or `_` followed by up to 63 letters, digits or `_`. |
| `schema` | String | `batch_control` | Optional, `database` only. A lower-case identifier: a letter or `_` followed by up to 62 lower-case letters, digits or `_`. |
| `tlsMode` | `VERIFY_FULL`, `VERIFY_CA`, `REQUIRE` or `DISABLE` | `VERIFY_FULL` | Optional. `VERIFY_FULL` checks the server certificate and its host name against the controller's Java trust store; `VERIFY_CA` checks the certificate's issuer but not the host name; `REQUIRE` encrypts without checking; `DISABLE` connects without TLS and is accepted only to a loopback address (`localhost`, `127.0.0.0/8`, `::1`). For a MySQL server on another host, use `VERIFY_FULL`: with `VERIFY_CA` or `REQUIRE` a MySQL server refuses the login. |
| `credentialsId` | String | none | Required. The id of a Username with password credential. |

### Keys of a webhook target

| Key | Type | Default | Description |
|---|---|---|---|
| `credentialsId` | String | none | Required. The id of a Secret text credential holding the URL: `https`, or `http` to a loopback address. |
| `signingCredentialsId` | String | none | Required. The id of a Secret text credential holding the signing secret. |

### Examples

From `ExportCascTest` (test T-14-62), every field away from its default:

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

From `ExportMysqlAdministrationTest`:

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

## jenkins.authorizationStrategy

Batch Control adds two strategy symbols. Each takes the schema of the plugin strategy it is based
on; Batch Control's permissions are written `BatchControl/<Name>` (decision D-41). The plain symbols
`projectMatrix:` and `roleBased:` still install the plain strategies, with which permission windows
confer nothing (test T-02-20). See [Authorization strategies](../authorization-strategies.md).

| Symbol | Based on | Schema | Needs |
|---|---|---|---|
| `batchControlProjectMatrix` | Project-based Matrix Authorization Strategy | matrix-auth's `projectMatrix`: `entries`, each a `user` or `group` with `name` and `permissions` | The Matrix Authorization Strategy plugin |
| `batchControlRoleBased` | Role-Based Strategy | role-strategy's `roleBased`: `roles` with `global` and `items` lists, each role with `name`, `permissions`, `entries` and, for item roles, `pattern` | The Role-based Authorization Strategy plugin |

The permission names:

| Permission | Allows |
|---|---|
| `BatchControl/Request` | Creating run requests for jobs that require approval. |
| `BatchControl/Approve` | Approving or rejecting run requests, window requests, and activation and hold requests. |
| `BatchControl/RequestGrant` | Requesting permission windows. |
| `BatchControl/ViewHistory` | Reading the history, the dashboards and the CSV exports. |
| `BatchControl/Manage` | Managing the Batch Control configuration and revoking windows. Implied by `Overall/Administer`. |

See [Permissions](permissions.md) for what each one allows in full.

### Examples

From `StrategyCascTest` (test T-02-20):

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
            name: carol
            permissions:
              - Overall/Read
              - BatchControl/RequestGrant
```

From `StrategyCascTest` (test T-02-21):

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
        items:
          - name: team
            pattern: team-.*
            permissions:
              - Job/Configure
            entries:
              - user: bob
```

This example gives `bob` a standing `Job/Configure` on matching jobs, which change control does not
stop. With change control on, grant `BatchControl/RequestGrant` instead and let `bob` request
windows ([Change control](../change-control.md)).

## The job property

The Batch Control job property has the symbol `batchControl` inside a job. It is set on the job's
configure page or with the Pipeline `properties` step
([Pipeline properties step](../pipeline-step.md)), not in the global YAML.

| Key | Type | Default | UI label | Description |
|---|---|---|---|---|
| `approvalRequired` | Boolean | none | **Require approval to run** | Required (constructor parameter). A person's Build needs an approved run request. |
| `blockTimer` | Boolean | `false` | **Block cron (timer) triggers** | Optional. Refuses runs started by the job's cron trigger. |
| `blockUpstream` | Boolean | `false` | **Block upstream triggers** | Optional. Refuses runs started by an upstream job. |
| `allowedUpstreamJobs` | List of job full names | empty | **Allowed upstream jobs** | Optional. Upstream jobs exempt from `blockUpstream`. |
| `allowedUpstreamJobsText` | String | none | **Allowed upstream jobs** | Optional. The same list as text. |
| `jobApprovers` | List of user ids | empty | **Job-level approvers (optional restriction)** | Optional. Narrows the global approver list for this job; it never widens it. |
| `jobApproversText` | String | none | **Job-level approvers (optional restriction)** | Optional. The same list as text. |

The settings have no effect while run control is off.

From `NewJobPropertiesStepTest` (tests T-06-119, T-06-120):

```groovy
properties([batchControl(approvalRequired: true, blockTimer: false, blockUpstream: true, jobApprovers: ['a2'], allowedUpstreamJobs: ['up'])])
```

## Related topics

- [Configuration as Code](../configuration-as-code.md)
- [Global settings](../global-settings.md)
- [Authorization strategies](../authorization-strategies.md)
- [Chat and webhook notifications](../chat-and-webhook-notifications.md)
- [Record export](../record-export.md)
- [Permissions](permissions.md)
