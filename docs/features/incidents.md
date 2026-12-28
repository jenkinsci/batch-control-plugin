# Incidents

> **Who uses it:** administrators (set up), auditors, requesters
> **Turned on by:** **Manage Jenkins** > **Batch Control** > **Switches** > **Enable run control** or **Enable change control**. Which results open an incident is set in **Incidents and retention** > **Results that open an incident (comma-separated)**.

Batch Control registers every failed build as an incident automatically, so no failure depends on
someone remembering to report it. The people handling it acknowledge it, comment on it, request a
rerun with the original parameters and resolve it, and each step is kept with its user, time and
comment.

- An administrator chooses which build results open an incident.
- Whoever handles failures (any `BatchControl/ViewHistory` holder) acknowledges, comments and
  resolves.
- A user who may request runs of the job requests a rerun from the incident.
- An auditor reads the handling history and exports it.

## How it works

### Automatic registration

When a build completes with a result listed in **Results that open an incident**, Batch Control
opens an incident for it (SPEC item 11, decision D-10):

- The default results are `FAILURE` and `UNSTABLE`. `ABORTED` can be added. No other result can
  open an incident.
- The cause does not matter: a cron run, an upstream run, an approved request and a manual build
  all open one.
- Every job counts, whether or not it requires approval, including Pipeline jobs and multibranch
  children.
- Incidents are opened only while at least one switch is on, like every other record (decision
  D-13).

Each incident keeps:

- the failed run (`<job full name>#<build number>`), the job and the result;
- the build's parameters, masked: a password or other sensitive value as `********`, a file value
  as `[file] <original file name>`;
- the last 100 lines of the console log, with terminal colour codes removed and the build's
  sensitive parameter values and Jenkins `Secret` values masked (decision D-19);
- its handling history, and the reruns requested from it.

> [!WARNING]
> Console-log masking covers only the build's own sensitive parameter values and Jenkins `Secret`
> values. A token printed by a script, a stack trace or a third-party tool is stored and shown as
> it was printed to every `BatchControl/ViewHistory` holder
> ([Known limitations](../LIMITATIONS.md#secrets) item 15).

### Lifecycle

| Status (screen label) | Meaning | Next step |
|---|---|---|
| `OPEN` (**Open**) | Registered automatically; nobody has taken it yet | Acknowledge |
| `ACKNOWLEDGED` (**Acknowledged**) | Someone has taken it | Resolve |
| `RESOLVED` (**Resolved**) | Handled; final | none |

The lifecycle runs one way only: `OPEN` → `ACKNOWLEDGED` → `RESOLVED` (SPEC section 4). An incident
cannot skip **Acknowledge**, and a resolved incident cannot be reopened. A comment can be added in
every status, `RESOLVED` included, and does not change the status. Each transition and each comment
records the user, the time and the comment.

Batch Control never changes an incident's status by itself. A successful rerun links the run to
the incident, but resolving stays a human decision.

### Reruns

**Request Rerun** on an incident creates an ordinary run request for the incident's job, linked to
the incident (SPEC item 11, decision D-72):

- It carries the failed run's own parameter values, the original password values and the file
  values the build still holds included. You cannot change them; you choose only the approvers.
- Its reason is generated: `Rerun requested from incident <id> (failed run <job>#<n>)`.
- It goes through the normal [Run approval](run-approval.md): a designated approver approves it, and
  the approved run starts with exactly those values.
- The incident lists it under **Rerun requests**, and the request names the incident.
- When the linked run ends `SUCCESS`, the incident shows it under **Resolved by run**. The status
  does not change.

When a value of the failed run cannot be recovered, no request is created. This happens with a
`stashedFile` value, which the build clears when it completes, a core file whose copy is gone, or a
deleted build. You continue on the job's **Request Run** form instead:

- The form is filled with the values that could be recovered (for a deleted build, the
  non-sensitive values the incident recorded). Passwords and files are never filled in; the form
  names the ones you must provide again.
- The form says `The request you submit here will be linked to incident <id>`. Batch Control checks
  that link again when you submit: the incident must exist, belong to that job, and you must hold
  `BatchControl/ViewHistory` (decision D-72a).
- The submitted request is then linked like a rerun requested on the incident.

To rerun with different parameters, submit an ordinary run request from the job's **Request Run**
form. That request is not linked to the incident.

See [Known limitations](../LIMITATIONS.md#secrets) item 16 for every case in which a value cannot be
reused.

## Prerequisites

- To open, acknowledge, comment on and resolve incidents: `BatchControl/ViewHistory`.
  `BatchControl/Manage` and `Overall/Administer` imply it.
- To request a rerun: `BatchControl/ViewHistory`, and on the incident's job `BatchControl/Request`
  and `Job/Read`. `Job/Build` is not needed (decision D-38a).
- To change which results open an incident: `BatchControl/Manage`.
- For a rerun: at least one approver configured for the job. See [Approver sets](approver-sets.md).

> [!NOTE]
> `BatchControl/ViewHistory` lets its holder change an incident's status, not only read it. A
> read-only auditor account can also acknowledge and resolve incidents
> ([Known limitations](../LIMITATIONS.md#visibility-and-permissions) item 20).

## Set up incidents

To choose which results open an incident:

1. Go to **Manage Jenkins** > **Batch Control**.
1. In the **Incidents and retention** group, enter the results in **Results that open an incident
   (comma-separated)**, for example `FAILURE, UNSTABLE, ABORTED`.
1. Select **Save**.

Builds that complete after the save open incidents for those results. Incidents that already exist
are not changed.

### Verify the setup

Wait for, or cause, a failed build of any job, for example an approved run of a job whose shell
step is `exit 1`. On **Batch Control** > **Incidents**, the current month lists an incident for
that run with the status **Open**.

## Use incidents

### Open the incident list

1. Go to **Batch Control** (`/batch-control/`).
1. Select the **Incidents** tab.

The list shows one month at a time, the current month by default, 50 incidents per page, newest first,
with the columns **Run**, **Incident**, **Status** and **Created**. To see another month, select the
previous or next month button, or pick a month and select **Show**. **Newer** and **Older** move
between pages.

For a filtered list across several months, use the **Incidents** tab of
[Audit history](audit-history.md), which filters by period, job, result and status.

### Acknowledge an incident

1. On the **Incidents** screen, select the incident ID.
1. Under **Acknowledge**, optional: enter a comment in **Comment (optional)**.
1. Select **Acknowledge**.

The status changes to **Acknowledged**, and the **History** table on the page names you.

### Add a comment

1. On the incident's page, under **Add Comment**, enter the text in **Comment (required)**.
1. Select **Add Comment**.

The comment is added to the **History** table under the current status. The status does not change.

### Request a rerun

1. On the incident's page, under **Request Rerun**, select one or more approvers in **Approvers**.
1. Select **Request Rerun**.

The created run request's page opens, with the original parameters and the generated reason. When a
value cannot be recovered, the job's **Request Run** form opens instead: provide the files and
passwords it names, enter the approvers, and submit it.

### Resolve an incident

1. On the incident's page, under **Resolve**, optional: enter a comment in **Comment (optional)**.
1. Select **Resolve**.

The status changes to **Resolved**. This is final; comments remain possible.

### Review an incident as an auditor

1. Open the incident's page.

The page shows the run, the job, the result, the status, when it was created, the run that
resolved it if any, its rerun requests, the parameters, the **History** table (**Status**, **By**,
**At**, **Comment**) and the **Console Log Tail**.

To export incidents, use `incidents.csv` on the History screen. See
[CSV exports and monthly summaries](csv-and-monthly-summaries.md).

## Settings

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Results that open an incident (comma-separated)** | `incidentResults` (list) or `incidentResultsText` (comma-separated text) | `FAILURE, UNSTABLE` | Optional. Global. One or more of `FAILURE`, `UNSTABLE` and `ABORTED`, in any letter case, separated by commas or line breaks. Any other value is refused on save. |
| **Retention period (months)** | `retentionMonths` | `24` | Optional. Global. Incidents are deleted with the month they were created in once that month passes the retention period, whatever their status. See [Audit history](audit-history.md#retention). |

## What is recorded

- Each incident is stored as `incidents/<id>.xml` under `$JENKINS_HOME/batch-control/`, with an
  entry in `incidents/index/YYYY-MM.jsonl` for the month it was created in.
- Each acknowledgement, resolution and comment adds a transition with the user, the time and the
  comment. Incident handling writes no change record.
- A rerun is a run request: it appears in the **Run Requests** screen, the **Requests** tab of
  History and `requests.csv`, with the incident's ID in `incidentId`. It sends the same
  notifications as any run request.
- Incidents appear in `incidents.csv` and in the monthly summary's **Incidents still open** and
  **Incidents resolved** counts.
- With a [Record export](record-export.md) target, every incident change is sent to it; the console
  tail only when the target includes it.

## Configuration as Code

This slice comes from the end-to-end suite's configuration (`e2e/casc/jenkins.yaml`):

```yaml
unclassified:
  batchControl:
    incidentResults:
      - FAILURE
      - UNSTABLE
```

The same setting as one text value, as the plugin's tests apply it:

```yaml
unclassified:
  batchControl:
    incidentResultsText: "FAILURE, ABORTED"
```

A value other than `FAILURE`, `UNSTABLE` or `ABORTED` is never kept: Batch Control logs a warning
and the setting holds only the allowed names. See
[Configuration as Code reference](reference/casc.md).

## Limitations

### Console-log masking has a detection limit

Only the build's sensitive parameter values and Jenkins `Secret` values are masked in the stored
console tail. See [Known limitations](../LIMITATIONS.md#secrets) item 15.

### A rerun reuses only values the build still holds

Stashed files, deleted builds and builds of a re-created job lead to the **Request Run** form. A
failed run that holds the same parameter name twice is not rerun at all. See
[Known limitations](../LIMITATIONS.md#secrets) item 16.

### Viewing incidents also allows handling them

`BatchControl/ViewHistory` both opens the screen and allows acknowledge, comment and resolve. See
[Known limitations](../LIMITATIONS.md#visibility-and-permissions) item 20.

### Retention deletes incidents with their month

An incident that is still open is deleted with its month when the month passes the retention
period.

### Some states are not counted in the monthly summary

An acknowledged incident is counted neither as open nor as resolved. See
[Known limitations](../LIMITATIONS.md#records-and-screens) item 28.

## Troubleshooting

When working with incidents, you might encounter the following issues.

### A failed build opened no incident

This issue occurs when its result is not in **Results that open an incident** (for example
`ABORTED` with the default setting), or when both switches were off when it completed.

To resolve it, add the result to the setting, or turn a switch on. Builds that already completed
are not registered later.

### `Incident <id> is OPEN; only ACKNOWLEDGED incidents can be resolved (OPEN -> ACKNOWLEDGED -> RESOLVED, no skips, no reverse).`

This issue occurs when you resolve an incident that has not been acknowledged.

To resolve it, acknowledge the incident first, then resolve it.

### `Incident <id> is <status>; only OPEN incidents can be acknowledged (no reverse transitions).`

This issue occurs when someone else changed the status while you had the page open, or when you
try to acknowledge a resolved incident.

To resolve it, reload the page. A resolved incident cannot be reopened; add a comment instead.

### `Enter a comment.`

This issue occurs when you select **Add Comment** with an empty comment.

To resolve it, enter the comment text.

### `The comment contains a character that cannot be stored (...); remove it and submit again.`

This issue occurs when the comment holds a control character that XML cannot store.

To resolve it, remove the character named in the message and submit again.

### `Check at least one approver.`

This issue occurs when you select **Request Rerun** without an approver.

To resolve it, select one or more approvers.

### `No approvers are configured. Ask an administrator to add approvers in the Batch Control global configuration.`

This issue occurs when no approver is configured for the job.

To resolve it, ask an administrator to add approvers. See [Approver sets](approver-sets.md).

### The page has no **Request Rerun** form

This issue occurs when you lack `BatchControl/Request` or `Job/Read` on the incident's job. The page
then explains who can request a rerun, and links the job's page, where a user with those
permissions can submit an ordinary run request. When the job no longer exists or you cannot read
it, the page offers no rerun at all.

To resolve it, ask a user who holds `BatchControl/ViewHistory`, `BatchControl/Request` and
`Job/Read` on the job, or an administrator, to request the rerun.

### The Incidents tab is missing, or an action answers 403

This issue occurs when you lack `BatchControl/ViewHistory`. A user without any Batch Control
permission gets 404 at every `/batch-control/` URL instead.

To resolve it, ask an administrator for `BatchControl/ViewHistory`.

### `Results that open an incident: 'SUCCESS' cannot open an incident. Use FAILURE, UNSTABLE, ABORTED.`

This issue occurs when the setting names a result other than `FAILURE`, `UNSTABLE` or `ABORTED`. A
name that is not a build result at all gives `... is not a build result. Use FAILURE, UNSTABLE,
ABORTED.`, and an empty field gives `Results that open an incident: at least one result is
required, for example FAILURE, UNSTABLE.`

To resolve it, enter only allowed names, then select **Save**.

### An incident is missing from the list

This issue occurs when its file cannot be read. The controller log has a WARNING that starts with
`Skipping the incident '<id>'` (issue #165).

To resolve it, restore `incidents/<id>.xml` from a backup.

## Related topics

- [Run approval](run-approval.md)
- [Approver sets](approver-sets.md)
- [Audit history](audit-history.md)
- [Run dashboard](dashboard.md)
- [CSV exports and monthly summaries](csv-and-monthly-summaries.md)
- [Global settings](global-settings.md)
- [Record export](record-export.md)
- [Permissions reference](reference/permissions.md)
