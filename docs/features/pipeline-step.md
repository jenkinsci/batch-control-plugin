# Pipeline properties step

> **Who uses it:** Pipeline authors, administrators, auditors
> **Turned on by:** the Batch Control job property takes effect only while **Manage Jenkins** > **System** > **Batch Control** > **Switches** > **Enable run control** is selected.

A Pipeline can set its own Batch Control job settings with the `properties` step and the
`batchControl` symbol:

```groovy
properties([batchControl(approvalRequired: true, blockTimer: false, blockUpstream: true, jobApprovers: ['a2'], allowedUpstreamJobs: ['up'])])
```

The step does what saving the same values on the job's configure page does. The job holds exactly
one Batch Control property, the step's, and its settings are in force from the job's next start.

- A Pipeline author keeps the job's approval and trigger settings in the `Jenkinsfile`, next to the
  rest of the job's properties.
- An administrator knows that the step cannot leave a job with two conflicting copies of the
  settings, and reads its change in the change records.
- An auditor finds each change the step made as a `CONFIGURE` record with a diff.

> **Available since:** 1768.v78c88e6691fc. Earlier releases added a second copy of the property
> instead of replacing it (issue #205); see [Upgrading from an earlier release](#upgrading-from-an-earlier-release).

## How it works

### What the step sets

The `batchControl` symbol stands for the Batch Control job property, the **Batch Control** section
of a job's configure page. Its parameters are the property's fields:

| Parameter | Configure-page label | Type | Default | Description |
|---|---|---|---|---|
| `approvalRequired` | **Require approval to run** | Boolean | none | Required. A person's Build needs an approved run request. |
| `blockTimer` | **Block cron (timer) triggers** | Boolean | `false` | Optional. Refuses runs started by the job's cron trigger. |
| `blockUpstream` | **Block upstream triggers** | Boolean | `false` | Optional. Refuses runs started by an upstream job. |
| `allowedUpstreamJobs` | **Allowed upstream jobs** | List of job full names | empty | Optional. Upstream jobs exempt from `blockUpstream`. |
| `jobApprovers` | **Job-level approvers (optional restriction)** | List of user ids | empty | Optional. Narrows the global **Approvers** list for this job's run requests; it never widens it. |

What each setting does is described in [Run approval](run-approval.md). The settings have no effect
while run control is off.

The `properties` step comes from the Pipeline: Multibranch plugin and replaces every job property
it manages with the list it is given. The rules that follow are those of that step together with
Batch Control.

### The step is a configure-page save

When the step runs, Jenkins saves the job. Batch Control treats that save like a save of the
configure page with the same values (issue #205; tests T-06-119, T-06-121, T-06-122):

- **One property.** The job ends with exactly one Batch Control property, in memory and in its
  `config.xml`. A job created while run control is on already carries a property, the creation lock
  of [Job activation](job-activation.md); the step's copy replaces it rather than being added next to
  it. On every save of a job, Batch Control keeps only the newest copy, the one the configure page
  shows.
- **In force from the next start.** The build that runs the step started under the old settings.
  The step's settings apply from the job's next start: a person's Build, an upstream trigger, a
  timer, and the approver check of a run request decided afterwards (test T-06-120). An approver who
  is not on the step's `jobApprovers` cannot approve a request that was still pending when the step
  ran, and cannot be designated on a later one.
- **Activation is not affected.** Clearing the switches of the creation lock in the step does not
  activate a job, exactly as clearing them on the configure page does not. A job that is not
  activated still refuses timer and upstream runs, writes no `ACTIVATED` record and gets no
  activation request (tests T-06a-116, T-06a-117).
- **Removing it.** A later run of the step without `batchControl`, for example `properties([])`,
  removes the property. Nothing puts the creation lock back, and activation is unchanged (test
  T-06a-118).

### What is recorded

While run control or change control is on, the step's save writes one `CONFIGURE` change record for
the job (test T-06-123):

- **User.** The identity the build runs as, not the person who started the build. Without a queue
  item authenticator that is `SYSTEM`. With one, such as the Authorize Project plugin, it is the
  identity the authenticator gave the build (test T-06-124).
- **Grant.** Empty: the change shows **no grant** on the **Change Records** screen.
- **Diff.** The values the old property had removed, and the step's values added.

A run of the step that changes nothing writes no record, like any unchanged save
([Change records](change-records.md#when-a-save-writes-no-configure-record)).

## Prerequisites

- The Pipeline: Multibranch plugin, which provides the `properties` step.
- A Pipeline job whose script you can change, through its configure page or its `Jenkinsfile` in
  source control.
- Run control on, for the settings to take effect ([Global settings](global-settings.md)).
- Every user id in `jobApprovers` also on the global **Approvers** list; the job list only narrows
  it ([Approver sets](approver-sets.md)).

## Use the step

### As a Pipeline author

#### Set the Batch Control settings of a job

To set the Batch Control settings of a job from its Pipeline:

1. Add a `properties` step with `batchControl` at the top of the script:

   ```groovy
   properties([batchControl(approvalRequired: true, blockTimer: false, blockUpstream: true, jobApprovers: ['a2'], allowedUpstreamJobs: ['up'])])
   ```

   If the script already has a `properties` step, add `batchControl(...)` to its list. A second
   `properties` step replaces what the first one set.
1. Run the job once. If it requires approval, run it through an approved run request.

The settings are in force from the job's next start. To check them, open the job's **Configure**
page: the **Batch Control** section shows the step's values.

#### Clear the creation lock of a job

A job created while run control is on starts with all three switches selected. To clear them from
the Pipeline:

1. Set the three switches to `false`:

   ```groovy
   properties([batchControl(approvalRequired: false, blockTimer: false, blockUpstream: false)])
   ```

1. Run the job once through an approved run request; with the lock still in force, its plain
   Build needs an approval.

From the next start, a person's Build runs without a request. Timer and upstream runs stay refused
until the job is activated; see [Job activation](job-activation.md).

#### Remove the Batch Control settings of a job

To remove the property:

1. Remove `batchControl(...)` from the `properties` list, for example:

   ```groovy
   properties([])
   ```

1. Run the job once.

The job holds no Batch Control property. Its activation state does not change.

### As an auditor

#### Find the changes made by the step

To find the changes made by the step:

1. Go to **Batch Control** > **Changes**.
1. Look for `CONFIGURE` records of the job by `SYSTEM`, or by the identity your queue item
   authenticator gives the job's builds, with **no grant**.
1. Select **Diff** to see the settings before and after.

## Upgrading from an earlier release

Before 1768.v78c88e6691fc, the step added its copy of the property next to the one a job already
had. The configure page showed the step's copy, while the older copy stayed in force until the job's
next build.

On the first start of 1768.v78c88e6691fc or later, Batch Control keeps only the newest copy of each
job that holds more than one: the one its configure page showed (test T-06-125). For each such job:

- The controller log has one INFO line from
  `io.jenkins.plugins.batchcontrol.listener.NewestJobPropertyListener`:

  ```text
  The job '<job-name>' held <n> Batch Control properties; the newest one, the one its configure page shows, is now its only one (issue #205)
  ```

- While run control or change control is on, the job has one `CONFIGURE` record by `SYSTEM`, whose
  diff shows the settings that were dropped.

A job with one copy is not rewritten and gets no record (test T-06-126).

> [!IMPORTANT]
> Keeping the newest copy can relax a job whose older copy was stricter than the one its configure
> page showed. For example, a job still locked as created, whose step had cleared
> `approvalRequired`, no longer needs a run request for a person's Build. After upgrading, look for
> `CONFIGURE` records by `SYSTEM` on **Change Records**
> ([Limitations](../LIMITATIONS.md#automation-and-generated-jobs) item 94).

## Limitations

### The step's save is not change-controlled

The step's `CONFIGURE` record carries no permission window, and change control does not stop the
save of a build that runs as `SYSTEM`. Builds that run as `SYSTEM` are a known gap of change
control; see [Authorization strategies](authorization-strategies.md) and
[Limitations](../LIMITATIONS.md#system-builds-and-the-global-matrix-upgrade).

### Settings apply from the next start only

The build that runs the step is already running under the old settings. A change that tightens the
job does not stop that build.

### Upgrading keeps the newest copy, not the strictest

See [Upgrading from an earlier release](#upgrading-from-an-earlier-release) and
[Limitations](../LIMITATIONS.md#automation-and-generated-jobs) item 94.

## Troubleshooting

When using the step, you might encounter the following issues.

### The configure page shows the step's values, but the old ones still apply

This issue occurs on releases earlier than 1768.v78c88e6691fc, where the step added a second copy.
To resolve it, upgrade, and read
[Upgrading from an earlier release](#upgrading-from-an-earlier-release) first.

### The job still refuses timer and upstream runs after the step cleared the switches

This issue occurs when the job is not activated. The step never activates a job.
To resolve it, request activation of the job ([Job activation](job-activation.md)).

### An approver on `jobApprovers` is refused

This issue occurs when the user id is not on the global **Approvers** list, which `jobApprovers` can
only narrow.
To resolve it, ask an administrator to add the user to **Approvers**
([Approver sets](approver-sets.md)).

## Related topics

- [Run approval](run-approval.md)
- [Job activation](job-activation.md)
- [Approver sets](approver-sets.md)
- [Change records](change-records.md)
- [Configuration as Code](configuration-as-code.md)
