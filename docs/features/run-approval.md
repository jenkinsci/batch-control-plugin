# Run approval

> **Who uses it:** administrators (set up), requesters, approvers, auditors
> **Turned on by:** **Manage Jenkins** > **Batch Control** > **Switches** > **Enable run control**, then **Require approval to run** in the job's **Batch Control** section

Run approval makes a job run only through an approved run request. A requester states a reason,
fills in the parameters and picks approvers; the build starts by itself once one of those approvers
approves, with exactly the values the approver saw.

- Requesters submit, follow, re-address and cancel run requests from the job page.
- Approvers approve or reject them on the **Run Requests** screen.
- Administrators choose which jobs need approval and which unattended triggers are blocked.
- Auditors read every request, decision and refused run in the history.

## How it works

Batch Control checks every submission to the build queue. With **Enable run control** cleared, it
lets everything through and Jenkins behaves as it does without the plugin. With it selected, a job
whose **Require approval to run** is selected takes a run started by a person only when that run
carries an approved run request. Each approval admits exactly one build.

Unattended runs (timer, upstream, SCM and other triggers) are governed separately, by the job's
activation and its two trigger switches. See [Job activation](job-activation.md) and
[Blocked runs](#blocked-runs).

### Run request states

| Status (as shown) | Meaning | What ends it |
|---|---|---|
| **Pending** | Waiting for one of the designated approvers. | Approve, reject, cancel, pending timeout, or the job being renamed, moved or deleted. |
| **Approved** | Approved; the build is submitted to the queue. Shown as **Approved, waiting to run** on the request page. | The build starting (**Executed**), the approved-run timeout (**Expired**), or the job being renamed, moved or deleted (**Invalidated**). |
| **Executed** | The approved build started. The request links the build (`<job>#<number>`). | Final. |
| **Rejected** | An approver rejected it with a comment. | Final. |
| **Cancelled** | The requester, or a `BatchControl/Manage` holder, withdrew it while pending. | Final. |
| **Expired** | Not decided within the pending timeout, or approved but never submitted to the queue in time. | Final. |
| **Invalidated** | The job was renamed, moved or deleted while the request was open. | Final. |

The first decision closes the request. A rejected request cannot be reopened; the requester
submits a run again instead.

An approved run that waits in the build queue past the approved-run timeout and then starts ends
**Executed**, not **Expired**. **Expired** after approval means the run was never submitted in time.

### What the build receives

On approval, Batch Control submits the build with the parameter values stored at submission, with
their types (a password stays a password, a file stays the uploaded file). The build's cause reads:

```text
Approved batch run request <id> (requested by <requester>, approved by <approver>)
```

The approval is consumed when the build is admitted to the queue. A second build cannot reuse it:
an attempt is refused and recorded as `MARKER_REUSE_BLOCKED`.

Approval is refused, and an approved run is not submitted, when the build could receive values
other than the ones the approver saw:

- The stored values repeat a parameter, name different parameters than the request shows, or cannot
  be loaded any more (for example because the plugin providing the parameter type was removed).
- The job's parameter definitions changed since the request was submitted: a parameter the request
  holds was removed from the job, or a parameter with a default was added. A parameter added
  without a default (a file parameter, for example) does not count.

A request that holds no parameter values at all is not affected by later parameter changes. Its
build runs with every parameter at the job's default, as any build without values does.

### Approved runs and the build queue

The approved-run timeout (default 60 minutes) counts from the approval. A background task checks
once a minute and ends as **Expired** any approved request whose run has not been taken by the
queue or an executor in that time. A run that the queue or an executor already holds is never
expired and never submitted a second time, including the short gap while an executor starts the
build.

If the approved run's queue item is cancelled (from the build queue, or by disabling the job), the
request stays **Approved** with the note **(queued run cancelled: it will not start)**. Batch
Control never submits it again; the approved-run timeout ends it. To run the job, submit a run
request again.

### Restarts

Requests survive a restart. Once Jenkins has completed its initialization, startup recovery looks
at every **Approved** request that has not run:

- If a build carrying the request already exists, the request is marked **Executed**.
- If the queue or an executor already holds the run, nothing is submitted.
- Otherwise the run is submitted once.

For these requests the approved-run timeout counts again from the recovery time. If Jenkins takes
more than ten minutes to complete its initialization, nothing is submitted and the requests expire.
See [Approved runs are not recovered after a slow start](#approved-runs-are-not-recovered-after-a-slow-start).

### Renames, moves and deletes

A request does not follow its job. Renaming, moving or deleting the job ends its open requests as
**Invalidated**, cancels their queued runs and notifies the requester. The request page shows the
reason in **Why it was invalidated**:

```text
Target job renamed or moved: '<old name>' -> '<new name>'
Target job deleted: '<job>'
Target job deleted with its folder: '<folder>'
```

> [!NOTE]
> With run control off, a rename, move or delete also invalidates open requests. This is the
> current behaviour; the decision is open (T-07-25) and it may change.

While run control is on and the job requires approval, if this happens while an executor is
starting an approved run of a Freestyle job (or another `AbstractBuild` job), the build is stopped before its workspace, SCM checkout, build wrappers and
build steps, and ends `ABORTED` with:

```text
Aborted by Batch Control: approved run request <id> was invalidated before its build started (<reason>)
```

A Pipeline run is not stopped in that gap, and nothing is stopped with run control off or on a job
that does not require approval.

### Blocked runs

While run control is on, these submissions of an approval-required job are refused at queue entry.
Nothing is queued.

| How the run is started | What the person or caller sees | Recorded as |
|---|---|---|
| **Direct Build (needs approval)** on a job without parameters | Jenkins' message "Failed to schedule build. Reload the page and try again." | Not recorded |
| The parameters page in a browser, by a holder of `BatchControl/Request` | The **Request Run** form, with the entered values filled in | Not recorded |
| The parameters page in a browser, by anyone else | An **Approval required** page | Not recorded |
| `build` or `buildWithParameters` from a script | HTTP 400 with a `text/plain` message | Not recorded |
| CLI `build` | A non-zero exit code and the approval message | Not recorded |
| A build token (`build?token=`, Build Authorization Token Root) | HTTP 403 with a `text/plain` message | `REMOTE_RUN_BLOCKED` |
| Pipeline **Replay** or Pipeline's own **Rebuild** | An **Approval required** page | `TRIGGER_BLOCKED` |
| The rebuild plugin's `rebuild/` URL, or naginator's **Retry** | That plugin's own failure message | `MARKER_REUSE_BLOCKED` or `TRIGGER_BLOCKED` |
| An automatic retry (naginator) of an approved run | Nothing; the retry does not happen | `MARKER_REUSE_BLOCKED` or `TRIGGER_BLOCKED` |

The rebuild plugin's **Rebuild** link is hidden on approval-required jobs. Jenkins' own build link
stays, relabelled **Direct Build (needs approval)**.

Unattended triggers are refused when the job's switch blocks them, or when the job is not
activated:

| Trigger | Refused when | Recorded as |
|---|---|---|
| Timer (cron) | **Block cron (timer) triggers** is selected, or the job is not activated | `TRIGGER_BLOCKED` |
| Upstream job | **Block upstream triggers** is selected and the upstream job is not in **Allowed upstream jobs**, or the job is not activated | `TRIGGER_BLOCKED` |
| SCM and other triggers | The job is not activated | `TRIGGER_BLOCKED` |

The trigger switches apply whether or not **Require approval to run** is selected. With
**Block upstream triggers** selected and **Allowed upstream jobs** empty, every upstream job is
refused. An allowed entry matches the upstream job's full name exactly.

A refused timer run also writes a log line at `INFO`, at most once an hour per job. Further
refusals within the hour are logged at `FINE`. A run refused by **Block cron (timer) triggers**
logs the first line, and one refused because the job is not activated logs the second:

```text
Blocked timer-triggered run of job '<job>' (blockTimer=true) (further occurrences for this job are logged at FINE for the next hour)
Blocked a timer-triggered run of job '<job>' (the job is not activated) (further occurrences for this job are logged at FINE for the next hour)
```

A matrix configuration or Maven module started by its parent's run is never refused on its own;
it follows the parent job.

## Prerequisites

- To set up: `Overall/Administer`, or `BatchControl/Manage` for the global settings and
  `Job/Configure` on each job. With change control on, a user who does not hold `Job/Configure`
  permanently gets it through a permission window; see [Change control](change-control.md).
- To request a run: `BatchControl/Request` and `Job/Read` on the job. `Job/Build` is not needed.
- To decide: `BatchControl/Approve`, a place on the global **Approvers** list, and being designated
  on the request. See [Approver sets](approver-sets.md).
- At least one approver on the global **Approvers** list.

> [!WARNING]
> Administrators are recorded, not stopped. A user with `Overall/Administer` can turn run control
> off, clear **Require approval to run** or change the approver list. Those changes are recorded.
> See [Known limitations](../LIMITATIONS.md#scope-of-control), item 1.

## Set up run approval

To set up run approval:

1. Go to **Manage Jenkins** > **Batch Control**.
1. In **Approval**, enter the user IDs of the approvers in **Approvers**, one per line.
1. Optional. Change **Pending request timeout (hours)** and **Approved-but-not-run timeout (minutes)**.
1. In **Switches**, select **Enable run control**.
1. Select **Save**.
1. Open the job and select **Configure**.
1. In the **Batch Control** section, select **Require approval to run**.
1. Optional. Select **Block cron (timer) triggers** or **Block upstream triggers**, and list the
   permitted upstream jobs in **Allowed upstream jobs**, one full name per line.
1. Optional. Restrict who may approve this job in **Job-level approvers (optional restriction)**.
   See [Approver sets](approver-sets.md).
1. Select **Save**.

The job's build link reads **Direct Build (needs approval)**, and the job page shows
**Request Run** to users who may request a run.

A job created while run control is on starts with **Require approval to run**,
**Block cron (timer) triggers** and **Block upstream triggers** selected and **Allowed upstream jobs**
empty, and it is not activated. See [Job activation](job-activation.md).

> [!NOTE]
> Values supplied when the job is created (a `config.xml` body, CLI `create-job`, Job DSL or a
> copied job) do not survive this lock, except **Job-level approvers (optional restriction)**,
> which is kept. This is the current behaviour; the decision is open (P-13, P-14, see
> [Known limitations](../LIMITATIONS.md#automation-and-generated-jobs), item 13) and it may change.

You can also set the job switches from a Pipeline with the `batchControl` job property:

```groovy
properties([batchControl(approvalRequired: true, blockTimer: false, blockUpstream: true, jobApprovers: ['a2'], allowedUpstreamJobs: ['up'])])
```

### Verify the setup

Open the job as a requester. The job page shows the notice "Batch Control: manual runs of this job
need an approved run request." with the link **Open the run request form**, and selecting
**Direct Build (needs approval)** does not start a build.

## Use run approval

### As a requester

#### Request a run

1. Open the job, then select **Request Run**.
1. In **Reason**, describe why the run is needed.
1. In **Approvers**, select one or more approvers. Any one of them may decide.
1. In **Parameters**, enter the values for the run.
1. Select **Submit Request**.

![The Request Run form with a reason, one approver selected and three parameters](../images/request-run.png)

The request page opens with the status **Pending**, and the designated approvers are notified if
notifications are set up. If only one approver can be chosen, that approver is preselected.

If you started the job another way first, for example from the parameters page, the form opens with
your values filled in and the notice "The build was not started: this job only runs through an
approved run request." Password parameters are not carried over, and the form names each file
parameter whose file you select again.

If you submit a request identical to one of yours that is still pending (same job, values, reason,
approvers and incident), no second request is created: the browser opens the existing request with
the notice "An identical request of yours is already pending, so it was not submitted again."
Requests with password or file values are never treated as identical.

#### Follow a request

1. Open **Batch Control**, then select the **Run Requests** tab.
1. Find the request under **Pending Requests**, **Active** or **Ended**, and select its ID.

After approval the request page reads "This request is approved and the run starts shortly." Reload
it to see the status change to **Executed** and the build number appear in **Executed run**.

#### Change the approvers

While the request is pending, you can change who may decide it:

1. Open the request page.
1. In **Change Approvers**, select the approvers you want and clear the others.
1. Select **Change Approvers**.

The **Approver Changes** table on the request page lists the previous set, the replacement set, who
changed it and when.

#### Cancel a request

1. Open the request page.
1. Select **Cancel Request**.
1. In the confirmation dialog, select **Withdraw request**.

The request ends as **Cancelled**. Only a pending request can be cancelled; an approved request
cannot.

### As an approver

#### Approve a run request

1. Open **Batch Control**, then select the **Run Requests** tab.
1. Under **Pending Requests**, select the request ID.
1. Read **Reason**, **Parameters** and **Recent Runs of This Job**.
1. Optional. Enter a comment in **Comment**.
1. Select **Approve**.

![A pending run request with its reason, parameters and the Approve and Reject buttons](../images/approval.png)

The build is submitted at once, and the request moves to **Active** until the build starts.

If the job is disabled, the page reads "This job is disabled. Enable it first, then approve. You can
still reject the request."

#### Reject a run request

1. Open the request page.
1. In **Comment**, enter the reason for the rejection. The requester sees it.
1. Select **Reject**.
1. In the confirmation dialog, select **Reject request**.

The request ends as **Rejected**. Nothing runs.

## Settings

Global settings, in **Manage Jenkins** > **Batch Control**:

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Enable run control** | `runControlEnabled` | Cleared (`false`) | Required. Global switch. While cleared, no run is refused and the job settings have no effect. |
| **Approvers** | `approvers` | Empty | Required while either switch is on. User IDs that may be designated as approvers, one per line, at most 100. Unknown user IDs are refused. |
| **Allow administrators to approve their own requests** | `allowAdminSelfApproval` | Selected (`true`) | Optional. See [Approver sets](approver-sets.md). |
| **Pending request timeout (hours)** | `pendingTimeoutHours` | `72` | Optional. A request not decided in this time ends as **Expired**. Minimum 1. |
| **Approved-but-not-run timeout (minutes)** | `approvedRunTimeoutMinutes` | `60` | Optional. An approved request whose run is not taken by the queue or an executor in this time ends as **Expired**. Minimum 1. |

Job settings, in the job's **Batch Control** section (Pipeline symbol `batchControl`):

| Setting (UI label) | Key | Default | Description |
|---|---|---|---|
| **Require approval to run** | `approvalRequired` | Cleared | Optional. A person's run needs an approved run request. |
| **Block cron (timer) triggers** | `blockTimer` | Cleared | Optional. Refuses timer-triggered runs. |
| **Block upstream triggers** | `blockUpstream` | Cleared | Optional. Refuses runs triggered by an upstream job not in **Allowed upstream jobs**. |
| **Allowed upstream jobs** | `allowedUpstreamJobs` | Empty | Optional. Full names of upstream jobs that pass **Block upstream triggers**, one per line. |
| **Job-level approvers (optional restriction)** | `jobApprovers` | Empty | Optional. Narrows the global **Approvers** list for this job. See [Approver sets](approver-sets.md). |

The defaults in this table apply to jobs that existed before run control was turned on and to jobs
created while it is off. A job created while run control is on starts locked, as described in
[Set up run approval](#set-up-run-approval).

A request body larger than 100 MB is refused. The limit is the system property
`io.jenkins.plugins.batchcontrol.maxRequestBodyBytes`, in bytes.

## What is recorded

- **Run requests**: every request keeps its job, reason, masked parameter values, requester,
  designated approvers, approver changes, status, creation and decision times, who decided or
  cancelled, the decision comment, whether it was self-approved and the build it ran. They appear on
  the **Run Requests** screen. `requests.csv` holds one row per request, without the approver
  changes; see [CSV exports and monthly summaries](csv-and-monthly-summaries.md).
- **Builds**: an approved build is listed in the run history with the cause **Approved request** and
  its request ID. See [Audit history](audit-history.md).
- **Refused runs**: `TRIGGER_BLOCKED`, `MARKER_REUSE_BLOCKED` and `REMOTE_RUN_BLOCKED` change
  records, as listed in [Blocked runs](#blocked-runs). Repeats of the same trigger refusal within an
  hour are merged into one record.
- **Notifications**: request created, approvers changed, approved, rejected, expiring (pending
  requests only), expired, cancelled and invalidated. See
  [Mail notifications](mail-notifications.md) and
  [Chat and webhook notifications](chat-and-webhook-notifications.md).

A request is visible to `BatchControl/Manage` holders, its requester, its designated approvers and
anyone with `Job/Read` on the job. Password values show as `********` and file values as
`[file] <name>`.

> [!NOTE]
> This visibility is the current behaviour; the decision is open (P-09, see
> [Known limitations](../LIMITATIONS.md#visibility-and-permissions), items 21-24) and it may change.

## Configuration as Code

The global settings live under `unclassified.batchControl`. This slice is from the tested
end-to-end fixture:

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
```

See [Configuration as Code reference](reference/casc.md) for every key.

## Limitations

### A started build is not stopped

Blocking happens at queue entry. Turning run control off, changing the job or renaming it does not
stop a build that has started. The only exception is the Freestyle start gap described in
[Renames, moves and deletes](#renames-moves-and-deletes). See
[Known limitations](../LIMITATIONS.md#scope-of-control), item 7.

### A rename costs open requests

Renaming or moving a job invalidates its open requests, and the requesters submit them again. See
[Known limitations](../LIMITATIONS.md#records-and-screens), item 30.

### Some build buttons only show a generic failure

Jenkins' build link on a job without parameters, naginator's **Retry** and similar buttons cannot be
hidden and show only their own failure message. The job page's notice explains why and links
**Request Run**. See [Known limitations](../LIMITATIONS.md#activation-and-other-plugins-buttons),
items 40 and 41.

### Parameter changes during approval need a request again

A request whose job's parameters changed while it was open cannot be approved; reject it and submit
the run again. See [Known limitations](../LIMITATIONS.md#records-from-development-builds-and-strategy-changes),
item 93.

### Pre-filled values travel in the URL

When a refused build opens the **Request Run** form with values filled in, the values are in the
URL. Values over 2,000 characters are not carried, and files are never carried. See
[Known limitations](../LIMITATIONS.md#the-new-job-page-and-pre-filled-requests), item 48.

### Approved runs are not recovered after a slow start

If Jenkins takes more than ten minutes to complete its initialization, startup recovery submits
nothing and the approved requests expire. Submit the runs again only after they have expired: an
approved request cannot be cancelled, and recovery at the next start submits one still approved.
See [Known limitations](../LIMITATIONS.md#records-and-screens), item 57.

### An upstream chain is judged by the job directly above

A run called from another job is an upstream run, whoever started the chain. A person who may build
an unprotected caller can get a protected job run through it. See
[Known limitations](../LIMITATIONS.md#scope-of-control), items 4 and 58.

## Troubleshooting

When working with run approval, you might encounter the following issues.

### `Failed to schedule build. Reload the page and try again.`

This issue occurs when you select **Direct Build (needs approval)** on an approval-required job
without parameters. Batch Control refused the run.
To resolve it, select **Request Run** and submit a run request.

### `Approval required: job '<job>' only runs through an approved batch-control run request.`

This issue occurs when a script, the CLI or another user-started path tries to build an
approval-required job.
To resolve it, submit a run request at the URL the message names (`<job URL>batch-control/`).

### `Not scheduled: job '<job>' requires an approved batch-control run request, and a build token does not substitute for one.`

This issue occurs when a build token triggers an approval-required job.
To resolve it, submit a run request instead, or clear **Require approval to run** if the job does not
need approval.

### `Replay is not available for job '<job>'`

This issue occurs when you replay a build of an approval-required Pipeline. A replay would run
changed code without approval.
To resolve it, submit a run request. To change the Pipeline, change the job's definition.

### `You may not request runs of this job`

This issue occurs when you lack `BatchControl/Request` or `Job/Read` on the job.
To resolve it, ask an administrator for `BatchControl/Request`, or ask a user who has it to request
the run.

### `No approvers are configured.`

This issue occurs when the global **Approvers** list is empty, or when every listed approver is
excluded for this job (by **Job-level approvers (optional restriction)** or because you cannot
approve your own request).
To resolve it, ask an administrator to add approvers.

### `The requester does not have Build permission on this job.`

This notice on a request page is informational. A request needs only `BatchControl/Request` and
`Job/Read`. The notice can lag a permission change by up to five minutes.

### `The job '<job>' is disabled; enable it first, then approve.`

This issue occurs when you approve a request of a disabled job.
To resolve it, enable the job, then approve. You can still reject the request.

### `The stored parameter values of request <id> do not match the values shown`

This issue occurs when the stored values cannot be shown exactly as the build would receive them.
To resolve it, reject the request and ask the requester to submit the run again.

### `The job '<job>' no longer defines [<names>]`

This issue occurs when the job's parameters changed after the request was submitted. The message
also reads `now also defines [<names>]` when a parameter was added.
To resolve it, reject the request and ask the requester to submit the run again.

### `The request was not submitted: it is larger than the limit of <size> for a run request.`

This issue occurs when the uploaded files exceed the request size limit (100 MB by default).
To resolve it, use smaller files, or ask an administrator to raise
`io.jenkins.plugins.batchcontrol.maxRequestBodyBytes`.

### The request shows `(queued run cancelled: it will not start)`

This issue occurs when someone cancelled the approved run's queue item, or disabled the job while
the run was queued.
To resolve it, enable the job if needed, then submit a run request again. The old request expires by
itself.

### A request expired with `Expired: approved but not started within <n> minutes.`

This issue occurs when the approved run could not be submitted in time, for example because Jenkins
was down longer than the timeout.
To resolve it, submit a run request again.

## Related topics

- [Getting started](getting-started.md)
- [Concepts](concepts.md)
- [Approver sets](approver-sets.md)
- [Job activation](job-activation.md)
- [Global settings](global-settings.md)
- [Change control](change-control.md)
- [Incidents](incidents.md)
- [Audit history](audit-history.md)
- [Permissions reference](reference/permissions.md)
- [Known limitations](../LIMITATIONS.md)
