# Run dashboard

> **Who uses it:** administrators, approvers, auditors
> **Turned on by:** **Manage Jenkins** > **Batch Control** > **Switches** > **Enable run control** or **Enable change control**. Runs are recorded while at least one of them is on.

The **Run Dashboard** shows the most recent builds of every job on one screen, with what started
each one, who ran it, its parameters, its result and how long it took. A run that came from an
approved request is on the same line as that request.

- An administrator checks last night's batch runs without opening each job.
- An approver follows an approved request to the run it started.
- An auditor sees who aborted a run.

## How it works

### Which runs are shown

The dashboard lists the 50 most recent runs, newest first by start time, across all jobs
(decision D-67). It has no filter and no paging. For older runs, filters and the CSV export, use the
link to the [Audit history](audit-history.md) screen under the table.

Batch Control records a run when the build completes, for every job, whether the job is
approval-required or not (SPEC item 10):

- Freestyle and Pipeline builds, and the builds of multibranch and organization folder children.
- Runs from every cause: a person, a timer, an upstream job, an approved request, an SCM change and
  anything else.

A build that is still running is not on the dashboard yet. A build that completes while both
switches are off is never recorded (decision D-13).

### Columns

| Column | Content |
|---|---|
| **Run** | The result icon, the job, the build number (`#12`) and the result label: Success, Unstable, Failed, Not built or Aborted. For an aborted run, **Aborted by** and the user, when Jenkins recorded who aborted it. |
| **Cause** | User, Timer, Upstream job, Approved request, SCM change or Other. |
| **User** | The user who started the run. For a run of an approved request, the requester. Empty for an unattended run. |
| **Parameters** | The first three `name=value` lines; further lines are folded under "*n* more". Each value is cut at 120 characters. |
| **Started** | The start time, in the controller's time zone. |
| **Duration** | How long the build took, for example `3 min 20 sec`. |
| **Request id** | For an Approved request run, the run request it executed. |

### How causes are classified

Batch Control gives each run one cause, checked in this order (SPEC item 10):

1. **Approved request**: the run is the execution of an approved run request.
1. **User**: a person started the build (Jenkins recorded a user cause).
1. **Timer**: a cron trigger.
1. **Upstream job**: another job started it, including a Pipeline `build` step.
1. **SCM change**: an SCM trigger.
1. **Other**: any other cause.

A Rebuild of an approved run copies the earlier run's causes, but it is not that request's
execution. It is classified by its own causes, belongs to the user who clicked it, and carries no
request id.

### Links

- The job and the build number link to their pages only for a viewer with `Job/Read` on the job;
  for anyone else they are plain text (decision D-44).
- The **Request id** links to the request page only for a viewer who may open that request.
- A request ID is a UUID, shown shortened; the full ID is the tooltip.

### Masking

The dashboard shows a password or other sensitive parameter value as `********` and a file
parameter value as `[file] <original file name>`. Batch Control stores run records already masked,
so the plain value is never in its files (decision D-72).

### Reading cost

The dashboard reads at most 500 of the newest stored run records to pick the 50 most recently
started, whatever the store holds (SPEC item 4). A stored line longer than 1 MiB is skipped; the
screen then says how many it skipped, and the controller log names the file.

## Prerequisites

- `BatchControl/ViewHistory`. `BatchControl/Manage` and `Overall/Administer` imply it.
- At least one switch on, so that runs are recorded. See [Global settings](global-settings.md).

> [!NOTE]
> The dashboard is not filtered per job. Every `BatchControl/ViewHistory` holder sees the runs,
> users and parameters of every job ([Known limitations](../LIMITATIONS.md#visibility-and-permissions)
> item 19).

## Use the run dashboard

### Open the run dashboard

1. Go to **Batch Control** (`/batch-control/`).
1. Select the **Dashboard** tab.

The **Run Dashboard** lists the 50 most recent runs.

### Follow an approved run to its request

1. On the **Run Dashboard**, find a row whose **Cause** is **Approved request**.
1. Select the ID in **Request id**.

The run request page opens with the reason, the approvers and the decision.

### See who aborted a run

1. On the **Run Dashboard**, find a row whose **Run** cell reads **Aborted**.

The line below it reads **Aborted by** and the user, when Jenkins recorded one.

### Find older runs

1. On the **Run Dashboard**, below the table, select **History**.
1. On the **History** screen, set **From** and **To**, then select **Filter**.

The **Runs** tab of History has the same seven columns, with filters, paging and `runs.csv`.

## What is recorded

Each completed build writes one run record to `runs/YYYY-MM.jsonl` under
`$JENKINS_HOME/batch-control/`, in the month of its start time. The same record appears on the
dashboard, on the **Runs** tab of History and in `runs.csv`. A build whose result is in **Results
that open an incident** also opens an incident (see [Incidents](incidents.md)). Opening the dashboard records
nothing.

## Limitations

### At most 50 runs, no filter

The dashboard is a recent-activity view. Use [Audit history](audit-history.md) for anything older
or narrower.

### Only completed builds

A running build appears once it completes.

### Nothing while both switches are off

Builds that complete while both switches are off are not recorded and never appear.

### Approved runs recorded by an older development build have no user

See [Known limitations](../LIMITATIONS.md#records-from-development-builds-and-strategy-changes) item 42.

## Troubleshooting

When working with the run dashboard, you might encounter the following issues.

### `No runs recorded.`

This issue occurs when no build has completed while a switch was on.

To resolve it, make sure that **Enable run control** or **Enable change control** is on in the
[Global settings](global-settings.md), then run a build.

### The Dashboard tab is missing, or `/batch-control/dashboard/` answers 403

This issue occurs when you lack `BatchControl/ViewHistory`. A user without any Batch Control
permission gets 404 at every `/batch-control/` URL.

To resolve it, ask an administrator for `BatchControl/ViewHistory`.

### A run is missing from the dashboard

This issue occurs when 50 runs started after it, when it is still running, or when it completed
while both switches were off.

To resolve it, look it up on the **Runs** tab of [Audit history](audit-history.md) with its job and
period.

### The job name is plain text, not a link

This issue occurs when you lack `Job/Read` on the job.

To resolve it, ask for `Job/Read` on the job if you need its pages. The dashboard row itself is
complete.

### `<n> over-long record(s) (larger than 1 MiB) were skipped while reading the newest records and are not listed here.`

This issue occurs when a stored run record line is longer than 1 MiB, for example because of very
large parameter values.

To resolve it, read the file named in the controller log. The CSV export skips the same lines.

## Related topics

- [Audit history](audit-history.md)
- [Incidents](incidents.md)
- [Run approval](run-approval.md)
- [CSV exports and monthly summaries](csv-and-monthly-summaries.md)
- [Concepts](concepts.md)
- [Permissions reference](reference/permissions.md)
