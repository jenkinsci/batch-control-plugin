# Audit history

> **Who uses it:** auditors, administrators, approvers
> **Turned on by:** **Manage Jenkins** > **Batch Control** > **Switches** > **Enable run control** or **Enable change control**. Records are written while at least one of them is on.

The **History** screen is the filtered audit view of everything Batch Control records: run records,
incidents, change records and run requests. It reads a store that lives outside the builds, so the
trail survives build rotation, and it is the place to answer "who ran what, who approved it, and
what changed" for any period.

- An auditor filters by period, job, user, result and status, pages through the results and
  downloads the same selection as CSV.
- An administrator sets how long records are kept and reads what each retention pass deleted.
- An approver checks the decisions and the runs that followed them.

## How it works

### What is recorded

Batch Control writes records only while at least one switch is on. With both switches off it records
nothing, and the screens keep showing what was recorded before (SPEC item 9, decision D-13).

| Record | Written when | Shown on |
|---|---|---|
| Run record | Every completed build of every job (Freestyle, Pipeline and multibranch children alike), whatever started it | **Runs** tab, [Run dashboard](dashboard.md), `runs.csv` |
| Incident | A build ends with a result listed in **Results that open an incident** | **Incidents** tab, [Incidents](incidents.md) screen, `incidents.csv` |
| Change record | An item is created, configured, deleted, renamed or moved, a setting changes, retention deletes data, and the other events listed in [Change records](change-records.md) | **Changes** tab, **Change Records** screen, `changes.csv` |
| Run request | A run request is submitted, and each time it changes | **Requests** tab, **Run Requests** screen, `requests.csv` |

The records are append-only. Batch Control has no screen or API to edit or delete one; only
retention removes them (SPEC item 4).

### The History screen and its tabs

The History screen is at `/batch-control/history/`. It has one filter form, four tabs and an export
area. Switching tabs keeps the filter and starts again at page 1.

| Tab | One row per | Columns |
|---|---|---|
| **Runs** (default) | Run record | **Run**, **Cause**, **User**, **Parameters**, **Started**, **Duration**, **Request id** |
| **Incidents** | Incident | **Run**, **Incident**, **Status**, **Created** |
| **Changes** | Change record | **Type**, **Target**, **User**, **At**, **Grant**, **Detail** |
| **Requests** | Run request | **Request**, **Job**, **Requester**, **Approvers**, **Decided by**, **Status**, **Created**, **Decided** |

![The History screen on the Requests tab. The filter row holds From 11/22/2026, To 12/21/2026, Job, User, a Status list set to Any and the Filter button. Below it the Runs, Incidents, Changes and Requests buttons, Requests selected. The table lists eight run requests with the columns Request, Job, Requester, Approvers, Decided by, Status (Executed, Pending, Cancelled, Rejected badges), Created and Decided. The footer reads Page 1 (8 matching records).](../images/history.png)

Cell details:

- **Run** shows the result icon, the job, the build number (`#12`) and the result label
  (Success, Unstable, Failed, Not built, Aborted). The job and the build link to their pages only
  for a viewer with `Job/Read` on the job; otherwise they are plain text (decision D-44). An aborted
  build shows **Aborted by** with the user, when Jenkins recorded who aborted it.
- **Cause** is one of User, Timer, Upstream job, Approved request, SCM change or Other.
- **User** of a run started by an approved request is the requester, not the approver. A Rebuild
  of such a run belongs to the user who clicked it and carries no request id.
- **Parameters** shows the first three `name=value` lines and folds the rest under "*n* more";
  each value is cut at 120 characters. A password or other sensitive value shows as `********`,
  and a file value as `[file] <original file name>`.
- **Request id** and **Request** link to the request page only for a viewer who may open that
  request; otherwise the id is plain text.
- **Status** of a run request reads Pending, Approved, waiting to run, Executed, Rejected,
  Cancelled, Expired or Invalidated. An incident status reads Open, Acknowledged or Resolved.
- **Grant** on the Changes tab links to the permission window the change was made under, when
  the viewer may open it.

The **Requests** tab lists run requests only. Permission window requests are on the **Grants**
screen ([Change control](change-control.md)), and activation and hold requests on the
**Activations** screen ([Job activation](job-activation.md)).

### The filter

The filter form has **From**, **To**, **Job**, **User**, and, on the tabs whose records carry them,
**Result** and **Status**. Select **Filter** to apply it. The filter is a plain GET form: it never
changes anything, and the resulting URL can be bookmarked or shared.

| Field | Applies to | Rule |
|---|---|---|
| **From**, **To** | every tab | Dates as `YYYY-MM-DD`, both inclusive. With neither, the period is the last 30 days up to today. With only **To**, the period is the 30 days ending on it. With only **From**, it runs from that date to today. |
| **Job** | every tab | A case-insensitive substring of the job's full name. On the Changes tab it matches the record's target. |
| **User** | Runs, Changes, Requests | The exact user ID, compared the way Jenkins compares user IDs (case-insensitively by default). On the Requests tab it matches the requester. It does not apply to incidents. |
| **Result** | Runs, Incidents | A list starting with **Any**. Runs offer every build result; Incidents offer Failed, Unstable and Aborted. |
| **Status** | Incidents, Requests | A list starting with **Any**: the incident statuses, or the run request statuses. |

The period is matched against one timestamp per record: a run's start time, an incident's creation
time, a change record's time, and a run request's creation time.

Dates are calendar days in the controller's time zone, the zone that Batch Control also uses for
month files and for the times it shows.

Date validation (issue #167):

- A date must be a real calendar day written exactly as `YYYY-MM-DD`, with a year from 1970 to 9999.
  Anything else is refused with `'<input>' is not a valid date. Enter a date as YYYY-MM-DD (a real
  calendar day, year 1970 to 9999).` below the field.
- A **From** date after the **To** date is refused with `The start date is after the end date.
  Enter an end date on or after <from>.` below **To**.
- While a date is refused, the screen keeps what you typed, lists nothing and says
  `Nothing is listed or exported until the dates above are corrected.`
- The CSV exports of the same query answer HTTP 400 instead of a file. The body is the date
  message shown below the field (`'<input>' is not a valid date. …` or `The start date is after
  the end date. …`); when both dates are refused, both messages are joined with a space.

Free-text values are trimmed and cut at 256 characters. A Result or Status value in a hand-edited
URL that holds anything other than letters and underscores, or more than 32 characters, is not
applied, and the screen says `Not a result name: not applied.` or `Not a status name: not
applied.` A well-formed value that names no result or status is applied and matches nothing.

### Paging and large periods

Each tab shows 50 rows per page, newest first. **Newer** and **Older** move between pages, and the
footer reads `Page <n> (<count> matching records)`.

A page load reads a bounded amount of data, whatever the period holds (SPEC item 4):

- A screen scans at most 50,000 records of the requested period. When a period holds more, the
  screen says `This period holds more records than one screen can scan (the newest 50,000 were
  read), so this list and its count are incomplete.` and links the CSV export, which is complete.
  The count is then a lower bound.
- A stored line longer than 1 MiB is skipped on every read path, the CSV exports included. A screen
  that skipped one says how many, and the controller log names the file that holds them.

### Blocked re-use alert

When someone submits an already consumed approval again, the run is refused and a
`MARKER_REUSE_BLOCKED` change record is written, but no run record. So that the attempt is not
missed on the Runs tab, every tab shows the alert **Blocked re-use of an approved-run marker**
above its table when such records match the period, job and user filters. The alert lists the
newest 10 attempts (**Job**, **Attempted by**, **At**, **Detail**) and says how many more exist;
the Changes tab and `changes.csv` have all of them (decision D-30). See
[Run approval](run-approval.md) for what causes it.

### The history store

Batch Control keeps its records under `$JENKINS_HOME/batch-control/`, separately from the builds
(SPEC item 4, ARCHITECTURE section 5). The parts the History screen reads:

```text
$JENKINS_HOME/batch-control/
├── runs/YYYY-MM.jsonl             run records, one JSON line each, one file per month
├── changes/YYYY-MM.jsonl          change records, one file per month
├── changes/diff/<id>.patch        the configuration diff of a change record
├── incidents/<id>.xml             one incident (it changes state, so it is a file of its own)
├── incidents/index/YYYY-MM.jsonl  the incidents created in that month
└── requests/run/<id>.xml          one run request
```

- Month files are append-only. A run record goes into the month of its start time, a change
  record into the month of its time, and an incident into the month it was created.
- Month names and record IDs use ASCII digits and the controller's time zone, so a change of the
  controller's locale does not break retention or the screens.
- Incident and change record IDs look like `20261222-101530-a1b2c3` (creation time plus six
  random characters). Run request IDs are UUIDs.

The same directory holds permission windows, activation state and the record export journal; see
[Change control](change-control.md), [Job activation](job-activation.md) and
[Record export](record-export.md).

### Damaged files

One damaged file costs only itself (issue #165):

- A run request file that cannot be read or parsed is left out of the Requests tab and
  `requests.csv`. The controller log carries a WARNING:
  `Skipping the run request '<id>' in History: its file cannot be read`.
- An incident file that cannot be read is left out of the Incidents screen, the Incidents tab,
  `incidents.csv` and the monthly summary counts. The log says
  `Skipping the incident '<id>': its file cannot be read; it is left out until it can be read`.
- The rest of each screen and export is shown as usual.

What an unreadable request means for the open-request work (expiry, approval, recovery) is
described in [Known limitations](../LIMITATIONS.md#records-and-screens) item 32.

### Retention

A retention pass runs once a day. With **Retention period (months)** set to *N*, it keeps the
current month and the *N* months before it, and deletes older data (SPEC item 12):

- **Month files.** For each month older than that, it deletes the run records, the change records
  with their diffs, and every incident created in that month, whatever the incident's status.
  It then writes one `RETENTION` change record whose target is the month (`YYYY-MM`) and whose detail
  reads `Deleted the <YYYY-MM> run records, change records and incidents: older than
  retentionMonths=<N>`.
- **Closed requests and ended grants.** It deletes run requests, permission window requests and
  activation requests that are closed, and permission windows that have ended, when their last
  activity lies before the first kept month. A pass that deleted any of them writes one
  `RETENTION` change record with the target `requests` and a detail such as `Deleted 2 closed run
  requests, 1 closed grant requests and 0 ended grants last active before <YYYY-MM>: older than
  retentionMonths=<N>`.

For example, with the default of 24 in December 2026, retention keeps December 2024 to December
2026 and deletes November 2024 and older.

Retention keeps some data past the period and writes no `RETENTION` record for it:

- A permission window whose items still wait for review stays until every item on it is reviewed
  or deleted.
- A month or a closed request, window or incident that a record export target has not received yet
  stays until it has. **Manage Jenkins** names the target that holds it. See
  [Record export](record-export.md) and [Known limitations](../LIMITATIONS.md#record-export) item 76.
- A closed request or window whose file cannot be read stays on disk unchanged. The pass logs
  `Retention skips the closed <kind> '<id>': its file cannot be read; it is kept and read again
  on the next pass`, deletes everything else that is due, and tries that file again on the next
  pass (issue #165).

Retention deletes one file at a time, so it never holds up the build queue or build completion
(SPEC item 4).

## Prerequisites

- To open the History screen: `BatchControl/ViewHistory`. `BatchControl/Manage` and
  `Overall/Administer` imply it.
- To change the retention period: `BatchControl/Manage`.
- Records exist only for the time at least one switch was on. See
  [Global settings](global-settings.md).

> [!WARNING]
> `BatchControl/ViewHistory` is an instance-wide audit read. Its holder sees every run, request,
> parameter value, reason and comment of every job, with no `Job/Read` check. Grant it only to
> people who may see the whole audit trail ([Known limitations](../LIMITATIONS.md#visibility-and-permissions)
> item 19).

## Use the History screen

### Open the History screen

1. Go to **Batch Control** (`/batch-control/`).
1. Select the **History** tab.

The screen opens on the **Runs** tab with the last 30 days.

### Find the runs of a job in a period

1. On the **History** screen, select **Runs**.
1. In **From** and **To**, enter the first and last day.
1. In **Job**, enter part of the job's full name, for example `nightly`.
1. Optional: in **Result**, select **Failed**.
1. Select **Filter**.

The table lists the matching runs, newest first. The **Request id** column shows which runs
started from an approved request.

### Find what a user did

1. On the **History** screen, enter the user ID in **User**.
1. Select **Filter**.
1. Select **Runs** for the runs the user started or requested, **Changes** for the changes the
   user made, and **Requests** for the run requests the user submitted.

The Changes tab also lists the refused attempts recorded under that user, such as
`MARKER_REUSE_BLOCKED` and `TRIGGER_BLOCKED`.

### Review the decisions on run requests

1. On the **History** screen, select **Requests**.
1. Optional: in **Status**, select **Rejected**, or another status.
1. Select **Filter**.

Each row shows the designated approvers and, in **Decided by**, who approved, rejected or
cancelled the request. Select a request ID to open its page with the full decision history.

### Export what the screen lists

1. Set the filter.
1. Under **Export**, select `runs.csv`, `incidents.csv`, `changes.csv` or `requests.csv`.

The download holds every matching record of the period, without the 50,000-record screen limit.
See [CSV exports and monthly summaries](csv-and-monthly-summaries.md) for the columns.

### Set the retention period

1. Go to **Manage Jenkins** > **Batch Control**.
1. In the **Incidents and retention** group, enter a whole number of 1 or more in
   **Retention period (months)**.
1. Select **Save**.

The next daily pass applies the changed period. The save writes a `CONFIG_CHANGE` record naming
the old and the changed value.

## Settings

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Retention period (months)** | `retentionMonths` | `24` | Optional. Global. A whole number of 1 or more. Retention keeps the current month and this many months before it. An empty or smaller value is refused with `Retention period (months): a value is required (a whole number of 1 or more).` |

## What is recorded

- Each month that retention deletes: one `RETENTION` change record with the month as target.
- Each retention pass that deletes closed requests or ended windows: one `RETENTION` change record
  with the target `requests`, counting what it deleted.
- A change of the retention period: one `CONFIG_CHANGE` record.
- Viewing the History screen or downloading an export records nothing.

## Configuration as Code

The retention period is part of the Batch Control global configuration. This slice comes from the
end-to-end suite's configuration (`e2e/casc/jenkins.yaml`):

```yaml
unclassified:
  batchControl:
    retentionMonths: 24
```

See [Configuration as Code reference](reference/casc.md) for the whole schema.

## Limitations

### History is not filtered per job

Every `BatchControl/ViewHistory` holder sees every record. Run links follow `Job/Read`, the content
does not. See [Known limitations](../LIMITATIONS.md#visibility-and-permissions) item 19.

### Nothing is recorded while both switches are off

Builds, incidents and changes made while both switches are off never appear in History. Turn a
switch on before the period you need to audit.

### Changes made outside Jenkins are not recorded

An edit of a `config.xml` on disk followed by **Reload Configuration from Disk** writes no
`CONFIGURE` record. See [Known limitations](../LIMITATIONS.md#scope-of-control) item 5.

### Retention deletes open incidents with their month

Retention deletes a month's incidents whatever their status. Resolve or export incidents you need
to keep before their month passes the retention period, or raise the period.

### Records longer than 1 MiB are skipped

A stored line longer than 1 MiB is skipped on every screen and export. The screen says so, and the
controller log names the file.

## Troubleshooting

When working with the History screen, you might encounter the following issues.

### `Nothing is listed or exported until the dates above are corrected.`

This issue occurs when **From** or **To** is not a valid `YYYY-MM-DD` date from 1970 to 9999, or
when **From** is after **To**.

To resolve it, correct the date named in the message below the field, then select **Filter**.

### The History tab is missing, or `/batch-control/history/` answers 403

This issue occurs when you hold some Batch Control permission but not `BatchControl/ViewHistory`.
A user without any Batch Control permission gets 404 at every `/batch-control/` URL instead.

To resolve it, ask an administrator for `BatchControl/ViewHistory`.

### `This period holds more records than one screen can scan (the newest 50,000 were read), so this list and its count are incomplete.`

This issue occurs when the period holds more than 50,000 records of the selected kind.

To resolve it, narrow the period or the job filter, or select **download it** for the complete CSV
export.

### A run request or incident is missing from History

This issue occurs when its file cannot be read. The controller log names it in a WARNING that
starts with `Skipping the run request` or `Skipping the incident`.

To resolve it, restore the file named in the log from a backup. It reappears on the next page load.

### The User filter has no effect on the Incidents tab

This issue occurs because incidents carry no user. The User filter applies to the Runs, Changes and
Requests tabs only.

To resolve it, use **Job**, **Result** and **Status** on the Incidents tab.

### Old months are not deleted

This issue occurs when a record export target has not received them yet. **Manage Jenkins** shows
`Batch Control: record export holds months from retention`, and the Batch Control configuration
lists the held months under **Retention period (months)**.

To resolve it, fix the target's delivery or remove the target. See
[Record export](record-export.md).

## Related topics

- [Run dashboard](dashboard.md)
- [Incidents](incidents.md)
- [CSV exports and monthly summaries](csv-and-monthly-summaries.md)
- [Change records](change-records.md)
- [Record export](record-export.md)
- [Global settings](global-settings.md)
- [Permissions reference](reference/permissions.md)
- [Known limitations](../LIMITATIONS.md#records-and-screens)
