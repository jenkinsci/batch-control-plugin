# Job activation

> **Who uses it:** administrators, requesters, approvers, auditors
> **Turned on by:** **Manage Jenkins** > **Batch Control** > **Switches** > **Enable run control**

Activation decides whether a job may run unattended. A job created while run control is on does
not start from its timer, an upstream job or any other trigger until an approver approves an
activation request (`ACTIVATE`). Taking a job out of service is a hold request (`HOLD`), approved
the same way.

- Requesters ask for a job to be put into service or put on hold, with a reason and approvers.
- Approvers decide on the **Activations** screen.
- Auditors see every activation and hold as an `ACTIVATED` or `HELD` record.

Creating a job and putting it into service are two separate, recorded acts. Editing the job's
configuration never activates it.

## How it works

### What activation controls

Activation governs unattended runs only. Unattended means every cause that is not a person acting
now: timer, upstream, SCM, webhook and other trigger causes, runs submitted by scripts or plugin
code without a person, and automatic retries such as naginator's.

While run control is on, an unattended run starts only if both are true:

- the job is activated, and
- the job's own switch for that trigger lets it through (**Block cron (timer) triggers**,
  **Block upstream triggers** with **Allowed upstream jobs**).

Activation never overrides those switches, and clearing the switches never activates the job. This
applies to every job whatever **Require approval to run** says, and to every user, administrators
included.

Activation does not concern runs started by a person. Those follow
[Run approval](run-approval.md): an approved run request of a job that is not activated still runs.

With **Enable run control** cleared, activation has no effect: unattended runs pass as they do
without the plugin. The state is kept and applies again once run control is turned on.

### Which jobs start activated

| Job | State |
|---|---|
| A job or computed folder (multibranch project, organization folder) present when this version of the plugin was first installed | Activated, by `(upgrade)` |
| A job created while run control is off | Activated, by `(uncontrolled)` |
| A job created while run control is on | **Not activated**, and locked: **Require approval to run**, **Block cron (timer) triggers** and **Block upstream triggers** selected, **Allowed upstream jobs** empty |

Turning run control on therefore never stops an existing schedule. Plain folders have no
activation.

> [!NOTE]
> Values supplied when a job is created under run control (a `config.xml` body, CLI `create-job`,
> Job DSL or a copied job) do not survive the lock, except the job-level approver list, which is
> kept. This is the current behaviour; the decision is open (P-13, P-14) and it may change.

### Activation and hold requests

| Request status | Meaning |
|---|---|
| **Pending** | Waiting for one of the designated approvers. The job's state does not change yet. |
| **Approved** | Approved; the job is activated (`ACTIVATE`) or on hold (`HOLD`). Listed under **Active** while it is the request in effect. |
| **Rejected** | Rejected with a comment. The job's state does not change. |
| **Cancelled** | Withdrawn by the requester, or by a `BatchControl/Manage` holder, while pending. |
| **Expired** | Not decided within the pending timeout. |
| **Invalidated** | The job was renamed, moved or deleted, or another request for the same job was approved first. |

Approving a request invalidates the other pending requests for the same job with the reason
"Superseded by the approval of activation request `<id>`". The approved request that a later
decision replaced is listed as **Approved (superseded)**.

An `ACTIVATE` request is refused for a job that is already activated, and a `HOLD` request for a job
that is not activated.

### Renames, moves and deletes

- **Rename or move**: the activation follows the job. Pending activation and hold requests for it
  are invalidated.
- **Move by a user without `Overall/Administer` while run control and change control are both on**:
  the job is put on hold and locked like a job created under run control. The `HELD` record starts
  "Put on hold by a move".
- **Delete**: the activation is removed. A job created later under the same name starts not
  activated.

### Folders and generated jobs

A computed folder (a multibranch project or organization folder) carries the activation of the jobs
it generates. The outermost computed folder above a job carries it: the branch jobs of a
multibranch project inside an organization folder follow the organization folder. Make the
activation or hold request on that folder. A request on an inner computed folder is refused and
names the folder to use.

A matrix configuration or Maven module follows its parent job and has no activation of its own.

## Prerequisites

- To request: `BatchControl/Request` and `Job/Read` on the job.
- To decide: `BatchControl/Approve`, a place on the global **Approvers** list, and being designated
  on the request. See [Approver sets](approver-sets.md).
- **Enable run control** selected, for activation to have an effect.

## Use job activation

### As a requester

#### Request activation of a job

1. Open the job. The notice reads "Batch Control: this job is not activated." (or "is on hold.").
1. In the notice, select **Request activation**.
1. Under **Request Activation: ACTIVATE (put into service)**, enter a **Reason**.
1. In **Approvers**, select one or more approvers.
1. Select **Submit Request**.

The job page lists the request as "Pending ACTIVATE (put into service) request `<id>` by `<you>`".
The job stays not activated until an approver approves the request.

#### Request a hold

1. Open the job. The notice reads "Batch Control: this job is activated."
1. In the notice, select **request a hold**.
1. Under **Request a Hold: HOLD (take out of service)**, enter a **Reason**.
1. In **Approvers**, select one or more approvers.
1. Select **Submit Request**.

The job keeps running unattended until an approver approves the hold. To stop it at once, use
Jenkins' **Disable Project**, or ask an administrator to clear **Enable run control**.

#### Change the approvers or cancel a request

1. Open **Batch Control**, then select the **Activations** tab.
1. Select the request ID.
1. To change the approvers, select them in **Change Approvers**, then select **Change Approvers**.
1. To withdraw the request, select **Cancel Request**, then **Withdraw request**.

### As an approver

#### Decide an activation request

1. Open **Batch Control**, then select the **Activations** tab.
1. Under **Pending Requests**, find a request marked **Awaiting your decision** and select its ID.
1. To approve, optionally enter a **Comment (optional)**, then select **Approve Activation** or
   **Approve Hold**.
1. To reject, enter a **Rejection comment (required)**, then select **Reject**.

An approval changes the job's state at once and writes an `ACTIVATED` or `HELD` record. A rejection
leaves the state as it was.

### Verify the state of a job

Open the job page. The Batch Control notice shows one of:

| Notice | Meaning |
|---|---|
| **Batch Control: this job is activated.** | Timer and upstream triggers may start it, as far as its own trigger settings allow. |
| **Batch Control: this job is not activated.** | Timer and upstream triggers do not start it until an activation request is approved. |
| **Batch Control: this job is on hold.** | As not activated; an approved hold took it out of service. |

The notice is shown while run control is on, to users with `Job/Read` on the job. The
**Activation** page linked from it shows the **State** row and who activated the job
(**Activated by**) or put it on hold (**Put on hold by**).

## What is recorded

- `ACTIVATED`: an approved `ACTIVATE` request. The detail reads "Activated by approval of activation
  request `<id>` (ACTIVATE, requested by `<user>`)", with ", self-approved" when it applies. Jobs
  activated at install or at creation with run control off get one record each, beginning
  "Activated by upgrade" or "Activated at creation".
- `HELD`: an approved `HOLD` request, or a move as described in
  [Renames, moves and deletes](#renames-moves-and-deletes).
- `TRIGGER_BLOCKED`: an unattended run refused because the job is not activated. The detail names
  the cause and `switch=activation`. Repeats within an hour are merged into one record.
- Notifications: request created, approvers changed, approved, rejected, expiring, expired,
  cancelled and invalidated. See [Mail notifications](mail-notifications.md).

The records are in the change history; see [Change records](change-records.md) and
[Audit history](audit-history.md).

## Configuration as Code

Activation has no Configuration as Code setting. A job created or updated through Configuration as
Code or Job DSL while run control is on is not activated by it; activate it with a request. The
approvers and pending timeout are the global settings described in
[Approver sets](approver-sets.md) and [Run approval](run-approval.md#settings).

## Limitations

### Generated jobs need an activation request

Jobs created by a seed job, Job DSL or a script while run control is on start not activated and
locked. Each one needs an approved activation request before its timer runs. See
[Known limitations](../LIMITATIONS.md#automation-and-generated-jobs), item 13.

### A hold is not immediate

A hold takes effect only when approved. For an immediate stop, use **Disable Project** or the
run-control switch. See [Known limitations](../LIMITATIONS.md#activation-and-other-plugins-buttons),
item 39.

### Other plugins' buttons show a generic failure

A refused run from another plugin's button shows only that plugin's own message. The job page's
notice says why. See [Known limitations](../LIMITATIONS.md#activation-and-other-plugins-buttons),
item 40.

### A Pipeline `build` step to a refused job fails the caller

When a job called from a Pipeline `build` step is refused, the calling build ends as `FAILURE`, even
with `wait: false`. See [Known limitations](../LIMITATIONS.md#scope-of-control), item 4.

## Troubleshooting

When working with job activation, you might encounter the following issues.

### A timer or upstream job does not start the job, and no build appears

This issue occurs when the job is not activated, or when its **Block cron (timer) triggers** or
**Block upstream triggers** is selected. The change history has a `TRIGGER_BLOCKED` record whose
detail names the blocking switch (`activation`, `blockTimer` or `blockUpstream`).
To resolve it, request activation, or clear the named switch.

### `Job '<job>' is already activated.`

This issue occurs when you request `ACTIVATE` for an activated job.
To resolve it, nothing is needed. To take the job out of service, request a hold.

### `Job '<job>' is not activated, so it cannot be put on hold.`

This issue occurs when you request `HOLD` for a job that is not activated.
To resolve it, nothing is needed: unattended triggers already do not start it.

### `'<job>' does not carry an activation of its own; request it on '<folder>'.`

This issue occurs when you request activation of a job generated by a computed folder, or of a
computed folder inside another computed folder.
To resolve it, make the request on the folder the message names.

### `A reason is required to create an activation request.`

This issue occurs when you submit the form without a reason.
To resolve it, enter a reason.

### `The activation marker of '<job>' cannot be written in its directory`

This issue occurs when Jenkins cannot write to the job's directory at approval time. The request
stays pending.
To resolve it, fix the directory's permissions or disk space, then approve again.

### The **Request activation** link is missing

This issue occurs when you lack `BatchControl/Request` or `Job/Read` on the job.
To resolve it, ask an administrator for the permission, or ask a user who has it to make the request.

## Related topics

- [Run approval](run-approval.md)
- [Approver sets](approver-sets.md)
- [Concepts](concepts.md)
- [Change control](change-control.md)
- [Change records](change-records.md)
- [Permissions reference](reference/permissions.md)
- [Known limitations](../LIMITATIONS.md)
