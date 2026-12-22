# Permissions

> **Who uses it:** administrators

Batch Control defines five permissions and checks a few of Jenkins' own. This page lists each one:
its name as Jenkins shows it, what it allows, who typically needs it and what implies it. For the
roles that combine them, see [Concepts](../concepts.md#roles).

## How the permissions appear

The five permissions form the group **Batch Control** in the permission matrix of matrix-auth and in
the permission lists of role-strategy. In Configuration as Code and scripts, each is named
`BatchControl/<Name>`, for example `BatchControl/Request`. That name stays the same whatever the group's
display title (decision D-41).

Jenkins' own job permissions appear in the matrix under the group **Job** and are written `Job/<Name>`
in Configuration as Code, for example `Job/Read`. Jenkins' API calls them `Item` permissions.

Assign the permissions with an authorization strategy that draws a permission matrix or roles, such as
matrix-auth or role-strategy. They cannot be assigned on **Logged-in users can do anything**. Change
control also needs a Batch Control strategy variant; see
[Authorization strategies](../authorization-strategies.md).

## Summary

| Permission | Scope | Implied by | Typical holder |
|---|---|---|---|
| `BatchControl/Request` | Global, folder or job | `BatchControl/Manage` | Requesters |
| `BatchControl/Approve` | Global | `BatchControl/Manage` | Approvers |
| `BatchControl/RequestGrant` | Global | `BatchControl/Manage` | Requesters who change jobs under change control |
| `BatchControl/ViewHistory` | Global | `BatchControl/Manage` | Auditors, approvers |
| `BatchControl/Manage` | Global | `Overall/Administer` | Batch Control managers |

`Overall/Administer` implies `BatchControl/Manage`, which implies the other four, so administrators pass
every Batch Control permission check. Implication grants the permission, not a place in the approval
flow: to decide a request, a user must still be on the **Approvers** list and designated on that
request, whatever they hold.

A user who holds none of the five permissions does not see the **Batch Control** page at all:
`/batch-control/` and every URL below it answer 404. A user who holds at least one but not the one a
screen needs gets 403 from that screen, and each tab on the Batch Control page is shown only to users
who may open it (SPEC item 2).

## BatchControl/Request

**Shown in the matrix as:** **Request** in the **Batch Control** group.
**Description in Jenkins:** "Create run requests for approval-protected jobs."

Allows, on a job where the holder also has `Job/Read`:

- submitting a run request for a job that requires approval, from **Request Run**, from the job
  notice's **Open the run request form** link, or from a refused build;
- submitting an activation or hold request for the job;
- viewing their own requests, and cancelling them or changing their designated approvers while they
  are pending;
- requesting a rerun from an incident, together with `BatchControl/ViewHistory`
  ([Incidents](../incidents.md)).

`Job/Build` is not needed to request a run (decision D-38a). The request page and the approver
notification say when the requester lacks `Job/Build` on the job, so the approver knows that approving
also authorises a run the requester could not start.

`BatchControl/Request` is the only Batch Control permission that can be assigned on a folder or a job as
well as globally (decisions D-38a and D-38b). It is checked on the job for every job-specific use. A
user who holds it only on some jobs or folders reaches the Batch Control page and its **Run Requests**
tab once they have requests of their own, the **Activations** tab whenever they reach the Batch Control
page, and sees there only the requests they may see.

**Who needs it:** the people who ask for runs. On a job that requires approval, assign
`BatchControl/Request` instead of `Job/Build`: while run control is on, `Job/Build` confers nothing by
itself on such a job.

## BatchControl/Approve

**Shown in the matrix as:** **Approve** in the **Batch Control** group.
**Description in Jenkins:** "Approve or reject run requests and grant requests."

Allows a user to approve or reject a run request, an activation or hold request, or a permission window
request, when all of these hold (SPEC item 3, decisions D-29 and D-37):

- the user's ID is on the **Approvers** list of the [global settings](../global-settings.md), and on the
  job's own approver list if the job has one;
- the requester designated the user on that request;
- the user holds `BatchControl/Approve` at the moment of the decision. A user who loses it cannot decide
  requests that still name them.

The approver does not need any permission on the job. An approved run request is submitted even when the
approver holds only `Job/Discover` on the job, or nothing (SPEC item 5). `BatchControl/Approve` also
opens the **Run Requests** and **Activations** tabs, and the **Grants** tab while change control is on.

Holding `BatchControl/Approve` does not show a user requests on which they are not designated
([item 22 of the limitations](../../LIMITATIONS.md#visibility-and-permissions)).

**Who needs it:** the people on the **Approvers** list. Approvers usually also get
`BatchControl/ViewHistory`, and not `BatchControl/Request`.

## BatchControl/RequestGrant

**Shown in the matrix as:** **RequestGrant** in the **Batch Control** group.
**Description in Jenkins:** "Request temporary change permissions (JIT grants)."

Allows, while change control is on:

- requesting a permission window on a job or folder, from the **Grants** tab or from **Request Change
  Permission** on the item's page;
- opening the **Grants** tab;
- the item name suggestions of the window request form, which offer only jobs and folders the holder
  may read.

See [Change control](../change-control.md).

**Who needs it:** users who change jobs or folders but do not hold the standing `Job/Configure`,
`Job/Create` or `Job/Delete` permission.

## BatchControl/ViewHistory

**Shown in the matrix as:** **ViewHistory** in the **Batch Control** group.
**Description in Jenkins:** "View batch control history, dashboards and CSV exports."

Allows:

- opening the **Changes**, **Dashboard**, **Incidents** and **History** tabs and downloading their CSV
  exports;
- acknowledging, resolving and commenting on incidents (SPEC item 11);
- with `BatchControl/Request` and `Job/Read` on the job, requesting a rerun from an incident.

Without it, every history screen and CSV export is refused (SPEC item 12).

> [!WARNING]
> `BatchControl/ViewHistory` shows every request and run of the instance, with job names, parameter
> values, reasons and decision comments, without any `Job/Read` check
> ([item 19](../../LIMITATIONS.md#visibility-and-permissions)). It also lets its holder close incidents
> ([item 20](../../LIMITATIONS.md#visibility-and-permissions)).

**Who needs it:** auditors and approvers.

## BatchControl/Manage

**Shown in the matrix as:** **Manage** in the **Batch Control** group.
**Description in Jenkins:** "Manage the Batch Control global configuration and revoke grants. Implied by
Overall/Administer."

Allows:

- opening and saving the Batch Control configuration, on **Batch Control configuration**
  (`/batch-control-configuration/`) and in the Batch Control section of **Manage Jenkins** > **System**
  ([Global settings](../global-settings.md));
- revoking an active permission window;
- cancelling any pending run, activation, hold or permission window request, not only their own
  (SPEC item 7).

It does not allow changing chat and webhook channels, record export targets or the authorization
strategy; those need `Overall/Administer`.

**Who needs it:** the people who run Batch Control day to day without being Jenkins administrators.

## Jenkins permissions that Batch Control checks

| Permission | What Batch Control does with it |
|---|---|
| `Overall/Read` | Needed for every Batch Control page, as for any Jenkins page. |
| `Overall/Administer` | Implies every Batch Control permission. Only its holders change chat and webhook channels ([Chat and webhook notifications](../chat-and-webhook-notifications.md)) and record export targets ([Record export](../record-export.md)), install or revert a Batch Control strategy, and mark an item as reviewed from the administrative monitor. While **Allow administrators to approve their own requests** is selected, they may designate themselves and approve their own requests. They are not stopped by the delete veto or the move rules of change control. |
| `Job/Read` | Needed on the job, with `BatchControl/Request`, to request a run, an activation or a hold. It also decides who sees a job's run requests ([item 21](../../LIMITATIONS.md#visibility-and-permissions)). A run shown on a Batch Control screen links to its build only for users with `Job/Read` on the job (SPEC item 6). |
| `Job/Build` | Not needed to request a run. While run control is on, it starts no direct build of a job that requires approval; on other jobs, and while run control is off, it keeps its Jenkins meaning. The request page says when the requester lacks it ([item 49](../../LIMITATIONS.md#visibility-and-permissions)). |
| `Job/Discover` | Enough for an approver: an approved run is submitted whatever the approver holds on the job. |
| `Job/Configure` | What a `CONFIGURE` window adds on its item. While change control is on, a user who lacks it on a job and holds `BatchControl/RequestGrant` globally sees **Request Change Permission** on the job. The entry is not shown on a sub-item of a job, such as a multi-configuration project's configuration; the window is requested on the parent job. Standing holders are listed by the **Batch Control: standing change permissions bypass change control** monitor. A user who holds it natively, not through a window, and holds `BatchControl/Request` can mark a job as reviewed on the job's Batch Control page. |
| `Job/Create` | What a `CREATE` window adds directly inside one regular folder. Needed at the destination of a move while change control is on. |
| `Job/Delete` | What a `DELETE` window adds on one job. While change control is on, deleting a job needs an active `DELETE` window even for a user who holds `Job/Delete` (administrators excepted). Needed on the item to move it. |
| `Job/Move` | From the Folders plugin. While change control is on, a move by a non-administrator also needs `Job/Delete` on the item and `Job/Create` at the destination ([item 44](../../LIMITATIONS.md#moving-items)). |

A `CONFIGURE` window also answers the permissions Jenkins derives from `Job/Configure`, such as reading
the job's `config.xml` ([item 33](../../LIMITATIONS.md#before-you-switch-either-control-on)).

## Assign the permissions

With a project-based matrix (matrix-auth's or the Batch Control variant), you can give a requester
`BatchControl/Request` on one folder only.

To give a requester the permissions to request runs of one folder's jobs:

1. Go to **Manage Jenkins** > **Security**, and give the requester `Overall/Read` in the global
   matrix.
1. Go to the folder and select **Configure**.
1. In the folder's authorization property, give the requester `Job/Read` and **Request** in the
   **Batch Control** group.
1. Select **Save**.

The requester can request runs of the approval-required jobs in that folder. Assign the global
permissions (`BatchControl/Approve`, `BatchControl/RequestGrant`, `BatchControl/ViewHistory`,
`BatchControl/Manage`) in the global matrix or a global role.

## Configuration as Code

The permissions in a matrix entry, from the reference configuration of the end-to-end suite
(`e2e/casc/jenkins.yaml`):

```yaml
jenkins:
  authorizationStrategy:
    batchControlProjectMatrix:
      entries:
        - user:
            name: approver-1
            permissions:
              - Overall/Read
              - Job/Read
              - View/Read
              - BatchControl/Approve
              - BatchControl/ViewHistory
        - user:
            name: auditor
            permissions:
              - Overall/Read
              - View/Read
              - BatchControl/ViewHistory
```

See [Authorization strategies](../authorization-strategies.md) and [CasC reference](casc.md).

## Related topics

- [Concepts](../concepts.md)
- [Authorization strategies](../authorization-strategies.md)
- [Global settings](../global-settings.md)
- [Run approval](../run-approval.md)
- [Change control](../change-control.md)
- [Known limitations: visibility and permissions](../../LIMITATIONS.md#visibility-and-permissions)
