# CSV exports and monthly summaries

> **Who uses it:** auditors, administrators

Batch Control exports its run records, incidents, change records and run requests as CSV files for
audits and reports, and counts each month's runs, incidents and decisions in a monthly summary.
Both are part of the [Audit history](audit-history.md) screen and use the same filter.

- An auditor downloads the records of a period into a spreadsheet or another tool.
- A manager reads one month's figures on a screen, or a script reads them as JSON.

## How it works

### The four exports

Each export is a URL under `/batch-control/history/`:

| Export | Holds | Period matched against |
|---|---|---|
| `runs.csv` | Run records | The run's start time |
| `incidents.csv` | Incidents | The incident's creation time |
| `changes.csv` | Change records | The change record's time |
| `requests.csv` | Run requests | The request's creation time |

An export applies the History filter given in its query string: `from`, `to`, `job`, `user`,
`result` and `status`, with the same rules as the screen (see
[The filter](audit-history.md#the-filter)). Each kind uses the filters that apply to it:

| Export | `job` | `user` | `result` | `status` |
|---|---|---|---|---|
| `runs.csv` | job full name | user of the run | build result | not used |
| `incidents.csv` | job full name | not used | build result | incident status |
| `changes.csv` | target | user of the change | not used | not used |
| `requests.csv` | job full name | requester | not used | run request status |

Without `from` and `to`, an export covers the last 30 days up to today, like the screen. The export
buttons on the History screen carry the current filter, so the file holds what the screen lists.

An export is complete for its period: it is not bound by the 50,000-record limit of a screen. Rows
are newest first. Only a stored line longer than 1 MiB is skipped, as on the screens; the screen
says when that happened (SPEC item 4).

### Columns

The column names are the header row of each file, exactly as written.

#### `runs.csv`

| Column | Content |
|---|---|
| `runId` | `<job full name>#<build number>` |
| `jobFullName` | The job's full name |
| `number` | The build number |
| `causeType` | `USER`, `TIMER`, `UPSTREAM`, `APPROVED_REQUEST`, `SCM` or `OTHER` |
| `user` | The user who started the run. For a run of an approved request, the requester. Empty for an unattended run. |
| `parameters` | `name=value` pairs separated by `, `, masked (see [Masking](#masking)) |
| `result` | `SUCCESS`, `UNSTABLE`, `FAILURE`, `NOT_BUILT` or `ABORTED` |
| `startedAt` | Start time |
| `durationMs` | Duration in milliseconds |
| `abortedBy` | The user who aborted the run, when Jenkins recorded one |
| `runRequestId` | The run request the run executed, for an `APPROVED_REQUEST` run |

#### `incidents.csv`

| Column | Content |
|---|---|
| `id` | The incident ID |
| `runId` | The failed run, `<job full name>#<build number>` |
| `jobFullName` | The job's full name |
| `result` | The failed run's result: `FAILURE`, `UNSTABLE` or `ABORTED` |
| `status` | `OPEN`, `ACKNOWLEDGED` or `RESOLVED` |
| `createdAt` | When the incident was registered |
| `resolvedByRunId` | The successful rerun linked to the incident, if any |
| `rerunRequestIds` | The run requests made as reruns of this incident, separated by spaces |

The console log tail and the handling comments are not exported; they are on the incident's page.

#### `changes.csv`

| Column | Content |
|---|---|
| `id` | The change record ID |
| `type` | The record type, for example `CONFIGURE`, `CONFIG_TOGGLE`, `RETENTION` or `MARKER_REUSE_BLOCKED`. See [Change records](change-records.md). |
| `target` | The item full name, or what else the record is about (a month for `RETENTION`) |
| `user` | The user the record names |
| `at` | When it was recorded |
| `grantId` | The permission window the change was made under, if any |
| `detail` | The record's text |

The configuration diff is not exported; it is on the **Change Records** screen.

#### `requests.csv`

| Column | Content |
|---|---|
| `id` | The run request ID |
| `jobFullName` | The job's full name |
| `parameters` | `name=value` pairs separated by `, `, masked |
| `reason` | The requester's reason |
| `requester` | The requester's user ID |
| `approver` | The designated approvers, separated by `;` |
| `status` | `PENDING`, `APPROVED`, `REJECTED`, `CANCELLED`, `EXPIRED`, `EXECUTED` or `INVALIDATED` |
| `createdAt` | When the request was submitted |
| `decidedAt` | When it was approved, rejected or cancelled |
| `decisionComment` | The approver's comment |
| `selfApproved` | `true` when an administrator approved their own request, otherwise `false` |
| `incidentId` | The incident the request reruns, if any |
| `executedRunId` | The run the request started, `<job full name>#<build number>` |
| `decidedBy` | The user who approved, rejected or cancelled the request |

`decidedBy` is the last column, so tools that read the earlier columns by position keep working
(decision D-37).

### File format

- **Encoding.** UTF-8. Every export starts with the UTF-8 byte order mark (EF BB BF), followed
  directly by the header row, so that Excel reads non-ASCII job names, reasons and comments
  correctly. The byte order mark is always written; there is no option to leave it out (decision
  D-85). The response's content type is `text/csv; charset=UTF-8`, and the file is offered as a
  download named after the export.
- **Header.** The first row is the header, also when no record matches.
- **Quoting.** A cell that contains a comma, a double quote or a line break is enclosed in double
  quotes, with inner quotes doubled (RFC 4180). A multi-line value stays one record. Rows end with
  CR LF.
- **Formula protection.** A cell whose first non-whitespace character is `=`, `+`, `-` or `@` is
  prefixed with `'`, so a spreadsheet does not evaluate it as a formula (decision D-18). The stored
  value is otherwise kept as it was, leading spaces included.
- **Values.** Times are ISO 8601 instants in UTC, for example `2026-12-21T10:43:23.512Z`. Causes,
  results and statuses are the constant names shown above, not the screen labels. An empty cell
  means no value.

### Masking

Exports never hold a secret in plain text (SPEC section 6, decision D-72):

- A password or other sensitive parameter value is `********`.
- A file parameter value is `[file] <original file name>`, never its content, its Base64 or a
  server path.

### The monthly summary

The monthly summary counts one month. It is shown in three places:

- At the bottom of the History screen, **Monthly Summary (*YYYY-MM*)**, for the month of the
  filter's **To** date.
- On its own screen, **Monthly Summary (*YYYY-MM*)**, at `/batch-control/history/monthly?month=YYYY-MM`.
  Without a valid `month`, it shows the current month.
- As JSON at `/batch-control/history/summary?month=YYYY-MM`. Without `month`, it counts the
  current month.

| Screen label | JSON key | Counts |
|---|---|---|
| **Runs** | `runs` | Run records whose run started in the month, any result |
| **Successful runs** | `success` | Of those, `SUCCESS` |
| **Failed runs** | `failure` | Of those, `FAILURE` |
| **Unstable runs** | `unstable` | Of those, `UNSTABLE` |
| **Incidents still open** | `incidentsOpen` | Incidents created in the month whose status is now `OPEN` |
| **Incidents resolved** | `incidentsResolved` | Incidents created in the month whose status is now `RESOLVED` |
| **Run requests approved** | `requestsApproved` | Run requests decided in the month whose status is now `APPROVED` or `EXECUTED` |
| **Run requests rejected** | `requestsRejected` | Run requests decided in the month whose status is now `REJECTED` |

The JSON object holds exactly these eight keys, each with a number:

```json
{"runs":4,"success":2,"failure":1,"unstable":1,"incidentsOpen":1,"incidentsResolved":1,"requestsApproved":1,"requestsRejected":1}
```

The incident and request counts follow the current status, so a past month's figures change when
one of its incidents is resolved later. Permission window requests and activation requests are not
counted.

## Prerequisites

- `BatchControl/ViewHistory`, for every export and every summary. `BatchControl/Manage` and
  `Overall/Administer` imply it.

> [!WARNING]
> An export holds every matching record of every job, with parameters, reasons and comments.
> `BatchControl/ViewHistory` is not filtered per job
> ([Known limitations](../LIMITATIONS.md#visibility-and-permissions) item 19). Store the files as
> carefully as you store the Jenkins audit trail.

## Use the exports and summaries

### Download an export from the History screen

1. Go to **Batch Control** > **History**.
1. Set **From**, **To** and the other filters, then select **Filter**.
1. Under **Export**, select `runs.csv`, `incidents.csv`, `changes.csv` or `requests.csv`.

The browser downloads the file for the filtered period.

### Download an export from a script

Send a GET request with an API token of a user who holds `BatchControl/ViewHistory`:

```shell
curl --user "<user-id>:${JENKINS_API_TOKEN}" \
  "https://<jenkins-host>/batch-control/history/runs.csv?from=2026-11-01&to=2026-11-30&job=<job-name>"
```

The response is the CSV file. An invalid date answers HTTP 400 with a message instead of a file.

### Read a month's figures

1. Go to **Batch Control** > **History**.
1. Under **Monthly Summary**, select **Monthly summary**.
1. To see another month, change `month=` in the address to `YYYY-MM`.

The screen lists the eight counts in words. Select **This month as JSON** for the same figures as
JSON.

### Open an export in Excel

1. Download the export.
1. Open the file in Excel.

Excel reads the byte order mark and shows non-ASCII text correctly. Cells that begin with a quote
character `'` are values that would otherwise have been read as formulas.

## What is recorded

Downloading an export or reading a summary records nothing.

## Limitations

### The byte order mark reaches strict CSV parsers

A parser that does not expect a byte order mark sees it before the first header name, for example
`﻿runId`. Excel, LibreOffice and most CSV libraries handle it; otherwise strip the first three
bytes. See [Known limitations](../LIMITATIONS.md#the-new-job-page-and-pre-filled-requests) item 51.

### Some states are not counted in the monthly summary

An `ACKNOWLEDGED` incident is counted neither as open nor as resolved, and a request that was
approved and then expired or was invalidated is counted neither as approved nor as rejected. See
[Known limitations](../LIMITATIONS.md#records-and-screens) item 28.

### Exports do not carry diffs, console tails or comments of incidents

`changes.csv` has no diff column and `incidents.csv` has no console tail or handling comments. Open
the **Change Records** screen or the incident's page, or use [Record export](record-export.md),
which can include diffs and console tails.

### An unreadable file is left out

A run request or incident whose file cannot be read is left out of `requests.csv`, `incidents.csv`
and the summary counts, with a WARNING in the controller log naming it (issue #165). See
[Damaged files](audit-history.md#damaged-files).

## Troubleshooting

When working with the CSV exports and monthly summaries, you might encounter the following issues.

### HTTP 400 `'<input>' is not a valid date. Enter a date as YYYY-MM-DD (a real calendar day, year 1970 to 9999).`

This issue occurs when `from` or `to` is not a real calendar day written as `YYYY-MM-DD`, or its year
is before 1970 or after 9999, for example `2025-06-31` or `1969-12-31` (issue #167).

To resolve it, correct the date in the query string or on the History screen.

### HTTP 400 `The start date is after the end date. Enter an end date on or after <from>.`

This issue occurs when `from` is later than `to`.

To resolve it, swap the dates or correct the one that is wrong.

### HTTP 400 `The month parameter must have the form YYYY-MM`

This issue occurs when the `month` of the JSON summary is not `YYYY-MM`.

To resolve it, send the month as `YYYY-MM`, for example `month=2026-11`.

### The export holds only the last 30 days

This issue occurs when the export URL carries no `from` and `to`.

To resolve it, add `from` and `to`, or download the export from the History screen after setting
the period.

### The first header name reads `﻿runId` or `ï»¿runId`

This issue occurs when the tool that reads the file does not expect a UTF-8 byte order mark.

To resolve it, open the file as UTF-8 with BOM, or strip the first three bytes before parsing.

### The export or summary answers 403 or 404

This issue occurs when you lack `BatchControl/ViewHistory`. A user with some other Batch Control
permission gets 403; a user with none gets 404.

To resolve it, ask an administrator for `BatchControl/ViewHistory`.

## Related topics

- [Audit history](audit-history.md)
- [Incidents](incidents.md)
- [Change records](change-records.md)
- [Run approval](run-approval.md)
- [Record export](record-export.md)
- [REST API](rest-api.md)
- [Permissions reference](reference/permissions.md)
