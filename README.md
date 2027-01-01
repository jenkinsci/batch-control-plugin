Korean translation: [README.ko.md](README.ko.md)

# Batch Control

Run approval, time-boxed change permissions and an audit history kept apart from
builds, for Jenkins instances that are operated as a **batch execution manager**
rather than as a CI server.

It is for teams whose nightly and periodic production workload runs on Jenkins,
where starting a job by hand or changing what it does is an operational change.
Installing the plugin changes nothing by itself: both controls are off until an
administrator turns them on.

**Documentation:** [Getting started](docs/features/getting-started.md) ·
[Concepts](docs/features/concepts.md) · [All features](docs/features/README.md) ·
[Permissions](docs/features/reference/permissions.md) ·
[Known limitations](docs/LIMITATIONS.md)

## See it in action

**Requester's view:** a manual build of a protected job is refused, the same
values go out as a run request with a reason, and once approver-1 approves it
the build runs once with those values.

![Animated recording of the requester's view, signed in as requester, under a step bar reading Press Build, Refused, Send request, Approved, runs once. On the build form of batch » daily-settlement the requester enters BUSINESS_DATE 2026-10-08, SCOPE ALL and DRY_RUN unchecked, and presses Build. The build is not started: the Request Run form opens with a framed notice saying so and the same values filled in. The requester types a reason and submits with approver-1 checked. After approver-1 approves with a comment, the request shows Executed with run #3, whose console names the approved request and settles business date 2026-10-08, scope ALL, dry run false.](docs/images/flow-requester.gif)

**Approver's view:** a pending run request shows its reason and parameters as
submitted; the approver adds a comment and approves, and the build appears on
the Run Dashboard with the cause *Approved request*.

![Animated recording of the approver's view, signed in as approver-1, under a step bar reading Request arrives, Check the values, Approve, Runs once, logged. Run Requests lists one pending request, for batch/daily-settlement from requester. Its page shows the reason, Vendor file came late, and the parameters BUSINESS_DATE 2026-10-08, SCOPE ALL and DRY_RUN false, each framed, with the Decision area right below them. The approver types the comment Vendor confirmed, go ahead, and presses Approve; the status becomes Approved, waiting to run, decided by approver-1. The Dashboard then lists batch/daily-settlement #3, Success, with the cause Approved request, the user requester and the same three parameter values.](docs/images/flow-approver.gif)

Both were recorded against the Docker Compose demo; try it yourself with the
demo in [`demo/`](demo/README.md).

## Key features

- **[Run approval](docs/features/run-approval.md).** A person's manual run of a protected job (Build Now, REST,
  CLI, Replay) is refused at queue entry and becomes a run request. Only the
  designated approvers may decide it; the first decision closes it, and nobody
  approves their own request (administrators may, unless the settings say
  otherwise; see [Approver sets](docs/features/approver-sets.md)). The approved build gets
  exactly the parameters the approver saw, once.
- **[Activation](docs/features/job-activation.md).** A job created while run control is on starts with
  **Require approval to run**, **Block cron (timer) triggers** and
  **Block upstream triggers** checked. It does not run on a timer, upstream
  trigger, SCM trigger or webhook until an approver activates it, and timer and
  upstream triggers also need those switches cleared. An approved hold request
  takes an activated job out of service again. Existing jobs keep their
  schedules.
- **[Permission windows](docs/features/change-control.md).** A user without standing rights requests `CREATE`,
  `CONFIGURE` or `DELETE` on one job or folder for a limited time; the window
  closes by itself. While change control is on, deleting a job needs an
  approved `DELETE` window even from a user whose standing permissions allow it
  (administrators excepted).
- **[Audit history](docs/features/audit-history.md) independent of builds.** Runs, requests, decisions,
  configuration changes from every path (UI, REST, CLI, Job DSL) with diffs, and
  failures are kept under
  `$JENKINS_HOME/batch-control/`, with history screens, a
  [run dashboard](docs/features/dashboard.md), [change records](docs/features/change-records.md)
  and [CSV exports](docs/features/csv-and-monthly-summaries.md) but no edit or delete
  before retention expiry.
- **[Incidents](docs/features/incidents.md).** Failed and unstable runs open an incident (the default;
  aborted runs can be added in the settings) with the last 100 console lines,
  to acknowledge, resolve and rerun through a request.
- **[Chat and webhook notifications](docs/features/chat-and-webhook-notifications.md).** Approvers hear about requests in Slack,
  Microsoft Teams (Workflows), Google Chat or any receiver of a JSON webhook,
  optionally signed with HMAC-SHA256. The message links to the request, and the decision is still made in
  Jenkins. Off until a Jenkins administrator adds a channel.
- **[Record export](docs/features/record-export.md).** A continuous, lossless copy of every record, written by
  Jenkins into fixed `bc_*` tables in a PostgreSQL, MySQL or MariaDB database
  or posted as signed JSON to a webhook receiver, for audits and retention beyond Jenkins. Off until
  a Jenkins administrator adds a target.
- **Fits your security setup.** Works through Batch Control variants of Matrix
  Authorization Strategy and Role-based Authorization Strategy
  ([Authorization strategies](docs/features/authorization-strategies.md));
  [e-mail notifications](docs/features/mail-notifications.md) (off by default);
  configurable with [Configuration as Code](docs/features/configuration-as-code.md) and,
  per Pipeline job, with the [`properties` step](docs/features/pipeline-step.md); read
  endpoints for [scripts and dashboards](docs/features/rest-api.md).

## Screenshots

The frames drawn on each screenshot mark where to look.

### 1. Set it up (administrator)

**Administrator:** turns on run control, change control or both, and lists the
approvers.

![Batch Control section of Manage Jenkins → System, its settings in five groups: Switches, Approval, Permission windows, Incidents and retention, and Notifications and strategy. Under Switches, one frame surrounds the Enable run control and Enable change control checkboxes, both checked; under Approval, another surrounds the Approvers list, which holds approver-1, approver-2 and admin. The other settings follow, down to Send e-mail notifications and Chat and webhook notifications with its Add channel button.](docs/images/global-config.png)

### 2. Run a protected job (run control)

**Requester:** chooses **Request Run** on a job that requires approval, gives a
reason and picks the approvers.

![Request Run form of the job batch » daily-settlement, with Request Run selected in the job's sidebar. A frame surrounds the Reason field, filled in, and the Approvers checkboxes, where approver-1 is checked and approver-2 and admin are not. The job's three build parameters and the Submit Request button follow.](docs/images/request-run.png)

**Approver:** reads the reason and the parameters, then chooses **Approve** or
**Reject**.

![Pending run request titled Run request: batch/daily-settlement, as its approver sees it: status Pending, the requester, the approver, the request ID, the reason and the three parameter values. Under Decision, one comment box and, framed together, the Approve and Reject buttons side by side. The job's two recent runs follow below.](docs/images/approval.png)

**Anyone with the `BatchControl/ViewHistory` permission:** finds that request in
**History** and sees who asked, who decided and that it ran.

![Batch Control History page in its Requests view, listing eight run requests with their job, requester, approvers, who decided, status, and created and decided times. A frame surrounds the first row: batch/daily-settlement, requested by requester, decided by approver-1, Executed. Of the other seven, four are Executed, one is Pending, one Cancelled and one Rejected.](docs/images/history.png)

### 3. Change a job safely (change control)

**Requester:** requests a permission window, here `CONFIGURE` on one job for 60
minutes, and gives a reason.

![Request Change Permission form, prefilled for the job batch/nightly-load. One frame surrounds Actions, where Configure is checked and Create and Delete are not, and Duration, set to 60 minutes; another surrounds the Reason field, filled in. Two approvers are checked below, above the Request Grant button.](docs/images/permission-window.png)

**Approver:** reads the request, then chooses **Approve** or **Reject**. An
approved window closes by itself when the time is up.

![Pending permission window request titled Grant request: batch/nightly-load, as its approver sees it: Freestyle project batch/nightly-load, action CONFIGURE, 60 minutes, status Pending, the requester, the approvers and the reason, with a note that the window does not allow renaming and a warning about the account builds run as. Under Decision, one frame surrounds the Approve button and another the Reject button.](docs/images/permission-window-approval.png)

## Requirements

- **Jenkins 2.568.3 or newer** on **Java 21 or 25**.
- **Required plugins:** `cloudbees-folder`, `ionicons-api`, `caffeine-api`,
  `credentials` and `plain-credentials`, resolved for you on installation.
- **An authorization strategy that draws a permission matrix**, such as Matrix
  Authorization Strategy or Role-based Authorization Strategy; the Batch
  Control permissions cannot be assigned on "Logged-in users can do anything".

Batch Control loads without these plugins; if one is installed, it must be at
least this version:

| Optional plugin | Minimum version |
|---|---|
| `matrix-auth` | 3.3 |
| `role-strategy` | 927.v9cf5527c4085 |
| `configuration-as-code` | 2121.v86fe99d4b_b_a_b_ |
| `mailer` | 534.v1b_36f5864073 |
| `rebuild` | 338.va_0a_b_50e29397 |
| `file-parameters` | 433.va_0b_80359d54d |
| `postgresql-api` | 42.7.11-94.v50c5c1c8f3b_d |
| `mariadb-api` | 3.5.10-202.v20418813713a_ to load; 4.0.0 or later to use |

With an older version installed Batch Control does not load. **Plugins →
Available plugins** offers the upgrade; **Deploy Plugin** does not, so upgrade
first. `mariadb-api` is needed only for a MySQL / MariaDB record export target,
which connects only with version 4.0.0 or later (for example
`4.0.0-212.v0c55d89d2c44`); with an older one Batch Control loads, and the
target says "the MariaDB API plugin 4.0.0 or later is required".

## Installation

Install from **Manage Jenkins → Plugins → Available plugins** (search for
*Batch Control*), or upload a build under **Advanced settings → Deploy Plugin**.
Building needs Maven and JDK 21 or 25: `mvn clean package` produces
`target/batch-control.hpi`.

## Try it locally

The Docker Compose demo in `demo/` starts a throwaway Jenkins with Batch Control
installed, both controls on, three users and two protected jobs. From the
repository root, run `cd demo && docker compose up` (the first start builds the
image in a few minutes), then open <http://localhost:8080/>. It is for local
evaluation only: Jenkins listens on 127.0.0.1 and the passwords are fixed. The
logins and a walkthrough are in [`demo/README.md`](demo/README.md).

## Quick start

1. In **Manage Jenkins → System → Batch Control**, check **Enable run control**
   (and **Enable change control** for permission windows), list the approvers'
   user IDs under **Approvers**, and save. A `BatchControl/Manage` holder
   without `Overall/Administer` uses **Batch Control → Configuration** instead,
   which has the same fields.
2. For change control only, select the Batch Control strategy: the monitor on
   **Manage Jenkins** offers **Install the Batch Control variant**
   ([details](docs/USER-GUIDE.md#2-select-a-batch-control-authorization-strategy)).
3. Give requesters `BatchControl/Request` and approvers `BatchControl/Approve`,
   both with `Overall/Read` and `Item/Read`.
4. On a job, check **Require approval to run** (section **Batch Control**).
5. The requester chooses **Request Run** on the job, fills in the parameters, a
   reason and the approvers, and submits.
6. The approver opens **Batch Control** (in the **☰** menu) → **Run Requests**
   and chooses **Approve** or **Reject**. On approval the build is queued.

Jobs created while run control is on need an approved activation before they run
unattended ([Job activation](docs/features/job-activation.md)).
[Getting started](docs/features/getting-started.md) walks through the same steps with
screenshots, and [Global settings](docs/features/global-settings.md) explains every
field.

## Read before you turn it on

- [Administrators are recorded, not stopped](docs/USER-GUIDE.md#administrators-are-recorded-not-stopped):
  `Overall/Administer` implies every Batch Control permission.
- [Upstream jobs are entry points](docs/USER-GUIDE.md#upstream-jobs-are-entry-points):
  a job allowed to trigger a protected job runs it for whoever can start that
  job.
- [Plan for the new-job lock and activation](docs/USER-GUIDE.md#plan-for-the-new-job-lock-and-activation-before-enabling-run-control),
  especially if jobs are generated by scripts or Job DSL.
- [A Pipeline `properties` step is a configure-page save](docs/USER-GUIDE.md#4-configure-jobs):
  it replaces the job's Batch Control settings without a permission window.
- [Turning change control off cuts off work in progress](docs/USER-GUIDE.md#turning-change-control-off-cuts-off-work-in-progress):
  every open window is revoked at once.

## Permissions

| Permission | What it allows |
|---|---|
| `BatchControl/Request` | Create run, activation and hold requests (with `Item/Read` on the job; `Item/Build` is not required) |
| `BatchControl/Approve` | Approve or reject run, activation, hold and window requests |
| `BatchControl/RequestGrant` | Request temporary change permissions |
| `BatchControl/ViewHistory` | View the history screens, dashboards and CSV exports, for every job, and acknowledge or resolve incidents |
| `BatchControl/Manage` | Manage the global configuration and revoke windows (implied by `Overall/Administer`) |

[The full rules](docs/features/reference/permissions.md), including the core
permissions Batch Control checks.

## Documentation

Every feature has its own page under [`docs/features/`](docs/features/README.md). Start
with [Getting started](docs/features/getting-started.md) and
[Concepts](docs/features/concepts.md), then read by role:

| You are | Read |
|---|---|
| An administrator setting it up | [Getting started](docs/features/getting-started.md), [Global settings](docs/features/global-settings.md), [Authorization strategies](docs/features/authorization-strategies.md), [Configuration as Code](docs/features/configuration-as-code.md) |
| A requester who runs or changes jobs | [Run approval](docs/features/run-approval.md), [Change control and permission windows](docs/features/change-control.md) |
| An approver | [Run approval](docs/features/run-approval.md), [Approver sets](docs/features/approver-sets.md), [Job activation](docs/features/job-activation.md) |
| An auditor | [Audit history](docs/features/audit-history.md), [Change records](docs/features/change-records.md), [CSV exports and monthly summaries](docs/features/csv-and-monthly-summaries.md), [Record export](docs/features/record-export.md) |
| An operator who handles failures | [Incidents](docs/features/incidents.md), [Run dashboard](docs/features/dashboard.md) |

Reference: [Permissions](docs/features/reference/permissions.md),
[Configuration as Code keys](docs/features/reference/casc.md),
[Webhook payloads](docs/features/reference/webhook-payloads.md),
[REST API](docs/features/rest-api.md).

- [Known limitations](docs/LIMITATIONS.md): the complete list, worth reading
  before you turn either control on.
- [User guide](docs/USER-GUIDE.md): the earlier single-page guide, kept for
  its links.
- Issues and feature requests: <https://github.com/jenkinsci/batch-control-plugin/issues>.

## Contributing

Issues and pull requests are welcome; [`CONTRIBUTING.md`](CONTRIBUTING.md) is
the guide. `docs/SPEC.md` is the functional contract (if the code and the spec
disagree, the code is wrong); it, `docs/DECISIONS.md` and `docs/ARCHITECTURE.md`
are written largely in Korean, with the newer sections in English.

## Reporting security vulnerabilities

Please **do not** open a GitHub issue. Report privately in the Jenkins
[**SECURITY** project](https://issues.jenkins.io/secure/CreateIssueDetails!init.jspa?pid=10180&issuetype=10103)
under the `specific-plugin` component, naming the plugin in the summary, or mail
`jenkinsci-cert@googlegroups.com`. Full policy:
<https://www.jenkins.io/security/reporting/>.

## License

MIT. See [`LICENSE`](LICENSE).
