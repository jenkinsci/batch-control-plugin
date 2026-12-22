# Getting started

> **Who uses it:** administrators trying Batch Control for the first time

In this tutorial you install Batch Control, turn on run control, and follow one manual run of a job from
the request to the audit record. You act as three people: an administrator, a requester who asks for
the run, and an approver who decides. At the end you have:

- the Batch Control authorization strategy installed, with permissions for the three accounts;
- run control turned on, with one approver;
- a job that refuses direct manual runs;
- one approved run of that job, visible on the build page and in the Batch Control history.

The tutorial takes about 20 minutes. Use a test Jenkins, not production: turning on run control changes
how every job created afterwards starts ([Concepts](concepts.md#activation-of-a-job)).

## Before you begin

You need:

- Jenkins 2.568.3 or newer, on Java 21 or 25.
- The [Matrix Authorization Strategy](https://plugins.jenkins.io/matrix-auth/) plugin, version 3.3 or
  newer.
- A security realm with three accounts. This tutorial uses these user IDs:
  - `admin`, an administrator;
  - `requester`, who asks for the run;
  - `approver-1`, who approves it.
- A way to sign in as each account in turn, for example a second browser or a private window.

## Step 1: Install the plugin

1. Sign in as `admin`.
1. Go to **Manage Jenkins** > **Plugins** > **Available plugins**.
1. Search for **Batch Control**, select it, then select **Install**.
1. Restart Jenkins if the installation page asks for it.

Batch Control is installed. Nothing in Jenkins behaves differently yet: both of its switches are off
until you turn them on (SPEC item 1).

## Step 2: Select the Batch Control authorization strategy

Run control works with any strategy on which you can assign permissions. This tutorial installs the
Batch Control variant of the matrix strategy, so that you can turn on change control later without
changing strategies. If your Jenkins already uses matrix-auth or role-strategy, keep it for this
tutorial and add the permissions below to it; [Authorization strategies](authorization-strategies.md#convert-the-installed-strategy)
explains how to convert it later, keeping every entry.

1. Go to **Manage Jenkins** > **Security**.
1. Under **Authorization**, select **Batch Control: Project-based Matrix Authorization Strategy**.
1. Add the three accounts to the matrix with these permissions:

   | Account | Permissions |
   |---|---|
   | `admin` | `Overall/Administer` |
   | `requester` | `Overall/Read`, `View/Read`, `Job/Read`, and **Request** in the **Batch Control** group |
   | `approver-1` | `Overall/Read`, `View/Read`, `Job/Read`, and **Approve** and **ViewHistory** in the **Batch Control** group |

1. Select **Save**.

The requester does not get `Job/Build`. On a job that requires approval, `BatchControl/Request` is what
lets a person ask for a run ([Permissions](reference/permissions.md#batchcontrolrequest)).

## Step 3: Turn on run control

1. Go to **Manage Jenkins** > **System**, and scroll to the **Batch Control** section.
1. Under **Approval**, in **Approvers**, enter `approver-1`.
1. Under **Switches**, select **Enable run control**.
1. Select **Save**.

Run control is on. The save is refused if **Approvers** is empty or names an account Jenkins does not
know; see [Troubleshooting](#troubleshooting).

Jobs that existed before you installed the plugin keep running on their schedules. Jobs you create from
now on start locked, as the next step shows.

## Step 4: Create a job that requires approval

1. Select **New Item**.
1. Enter `daily-settlement` as the item name, select **Freestyle project**, then select **OK**.
1. On the configuration page, select **This project is parameterized**, then **Add Parameter** >
   **String Parameter**, and enter `BUSINESS_DATE` as its name.
1. Find the **Batch Control** section. **Require approval to run**, **Block cron (timer) triggers** and
   **Block upstream triggers** are already selected, because the job was created while run control is
   on (decisions D-31 and D-34). Leave them as they are.
1. Select **Save**.

The job page shows the notice **Batch Control: manual runs of this job need an approved run request.**
It also shows **Batch Control: this job is not activated.** and a notice that unattended triggers of
this job are blocked. Activation matters only for unattended
starts, such as a timer; an approved manual run does not need it ([Job activation](job-activation.md)).

### Verify the job refuses a direct run

1. On the job page, look at the sidebar. The build entry reads **Direct Build (needs approval)**, and
   an entry **Request Run** is present.
1. Select **Direct Build (needs approval)**, enter any value for **BUSINESS_DATE**, then select
   **Build**.

The build does not start. Jenkins shows the job's **Request Run** form instead, with the value you
entered filled in (decision D-60). Leave the form without submitting it. Even an administrator's direct
build of this job is refused ([Concepts](concepts.md#what-is-stopped-and-what-is-not)).

## Step 5: Request a run as the requester

1. Sign in as `requester`.
1. Go to the `daily-settlement` job and select **Request Run**.
1. In **Reason**, enter why the run is needed, for example `Settle 2026-12-21 after the late file`.
1. Under **Approvers**, check that **approver-1** is selected. With only one eligible approver, it is
   selected for you.
1. Under **Parameters**, enter `2026-12-21` in **BUSINESS_DATE**.
1. Select **Submit Request**.

The request page opens. Its status is **Pending**, and it shows the reason, the parameter values and
the designated approver. Because `requester` does not hold `Job/Build`, the page also says **The
requester does not have Build permission on this job.** This is expected: it tells the approver that
approving also authorises a run the requester could not start.

![The Request Run form with a reason, one approver and the job's parameters](../images/request-run.png)

## Step 6: Approve the request as the approver

1. Sign in as `approver-1`.
1. Go to **Batch Control** (`/batch-control/` on your Jenkins URL), then select the **Run Requests**
   tab. Its badge counts the requests awaiting your decision.
1. Select the request for `daily-settlement`.
1. Check the **Reason** and **Parameters**. These values, and only these, are what the build receives.
1. Under **Decision**, optionally enter a comment, then select **Approve**.

The request is approved, and Batch Control queues the build with the stored parameter values. The
status changes to **Approved, waiting to run** and then, once the build starts, to **Executed**.

![A pending run request with its parameters and the Approve and Reject buttons](../images/approval.png)

To reject instead, enter a comment and select **Reject**. The comment is required for a rejection, and
the requester sees it with your name and the time.

## Step 7: See the build and its record

1. On the request page, follow the link to the job, and open build **#1**.
1. Check the build's cause. It reads **Approved batch run request** followed by the request ID,
   **requested by requester**, **approved by approver-1**.
1. Go to **Batch Control** and select the **History** tab.

The **Runs** list shows the build of `daily-settlement`, with the cause **Approved request**, the user
`requester`, the parameter `BUSINESS_DATE` and the request ID, which links back to the request. The
run record is written when the build finishes. It stays in the history after the build itself is
deleted, until the retention period ends ([Audit history](audit-history.md)).

You have completed one approved run. The approval is used up: any attempt to run build #1 again with
the same approval, for example with the Rebuild plugin, is refused and recorded. To run the job again,
the requester submits another request.

## Troubleshooting

When following this tutorial, you might encounter the following issues.

### `Approvers: at least one approver is required while run control or change control is on.`

This issue occurs when you select **Enable run control** with an empty **Approvers** list.

To resolve it, enter `approver-1` in **Approvers** and save again.

### `Approvers: 'approver-1' is not a known Jenkins user. Enter existing user ids, one per line. Nothing was saved.`

This issue occurs when the account does not exist yet, or its ID is spelled differently in your
security realm.

To resolve it, create the account or correct the ID. See [Global settings](global-settings.md#troubleshooting).

### The job page has no Request Run entry

This issue occurs when the signed-in user lacks `BatchControl/Request` or `Job/Read` on the job, when
**Require approval to run** is clear, or when run control is off.

To resolve it, check the matrix from step 2, the job's **Batch Control** section and the switch from
step 3.

### `No approvers are configured. Ask an administrator to add approvers in the Batch Control global configuration.`

This issue occurs when no listed approver is eligible for this request, for example when the only
listed approver is the requester.

To resolve it, list another approver in the [global settings](global-settings.md).

### The approver does not see the request

This issue occurs when `approver-1` was not designated on the request, or lacks
`BatchControl/Approve`. Only designated approvers decide a request.

To resolve it, sign in as `requester`, open the request and use **Change Approvers** to designate
`approver-1`, or fix the approver's permissions.

### The History tab is missing

This issue occurs when the signed-in user lacks `BatchControl/ViewHistory`.

To resolve it, give the user **ViewHistory** in the **Batch Control** group.

## Next steps

- Read [Concepts](concepts.md) for the model behind what you did.
- Let several approvers share requests: [Approver sets](approver-sets.md).
- Put scheduled jobs into service: [Job activation](job-activation.md).
- Turn on change control for configuration changes: [Change control](change-control.md).
- Send notifications to approvers: [Mail notifications](mail-notifications.md) and
  [Chat and webhook notifications](chat-and-webhook-notifications.md).
- Manage the same setup as code: [Configuration as Code](configuration-as-code.md).

## Related topics

- [Concepts](concepts.md)
- [Global settings](global-settings.md)
- [Authorization strategies](authorization-strategies.md)
- [Permissions](reference/permissions.md)
- [Run approval](run-approval.md)
- [Audit history](audit-history.md)
