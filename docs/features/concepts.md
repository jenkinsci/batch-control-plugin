# Concepts

> **Who uses it:** administrators, approvers, requesters, auditors

Batch Control adds two independent controls to Jenkins for teams that use it to run production batch
jobs: **run control**, which puts an approval in front of every manual run, and **change control**,
which replaces standing change permissions with short, approved permission windows. Both write to an
audit history that lives outside the builds. This page explains the model behind them; the task
pages explain how to use each part.

## The two controls

| | Run control | Change control |
|---|---|---|
| Question it answers | Who may start this job now, with which parameters, and who agreed? | Who may create, configure or delete this item, for how long, and who agreed? |
| How it controls | Refuses unapproved submissions at queue entry, and queues the approved run itself | Adds a Jenkins permission for a limited time through a Batch Control authorization strategy |
| Global switch | **Enable run control** | **Enable change control** |
| Per-item setting | The job's **Batch Control** section (**Require approval to run** and the trigger settings) | None; a window names one job or folder |
| Requests | Run requests, activation and hold requests | Permission window requests (grant requests) |
| Needs a Batch Control authorization strategy | No | Yes |

The two switches are separate. With only run control on, change control refuses nothing and no job
page offers **Request Change Permission**; with only change control on, run control refuses nothing and
no job page shows a run-control notice or a **Request Run** entry (SPEC item 1). The **Run Requests**
and **Activations** tabs of the Batch Control page are shown whichever switch is on; only the **Grants**
tab needs change control.

### Run control

When run control is on and a job has **Require approval to run** selected, a person cannot start the
job directly. The build button, the `build` and `buildWithParameters` REST endpoints, the CLI `build`
command and Pipeline Replay are refused at queue entry. Instead, the person submits a run request with
the parameter values and a reason. A designated approver reviews exactly those values and approves or
rejects. On approval, Batch Control queues the build with the stored values, once. See
[Run approval](run-approval.md).

Run control also decides whether a job may run *unattended*, that is, from any cause that is not a
person acting now: a timer, an upstream job, an SCM trigger, a script or an automatic retry. A job
created while run control is on does not run unattended until an approver activates it. See
[Job activation](job-activation.md).

### Change control

When change control is on, a user who does not hold a standing permission to change an item asks for
a permission window instead: one job or folder, one or more of `CREATE`, `CONFIGURE` and `DELETE`, a
duration and a reason. Once approved, the window adds the matching Jenkins permission to the user's
own account until it expires. The user works with the normal Jenkins screens, under their own name.
See [Change control](change-control.md).

Change control works through the authorization strategy, because Jenkins offers no way to intercept a
configuration save. A window confers its permission only while change control is on **and** one of the
two Batch Control authorization strategies is installed. See
[Authorization strategies](authorization-strategies.md).

### Recording

Recording does not depend on which control is on. While at least one switch is on, Batch Control
records every build's result, every item creation, configuration change, deletion, rename and move,
every request and decision, and every failure that opens an incident (decision D-13). The records live
in `$JENKINS_HOME/batch-control/`, separately from the builds, so they survive build rotation. They are
append-only; only the retention cleanup deletes them. See [Audit history](audit-history.md) and
[Change records](change-records.md).

## Activation of the controls

Installing the plugin changes nothing. Both switches start off (SPEC item 1, decision D-12), and with
both off:

- every build, configuration change and deletion behaves exactly as before the plugin was installed;
- no job page shows a Batch Control notice, a **Request Run** entry or a relabelled build link;
- no permission window confers anything, so every permission decision is the installed strategy's own;
- Batch Control writes no records, except the `ACTIVATED` records described in the note below.

> [!NOTE]
> Job activation bookkeeping runs whatever the switches, so a few `ACTIVATED` change records are
> written even with both switches off: one for each job that exists when the plugin is first
> installed ("Activated by upgrade", user `(upgrade)`), and one for each job created while run
> control is off ("Activated at creation", user `(uncontrolled)`). Whether these records belong to
> the "no records while both switches are off" rule (decision D-13) is an open decision, and this
> may change. See [Job activation](job-activation.md).

On the configuration form, a switch change takes effect when the configuration is saved. If the save
fails, nothing changes: neither the switch, nor its record, nor any side effect (SPEC item 1). Every switch change writes a
`CONFIG_TOGGLE` change record with the user, the time and the previous and resulting value.

Turning a switch on has these immediate effects:

| Switch turned on | Effect |
|---|---|
| **Enable run control** | Jobs with **Require approval to run** refuse direct manual runs. Jobs created from now on start locked and not activated. Jobs that existed when the plugin was first installed, and jobs created while run control was off, keep running on their schedules. |
| **Enable change control** | Standing `Job/Delete` no longer deletes a job without an active `DELETE` window (administrators excepted). Permission windows can be requested and approved. The **Grants** tab appears. |
| Either, when both were off | Recording starts. The configuration snapshot of every item is refreshed, so the first recorded change of an item compares against its configuration at that moment (decision D-76). |

Turning **Enable change control** off revokes every open permission window at that moment, with one
`GRANT_REVOKE` record per window naming the user who turned it off (SPEC item 1, decisions D-42 and
D-63). The windows do not come back when the switch is turned on again. Read
[item 34 of the limitations](../LIMITATIONS.md#before-you-switch-either-control-on) and
[item 29](../LIMITATIONS.md#records-and-screens) before you rely on this.

> [!NOTE]
> Turning a control off never interrupts a running build. Blocking happens only at queue entry
> (decision D-27).

## Lifecycle of a run request

A run request asks for one run of one job with fixed parameter values. Its states:

| State | Shown as | Meaning |
|---|---|---|
| `PENDING` | **Pending** | Waiting for a decision by one of its designated approvers. |
| `APPROVED` | **Approved, waiting to run** | Approved; Batch Control has submitted the run and the build has not started yet. |
| `EXECUTED` | **Executed** | The approved build started. The request links to it. |
| `REJECTED` | **Rejected** | A designated approver rejected it with a comment. The requester sees the comment, who rejected it and when. |
| `CANCELLED` | **Cancelled** | The requester, or a `BatchControl/Manage` holder, withdrew it while it was pending. |
| `EXPIRED` | **Expired** | Nobody decided within **Pending request timeout (hours)**, or the approved run was not queued within **Approved-but-not-run timeout (minutes)**. |
| `INVALIDATED` | **Invalidated** | The job was renamed, moved or deleted (or a folder above it was deleted) while the request was pending or approved. |

The transitions:

```text
PENDING  -> APPROVED -> EXECUTED
PENDING  -> REJECTED | CANCELLED | EXPIRED
APPROVED -> EXPIRED
PENDING | APPROVED -> INVALIDATED
```

Rules that follow from this model:

- **Every state after `PENDING` is final.** A rejected, cancelled, expired or invalidated request
  cannot be reopened. To try again, submit another request.
- **Parameters are fixed at submission.** No path changes them after approval. To run with other
  values, submit another request (SPEC item 5).
- **An approval is consumed once.** The approved run enters the queue exactly once. A Retry, Rebuild,
  Replay or re-queue of that build is refused and recorded as `MARKER_REUSE_BLOCKED` or
  `TRIGGER_BLOCKED` (decisions D-23 and D-30).
- **Transitions are atomic.** Of two approvals sent at the same moment, exactly one succeeds, and the
  build is queued once. The expiry is checked again just before the run is queued (decision D-20).
- **Pending and approved requests survive a restart.** A request that was approved but not yet queued
  when Jenkins stopped is queued after the restart, once (SPEC item 4).

Activation, hold and permission window requests go through the same pending, approved, rejected,
cancelled and expired states. An activation or hold request also ends as `INVALIDATED`, for example
when its job no longer exists or another request for the same job was approved. See [Run approval](run-approval.md) and [Approver sets](approver-sets.md).

## Lifecycle of a permission window

A permission window has two parts: the request and, once it is approved, the window itself (the
grant).

```text
Request: PENDING -> APPROVED (the window opens) | REJECTED | CANCELLED | EXPIRED
Window:  ACTIVE  -> EXPIRED (its end time passes) | REVOKED
```

- The window opens when the request is approved. From that moment the requester holds the
  permission on the one item it names.
- Expiry is a clock comparison at each permission check, not a timer. The first check after the end
  time is refused, also when the end time passed while Jenkins was stopped (decision D-08).
- A window is revoked when a `BatchControl/Manage` holder revokes it, when change control is turned
  off, or when its item is deleted. Each revocation writes a `GRANT_REVOKE` record.
- A window follows its item when an administrator renames or moves it, and never allows a rename
  itself (decisions D-71a and D-71c).

The length of a window is chosen from **Grant duration options (minutes, comma-separated)** or entered
as a custom duration, up to **Maximum grant duration (minutes)**. See
[Global settings](global-settings.md) and [Change control](change-control.md).

## Activation of a job

Activation answers a different question than a run request: may this job run *unattended* at all?

- While run control is on, a timer, upstream, SCM or other unattended start passes only if the job is
  activated and its own **Block cron (timer) triggers** or **Block upstream triggers** does not block
  that cause.
- A job created while run control is on starts **not activated** and locked: **Require approval to
  run**, **Block cron (timer) triggers** and **Block upstream triggers** selected, and **Allowed
  upstream jobs** empty (decisions D-31 and D-34).
- Jobs that existed when the plugin was first installed are recorded as activated, once, so
  installing never stops a schedule. A job created while run control is off is activated at creation
  (decision D-45).
- Activation is changed only by an approved `ACTIVATE` or `HOLD` request, never by editing the job.
  Clearing the job's switches does not activate it.
- An approved run request does not need activation: a person's approved run starts on a job that is
  not activated, and leaves it not activated.

See [Job activation](job-activation.md).

## Roles

Batch Control uses five permissions. A role is a set of them that you assign to people; the plugin
does not define roles itself. See [Permissions](reference/permissions.md) for each permission.

| Role | Does | Typical permissions |
|---|---|---|
| Requester | Submits run requests, activation and hold requests, and permission window requests. | `Overall/Read`, `Job/Read`, `BatchControl/Request`, `BatchControl/RequestGrant` |
| Approver | Decides the requests that name them as a designated approver. | `Overall/Read`, `Job/Read`, `BatchControl/Approve`, often `BatchControl/ViewHistory` |
| Auditor | Reads the history, the dashboard, the incidents and the CSV exports. | `Overall/Read`, `BatchControl/ViewHistory` |
| Batch Control manager | Edits the Batch Control configuration, revokes windows, cancels pending requests. | `Overall/Read`, `BatchControl/Manage` |
| Administrator | Everything. Installs the authorization strategy and configures notification channels and record export targets. | `Overall/Administer` |

An approver needs two things at once: their user ID on the **Approvers** list of the global
configuration (and on the job's own approver list, if the job has one), and `BatchControl/Approve`
when they decide (SPEC item 3). Only the approvers the requester designated on a request may decide it; another
listed approver or an administrator outside that set cannot (decisions D-29 and D-37).

## What is stopped and what is not

> [!WARNING]
> Administrators are recorded, not stopped. `Overall/Administer` implies every Batch Control
> permission, so an administrator can turn either control off, clear a job's settings, change the
> authorization strategy or, while **Allow administrators to approve their own requests** is
> selected, approve their own request. Batch Control records each of these actions. Preventing them
> is out of scope (SPEC section 1, [item 1 of the limitations](../LIMITATIONS.md#scope-of-control)).

The gates still apply to administrators where they act like anyone else:

- On a job that requires approval, an administrator's direct build, REST build or Replay is refused.
  An administrator also runs such a job through a run request.
- A job that is not activated does not run unattended, whoever configured its trigger.
- An administrator who is not a designated approver of a request cannot decide it.

What run control stops, while it is on:

- a person's direct build of a job that requires approval, through the UI, REST, the CLI or Replay;
- a re-use of an approved run: Retry, Rebuild, Replay or re-queue of the approved build;
- an unattended start of a job that is not activated, or that its own trigger settings block.

What run control does not stop:

- a build that is already running (decision D-27);
- unattended starts of an activated job whose trigger settings allow them;
- a person's build of a job that does not require approval.

What change control stops while it is on, whatever authorization strategy is installed:

- deleting a job without an active `DELETE` window, even for a user who holds `Job/Delete`
  (administrators excepted);
- a non-administrator moving an item without `Job/Delete` on it and `Job/Create` at the destination.

What change control also stops once a Batch Control strategy is installed:

- renaming any item on the strength of a window;
- a user whose `Job/Configure` comes only from a window adding permanent authorization entries; the
  change is reverted and recorded as `GRANT_VIOLATION`.

What change control does not stop:

- a change made by a user who holds the standing permission. Change control adds permissions; it never
  takes them away. The administrative monitor **Batch Control: standing change permissions bypass
  change control** lists such users (with the limits in
  [item 12](../LIMITATIONS.md#the-authorization-strategy));
- a change made on disk outside Jenkins, which is not recorded either
  ([item 5](../LIMITATIONS.md#scope-of-control));
- a change to a Pipeline script kept in source control (SPEC section 1).

## Related topics

- [Getting started](getting-started.md)
- [Global settings](global-settings.md)
- [Authorization strategies](authorization-strategies.md)
- [Permissions](reference/permissions.md)
- [Run approval](run-approval.md)
- [Job activation](job-activation.md)
- [Change control](change-control.md)
- [Audit history](audit-history.md)
- [Known limitations](../LIMITATIONS.md)
