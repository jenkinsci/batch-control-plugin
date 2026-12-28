# Approver sets

> **Who uses it:** administrators (set up), requesters, approvers
> **Turned on by:** **Manage Jenkins** > **Batch Control** > **Approval** > **Approvers**

Every Batch Control request names its own set of approvers. The requester picks one or more people
from the configured approver list, and any one of them may decide. Nobody outside the set can
decide the request, and a requester cannot approve their own request unless an administrator
exception is turned on.

- Administrators keep the global **Approvers** list and, per job, an optional narrower list.
- Requesters choose the approvers of each request and can change them until a decision.
- Approvers see and decide the requests they are designated on.

The same rules apply to run requests ([Run approval](run-approval.md)), activation and hold
requests ([Job activation](job-activation.md)) and permission window requests
([Change control](change-control.md)). The job-level list applies to run, activation and hold
requests only.

## How it works

### Who can be designated

When a requester submits a request, each designated approver must be:

- on the global **Approvers** list,
- on the job's **Job-level approvers (optional restriction)** list, if that list is not empty, and
- someone other than the requester, unless the requester is an administrator and
  **Allow administrators to approve their own requests** is selected.

At least one approver must be designated. The **Approvers** checkboxes on a request form offer only
the people who pass these checks. If exactly one person passes, that person is preselected.

User IDs are compared with the user ID strategy of the Jenkins security realm, so on a
case-insensitive realm `Approver-1` and `approver-1` are the same user.

### Who can decide

A decision is accepted only from a user who, at the moment of the decision:

- is in the request's designated set,
- holds `BatchControl/Approve`,
- is still on the global **Approvers** list,
- is still on the job's **Job-level approvers (optional restriction)** list, if it is not empty, and
- is not the requester, unless the self-approval exception applies.

Holding `BatchControl/Approve` or `Overall/Administer` without being designated is not enough: an
administrator outside the set cannot approve or reject the request.

### One decision closes the request

Any one member of the set decides for all of them. The first approval or rejection closes the
request, and later attempts by other members are refused. The request records who decided in
**Decided by**. Batch Control has no sequential steps and no rule that requires more than one
approval.

### Self-approval

The two-person rule means a requester cannot designate themselves or decide their own request. The
one exception is **Allow administrators to approve their own requests**: while it is selected (the
default), a user with `Overall/Administer` may designate and approve themselves. Such a decision is
marked **Self-approved: Yes** on the request page and `selfApproved` in `requests.csv`. With the
option cleared, administrators are bound by the two-person rule too.

### Changing the set

While a request is pending, its requester can replace the designated set. The replacement set passes the
same designation checks. Each change is recorded with the previous set, the replacement set, who changed it
and when. Approvers removed from the set can no longer decide. There is no delegation or deputy:
when an approver is absent, the requester changes the set.

## Prerequisites

- To set the global list: `BatchControl/Manage` or `Overall/Administer`.
- To set the job-level list: `Job/Configure` on the job. With change control on, a user who does
  not hold `Job/Configure` permanently gets it through a permission window; see
  [Change control](change-control.md).
- Every approver needs `BatchControl/Approve` and an existing Jenkins user account.

## Set up approver sets

To set up the approver list:

1. Go to **Manage Jenkins** > **Batch Control**.
1. In **Approval** > **Approvers**, enter the user IDs, one per line.
1. Optional. Clear **Allow administrators to approve their own requests**.
1. Select **Save**.

To narrow the list for one job:

1. Open the job and select **Configure**.
1. In the **Batch Control** section, enter the user IDs in
   **Job-level approvers (optional restriction)**, one per line.
1. Select **Save**.

Only people who are also on the global list can be designated for that job.

### Verify the setup

Open a job's **Request Run** form as a requester. The **Approvers** checkboxes list the global
approvers, narrowed by the job-level list, without your own user ID.

## Use approver sets

### As a requester

#### Choose approvers

1. On the request form, in **Approvers**, select one or more approvers.
1. Select **Submit Request**.

Choose more than one approver when you want the request decided by whoever is available first.

#### Change the approvers of a pending request

1. Open the request page.
1. In **Change Approvers**, select the approvers you want and clear the others.
1. Select **Change Approvers**.

The **Approver Changes** table on the request page lists the change.

### As an approver

#### Find the requests waiting for you

1. Open **Batch Control**, then select the **Run Requests**, **Activations** or **Grants** tab.
1. Look under **Pending Requests**. On the **Activations** tab, requests you are designated on are
   marked **Awaiting your decision**.

You see a request if you are designated on it, if you requested it, or if you hold
`BatchControl/Manage`. A run request is also visible to anyone with `Job/Read` on its job; activation,
hold and permission window requests are not. `BatchControl/Approve` alone does not make a request
visible.

> [!NOTE]
> This visibility is the current behaviour; the decision is open (P-09, see
> [Known limitations](../LIMITATIONS.md#visibility-and-permissions), items 21-24) and it may change.

#### Decide a request

Open the request page and approve or reject it. See
[Approve a run request](run-approval.md#approve-a-run-request) and
[Decide an activation request](job-activation.md#decide-an-activation-request).

## Settings

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Approvers** (global) | `approvers` | Empty | Required while **Enable run control** or **Enable change control** is selected. User IDs that may be designated, one per line, at most 100. Each must be a known Jenkins user; unknown IDs are refused and nothing is saved. |
| **Allow administrators to approve their own requests** (global) | `allowAdminSelfApproval` | Selected (`true`) | Optional. Lets a user with `Overall/Administer` designate and approve themselves. Each such decision is marked self-approved. |
| **Job-level approvers (optional restriction)** (job) | `jobApprovers` | Empty | Optional. Narrows the global list for this job. Empty means the global list applies. |

## What is recorded

- **Designated set**: the **Approvers** row of each request, and the `approver` column of
  `requests.csv` (the set joined by `;`).
- **Decision**: **Decided by**, **Decided**, the comment, and **Self-approved** when it applies.
  `requests.csv` holds `decidedBy` and `selfApproved`.
- **Approver changes**: the **Approver Changes** table on the request page.
- **Notifications**: the designated approvers are notified of a request and of a change of
  approvers. See [Mail notifications](mail-notifications.md).
- **Configuration**: a change to the global list or the job-level list is a configuration change.
  See [Change records](change-records.md).

## Configuration as Code

This slice is from the tested end-to-end fixture:

```yaml
unclassified:
  batchControl:
    approvers:
      - approver-1
      - approver-2
      - approver-disc
      - admin
    allowAdminSelfApproval: true
```

See [Configuration as Code reference](reference/casc.md).

## Limitations

### One account per person

Batch Control compares user IDs only. One person with two accounts can request with one and approve
with the other, and it is recorded as a normal approval. See
[Known limitations](../LIMITATIONS.md#visibility-and-permissions), item 25.

### Request details are visible to anyone who can read the job

Reasons and parameter values are visible to every `Job/Read` holder on the job. See
[Known limitations](../LIMITATIONS.md#visibility-and-permissions), items 21 and 22.

### API clients must send the json field to designate several approvers

A `multipart/form-data` post keeps only the last `approvers` value. Send the form's `json` field with
an `approvers` array, or post url-encoded. See
[Known limitations](../LIMITATIONS.md#visibility-and-permissions), item 56.

### No multi-step approval

A request needs one approval. Requiring several approvers, or approval in sequence, is not
available.

## Troubleshooting

When working with approver sets, you might encounter the following issues.

### `At least one approver must be designated.`

This issue occurs when you submit a request without selecting an approver.
To resolve it, select at least one approver.

### `User '<id>' is not on the configured approver list.`

This issue occurs when you designate a user who is not on the global **Approvers** list.
To resolve it, designate someone on the list, or ask an administrator to add the user.

### `User '<id>' is no longer on the configured approver list.`

This issue occurs when a designated approver decides after an administrator removed them from the
global **Approvers** list.
To resolve it, ask the requester to designate another approver with **Change Approvers**.

### `User '<id>' is not an allowed approver for this job.`

This issue occurs when the job's **Job-level approvers (optional restriction)** list does not include
the designated user.
To resolve it, designate someone on the job-level list.

### `User '<id>' is not an allowed approver for job '<job>'.`

This issue occurs when a designated approver decides after the job's
**Job-level approvers (optional restriction)** list changed to exclude them.
To resolve it, ask the requester to designate an approver on the job-level list.

### `You cannot designate yourself as an approver of your own request.`

This issue occurs when you designate yourself and are not an administrator, or the self-approval
option is cleared.
To resolve it, designate another approver.

### `Separation of duties: you may not decide your own request.`

This issue occurs when you try to decide a request you submitted.
To resolve it, ask another designated approver to decide it.

### `Only a designated approver may decide request <id>.`

This issue occurs when you are not in the request's designated set, even as an administrator.
To resolve it, ask the requester to add you with **Change Approvers**, or leave the decision to a
designated approver.

### `Approvers: at least one approver is required while run control or change control is on.`

This issue occurs when you save the global settings with an empty list and a switch on.
To resolve it, enter at least one user ID.

### `Approvers: '<id>' is not a known Jenkins user`

This issue occurs when a user ID in the global list does not exist in the security realm.
To resolve it, correct the ID. Nothing was saved.

## Related topics

- [Run approval](run-approval.md)
- [Job activation](job-activation.md)
- [Change control](change-control.md)
- [Global settings](global-settings.md)
- [Permissions reference](reference/permissions.md)
- [Known limitations](../LIMITATIONS.md)
