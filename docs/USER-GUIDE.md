# Batch Control user guide

This guide is the detailed reference for Batch Control. The
[README](../README.md) has the overview, requirements, installation and a quick
start; the complete list of known limitations is in
[`LIMITATIONS.md`](LIMITATIONS.md). To try the plugin on a throwaway local
Jenkins first, use the Docker Compose demo described in
[`demo/README.md`](../demo/README.md). Identifiers such as `D-37` (a design
decision) or "SPEC item 3" let the maintainer trace a statement; you do not need
them to use the plugin. They point into [`SPEC.md`](SPEC.md),
[`DECISIONS.md`](DECISIONS.md) and [`ARCHITECTURE.md`](ARCHITECTURE.md), which
are written largely in Korean, with the newer sections in English.

**Contents:** [Why](#why) · [The two controls](#the-two-controls) · [What run
control stops](#what-run-control-stops-and-what-it-does-not) ·
[Activation](#activation-putting-a-job-into-service) ·
[Configuration](#configuration) · [The screens](#the-screens) · [Notifications
and approver sets](#notifications-and-approver-sets) · [Chat and webhook
notifications](#chat-and-webhook-notifications) · [Record
export](#record-export) · [Limitations](#limitations) · [Compared with other
approaches](#compared-with-other-approaches) · [Roadmap](#roadmap)

## Why

Starting a production batch job (a Spring Batch job, a data load, a settlement
run, a reconciliation script) by hand outside its schedule, or changing what it
does, is an operational change: who started it, with which parameters, who
agreed to it, and why? Jenkins answers only in part. `Item/Build` lets a user
start any job at any moment, `Item/Configure` lets them change one permanently,
and the record lives in the build, so it disappears when the build is rotated
out. Batch Control adds the approval, the time limit and a record independent of
build retention. Installing it changes nothing: both controls are off until an
administrator turns them on, independently.

## The two controls

Recording does not depend on which control is on: if either one is, runs,
changes, decisions and failures are recorded.

### Run control

With run control on and "Require approval to run" set on a job, whoever wants to
run the job submits the parameters and a reason. A designated approver sees
exactly those parameters and approves, or rejects with a reason the requester
can read ([More than one approver](#more-than-one-approver)). On approval the
plugin queues the build with the stored parameters. No path edits parameters
after approval, and the approval is consumed by a single queue submission, so it
cannot be replayed, re-queued or rebuilt; the attempt is blocked and recorded.

Run control also decides whether a job may run *unattended*: a job created while
run control is on does not run on a timer, an upstream trigger, an SCM trigger
or a webhook until an approver has activated it
([Activation](#activation-putting-a-job-into-service)).

### Change control

A user who does *not* hold the standing permission to create, configure or
delete a job asks for a permission window instead: one item (a job, or a folder
of any kind), some combination of `CREATE`, `CONFIGURE` and `DELETE`, a duration
and a reason. The window grants nothing on any other item, not even on the jobs
and folders inside a folder it names; to change a job in a folder, request a
window for that job.

| Action | Applies to | Allows |
|---|---|---|
| `CONFIGURE` | any job or folder | The item's own configuration only. A folder's settings still affect the items inside it: implicitly loaded Pipeline libraries, for example, and the items a multibranch project or organization folder generates, which reconfiguring it can create or delete. |
| `CREATE` | a regular folder only (not a job, multibranch project or organization folder) | Creating items directly inside it, never inside a nested folder. |
| `DELETE` | a job only | Deleting it. |

- A request for `CREATE` or `DELETE` where it cannot apply is refused at
  submission. Every request shows the item's kind (Pipeline, Freestyle project,
  Folder, Multibranch Pipeline, Organization Folder, ...) next to its name, and
  approval is refused if the item is gone or its kind has changed.
- **A window follows its item, not its name.** When an administrator or a user
  with their own permissions renames or moves the item, the window follows it,
  as do the windows on the items inside a renamed or moved folder. Deleting the
  item ends the window, as do creating a new item at its name and starting
  Jenkins after the item vanished. So renaming, moving, swapping or re-creating
  items never makes a window reach an item nobody approved.
- **A window adds.** It adds its permissions to what the user already has, for
  as long as it lasts; it never takes anything away and imposes nothing on
  standing holders, whom the "standing change permissions" monitor points out.
- **Deleting is vetoed.** While change control is on, deleting a job needs an
  active `DELETE` window even from a user whose standing permissions allow it;
  only administrators are not vetoed. No window confers `Item/Delete` on a
  folder, multibranch project or organization folder (deleting one deletes
  everything inside it), so only an administrator can delete one of those.
- **Moving** an item between folders (the folders plugin's `Item/Move`, UI and
  REST) counts as deleting it here and creating it there: a user without
  `Overall/Administer` needs `Item/Delete` on the item and `Item/Create` at the
  destination, each standing or from an active window, and a `CREATE` window's
  name restriction is matched against the moved item's name. No window can
  authorise moving a folder of any kind; that needs an administrator or standing
  `Item/Delete` on it. While run control is also on, a job moved by a
  non-administrator arrives not activated and locked, recorded as `HELD`, like a
  new job ([Limitations](LIMITATIONS.md#moving-items)).
- **Renaming** a job or folder of any kind is never authorised by a window,
  because permissions matched by full name follow a rename. It needs an
  administrator, the user's own `Item/Configure` on the item, or their own
  `Item/Delete` on it plus `Item/Create` in its parent.
- A refused move or rename changes nothing, tells the user why and is recorded
  as a `GRANT_VIOLATION` (once per minute for the same attempt).

The holder works under their own account, with every usual Jenkins safeguard in
place. The approver decides *who* may change *what*, and *for how long*; the
change itself does not exist yet and is never shown to them, and what was
changed is answered afterwards by the change record and its diff. Expiry is a
clock comparison at each permission check: no timer, no revocation step, and the
window stays closed across a restart. A `BatchControl/Manage` holder can revoke
one early.

## What run control stops, and what it does not

Run control intercepts builds at queue entry and decides on the *cause* Jenkins
attached to the submission.

- **Refused:** "Build Now", the `build` and `buildWithParameters` REST
  endpoints, `jenkins-cli build`, Pipeline Replay, and a submission carrying a
  build token, which Jenkins attributes to no user at all.
- **Admitted:** an approved run request (once) and, **on an activated job
  only**, timer (cron) and upstream triggers, SCM triggers, webhooks,
  submissions from scripts and plugin code, and any other cause that is not a
  person acting now. An automatic retry (naginator and the like) counts as
  unattended even when the retried build was started by a person.

So what started a build decides, not how often the job has run: a person needs
an approved request every time, the hundredth run included, while automation
needs only the job's activation, decided once per job, and existing jobs are
activated (below). `Block cron (timer) triggers` and `Block upstream triggers`
(with a list of upstream jobs that may still trigger) make a single job
stricter; nothing narrows the SCM or other unattended paths on an activated job
beyond activation.

### Activation: putting a job into service

A job created while run control is on starts **not activated**: no unattended
cause (timer, upstream, SCM, webhook, script or plugin code, automatic retry)
starts it until an approver approves an `ACTIVATE` request. This holds for every
user including administrators. Clearing `Require approval to run`, `Block cron
(timer) triggers` or `Block upstream triggers`, or removing the job property,
does **not** activate a job, and no configuration write path (web form, REST
`config.xml`, CLI, script, JCasC) can: activation is stored by the plugin,
outside the job configuration.

- The job's page says whether it is activated, not activated or on hold, and
  offers a `BatchControl/Request` holder **Request activation** (on an activated
  job, **request a hold**). The request carries a reason and one or more
  designated approvers and is decided like a run request, on the **Activations**
  screen; approval writes an `ACTIVATED` record.
- An approved hold (`HOLD`) marks the job not activated and writes a `HELD`
  record. For an immediate stop, Jenkins' **Disable Project** and the global
  run-control switch remain available.
- An activation survives configuration edits, renames and moves, and is removed
  when the job is deleted.
- Existing schedules continue: every job and folder present when this version is
  first installed is recorded as activated once (`activatedBy = (upgrade)`); a
  job created while run control is **off** is activated at creation
  (`activatedBy = (uncontrolled)`); with run control off nothing is gated.
- Computed folders (multibranch projects, organization folders) carry activation
  for their children: one created while run control is on starts not activated,
  the `ACTIVATE`/`HOLD` request is made on the folder, and a child runs
  unattended only if its nearest computed-folder ancestor is activated. The
  child's page names that folder to viewers who may read it.

### Upstream jobs are entry points

A Pipeline `build` step submits the job it calls with one cause, an upstream
cause naming the calling build, and the gate judges that cause alone. On the
called job the run is therefore unattended whoever started the chain: a person's
Build Now on a job above is not told apart from that job's timer. The called job
must be activated, and `Block upstream triggers` and `Allowed upstream jobs` are
matched against the job directly above; what started the chain, and any job in
between, is not read.

So every job that may call a protected job is an entry point to it, and so is
every job that may call one of those. Listing B in `Allowed upstream jobs`
trusts whatever can start B: if A calls B and B calls the protected job, the
protected job runs whoever starts A, while A calling it directly is refused,
which fails A
([Limitations](#a-protected-job-refused-at-queue-entry-fails-its-caller)).
A person who may build an entry point runs the protected job through it without
a request, even with no permission on the protected job, and so do the entry
point's timer and other triggers. What reaches the protected job, with which
parameter values, is decided by whoever can change an entry point's script. An
edit to a job's configuration is recorded with its diff, and while change
control is on a user without standing `Item/Configure` makes one only through
an approved window; a Pipeline script kept in Git changes outside Batch Control
([out of scope](#out-of-scope-by-design)).

- On the protected job, check `Block upstream triggers` and list in `Allowed
  upstream jobs` only jobs that, with everything that can start them, you trust
  as much as the protected job.
- On each entry point whose manual run should need approval, check `Require
  approval to run`: a person's run of the chain then takes one approved
  request, for the entry point. Its timer keeps running it, and the protected
  job through it, unless `Block cron (timer) triggers` is checked there too.

The protected job's run record has cause `UPSTREAM` and no user; the person
appears only on the record of the job they started. Jenkins' build page of the
protected job shows the chain ("Started by upstream project … originally caused
by …"). This was measured with builds running as SYSTEM, Jenkins' default.
Under Authorize Project, where a build runs as the triggering user or another
account, the `build` step's own `Item/Build` check on the called job could
refuse the call before the gate is asked; that is not tested ([item
58](LIMITATIONS.md#scope-of-control)).

### Where refusals are shown and recorded

**Blocking happens only at queue entry.** Nothing interrupts a running build:
not a switch, a job property, a configuration change, or a window expiring
mid-build.

A person refused at a REST `build` call, at the CLI, or at the build link of a
job with parameters gets an "approval required" page or CLI message linking to
the request form. The build link of a job without parameters shows only Jenkins'
toast, "Failed to schedule build. Reload the page and try again."; the approval
notice on the job page carries the reason. Pipeline Replay (no UI channel for a
message), a build-token submission (a script reading an HTTP status) and a timer
or upstream trigger turned away by a per-job option or by activation have no
screen at all; each is logged and recorded:

- a blocked build-token attempt gets its own record;
- a person's refused Replay, Retry or Rebuild gets a `TRIGGER_BLOCKED` record
  per attempt naming the build it re-runs; a repeat within a minute is merged,
  at most 20 are listed per user in any 10 minutes, the next one writes a
  summary record saying further refusals are counted, not listed, and a closing
  record at the end of the 10 minutes gives their number and the builds. No
  record is ever rewritten;
- a refused timer or upstream submission, or any unattended submission refused
  because the job is not activated, is coalesced into at most one
  `TRIGGER_BLOCKED` record per job and cause per hour.

While `Block cron (timer) triggers` or `Block upstream triggers` is on, the
job's page shows a notice naming the switch to anyone who can read the job.

## Configuration

### 1. Turn on what you need

The same fields and checks are in two places:

- **Batch Control → Configuration** (`/batch-control-configuration/`), the
  **Configuration** button at the top of the Batch Control page ([The
  screens](#the-screens)). It needs only
  `BatchControl/Manage`, so a holder without `Overall/Administer`, to whom
  Manage Jenkins is not open, configures the plugin here. It is also listed as
  **Batch Control** on Manage Jenkins.
- The Batch Control section of **Manage Jenkins → System**, which needs
  `Overall/Manage`; a holder of `BatchControl/Manage` alone gets 403 there.

Every save that changes something is recorded: a switch flip writes
`CONFIG_TOGGLE`, any other field (the approver list included) one
`CONFIG_CHANGE` naming the user and each field's old and new value. Installing
or reverting a strategy variant (step 2) with Batch Control's buttons writes
`STRATEGY_CHANGE`; changing the strategy on **Manage Jenkins → Security** writes
no Batch Control record. A save that changes nothing writes nothing.

The section groups its fields under five headings, in the order of the table
below: **Switches**, **Approval**, **Permission windows**, **Incidents and
retention**, and **Notifications and strategy**. The last is always shown,
because it holds the chat and webhook channels.

| Field | Default | Meaning |
|---|---|---|
| Enable run control | off | The approval gate at queue entry |
| Enable change control | off | Permission windows, the delete veto and the standing-permission monitor |
| Approvers | empty | The user IDs allowed to be designated as an approver |
| Allow administrators to approve their own requests | on | When off, separation of duties applies to administrators too |
| Pending request timeout (hours) | 72 | A pending request expires after this |
| Approved-but-not-run timeout (minutes) | 60 | An approved request that was never queued expires after this |
| Grant duration options (minutes, comma-separated) | 15, 30, 60 | The choices offered on the window request form |
| Maximum grant duration (minutes) | 240 | Upper bound on a custom duration |
| Notify before expiry (minutes) | 10 | How long before a pending request or an active grant window expires its requester or holder is notified |
| Results that open an incident (comma-separated) | FAILURE, UNSTABLE | `ABORTED` can be added |
| Retention period (months) | 24 | Month files older than this are deleted, and the deletion is recorded, except what a record export target has not received yet ([Operating a target](#operating-a-target)) |
| Record export | empty | Targets that receive a copy of every record: a PostgreSQL, MySQL or MariaDB database, or a signed webhook; only `Overall/Administer` can change them ([Record export](#record-export)) |
| Send e-mail notifications | off | Shown only while the Mailer plugin is installed; no mail is sent while it is off |
| Chat and webhook notifications | empty | Channels that post request events to Slack, Microsoft Teams, Google Chat or a JSON webhook; only `Overall/Administer` can change them ([Chat and webhook notifications](#chat-and-webhook-notifications)) |
| Batch Control strategy | shown only while installed | Not a saved field: while a Batch Control authorization strategy variant is installed (step 2), a Jenkins administrator (`Overall/Administer`) finds **Revert to the plain strategy**, with what reverting does, under the **Advanced** button of **Notifications and strategy**, as its last entry; anyone else gets no Advanced button, no word of the revert, and reads "Only a Jenkins administrator can change the authorization strategy." instead |

A request cannot be created unless every designated approver is on the Approvers
list, and `BatchControl/Approve` is checked on them again when they decide.

**Turning change control off is an abrupt kill switch.** While it is off no
window confers anything, so every decision is the installed strategy's own.
Flipping it off *revokes* every open window, one revocation record per closure
naming who flipped it; anyone mid-change loses the permission to finish, with no
warning and no way back but a new request. The alternative was a switch that
leaves windows conferring `Item/Configure` for up to the maximum grant duration
after the control was supposedly off. Nothing accumulates while it is off: a
window cannot be requested or approved (both refusals explain themselves and are
recorded) and the Grants screen is closed, though its URL still answers with an
explanation rather than a dead link. History and Change Records keep showing the
windows that existed and the changes made under them.

### 2. Select a Batch Control authorization strategy

Change control does nothing until this is done, and it is the step most easily
missed: windows get approved and have no effect. A window confers its
permissions only when a Batch Control variant is selected *and* change control
is on; run control and recording need neither.

- Under **Manage Jenkins → Security → Authorization**, choose **Batch Control:
  Project-based Matrix Authorization Strategy** for matrix-auth or **Batch
  Control: Role-Based Strategy** for role-strategy (927 or newer). Each is a
  drop-in subclass of the upstream strategy: matrix, folder and agent
  authorization properties and role assignments stay configurable and effective.
- On a plain strategy, turn change control on first: a monitor on **Manage
  Jenkins** says grants confer nothing and offers **Install the Batch Control
  variant**, which converts the configuration in one click with every entry kept
  (there is no such button on the Security page). The monitor warns and offers
  the reinstall whenever change control is on without a variant, for example
  after a plain strategy is selected on the Security page. Its **Dismiss**
  button hides it from **Manage Jenkins** for good, install button and
  warnings included; turn it back on under **Manage Jenkins → System →
  Administrative monitors** (tick **Batch Control: grants need a Batch
  Control authorization strategy** and save), or use the same findings and
  controls under **Administrator checks** on the Batch Control overview.
- From Jenkins' built-in global "Matrix-based security", read [the conversion
  note](#converting-from-the-global-matrix-strategy-turns-on-per-item-permissions)
  first.
- To go back, a Jenkins administrator uses **Revert to the plain strategy**,
  under the **Advanced** button of the Batch Control section's **Notifications
  and strategy** group (**Manage Jenkins → System**), shown while a variant is
  installed.

While a window is open, the variant *adds* its action (`Item/Create`,
`Item/Configure` or `Item/Delete`) on the one item it names (`Item/Create`
directly inside it) and passes every other decision through, so with no active
window it behaves exactly like the plain strategy. It resolves permissions the
way Jenkins does, through the `impliedBy` chain, so a `CONFIGURE` window also
confers what Jenkins implies from `Item/Configure`
([Limitations](#limitations)). On role-strategy 927 and newer, saving **Manage
Roles** or the redesigned **Assign Roles** page keeps the variant in place.

### 3. Assign the permissions

| Permission | What it allows |
|---|---|
| `BatchControl/Request` | Create run requests for approval-protected jobs, and activation and hold requests (with `Item/Read` on the job; `Item/Build` is not required) |
| `BatchControl/Approve` | Approve or reject run, activation, hold and window requests |
| `BatchControl/RequestGrant` | Request temporary change permissions |
| `BatchControl/ViewHistory` | View the history screens, dashboards and CSV exports |
| `BatchControl/Manage` | Manage the global configuration on **Batch Control → Configuration**, and revoke windows |

`Manage` is implied by `Overall/Administer` and implies the other four, so
administrators pass every check. A requester typically holds `Overall/Read`,
`Item/Read`, `Request` and `RequestGrant`, deliberately without
`Item/Configure`, which a `CONFIGURE` window supplies. An approver usually gets
`Approve` and `ViewHistory` but not `Request`; `ViewHistory` is broader than its
name ([Limitations](#limitations)).

**On approval-required jobs, grant `Request` instead of `Build`.** A run request
needs `Request` and `Item/Read` on the job, nothing else, and while run control
is on `Item/Build` confers nothing on such a job, since every direct path is
refused and the plugin queues the approved run. Keep `Item/Build` for jobs that
do not require approval, and for the whole instance while run control is off.
Because an approval can authorise a run for someone who could not start the job,
the request page and the approver notification say so when the requester lacks
`Item/Build`; to let only Build holders ask, assign `Request` only to them. A
requester without `Item/Build` posting to `/build` from a script gets Jenkins'
own 403 ("missing the Job/Build permission"), because core checks Build first;
such users use **Request Run** or, from plugin code, the Java service API. There
is no REST API for requests ([Roadmap](#roadmap)).

### 4. Configure jobs

The job configuration's **Batch Control** section, with inline help, holds
`Require approval to run`, the two trigger overrides with their `Allowed
upstream jobs` list, and an optional job-level approver list that narrows the
global one. Before allowing an upstream job, read [Upstream jobs are entry
points](#upstream-jobs-are-entry-points).

While run control is on, **every newly created job starts locked**: all three
switches on and the allowed-upstream list empty, whoever created it and however.
The switches set how strict a job is once in service; they do not put it into
service. Clearing them is a recorded change that, with change control on, needs
a window, and the job still runs unattended only after an approved `ACTIVATE`
request ([Activation](#activation-putting-a-job-into-service)); clearing
`Require approval to run` does let a person use Build Now without a request.
Values in the creation payload are overwritten: an `approvalRequired=false`, a
`blockTimer=false` or an allowed-upstream list in a `config.xml` POST, a CLI
`create-job`, a Job DSL seed or a copied job. Only the job-level approver list
is carried over, since it can only narrow who may approve. If your instance
generates jobs from scripts, read [the automation
note](LIMITATIONS.md#automation-and-generated-jobs) first.

**A Pipeline `properties` step is a configure-page save.** A
`properties([batchControl(...)])` step in a job's Pipeline script replaces the
job's Batch Control property, including the lock a new job starts with, exactly
as saving the same values on the job's configure page does:

- The job holds one Batch Control property, the step's, and its settings are in
  force from the job's next start.
- The save is recorded as one `CONFIGURE` change by the account the build runs
  as: SYSTEM, unless Authorize Project or another queue item authenticator sets
  one.
- The step needs no permission window: the save happens inside the build, and
  its `CONFIGURE` record names no window. Batch Control does not change who may
  run a Pipeline that calls the step.
- Activation is not affected: a job that is not activated stays not activated,
  whatever the step sets ([Activation](#activation-putting-a-job-into-service)).
- A later run of the step without `batchControl` removes the property; the
  lock does not come back.

Before issue #205 was fixed, the step added a second copy to a job that already
had the property (every job created while run control is on has one), and the
old settings stayed in force until the job's next build. The first start after
upgrading leaves such a job with only its newest copy; read [item
94](LIMITATIONS.md#automation-and-generated-jobs) before you upgrade.

[`e2e/`](../e2e/) holds a working reference configuration (Dockerfile, plugin
list, security bootstrap, global settings) for the end-to-end suite; it is not a
deployment template, but its init scripts show each of these four steps.

## The screens

Everything is on the **Batch Control** page, `/batch-control/`. On Jenkins 2.568
its entry is not in the dashboard's left sidebar: open the **☰** (More actions)
menu in the page header and choose **Batch Control**. The page's tab bar
lists only the sections the user may act on; a user with no Batch Control
permission gets no entry and a 404 at that URL. Records live in
`$JENKINS_HOME/batch-control/`, separately from builds, so they outlive build
rotation. They are append-only: no edit or delete API exists, only retention
expiry.

### Run Requests, and the entries on a job's page

**Run Requests** carries each request's stored parameters, reason, requester,
approver, status and decision history, and is where the approver decides. The
request page's **Decision** area follows the parameters directly: one comment
box (optional when approving, required when rejecting) and the **Approve** and
**Reject** buttons. A refused decision comes back with the comment kept. While
the job is disabled only **Reject** is offered.

- A protected job's sidebar carries **Request Run**, the same form with the
  job's parameters, and Jenkins' build entry is relabelled **Direct Build (needs
  approval)**; following that one reaches the queue with no approval and is
  refused.
- While change control is on, **Request Change Permission** appears for a user
  without `Item/Configure` on the job and opens the window form with the job
  filled in; a folder's page offers it to a user lacking a permission a window
  could add there. The form takes one full name, shows the item's kind once it
  is recognised, has no scope type to choose, and says where each action
  applies.
- A `CONFIGURE` request on a folder, multibranch project or organization folder
  warns that the folder's settings apply to the items inside it, that
  reconfiguring a multibranch project or organization folder can create or
  delete its generated items, and that the window does not allow renaming it; on
  a job it states the rename rule alone.

### Other screens

| Screen | What it shows |
|---|---|
| **Grants** | Pending window requests, the time left on an active window, the history of expired ones and a link to request another. |
| **Activations** | Activation and hold requests, the ones awaiting your decision first; the approver decides here. A request starts from **Request activation** in the job page's notice. |
| **Dashboard** (titled *Run Dashboard*) | The 50 most recent builds, with a link to **History** for older ones, in seven columns: Run (the result icon, the job, `#n` and the result label), Cause (User, Timer, Upstream job, Approved request, SCM change, Other), User, Parameters (the first three; the rest folded under "N more"; values cut at 120 characters), Started, Duration and Request id, which links an approved run to its request. |
| **History** | Runs, incidents, change records and requests filtered by period, job, user, result and status, each exportable as CSV, and a monthly summary. Runs use the dashboard's seven columns; incidents show Run, Incident, Status and Created. A CSV cell whose first non-whitespace character is `=`, `+`, `-` or `@` is prefixed so a spreadsheet does not evaluate it. |
| **Change Records** | The create / configure / delete / rename / move trail from every path (UI, REST, CLI, Job DSL), with a unified diff and the window it was made under, or an explicit note where there was none. A change with no usable earlier configuration to compare is recorded without a diff, with a note saying why ([Limitations](LIMITATIONS.md#records-and-screens) item 53). |

### Incidents

**Incidents** collects the failures that opened automatically (listed as Run,
Incident, Status and Created), each with the last 100 console lines, and offers acknowledge, resolve, comment and a rerun
request. The lifecycle runs Open → Acknowledged → Resolved, one way only,
each transition with a user, a timestamp and a comment.

A rerun carries the failed build's original parameters, password and file values
included, fixed rather than editable; its form has only the approver checkboxes,
and the reason is generated from the incident. If a value can no longer be
recovered (a stashed file, which the build removes when it completes, or a
deleted build, including a same-numbered build of a re-created job), no request
is created there: the job's Request Run form opens with the other values filled
in, the requester provides files and passwords again, and the request is linked
to the incident only after the server re-validates the reference (the incident
exists, belongs to that job, and the submitter holds
`BatchControl/ViewHistory`). A rerun needs `Request` plus `Item/Read` on the job
(not `Item/Build`), and the screen needs `ViewHistory`, so the user needs all
three; the typical roles in step 3 give that only to administrators.

## Notifications and approver sets

### Notifications

E-mail goes through the Mailer plugin, an optional dependency, and is **off by
default**: nothing is sent until an administrator turns on **Send e-mail
notifications**, shown only while Mailer is installed, so installing Batch
Control sends no mail by itself. With it on, a message goes out when:

- a request is created or its approver set changes (to the designated
  approvers), or is approved or rejected (to the requester);
- a pending request is about to expire (`EXPIRING`, to the requester) or an
  active grant window is about to end (`GRANT_EXPIRING`, to its holder), once,
  **Notify before expiry (minutes)** (default 10) beforehand;
- a request ends without a decision: the requester is told when it expires
  (pending, or approved but never run) or is invalidated, with the reason, and
  the designated approvers of a pending request when it is cancelled, expires or
  is invalidated. A requester is not mailed about their own cancel.

A message carries the reason and, only when the Jenkins URL is configured under
**Manage Jenkins → System**, a link to the request, never one guessed from the
request ([Limitations](LIMITATIONS.md#notifications-and-computed-folders)).
Slack, Microsoft Teams, Google Chat and JSON webhooks are configured as
channels, independently of this switch ([Chat and webhook
notifications](#chat-and-webhook-notifications)). Other channels can be added by
another plugin against the same extension point (`BatchControlNotifier`).

### More than one approver

A run request or a grant request may designate several eligible approvers. Any
one of them may decide and the first decision closes the request; nobody else
may, not the rest of the approver list and not an administrator outside the set.
The self-approval ban applies to every member, and the requester may change the
set at any time before a decision.

### Restricting the name a CREATE window may create

A `CREATE` window request may carry an exact job name or a regular expression;
the window then confers `Item/Create` only for a new item whose name matches,
and without one it allows any name directly inside the folder. The pattern is
validated at submission and shown to the approver. It does not reach a child
that a computed folder (a multibranch project or an organization folder) creates
while indexing, since the system creates it
([Limitations](LIMITATIONS.md#notifications-and-computed-folders)).

## Chat and webhook notifications

Batch Control can post request events into a chat channel, so approvers hear
about a request where they already work: Slack, Microsoft Teams (through a
Workflows webhook), Google Chat, or a JSON webhook for any other receiver, such
as a relay to another chat tool or a ticket system. Each channel is an
*incoming webhook*, a secret URL that posts into one channel; no bot token,
sign-in or mapping of Jenkins users to chat users is involved.

- **Off until an administrator adds a channel.** The list is empty by default,
  and an empty list sends nothing and opens no connection, so installing or
  upgrading the plugin changes nothing. There is no separate switch: removing
  the last channel turns the feature off. It does not depend on **Send e-mail
  notifications**; use either or both.
- **One message per event per channel.** A channel subscribes to events, not to
  recipients: it receives each subscribed event once, whoever the event is
  addressed to. The message names the designated approvers, except that after
  an approval, rejection or cancellation Slack, Teams and Google Chat name who
  did it instead; the generic webhook always carries the approvers. Names are never mentions, because a webhook cannot map a
  Jenkins user to a chat user; a Slack
  channel can mention one user group instead ([step
  3](#3-add-the-channel)). "Request approved" in a shared channel also tells
  the other approvers that the request is already decided, since the first
  decision wins ([More than one approver](#more-than-one-approver)).
- **The decision stays in Jenkins.** A message has no Approve or Reject button.
  It links to the request's page, where the approver decides under their own
  account with every check in place. The link is included only when the Jenkins
  URL is set under **Manage Jenkins → System** (Jenkins Location); it is never
  guessed from the request.

### Who can set it up

Only a Jenkins administrator (`Overall/Administer`) can add, change or remove a
channel, or send a test message. The channels are the entry **Chat and webhook
notifications** in the **Notifications and strategy** group, on both
configuration pages ([step 1](#1-turn-on-what-you-need)). A
`BatchControl/Manage` holder without `Overall/Administer` sees them as a
read-only table (name, type, the credential id, folder, events, whether the
reason is included) under the note "Only a Jenkins administrator
(Overall/Administer) can add, change or remove channels.", and saving the page
leaves the channels as they are. The stricter permission is deliberate: a
channel picks a system credential and sends to the address it holds, so a
non-administrator who could configure one could use any Secret text credential
on the instance as a delivery target.

The frames drawn on the screenshots in this section mark where to look.

![The Chat and webhook notifications entry as a BatchControl/Manage holder without Overall/Administer sees it: a table with the columns Name, Type, Webhook URL credential, Folder, Events and Reason in messages. It lists six channels: a Slack channel marked Mentions user group S0614TZR7, a Microsoft Teams (Workflows) channel, a Google Chat channel, and three Generic JSON webhook channels, one marked Signed with credential r31-generic-sig and two marked Unsigned. Each row gives the credential id, the folder, the subscribed event titles, and Included or Not included. A frame surrounds the note below the table: Only a Jenkins administrator (Overall/Administer) can add, change or remove channels.](images/chat-channels-read-only.png)

Every change to the list is recorded as a `CONFIG_CHANGE` naming each channel's
type, name, credential ids, folder, events and reason setting, never a URL.

### 1. Get the webhook URL

The chat platforms change their menus from time to time; if a step below does
not match what you see, the platform's own documentation is the authority.

- **Slack.** In Slack's app settings (<https://api.slack.com/apps>), create an
  app for your workspace with **Create New App**, or open an existing one.
  Under **Incoming Webhooks**, switch on **Activate Incoming Webhooks**, choose
  **Add New Webhook to Workspace**, pick the channel and choose **Authorize**.
  For a private channel you must be a member of it. The URL, which starts with
  `https://hooks.slack.com/services/`, is then listed under **Webhook URLs for
  Your Workspace**.
- **Microsoft Teams.** Open **More options (…)** next to the channel, choose
  **Workflows**, and pick the template that posts webhook requests to a
  channel. Microsoft's documentation currently calls it **Send webhook alerts
  to a channel**; older Teams versions offered it as **Post to a channel when a
  webhook request is received**. Microsoft says each of the webhook templates
  uses a different kind of authentication, and Batch Control sends no sign-in
  token, so take the one that does not restrict who may post, not the variants
  "from specific people" or "from people in an org". Choose the team and
  channel, **Save**, and copy the webhook URL the workflow shows. The old Office
  365 connector webhooks are not supported. A workflow belongs to the person who
  created it; consider adding a co-owner, so that the channel keeps receiving
  messages after that person leaves.
- **Google Chat.** In a web browser (not the mobile app), open the space, click
  the arrow next to the space's name and choose **Apps & integrations**, then
  **Add webhooks**. Enter a name, for example *Batch Control*, and **Save**;
  then copy the URL with **More** → **Copy link**. It starts with
  `https://chat.googleapis.com/`. Incoming webhooks need a Business or
  Enterprise Google Workspace account, and an organisation can turn them off:
  if **Add webhooks** cannot be clicked, yours has. Google Chat turns an
  `http://` button link into `https://`, so the message's button (**Review
  request** or **View request**) works only when the Jenkins URL (**Manage Jenkins → System**, Jenkins
  Location) also answers with `https://` in place of `http://`. Otherwise the
  button opens a page that does not load, and approvers find the request under
  **Batch Control** instead.
- **Generic JSON webhook.** The URL of an endpoint you run that accepts a
  `POST` of the document described under [Receiving the generic
  webhook](#receiving-the-generic-webhook).

Every URL must start with `https://` or `http://`. Redirects are not followed:
a `3xx` answer is a failed delivery.

### 2. Store the URL as a credential

The URL is the secret: anyone who has it can post into the channel as Jenkins.
Batch Control therefore stores only a credential id and reads the URL from the
credential store at each delivery. The URL is never shown, logged, or written
to the Batch Control configuration or its change records.

You can add the credential from the channel form while you add the channel
([step 3](#3-add-the-channel)):

1. Choose **Add** next to the **Webhook URL credential** list. The menu lists
   the credential stores you may add to; under the heading **System**, choose
   **Global**. This "Global" is the system store's domain, described as
   "Credentials that should be available everywhere", not the credential's
   scope, which the dialog asks for after the kind.
2. In the dialog, pick the kind **Secret text** and choose **Next**.
3. Set **Scope** to **System (Jenkins and nodes only)**. The dialog starts at
   Global.
4. Paste the URL as the **Secret**, give the credential an id (and a
   description if you like) and choose **Create**.
5. The dialog closes and the list now offers the new credential, but does not
   select it: pick it in the list.

You can also add it beforehand: on **Manage Jenkins → Credentials**, choose
**Add Credentials** (or open **System → Global credentials (unrestricted)** and
choose **Add Credentials** there; the **System** page itself offers only **Add
domain**), and fill in the dialog in the same way: **Secret text**,
**Next**, scope **System**, the URL, **Create**.

Use scope **System** for a generic webhook's signing secret too; its field has
the same **Add** button. Any job can bind and read a credential with scope
Global, so anyone who may configure a job could post a fake "New request
awaiting a decision" message into the approvers' channel or, with the signing
secret, sign forged deliveries.

The form checks a credential as soon as you choose it, one just created with
**Add** included, and shows a warning under the field when:

- it has scope Global;
- no credential with that id exists in the system store, for example because it
  was deleted;
- it is not a Secret text credential.

Only the Secret text credentials of the system store are offered; credentials
kept in folders are not. The list names each credential by its id, followed by
its description in parentheses when it has one, so the form leads with the id
that the read-only table and the change record show. A saved id that the list
cannot offer, because its credential was deleted or is not Secret text, is
shown first as `<id> (not found)`, and the warning says which of the two it
is.

To rotate a URL, change the credential's secret. The next delivery uses the new
value; the channel itself needs no change.

### 3. Add the channel

Under **Chat and webhook notifications**, choose **Add channel** and the type:
**Slack**, **Microsoft Teams (Workflows)**, **Google Chat** or **Generic JSON
webhook**. Each field has inline help.

| Field | Default | Meaning |
|---|---|---|
| Name | required | A label, for example `ops-approvals`, shown in the Jenkins log, the test result and the failure warning. A save or JCasC import with a channel without a name, or with two channels of the same name, is refused. Names are compared after trimming spaces, and case-sensitively, so `Ops` and `ops` are two different channels. |
| Webhook URL credential | required | The Secret text credential from step 2. A save or JCasC import with a channel without one is refused. |
| User group to mention (Slack only) | empty | A Slack user group id: `S` followed by 1 to 19 uppercase letters and digits, for example `S0614TZR7`. Every message mentions the group, so its members are notified. The group's handle (`@ops-approvers`) does not work here, and a save or JCasC import with a value that is not a user group id is refused. User groups need a paid Slack plan. |
| Signing secret credential (generic webhook only) | empty: unsigned | A Secret text whose value signs every delivery ([Receiving the generic webhook](#receiving-the-generic-webhook)). If it cannot be found, the delivery fails rather than going out unsigned. |
| Folder | empty: every request | Only requests under this folder, by full name (`payments`, `payments/nightly`): a run request matches when its job is the folder or below it, a change request when its scope is. The folder is matched by name, so update the field when the folder is renamed or moved. |
| Events | every event except **Change window ends soon** | The events posted to the channel, below. With no box checked the channel receives nothing. A channel left at the default keeps following it: when a later version of Batch Control adds an event to the default, the channel receives it too. Any other choice is kept exactly as checked, and a new event is not added to it. |
| Include the request's reason and details | off | Adds the reason the requester typed and the detail lines (a change request's actions and duration, why a request ended). Everyone in the chat channel reads them, so turn it on only for a private channel whose members may read them. |

A refused save shows the page again with what you entered and says why at the
top. For a duplicate name it names both channels by their position in the list,
counted from 1, for example "Chat and webhook notifications: channels 2 and 7
are both named 'ops-approvals'. Each channel needs a name of its own." While you
edit the list, each channel whose name another channel in it also has shows
"Another channel in this list has the same name." under its Name field, both of
them included, so you need not compare the names by hand. The mark follows the
comparison above: `Ops` and `ops` are not marked.

To find a Slack user group's id, open the group in Slack and copy its id from
the group's menu (the wording differs between Slack versions), or list the ids
with Slack's `usergroups.list` API method. Mentioning the whole channel or a
single person is not offered.

The table below names the events by the titles a channel shows, on its check
boxes and in its messages. A channel is read by several people, so two of these
titles differ from those of the e-mail to an approver, "New request awaiting
your decision" and "Request routed to you".

| Event (checkbox) | JCasC name | Posted when |
|---|---|---|
| New request awaiting a decision | `REQUEST_CREATED` | A run, change, activation or hold request is created |
| Request routed to new approvers | `APPROVERS_CHANGED` | The requester changes the approvers of a pending request |
| Request approved | `APPROVED` | An approver approves the request |
| Request rejected | `REJECTED` | An approver rejects the request |
| Pending request expires soon | `EXPIRING` | A pending request reaches its timeout within **Notify before expiry (minutes)** |
| Change window ends soon | `GRANT_EXPIRING` | An active permission window ends soon; a personal reminder to its holder, so not subscribed by default |
| Request cancelled | `CANCELLED` | The request is withdrawn |
| Request expired | `EXPIRED` | The request times out, pending or approved but not run |
| Request invalidated | `INVALIDATED` | The request can no longer be used, for example because its job was renamed or deleted |

### 4. Send a test message

**Send test message**, under each channel, posts a fixed sample through the
credential chosen on the form, saved or not: the title "Test message from Batch
Control", the request id `TEST`, the job `example/sample-job`, the requester
`sample-requester`, the approver `sample-approver`, no real request data, and a
link to the Batch Control page when a Jenkins URL is set. It makes one attempt
without retries, does not count toward the failure warning, and shows only the
HTTP status the platform answered (for example "HTTP 200: the test message was
delivered.") or why nothing was sent: `credential not found`, `not a Secret
text credential`, `empty credential`, `unsupported URL`, `connection failed` or
`timed out`. It never shows the platform's response.

![A Slack channel in the Chat and webhook notifications list as an administrator sees it: Name r31-slack; Webhook URL credential, a list showing the credential by its id and description, r31-slack-url (e2e-31 r31-slack-url), with an Add button beside it; User group to mention S0614TZR7; Folder r31-pay; the nine Events checkboxes, all checked except Change window ends soon; and Include the request's reason and details, unchecked. One frame surrounds the chosen credential; another surrounds the result shown next to the Send test message button: HTTP 200: the test message was delivered.](images/chat-channel.png)

For Teams, success reads "accepted by Teams": Workflows answers `202` before it
posts the card, so if nothing appears in the channel, look at the flow's run
history in Workflows
([Limitations](LIMITATIONS.md#chat-and-webhook-notifications)). A generic
webhook receives the event `TEST`, which is none of the nine events
above; a receiver should answer it with a `2xx` and otherwise ignore it.

### What a message says

| Always | Only with "Include the request's reason and details" |
|---|---|
| The event's title, and the request's kind and id | The reason text |
| The job, or the change request's scope | The detail lines |
| The requester, and the designated approvers; after an approval, rejection or cancellation, who did it instead of the approvers (the generic webhook always keeps the approvers) | |
| The plugin's notices, for example that the requester does not hold `Item/Build` on the job | |
| A link to the request's page, when the Jenkins URL is set | |

Chat messages show users by their display names; the generic webhook sends
user ids. Text that users control (the reason, display names, job names) is
posted so that it cannot mention anyone, add formatting or form a link. In
Slack, Teams and Google Chat an invisible character is put into web addresses,
domain names and e-mail addresses for this, so such text does not paste back
exactly ([Limitations](LIMITATIONS.md#chat-and-webhook-notifications)). Long
values are shortened with a visible `…`. Slack messages show no link previews.
In Google Chat, a reason written over several lines keeps its line breaks, and
the message's button needs a Jenkins URL that answers over HTTPS
([step 1](#1-get-the-webhook-url)).

### Configuration as Code

The channels round-trip through JCasC under `unclassified: batchControl:
notificationChannels:`, one entry per channel with the symbol `slack`, `teams`,
`googleChat` or `genericWebhook`. The fields are `name`, `credentialsId`,
`folder`, `events` (the JCasC names above; leave it out for the default),
`includeReason`, `mentionGroupId` (Slack) and `signingCredentialsId` (generic
webhook). An `events` list that holds exactly the default events, in any order,
is stored as the default, and an export leaves `events` out for such a channel,
so it receives an event a later version adds to the default ([step
3](#3-add-the-channel)). The form's checks apply to an import too: an import
fails and leaves the list unchanged when a channel has no name, two channels
have the same name, a channel has no `credentialsId`, or a Slack channel's
`mentionGroupId` is not a user group id. The error names the channel.

The example below is a fragment to add to your existing JCasC file, not a file
to apply on its own. JCasC applies the whole configuration every time, on an
apply or a reload, together with the instance's own JCasC file, so every
setting the configuration declares returns to its declared value, undoing any
change made to it in the UI since.

The credentials can come from the same configuration, with scope `SYSTEM`, but
`credentials: system: domainCredentials:` replaces all the credentials of the
system store when JCasC applies it: any system credential it does not list is
deleted. Merge these entries into the credentials list your JCasC file already
has, or create the credentials in the UI (step 2) and leave the `credentials:`
part out.

```yaml
credentials:
  system:
    domainCredentials:
      - credentials:
          - string:
              scope: SYSTEM
              id: "slack-ops-approvals-webhook"
              secret: "${SLACK_OPS_APPROVALS_WEBHOOK}"
          - string:
              scope: SYSTEM
              id: "teams-payments-webhook"
              secret: "${TEAMS_PAYMENTS_WEBHOOK}"
          - string:
              scope: SYSTEM
              id: "gchat-data-webhook"
              secret: "${GCHAT_DATA_WEBHOOK}"
          - string:
              scope: SYSTEM
              id: "approval-system-url"
              secret: "${APPROVAL_SYSTEM_URL}"
          - string:
              scope: SYSTEM
              id: "approval-system-hmac"
              secret: "${APPROVAL_SYSTEM_HMAC}"
unclassified:
  batchControl:
    notificationChannels:
      - slack:
          name: "ops-approvals"
          credentialsId: "slack-ops-approvals-webhook"
          mentionGroupId: "S0614TZR7"
      - teams:
          name: "payments-approvals"
          credentialsId: "teams-payments-webhook"
          folder: "payments"
          events: [REQUEST_CREATED, APPROVERS_CHANGED, APPROVED, REJECTED, EXPIRING]
      - googleChat:
          name: "data-approvals"
          credentialsId: "gchat-data-webhook"
          folder: "data/nightly"
      - genericWebhook:
          name: "approval-system"
          credentialsId: "approval-system-url"
          signingCredentialsId: "approval-system-hmac"
          includeReason: true
```

JCasC reads the `${…}` values from environment variables or another secret
source, so the URLs and the signing secret stay out of the file. If your file
already has a `credentials:` or `unclassified:` key, add these entries under it
rather than repeating the key.

### Receiving the generic webhook

Each delivery is a `POST` with `Content-Type: application/json; charset=utf-8`,
the Jenkins `User-Agent`, and these headers:

| Header | Value |
|---|---|
| `X-Batch-Control-Event` | The event, for example `REQUEST_CREATED`; `TEST` from the test button |
| `X-Batch-Control-Delivery` | The body's `deliveryId`. It is the same on every retry of a delivery, so the receiver can drop duplicates |
| `X-Batch-Control-Timestamp` | Only with a signing credential: the Unix time, in seconds, at which the delivery was signed |
| `X-Batch-Control-Signature` | Only with a signing credential: `sha256=` followed by the lowercase hex HMAC-SHA256, keyed with the signing secret, of the timestamp, a `.` and the body |

The body has a fixed layout, schema version `1`; there are no templates. An
`APPROVED` event of a channel that includes the reason:

```json
{
  "schema": 1,
  "deliveryId": "0b8e1f4e-6d0c-4c55-9a43-2f1d0e7c9a11",
  "event": "APPROVED",
  "title": "Request approved",
  "kind": "RUN",
  "action": null,
  "requestId": "4b58b0bc-6d14-48ef-a402-664300e11d7d",
  "subject": "payments/nightly-settlement",
  "requester": "alice",
  "approvers": ["bob", "carol"],
  "actor": "bob",
  "notices": [],
  "url": "https://jenkins.example.com/batch-control/requests/4b58b0bc-6d14-48ef-a402-664300e11d7d/",
  "sentAt": "2026-12-17T01:42:07Z",
  "reason": "Vendor file came late; rerun for 2026-12-16.",
  "details": []
}
```

| Field | Meaning |
|---|---|
| `schema` | `1`, the layout version |
| `deliveryId` | A UUID, also sent as `X-Batch-Control-Delivery` |
| `event`, `title` | The event ([step 3](#3-add-the-channel)) and its title |
| `kind`, `action` | `RUN`, `GRANT` (a change request or permission window) or `ACTIVATION`; for `ACTIVATION`, `action` is `ACTIVATE` or `HOLD`, otherwise `null` |
| `requestId` | The request's id (`TEST` from the test button) |
| `subject` | The job's full name, or the change request's scope |
| `requester`, `approvers`, `actor` | User ids: the requester, the designated approvers, and who approved, rejected or cancelled (`null` when nobody did, as for an expiry) |
| `notices` | The plugin's notices, as sentences |
| `url` | The request's page, or `null` when no Jenkins URL is set |
| `sentAt` | When the event was handed to the channel, ISO 8601 in UTC |
| `reason`, `details` | Present only when the channel includes the reason |

The values are sent as they are, without the treatment chat messages get, so a
receiver that shows them as HTML, Markdown or chat text must escape them
itself.

Check the signature over the raw body, exactly as received and before parsing
the JSON, compare it in constant time, and refuse an old timestamp, so that a
recorded delivery cannot be replayed. A retry repeats the first attempt's
timestamp and signature, and with the default timeouts the last retry starts
within about two minutes of the first attempt, so allow a few minutes. In
Python:

```python
import hashlib
import hmac
import time

MAX_AGE_SECONDS = 300  # five minutes; a retry repeats the first attempt's timestamp


def is_authentic(secret: str, headers, body: bytes) -> bool:
    """headers: the request headers (a case-insensitive mapping in most frameworks);
    body: the raw request body, exactly as received, before any JSON parsing."""
    timestamp = headers.get("X-Batch-Control-Timestamp", "")
    signature = headers.get("X-Batch-Control-Signature", "")
    if not (timestamp.isascii() and timestamp.isdigit()):
        return False
    if abs(time.time() - int(timestamp)) > MAX_AGE_SECONDS:
        return False
    mac = hmac.new(secret.encode("utf-8"), timestamp.encode("ascii") + b"." + body, hashlib.sha256)
    return hmac.compare_digest("sha256=" + mac.hexdigest(), signature)
```

`secret` is the signing credential's value exactly as stored. Answer with a
`2xx` once the delivery is accepted, a duplicate `deliveryId` included;
anything else counts as a failure, and a `429` or `5xx` makes Batch Control
send it again. Answer within 10 seconds, and do slow work after answering: a
delivery that gets no answer in time counts as failed and is not sent again,
because the receiver may already have taken it ([When a delivery
fails](#when-a-delivery-fails)).

### When a delivery fails

- Each channel sends on its own background thread, in order, so a slow or
  failing endpoint never delays a request, the e-mail or another channel.
- Any `2xx` answer counts as delivered. A delivery is retried at most twice,
  after 2 and 10 seconds, and only when the message cannot have been posted
  yet or the receiver asks for it again: a refused connection, a connection not
  made within 5 seconds, a host name that cannot be resolved, a `429` (its
  `Retry-After` is honoured up to 30 seconds) or a `5xx`.
- No answer within 10 seconds after the request was sent, or another
  connection error once the request may have reached the receiver (a dropped
  connection, for example), is not retried: the platform may already have
  posted the message, and sending it again would post it twice. That message
  is lost and counts as a failed delivery
  ([Limitations](LIMITATIONS.md#chat-and-webhook-notifications) item 71). Any
  other answer, a `3xx` or another `4xx`, is not retried either.
- After three failed deliveries in a row to a channel (a delivery is one
  message with its retries), **Manage Jenkins** shows administrators a warning
  that names the channel, when the failures began, how many deliveries failed
  and the last HTTP status or failure kind, with a **Review channels** button.
  The time is given in the Jenkins server's time zone, which it names, like the
  times on the other Batch Control pages. While the channel is listed, each
  message gets one attempt without retries.
  The channel's next successful delivery clears the warning. A missing
  credential, a credential that is not Secret text or is empty, and a URL that
  is not `http` or `https` count as failed deliveries.
- Each failure is logged at `WARNING` (logger
  `io.jenkins.plugins.batchcontrol.ops`) with the channel, the event, the
  request id, the HTTP status and at most the URL's scheme and host; never the
  URL itself, the message or the response.
- Deliveries go through the proxy configured in Jenkins, its no-proxy hosts
  included. A loopback address gets no exception here, unlike in [record
  export](#webhook-targets).
- Deliveries are not audit records: like e-mails, they do not appear in the
  history.
- The timeouts and the retry delays are system properties:
  `io.jenkins.plugins.batchcontrol.ops.WebhookPoster.connectTimeoutSeconds`
  (default 5), `.requestTimeoutSeconds` (10), `.retryDelaysMillis`
  (`2000,10000`) and `.retryAfterCapSeconds` (30). They apply to every channel.
  `.retryDelaysMillis` sets the delays of the two retries; a delivery is never
  retried more than twice, so entries after the second are ignored, with one
  `WARNING` in the log naming the property.

![The warning on Manage Jenkins: Batch Control: these chat and webhook channels failed their last deliveries, so approvers may not hear about requests through them. Each stays listed until a message to it is delivered again. A frame surrounds the channel's line: Channel r31-fail: not delivered since 2026-12-18 11:31:01 KST (3 deliveries in a row). Last failure: HTTP 500. Below it: Check that the channel's credential still exists, is Secret text and holds the current webhook URL, then use Send test message on the channel. A Review channels button and a close button (×) are on the right.](images/chat-channel-warning.png)

The failure warning and the messages still waiting in a channel's queue (at
most 1,000) are kept in memory and do not survive a restart
([Limitations](LIMITATIONS.md#chat-and-webhook-notifications)).

Saving a change to a channel takes effect with the next event. Removing or
renaming a channel, or saving a change to any of its settings under the same
name, drops the messages still queued for it and clears its warning; a message
already being sent finishes. Saving the page without changing a channel leaves
its queue and its warning alone.

## Record export

Record export keeps a continuous copy of the Batch Control records outside
Jenkins, in a store you control: a PostgreSQL, MySQL or MariaDB database that
Jenkins writes into directly, or a receiver of signed JSON batches (a webhook).
It is meant for audits and for keeping records longer than the plugin's
retention period, in a place where nobody can rewrite them by editing files on the controller.

- **Off until an administrator adds a target.** The list is empty by default.
  With no target nothing is written, no thread runs and no connection is made,
  so installing or upgrading the plugin changes nothing.
- **Nothing is lost; an event may arrive twice.** Every run record and change
  record, and every change of a run, grant or activation request, a grant, an
  activation state or an incident, becomes an event with a stable id. A batch
  counts as delivered only when the database commits it or the webhook answers
  `2xx`; anything else is sent again, without limit. Delivery is therefore
  at-least-once: the database tables ignore an event they already have, and a
  webhook receiver must do the same.
- **A copy of the records, not a backup.** It holds the records the History
  screens show, not `$JENKINS_HOME`: no job configurations, build logs,
  configuration snapshots or typed parameter values. Keep backing up the
  controller as before.
- **Not analytics.** The plugin fixes the tables, so that "who approved this
  run" has the same SQL answer on every installation, but it offers no reports
  or aggregates on top of them.
- **Masked as on the screens.** Exported text is the masked text the plugin
  already shows: parameters as on the History screens, secrets as `********`.
  Configuration diffs and console tails are left out unless a target includes
  them ([step 3](#3-add-the-target)).
- **Jenkins does not wait for the copy.** A target that is down never slows or
  fails a save, a request or the queue gate. Its records wait on the
  controller's disk until it is back ([Operating a
  target](#operating-a-target)).

### Who can set up record export

Only a Jenkins administrator (`Overall/Administer`) can add, change, remove,
test, retry or resend a target: a target sends what a `BatchControl/ViewHistory`
holder can see out of Jenkins, beyond the reach of Jenkins permissions. The
targets are the entry **Record export** in the **Incidents and retention**
group, right after **Retention period**, on both configuration pages ([step
1](#1-turn-on-what-you-need)). A `BatchControl/Manage` holder without
`Overall/Administer` sees them as a read-only table, without hosts, credentials
or failure details, and saving the page leaves the targets as they are.

The frames drawn on the screenshots in this section mark where to look.

![The Record export entry as a BatchControl/Manage holder without Overall/Administer sees it, framed: a table with the columns Name, Kind, Status, Records, Diffs and console tails, Start point and Last delivered. It lists seven targets, six of kind Database and one Webhook named hook, each with the status Delivering and the records All. audit-diffs has its diffs and console tails Included, the others Not included. The start points are Everything retained, From 2026-12 for f-month, and From now for f-now and hook. Every target was last delivered 2026-12-21 10:58:40 KST. Below the table: Only a Jenkins administrator (Overall/Administer) can add, change, remove or resend record export targets.](images/record-export-read-only.png)

Every saved change to the list is recorded as one `CONFIG_CHANGE` naming each
target added, changed or removed by kind and name, with the start point of a
new target and the names of the fields that changed, never their values, for
example "exportTargets: added database target audit-main (start point
ALL_RETAINED)". A resend is recorded too, with the target and the month. No
password, URL or secret is ever shown, logged or recorded: a target holds
credential ids only.

### Before you start

For a **Database (PostgreSQL)** target you need:

1. **The PostgreSQL API plugin** (`postgresql-api`). It carries the PostgreSQL
   JDBC driver; Batch Control bundles none. Install it from **Manage Jenkins →
   Plugins → Available plugins**. Until it is installed, **Add target** does
   not offer **Database (PostgreSQL)**. The driver must be 42.7.11 or later;
   the plugin's version starts with the driver's, for example
   `42.7.11-94.v50c5c1c8f3b_d`, which is also the oldest version Batch Control loads with
   ([Requirements](../README.md#requirements)).
2. **A PostgreSQL server and a database on it**, reachable from the
   Jenkins controller (Jenkins writes from the controller, not from an agent).
   The plugin creates tables, never databases or schemas. Batch Control's
   automated tests run against PostgreSQL 15 and its end-to-end tests against
   PostgreSQL 17; other versions are not tested. Jenkins keeps one connection
   open per target, named `Jenkins Batch Control` in `pg_stat_activity`, with
   a connect timeout of 10 seconds and a statement timeout of 30 seconds.
3. **TLS on the server** (`ssl = on`), with a certificate that names the host as
   Jenkins connects to it (its common name or a subject alternative name) and
   is issued by an authority in the **Java trust store of the Jenkins
   controller**. The plugin checks the certificate there, as every other
   `https` connection of Jenkins does, and not in `~/.postgresql/root.crt` of
   the user Jenkins runs as, where the PostgreSQL driver looks by default. A
   connection without TLS is accepted only to a loopback address (`localhost`,
   `127.0.0.0/8`, `::1`).
4. **Password logins with `scram-sha-256`** for the role Jenkins writes with:
   the method `scram-sha-256` (recommended) or `md5` in `pg_hba.conf`. The
   plugin never sends the password in clear text. A server that asks for a
   clear-text password (method `password`), GSSAPI or SSPI gets no answer, and
   the connection is refused.

If the database's certificate comes from a private certificate authority, add
that authority to the trust store of the Java runtime Jenkins runs on, or to a
trust store Jenkins is started with, and restart Jenkins. A trust store given
with `javax.net.ssl.trustStore` replaces the default one for every `https`
connection Jenkins makes, so start from a copy of the JDK's own:

```bash
keytool -importkeystore -noprompt -srckeystore "$JAVA_HOME/lib/security/cacerts" -srcstorepass changeit \
  -destkeystore /var/lib/jenkins/truststore.p12 -deststoretype PKCS12 -deststorepass changeit
keytool -importcert -noprompt -alias audit-db-ca -file audit-db-ca.crt \
  -keystore /var/lib/jenkins/truststore.p12 -storetype PKCS12 -storepass changeit
# then start Jenkins with these Java options, for example in JAVA_OPTS:
#   -Djavax.net.ssl.trustStore=/var/lib/jenkins/truststore.p12
#   -Djavax.net.ssl.trustStorePassword=changeit -Djavax.net.ssl.trustStoreType=PKCS12
```

A **Database (MySQL / MariaDB)** target has requirements of its own; see
[MySQL and MariaDB targets](#mysql-and-mariadb-targets). A **Webhook** target
needs none of this; see [Webhook targets](#webhook-targets).

### 1. Prepare the database

Use two roles, so that the role Jenkins writes with cannot change past rows:

- an **owner** (`bc_owner` below), which a database administrator uses to create
  the tables and grant the rights. Its password never goes into Jenkins;
- a **writer** (`bc_writer` below), which Jenkins logs in as. It may read every
  `bc_*` table, add rows, and update the current tables, nothing more.

As a superuser, connected with `psql` to the database (`audit` here):

```sql
SET password_encryption = 'scram-sha-256';  -- the default since PostgreSQL 14
CREATE ROLE bc_owner LOGIN;
CREATE ROLE bc_writer LOGIN;
\password bc_owner
\password bc_writer
CREATE SCHEMA batch_control AUTHORIZATION bc_owner;
```

`\password` asks for each password and sends it to the server only in hashed
form. PostgreSQL lets every role connect to a new database by default; if your
database administrator revoked that, also run `GRANT CONNECT ON DATABASE audit
TO bc_writer;`.

**Create the tables as the owner** from the script that ships with the plugin,
`V1__tables.sql`. Take it from the release you run: in the repository it is
[`src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V1__tables.sql`](../src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V1__tables.sql)
(use the tag of your release), and in the plugin it is inside
`WEB-INF/lib/batch-control.jar`. In the script, `${schema}` stands for the
schema name:

```bash
# from the plugin installed on the controller
unzip -p "$JENKINS_HOME/plugins/batch-control/WEB-INF/lib/batch-control.jar" \
  io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V1__tables.sql > V1__tables.sql
# or from a downloaded batch-control.hpi
unzip -p batch-control.hpi WEB-INF/lib/batch-control.jar > batch-control.jar
unzip -p batch-control.jar io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V1__tables.sql > V1__tables.sql

sed 's/\${schema}/batch_control/g' V1__tables.sql > V1__batch_control.sql
psql -h audit-db.example.com -d audit -U bc_owner -v ON_ERROR_STOP=1 -f V1__batch_control.sql
```

The script creates the 13 tables of [Reading the copy](#reading-the-copy) and
records version 1 in `bc_schema_version`. Running it again changes nothing.

**Grant the writer its rights**, still as the owner:

```sql
SET search_path TO batch_control;

GRANT USAGE ON SCHEMA batch_control TO bc_writer;

-- SELECT on every table: the version check, the duplicate checks and the
-- comparison with the stored row read them.
GRANT SELECT ON bc_schema_version, bc_event, bc_source,
  bc_run, bc_change, bc_request_transition, bc_incident_transition,
  bc_run_request, bc_grant_request, bc_activation_request,
  bc_grant, bc_activation_state, bc_incident
  TO bc_writer;

-- INSERT on every table except bc_schema_version.
GRANT INSERT ON bc_event, bc_source,
  bc_run, bc_change, bc_request_transition, bc_incident_transition,
  bc_run_request, bc_grant_request, bc_activation_request,
  bc_grant, bc_activation_state, bc_incident
  TO bc_writer;

-- UPDATE on the current tables only.
GRANT UPDATE ON bc_source,
  bc_run_request, bc_grant_request, bc_activation_request,
  bc_grant, bc_activation_state, bc_incident
  TO bc_writer;
```

Never give the writer `DELETE` or `TRUNCATE` on any table, `UPDATE` on
`bc_event` or the history tables (`bc_run`, `bc_change`,
`bc_request_transition`, `bc_incident_transition`), or ownership of the
tables: with any of these, past rows could be changed or removed through the
credential Jenkins holds, and Test connection warns ([step
4](#4-test-the-connection)). `\dp batch_control.*` in `psql` lists the rights
as granted.

**Let the writer log in over TLS only**, from the controller's address, in
`pg_hba.conf`, then reload the configuration (`SELECT pg_reload_conf();`):

```text
# TYPE   DATABASE  USER       ADDRESS            METHOD
hostssl  audit     bc_writer  203.0.113.10/32    scram-sha-256
```

`203.0.113.10` stands for the address of your Jenkins controller. The owner
needs a line of its own only where your database administrator connects from.

When a later version of Batch Control ships a new table version, it brings a
migration script of its own. The writer cannot apply it, since it may not
create or alter tables, so the owner applies it the same way; Test connection
says when the tables are older than the plugin. Several Jenkins
controllers may write into the same tables: every row carries the controller's
instance id, and `bc_source` names each controller's URL. Upgrade them
together: once the tables are migrated, a controller whose Batch Control does
not know the new version stops writing to them
([Limitations](LIMITATIONS.md#record-export) item 88).

### 2. Store the role's password as a credential

Jenkins logs in with a **Username with password** credential of the system
store: username `bc_writer` and its password. Add it from the target's block
with **Add** next to **Credentials** ([step 3](#3-add-the-target)), or
beforehand on **Manage Jenkins → Credentials**. The dialog is the one described
for chat channels in [their step 2](#2-store-the-url-as-a-credential); pick the
kind **Username with password** instead of Secret text, and set **Scope** to
**System (Jenkins and nodes only)**. The dialog starts at Global, and with
Global any job can read the password and write rows of its own into the copy as
this role.

The field warns as soon as you choose a credential with scope Global, one that
cannot be found, or one that is not a Username with password credential. The
password is never shown, logged or recorded; to change it, change the
credential, and the next connection uses it.

### 3. Add the target

Open the Batch Control configuration (**Manage Jenkins → Batch Control**, or
**Batch Control → Configuration**), go to **Incidents and retention → Record
export**, choose **Add target** and then **Database (PostgreSQL)**.

![The Add target button of Record export, with its menu open above it: a Filter field, then three entries, Database (PostgreSQL), Database (MySQL / MariaDB) and Webhook, framed.](images/record-export-add-menu.png)

A new block starts with "New target. Nothing is sent until you save." Each field
has inline help.

| Field | Default | Meaning |
|---|---|---|
| Name | required | A label, for example `audit-main`: 1 to 64 letters, digits, `.`, `-` or `_`, not starting with `.`, and not a Windows device name (`CON`, `PRN`, `AUX`, `NUL`, `COM1` to `COM9`, `LPT1` to `LPT9`, in any letter case, with or without an extension). Names are compared without letter case, so `Audit` and `audit` cannot both be used. The name also names the file on the controller that keeps the target's position, and appears in the status, the warnings, the change history and every webhook batch. Renaming a target, even in letter case only, makes it a new target. |
| Host | required | The server's host name or IP address. The plugin builds the connection from the host, the port and the database itself; there is no JDBC URL and no extra driver setting. |
| Port | 5432 | 1 to 65535. |
| Database | required | The database of step 1, for example `audit`. |
| Schema | `batch_control` | A lower-case identifier: a letter or `_` followed by up to 62 lower-case letters, digits or `_`. The schema must exist. |
| TLS mode | verify-full | How the connection is protected; see below. |
| Credentials | required | The credential of step 2. |
| Records to send | all four | **Run records**; **Change records**; **Request state changes** (run, grant and activation requests, each time their status changes); **Grants, activation states and incidents**. At least one. A category selected later starts at the target's current position; **Resend** fills its past. |
| Include configuration diffs and console tails | off | When on, change records carry the configuration diff and incidents the console tail, the same masked text the History screens show. Their masking is best effort ([Limitations](LIMITATIONS.md#record-export) item 75): turn this on only when the database is protected as well as Jenkins is. |
| Enabled | on | Clear it to pause the target ([Operating a target](#operating-a-target)). |
| Start point | Everything retained | Where a new target starts ([step 5](#5-choose-the-start-point-and-save)). |

The TLS modes:

| Mode | What is checked |
|---|---|
| **verify-full** (default) | Encrypted; the certificate must be issued by an authority in the Java trust store, and must name the host. Use it wherever you can. |
| **verify-ca** | Encrypted; the certificate must be issued by an authority in the Java trust store, but the host name is not checked. That trust store usually holds the public certificate authorities, so a certificate any of them issued, for any name, passes. |
| **require** | Encrypted; the certificate is not checked at all. |
| **disable** | Not encrypted. Accepted only to a loopback address, where the connection never leaves the controller; a save with another host is refused. |

Use **verify-ca** and **require** only on a network you trust. With either, a
machine in the middle can pose as the database server, and the records it
accepts count as delivered without reaching the real database
([Limitations](LIMITATIONS.md#record-export) item 82).

### 4. Test the connection

**Test connection** connects with the values in the block, saved or not, and
writes nothing. It reports the TLS mode the connection used and the table
version, and checks the role's rights: `USAGE` on the schema first, then the
rights of step 1 on every `bc_*` table. It names each right the role lacks
together with its table, for example `SELECT on bc_event`, and each right it
should not have.

![A new Database target (PostgreSQL) block. Its status reads New target. Nothing is sent until you save. The fields hold Name audit-main, Host export-db, Port 5432, Database audit, Schema bc_main, TLS mode verify-full (default): encrypted, the certificate and host name are checked, and Credentials r32-pg-owner (e2e-32 PostgreSQL role bc_owner), with an Add button. Under Records to send, Run records, Change records, Request state changes and Grants, activation states and incidents are checked. Include configuration diffs and console tails is unchecked, with the note: Their masking is best effort. Leave this off unless the database is as protected as Jenkins. Enabled is checked. Start point offers Everything retained (2026-10 to now), selected, From a month and From now, with the note: Pending requests, active grants, activation states and open incidents are always sent. The start point cannot be changed after saving; Resend sends an earlier month later. A frame surrounds the Test connection button and its answer: Connected (TLS mode verify-full). Tables: none yet; this role may create them in schema bc_main.](images/record-export-new-database.png)

The screenshots in this section come from a test installation whose credential
belongs to the tables' owner, which may create the tables. Use the writer of
step 1 instead: with the owner's credential, Test connection warns that past
rows could be changed or removed through it.

| Answer | Meaning |
|---|---|
| "Connected (TLS mode verify-full). Tables: version 1; this role may insert and update them, and may not delete or change past rows." | Ready: the role has every right it needs, and none that could change past rows. Save. |
| "... This role lacks SELECT on bc_event, bc_run; INSERT on bc_source, which the plugin needs to write." | A grant of step 1 is missing; the answer names each missing right with its tables. A target saved like this stays "Not delivered" with SQL state 42501, and nothing is lost meanwhile. Without `SELECT` on `bc_schema_version`, the table version reads "Tables: present, version not readable." |
| "... This role may also *right* on *tables*, so past rows could be changed or removed through it. ..." | The role can write, but the copy is not protected: it has `DELETE`, `TRUNCATE`, or `UPDATE` on `bc_event` or a history table, for example because it owns the tables. Use the writer of step 1, or revoke those rights. |
| "... Missing tables: *tables*." | Some of the 13 tables exist and others do not, for example because a script was run only in part. Run the script of step 1 as the owner again; it creates only what is missing. |
| "Connected (...). This role lacks USAGE on schema *schema*, which the plugin needs to reach its tables. ..." | `GRANT USAGE ON SCHEMA` of step 1 is missing. Nothing else is checked until it is granted. |
| "Connected (...). Tables: none yet, and this role may not create them in schema *schema*. ..." | The schema is empty. Create the tables as the owner (step 1). |
| "Connected (...). Tables: none yet; this role may create them in schema *schema*." | The schema is empty and the role may create tables in it, so the plugin creates them at the first connection after the save. The role then owns them, with every right on them; that suits a trial, not an audit copy. |
| "Connected (...), but the schema *schema* does not exist. ..." | Create the schema (step 1), or correct the **Schema** field. |
| "Connected (...), but the check failed: SQL state *state*." | The check itself failed after connecting, for example because the connection dropped. The SQL state says why ([Troubleshooting record export](#troubleshooting-record-export)); choose **Test connection** again. |
| "Connected (...), but the tables are version 2; this plugin knows 1." | See [Troubleshooting record export](#troubleshooting-record-export). |
| "Could not connect (TLS mode *mode*): ..." | No connection was made; the SQL state or failure kind says why ([Troubleshooting record export](#troubleshooting-record-export)). |

### 5. Choose the start point and save

The start point decides what a new target receives first:

| Start point | Run and change records | Current state sent |
|---|---|---|
| **Everything retained** (the default; the option shows the months, for example "2026-10 to now") | Every record still kept, from the oldest retained month | Every stored request, grant, activation state and incident |
| **From a month** | From the beginning of that month, or of the oldest retained month if that is later | The open requests, grants and incidents, and those whose last activity is in that month or later |
| **From now** | Only records written after the save | The open requests, grants and incidents |

Pending requests, active grants, activation states and open incidents are always
sent, whatever the start point, so the copy knows about them before they next
change. History older than the target is not replayed step by step: each
request, grant, activation state and incident is sent once with what it keeps
about itself (when it was created and decided, by whom, its approver changes
and an incident's transitions).

Then choose **Save**. Nothing is sent before that. The save that adds the target
applies its start point once; afterwards the block shows it as a sentence, and
it cannot be changed. To send an earlier month later, use **Resend**. Moving the
start forward is not possible: to accept a gap, remove the target and add it
again later.

A save is refused, with nothing stored, when a target breaks a rule above, for
example a connection without TLS to a host that is not a loopback address: the
page comes back with what you entered and the reason at the top ("Nothing was
saved. Record export: ..."). After a successful save, the target connects,
sends the past records ("Sending past records", with the month reached and the
number of entities sent) and then shows "Delivering".

![The same target after saving. A frame surrounds its status: Delivering. Last delivered 2026-12-21 10:56:28 KST. Nothing unsent. The fields keep their values, and Start point now reads: Everything retained, chosen when the target was added. The start point cannot be changed; use Resend to send an earlier month again. The buttons Test connection and Resend… follow, and Add target is below the block.](images/record-export-entry.png)

### MySQL and MariaDB targets

A **Database (MySQL / MariaDB)** target writes the same 13 `bc_*` tables as a
PostgreSQL target, with the same names, columns and rules
([Reading the copy](#reading-the-copy)), into a MySQL or MariaDB database. The
setup follows the PostgreSQL steps above; this section gives what differs.

#### Before you start (MySQL and MariaDB)

1. **The MariaDB API plugin** (`mariadb-api`) **4.0.0 or later**. It carries
   MariaDB Connector/J, which connects to MySQL servers as well as to MariaDB
   servers; Batch Control bundles no driver, and does not use the MySQL API
   plugin. Install or update it from **Manage Jenkins → Plugins**. Its
   version starts with the driver's, for example `4.0.0-212.v0c55d89d2c44`.
   Until it is installed, **Add target** does not offer **Database (MySQL /
   MariaDB)**. An older version, such as `3.5.10-202.v20418813713a_`, lets
   Batch Control load and offers the kind, but no connection is ever made:
   Test connection and the target's status say "the MariaDB API plugin 4.0.0
   or later is required". 4.0.0 is the first driver that checks certificates
   only against the Java trust store ([Limitations](LIMITATIONS.md#record-export)
   item 90).
2. **A MySQL or MariaDB server**, reachable from the Jenkins controller. Tested
   end to end with **MySQL 8.4** and **MariaDB 11.4**, and by a shorter run
   (tables created, a run delivered, the TLS modes tried) with **MySQL 9.7**,
   **MariaDB 10.11** and **MariaDB 11.8**; Batch Control's automated tests run
   against MariaDB. Other versions are not tested. Connections time out after
   10 seconds and statements after 30 seconds.
3. **TLS on the server**, with a certificate that names the host as Jenkins
   connects to it and is issued by an authority in the **Java trust store of
   the Jenkins controller**, as for PostgreSQL ([Before you
   start](#before-you-start)). The plugin never presents a client certificate.
   A connection without TLS is accepted only to a loopback address.
4. **An account whose login method the plugin allows** (below): on MySQL,
   **verify-full** to any host that is not a loopback address.

#### TLS modes and login methods

The TLS modes are those of the PostgreSQL target ([step
3](#3-add-the-target)); the default is **verify-full**. The plugin sends the
password itself only inside TLS to a server whose host name was checked, or to
a loopback address; the other allowed methods never send it. So the login
method matters:

| Server and login method | verify-full | verify-ca, require | disable |
|---|---|---|---|
| MySQL 8.4 or 9, any account (`caching_sha2_password`, the default, or `mysql_native_password`) | Works | **Refused** to a host that is not a loopback address; works to a loopback address | Loopback address only |
| MariaDB, `mysql_native_password`, `ed25519` or `parsec` | Works | Works | Loopback address only |
| Clear-text password (`mysql_clear_password`), `sha256_password`, PAM (`dialog`), Kerberos, GSSAPI, Windows logins | Refused | Refused | Refused |

**Why MySQL needs verify-full:** a MySQL server asks every account to log in
with `caching_sha2_password` first, whatever method the account uses, and that
method can send the password itself, which the plugin allows only when the
host name was checked (verify-full) or the connection stays on the controller.
On MySQL 8.4 this holds for `mysql_native_password` accounts too, and MySQL 9
has no other method ([Limitations](LIMITATIONS.md#record-export) item 89).

The **TLS mode** field warns as soon as you choose verify-ca or require with a
host that is not a loopback address: "Every login to a MySQL server is refused
in this mode to a host that is not a loopback address, so MySQL needs
verify-full. MariaDB accounts using mysql_native_password, ed25519 or parsec
work in this mode." A refused login never sends the password, and says which
method the server asked for:

- in Test connection, for MySQL with verify-ca or require: "Could not connect
  (TLS mode require): the server asked for caching_sha2_password, which this
  plugin allows only with verify-full or to a loopback address, so MySQL needs
  verify-full to this host. ..." Choose verify-full;
- for a method never allowed: "Could not connect (TLS mode verify-full): the
  server asked for dialog, an authentication method this plugin does not
  allow. Give the account a method this plugin allows: mysql_native_password,
  ed25519 or parsec, or caching_sha2_password with verify-full or to a
  loopback address." Change the account's method;
- on a saved target, in the status: "Not delivered since ... Last failure: the
  server asked for dialog, an authentication method this plugin does not
  allow.", or for MySQL the `caching_sha2_password` text above without its
  explanation.

#### 1. Create the database, the tables and the accounts

Use an administrative account (for example `root`) to set up, and a separate
**writer** account (`bc_writer` below) for Jenkins, which may read every
`bc_*` table, add rows and update the current tables, nothing more. MySQL and
MariaDB have no schemas: the tables go directly into the database, so give the
copy a database of its own.

**Create the database** (`audit` here). Its name is a letter or `_` followed by
up to 63 letters, digits or `_`; on Linux servers the letter case matters:

```sql
CREATE DATABASE audit;
```

**Create the tables** from the script that ships with the plugin,
`V1__tables.sql`, taken from the release you run: in the repository it is
[`src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/mysql/V1__tables.sql`](../src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/mysql/V1__tables.sql)
(use the tag of your release), and in the plugin it is inside
`WEB-INF/lib/batch-control.jar`. In the script, `${collation}` stands for the
binary collation of the server, which tells upper from lower case and keeps
trailing spaces: **`utf8mb4_0900_bin` on MySQL**, **`utf8mb4_nopad_bin` on
MariaDB**.

Take the script out of the plugin, then run **only the two lines for your
server**: the `sed` line fills in its collation, and the client line runs the
result. The MySQL client is `mysql`; the MariaDB 11 client is `mariadb` (the
`mariadb:11.4` image, for example, has no `mysql` command). With `--ssl-ca`, both
client lines check the server's certificate and host name before the password
is sent. Without these options, the MySQL client connects with
`--ssl-mode=PREFERRED` and does not check the server at all; the MariaDB 11.4
client checks the server by default, but without `--ssl-ca` only through a
fingerprint derived from the password, which works only for
`mysql_native_password` and `ed25519` accounts. `audit-db-ca.crt` stands for
the file of the authority that issued the server's certificate.

```bash
# from the plugin installed on the controller
unzip -p "$JENKINS_HOME/plugins/batch-control/WEB-INF/lib/batch-control.jar" \
  io/jenkins/plugins/batchcontrol/ops/sql/mysql/V1__tables.sql > V1__tables.sql

# MySQL
sed 's/\${collation}/utf8mb4_0900_bin/g' V1__tables.sql > V1__mysql.sql
mysql --host=audit-db.example.com --user=root --password \
  --ssl-mode=VERIFY_IDENTITY --ssl-ca=audit-db-ca.crt audit < V1__mysql.sql

# MariaDB
sed 's/\${collation}/utf8mb4_nopad_bin/g' V1__tables.sql > V1__mariadb.sql
mariadb --host=audit-db.example.com --user=root --password \
  --ssl-verify-server-cert --ssl-ca=audit-db-ca.crt audit < V1__mariadb.sql
```

The MariaDB file on a MySQL server fails with `ERROR 1273 (HY000) ... Unknown
collation: 'utf8mb4_nopad_bin'`, and creates nothing.

The script creates the 13 tables and records version 1 in
`bc_schema_version`. Run again after it completed, it stops at that last
statement with a duplicate-key error, which changes nothing.

Instead of running the script, you may let the plugin create the tables
through an **owner** account with every right on the database
(`GRANT ALL ON audit.* TO ...`), in this order:

```sql
CREATE USER 'bc_owner'@'203.0.113.10' IDENTIFIED BY 'change-me' REQUIRE SSL;
GRANT ALL ON audit.* TO 'bc_owner'@'203.0.113.10';
```

1. Store the owner's user name and password as a credential, add the target
   with it ([step 2](#2-store-the-password-and-add-the-target)) and save. Test
   connection with the owner says "Tables: none yet; this account may create
   them in database audit." After the save, the plugin creates the 13 tables
   and the status shows "Delivering".
2. Create the writer and run its grants (the block below). They can only come
   now: a grant on a table needs the table.
3. Change the target's **Credentials** to the writer's, choose **Test
   connection** (it should give the ready answer of [step
   3](#3-test-the-connection-then-save)), and save. The target keeps its
   position.
4. Remove the owner's credential from Jenkins, and drop the owner account or
   keep it for the database administrator only.

**Create the writer and grant its rights**, after the tables exist (a grant
on a table needs the table). `203.0.113.10` stands for the address of the
Jenkins controller; `REQUIRE SSL` refuses the account's logins without TLS:

```sql
-- MySQL: caching_sha2_password, the default method. Needs verify-full.
CREATE USER 'bc_writer'@'203.0.113.10' IDENTIFIED BY 'change-me' REQUIRE SSL;
-- MariaDB: mysql_native_password, the default method there; ed25519 is also allowed:
--   INSTALL SONAME 'auth_ed25519';
--   CREATE USER 'bc_writer'@'203.0.113.10' IDENTIFIED VIA ed25519 USING PASSWORD('change-me') REQUIRE SSL;

-- SELECT on every bc_* table, INSERT on every one but bc_schema_version,
-- UPDATE on the current tables (bc_source among them), and nothing else.
GRANT SELECT                 ON audit.bc_schema_version      TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT         ON audit.bc_event               TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT         ON audit.bc_run                 TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT         ON audit.bc_change              TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT         ON audit.bc_request_transition  TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT         ON audit.bc_incident_transition TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT, UPDATE ON audit.bc_source              TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT, UPDATE ON audit.bc_run_request         TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT, UPDATE ON audit.bc_grant_request       TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT, UPDATE ON audit.bc_activation_request  TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT, UPDATE ON audit.bc_grant               TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT, UPDATE ON audit.bc_activation_state    TO 'bc_writer'@'203.0.113.10';
GRANT SELECT, INSERT, UPDATE ON audit.bc_incident            TO 'bc_writer'@'203.0.113.10';
```

Replace `change-me` with the password, or set it afterwards with
`ALTER USER`; a password typed into a statement may stay in the client's
history file. `SHOW GRANTS FOR 'bc_writer'@'203.0.113.10';` lists the rights as
granted.

`SELECT` and `INSERT` may also be granted on the whole database
(`ON audit.*`). **`UPDATE` may not:** granted on the database, it covers
`bc_event` and the history tables too. Never give the writer `DELETE`, `DROP`
(which also allows `TRUNCATE`), or `UPDATE` on `bc_event`, `bc_run`,
`bc_change`, `bc_request_transition` or `bc_incident_transition`: with any of
these, past rows could be changed or removed through the credential Jenkins
holds, and Test connection warns.

#### 2. Store the password and add the target

Store the writer's user name and password as a **Username with password**
credential with scope **System**, as in [step
2](#2-store-the-roles-password-as-a-credential). Then, under **Record export**,
choose **Add target → Database (MySQL / MariaDB)**. The block has the fields of
the PostgreSQL block ([step 3](#3-add-the-target)), with these differences:

| Field | Default | Meaning |
|---|---|---|
| Host | required | The server's host name or IP address; an IPv6 address is written as it is, for example `2001:db8::5`. There is no JDBC URL and no driver setting. |
| Port | 3306 | 1 to 65535. |
| Database | required | The database of step 1, for example `audit`. It must exist. |
| Schema | — | None: the database holds the tables. |
| TLS mode | verify-full | As above; verify-full for MySQL to any host that is not a loopback address. |

![A saved Database target (MySQL / MariaDB) block. A frame surrounds its status: Delivering. Last delivered 2026-12-21 18:33:20 KST. Nothing unsent. The fields hold Name my84, Host export-mysql, Port 3306, Database bc_my84, TLS mode verify-full (default): encrypted, the certificate and host name are checked, and Credentials r32-my-writer (e2e-32 MySQL account bc_writer), with an Add button; there is no Schema field. Under Records to send, Run records, Change records, Request state changes and Grants, activation states and incidents are checked. Include configuration diffs and console tails is unchecked, with the note: Their masking is best effort. Leave this off unless the database is as protected as Jenkins. Enabled is checked, with the note: A paused target sends nothing and keeps its position. Retention stays held for the months it has not received; removing the target releases them. Start point reads: Everything retained, chosen when the target was added. The start point cannot be changed; use Resend to send an earlier month again. The buttons Test connection and Resend… follow.](images/record-export-mysql.png)

#### 3. Test the connection, then save

**Test connection** connects with the block's values, saved or not, writes
nothing, and reports the TLS mode and the table version. It checks the
account's rights on every `bc_*` table, names each right the account lacks
with its table, and each right it should not have. The start point and the
save are as for PostgreSQL ([step 5](#5-choose-the-start-point-and-save)).

| Answer | Meaning |
|---|---|
| "Connected (TLS mode verify-full). Tables: version 1; this account may insert and update them, and may not delete or change past rows." | Ready. Save. |
| "... This account lacks SELECT on bc_event; UPDATE on bc_source, which the plugin needs to write." | A grant of step 1 is missing. A target saved like this stays "Not delivered", and nothing is lost meanwhile. |
| "... This account may also UPDATE on bc_run; DELETE on bc_event, so past rows could be changed or removed through it. ..." | The account can write, but the copy is not protected, for example because `UPDATE` was granted on the whole database. Revoke those rights. |
| "... Missing tables: *tables*." | Only some of the 13 tables exist. Run the script of step 1 again. |
| "Connected (...). Tables: none yet; this account may create them in database *database*." | The database is empty and the account may create the tables; the plugin creates them at the first connection after the save (the owner route of step 1). |
| "Connected (...). Tables: none yet, and this account may not create them in database *database*. ..." | Create the tables (step 1). |
| "Could not connect (...): ... The server refused the user name or the password." | Check the credential against the account, including the host part of the account (`'bc_writer'@'203.0.113.10'`). |
| "Could not connect (...): ... The database does not exist; ask a database administrator to create it." | Create the database (step 1), or correct **Database**. |
| "Could not connect (...): ... This account has no right on the database." | The grants of step 1 are missing. |
| "Could not connect (TLS mode verify-full): the TLS handshake failed: the server's certificate is not trusted by the Java trust store of the controller, or the server's TLS is not usable." | The certificate does not name the host as entered, or its authority is not in the Java trust store ([Before you start](#before-you-start)). |
| "Could not connect (...): the server does not offer TLS." | Turn on TLS on the server. |
| "Could not connect (...): the server asked for ..." | A login method the plugin refuses in this mode ([TLS modes and login methods](#tls-modes-and-login-methods)). |
| "Could not connect (...): the MariaDB API plugin 4.0.0 or later is required." | Update the MariaDB API plugin. |

When a later version of Batch Control ships a new table version, it brings a
MySQL migration script; apply it with the administrative account, as for
PostgreSQL ([step 1](#1-prepare-the-database)).

### Webhook targets

A webhook target suits a store that is not PostgreSQL, MySQL or MariaDB, or a
pipeline of your own: Jenkins posts the events as signed JSON batches of up to 100 events (and at
most 1 MiB) to a URL, and your receiver stores them. What the receiver does with
them is up to it; a receiver that wants the tables of [Reading the
copy](#reading-the-copy) applies the same rules as the database kind
([`DESIGN-RECORD-EXPORT.md` section 11](DESIGN-RECORD-EXPORT.md#11-the-tables)).

To add one:

1. Create two **Secret text** credentials with scope **System**, as for a chat
   channel ([step 2](#2-store-the-url-as-a-credential) there): one whose value
   is the receiver's URL, and one whose value is the signing secret, for
   example the output of `openssl rand -hex 32`. The URL must use `https`;
   `http` is accepted only to a loopback address (`localhost`, `127.0.0.0/8`,
   `::1`). The signing secret is required: the copy is only an audit record if
   the receiver can tell that a batch came from this Jenkins.
2. Under **Record export**, choose **Add target → Webhook**, and fill in
   **Name**, **URL credential** and **Signing secret credential**. The other
   fields are those of a database target ([step 3](#3-add-the-target)).
3. **Send test batch** signs and sends a batch with no events, with
   `X-Batch-Control-Event: export-test`, through the credentials chosen in the
   block, saved or not. It shows only the HTTP status, for example "HTTP 204:
   the receiver accepted the test batch.", or why nothing could be sent.
4. Choose the start point ([step 5](#5-choose-the-start-point-and-save)) and
   **Save**.

Each batch is a `POST` with these headers:

| Header | Value |
|---|---|
| `X-Batch-Control-Event` | `export`; `export-test` from the test button |
| `X-Batch-Control-Delivery` | A UUID for this request |
| `X-Batch-Control-Timestamp` | The Unix time, in seconds, at which the request was signed |
| `X-Batch-Control-Signature` | `sha256=` followed by the lowercase hex HMAC-SHA256, keyed with the signing secret, of the timestamp, a `.` and the body |

The body, schema version `1`:

```json
{
  "schema": 1,
  "source": { "instanceId": "<the Jenkins instance id>", "rootUrl": "https://jenkins.example.com/" },
  "target": "audit-copy",
  "events": [
    { "eventId": "runs/2026-12/000000048211-3f9a1c2e", "category": "RUN", "entity": "runRecord",
      "key": "etl/nightly#42", "op": "APPEND", "transition": null,
      "position": { "stream": "runs", "month": "2026-12", "offset": 48211 },
      "at": "2026-12-19T01:02:03Z", "data": { "...": "the run record, parameters masked" } },
    { "eventId": "entities/2026-12/000000009120-7b02d4e1", "category": "REQUEST", "entity": "runRequest",
      "key": "4b58b0bc-6d14-48ef-a402-664300e11d7d", "op": "UPSERT",
      "transition": { "from": "PENDING", "to": "APPROVED" },
      "position": { "stream": "entities", "month": "2026-12", "offset": 9120 },
      "at": "2026-12-19T01:00:41Z", "data": { "...": "the request after the change" } }
  ]
}
```

| Field | Meaning |
|---|---|
| `source.instanceId` | The Jenkins instance id; with `eventId`, it identifies an event |
| `eventId` | Stable across resends: `<stream>/<month>/<offset>-<hash>` for a record, `snapshot/<entity>/<key>/<hash>` for a current state sent by a start point or a resend. A different record never gets the id of another |
| `category` | `RUN`, `CHANGE`, `REQUEST` (run, grant and activation requests) or `ENTITY` (grants, activation states, incidents) |
| `entity`, `key` | What the event is about: `runRecord`, `changeRecord`, `runRequest`, `grantRequest`, `activationRequest`, `grant`, `activationState` or `incident`, and its key |
| `op` | `APPEND` (a run or change record), `UPSERT` (an entity after a change), `DELETE` (an entity removed by a change, such as the activation state of a deleted job), `SNAPSHOT` (a current state) |
| `transition` | `from` and `to` for an entity with a status, otherwise `null`. `from` is left out on a creation, and only there: when the first target is added, or one is added after a time with none, the plugin notes the status every entity has at that moment |
| `recovered` | Present, and `true`, only on an event rebuilt after a crash or a failed write ([Limitations](LIMITATIONS.md#record-export) item 73) |
| `previousKey` | On a rename or move, the old key |
| `position` | The stream, month and offset of a record; `null` for a snapshot |
| `at` | When the change happened (for a snapshot, when the entity was read), ISO 8601 in UTC |
| `data` | The record or entity after the change, under the plugin's field names in camelCase, masked. A change record with a diff carries `hasDiff: true`, and the diff itself only when the target includes diffs. When an event would exceed 1 MiB, its diff is cut and marked `diffTruncated: true`, then, if it is still too large, its console tail is cut and marked `logTailTruncated: true`. An incident's console tail can also arrive cut and marked so because the journal line of the change was kept within 1 MiB ([Limitations](LIMITATIONS.md#record-export) item 83) |

The receiver checks the signature over the raw body, refuses an old timestamp,
stores every event of the batch, and answers `2xx` only once all of them are
stored: a `2xx` is the promise that the whole batch is kept. Anything else, a
`3xx` (redirects are not followed), a `4xx`, a `5xx` or no answer in time, sends
the same events again after 2 seconds, 10 seconds, 1 minute and then every 5
minutes, without limit; a `429` with `Retry-After` is honoured up to that 5
minutes. Each attempt is signed when it is sent and carries a new
`X-Batch-Control-Delivery`, so recognise duplicates by `source.instanceId` and
`eventId`, never by the delivery id. Connection and answer timeouts are those
of the chat and webhook channels ([When a delivery
fails](#when-a-delivery-fails)). In Python:

```python
import hashlib
import hmac
import json
import time

MAX_AGE_SECONDS = 300  # each attempt, a retry included, is signed when it is sent


def is_authentic(secret: str, headers, body: bytes) -> bool:
    """headers: the request headers (a case-insensitive mapping in most frameworks);
    body: the raw request body, exactly as received, before any JSON parsing."""
    timestamp = headers.get("X-Batch-Control-Timestamp", "")
    signature = headers.get("X-Batch-Control-Signature", "")
    if not (timestamp.isascii() and timestamp.isdigit()):
        return False
    if abs(time.time() - int(timestamp)) > MAX_AGE_SECONDS:
        return False
    mac = hmac.new(secret.encode("utf-8"), timestamp.encode("ascii") + b"." + body, hashlib.sha256)
    return hmac.compare_digest("sha256=" + mac.hexdigest(), signature)


def handle(secret: str, headers, body: bytes, store) -> int:
    """Returns the HTTP status to answer. store: your storage, with transactions."""
    if not is_authentic(secret, headers, body):
        return 401
    batch = json.loads(body)
    instance_id = batch["source"]["instanceId"]
    with store.transaction():
        for event in batch["events"]:  # empty in a test batch
            # an event already stored is a normal duplicate: keep the first copy
            store.insert_if_absent(instance_id, event["eventId"], event)
    return 204  # only after every event is stored
```

`secret` is the signing credential's value exactly as stored.

- **Proxy.** A URL whose host is a loopback address is posted directly, never
  through the Jenkins proxy, so a batch for a receiver on the controller never
  leaves it. Any other host is reached through the proxy configured in Jenkins,
  if one is set, unless it is in the proxy's **No Proxy Host** list. Only
  record export posts to a loopback address directly: the chat and webhook
  channels treat it like any other host ([When a delivery
  fails](#when-a-delivery-fails)).
- **A receiver that writes PostgreSQL** has to replace U+0000 (`\u0000` in the
  JSON), which PostgreSQL `text` and `jsonb` cannot hold, for example with
  U+FFFD as the database kind does, and keep the event's id
  ([Limitations](LIMITATIONS.md#record-export) item 79).

### Reading the copy

The database kind writes 13 tables. Their names start with `bc_`, and their
columns are the plugin's field names in snake case, for example `decided_by`;
the full list of columns is in [`DESIGN-RECORD-EXPORT.md` section
11](DESIGN-RECORD-EXPORT.md#11-the-tables), and `\d batch_control.bc_run_request`
in `psql` shows one table. Every table has `instance_id`, the controller the
row came from.

In MySQL and MariaDB the tables have the same names and columns, and hold the
same rows; only the types differ. Times are `DATETIME(6)` in UTC, lists and
JSON values (`payload` among them) are `JSON`, long text is `LONGTEXT`, and
every text column uses the binary collation of step 1, so values that differ
only in letter case or trailing spaces stay distinct, as in PostgreSQL.
`bc_event` and `bc_activation_state` have one more column, `key_sha256`, the
SHA-256 of `event_id` or `job_full_name`, because those values can be longer
than a MySQL key allows; the tables are keyed on it, and the value keeps its own
column. `DESCRIBE audit.bc_run_request;` shows one table. The queries below
work on MySQL and MariaDB too; run them after `USE audit;` instead of
`SET search_path`.

| Table | Kind | One row per | Key |
|---|---|---|---|
| `bc_event` | raw, insert only | event written | `(instance_id, event_id)` |
| `bc_source` | current | controller (`root_url`, first and last seen) | `instance_id` |
| `bc_run` | history | run record | `(instance_id, event_id)`; `(instance_id, run_id)` is indexed but not unique |
| `bc_change` | history | change record | `(instance_id, change_id)` |
| `bc_request_transition` | history | request status change, with its `actor` | `(instance_id, event_id)` |
| `bc_incident_transition` | history | incident status change | `(instance_id, incident_id, at, status)` |
| `bc_run_request` | current | run request | `(instance_id, id)` |
| `bc_grant_request` | current | grant request | `(instance_id, id)` |
| `bc_activation_request` | current | activation request | `(instance_id, id)` |
| `bc_grant` | current | grant | `(instance_id, id)` |
| `bc_activation_state` | current | job | `(instance_id, job_full_name)` |
| `bc_incident` | current | incident | `(instance_id, id)` |
| `bc_schema_version` | meta | applied table version | `version` |

- **History tables only grow.** Each run record, change record and status
  change is one row, and is never changed.
- **Current tables hold the latest state.** An event replaces a row only when it
  is newer than the event the row came from, so batches sent again, in any
  order, leave the same rows. Each current row names that event in
  `last_event_id` and `last_event_at`.
- **Nothing is deleted.** An entity removed in Jenkins by a change, such as the
  activation state of a deleted job, gets `deleted_at`; a renamed or moved job
  gets a row under its new name, with `previous_key`. Records that Jenkins
  deletes at the end of its retention period stay in the copy; the deletion
  shows only as a `RETENTION` row in `bc_change`.
- **`bc_event` is the raw record.** It holds every event as received, in
  `payload` (`jsonb`). A reviewer who doubts a current row reads the
  `bc_event` rows behind it.
- **Request decisions.** `bc_request_transition` has one row per status change
  of a run, grant or activation request (`request_kind` `RUN`, `GRANT` or
  `ACTIVATION`), with `from_status`, `to_status` and `actor`: the requester on
  creation, the user who decided (`decided_by`) on a decision, and empty when
  the change records no user, as for an expiry. `from_status` is empty for a creation.
- **Times** are `timestamptz`. **Parameters** are the masked text the plugin
  shows, never typed values. The character U+0000, which PostgreSQL cannot
  store, is written as U+FFFD ([Limitations](LIMITATIONS.md#record-export)
  item 79).
- **Cut diffs and console tails** (on a target that includes them).
  `bc_change.diff_truncated` is `true` when a diff was cut to keep its event
  within 1 MiB. A cut console tail has no column of its own:
  `bc_incident.log_tail` holds what was kept, and only the event in
  `bc_event.payload` says `"logTailTruncated": true`.

The examples below use the schema `batch_control`. With several controllers in
one database, add `instance_id` to every join and filter; `bc_source` maps it to
the controller's URL.

**Who approved run 42 of `etl/nightly`?**

```sql
SET search_path TO batch_control;

SELECT r.run_id, r.started_at, r.result, r.started_by,
       q.requester, q.reason, q.decided_by, q.decided_at, q.decision_comment
FROM bc_run r
LEFT JOIN bc_run_request q ON q.instance_id = r.instance_id AND q.id = r.run_request_id
WHERE r.job_full_name = 'etl/nightly' AND r.build_number = 42
ORDER BY r.started_at;
```

A run with no request (empty `requester`) was not started through an approved
run request. More than one row means the job was deleted and created again
under the same name, or its build numbers were reset: `started_at` tells the
runs apart.

**What happened to one request, step by step?**

```sql
SELECT at, from_status, to_status, actor, recovered
FROM bc_request_transition
WHERE request_kind = 'RUN' AND request_id = '4b58b0bc-6d14-48ef-a402-664300e11d7d'
ORDER BY at;
```

**Every change record whose target is the job `etl/nightly`:**

```sql
SELECT at, change_type, changed_by, grant_id, detail, has_diff
FROM bc_change
WHERE target = 'etl/nightly'
ORDER BY at;
```

`grant_id` names the permission window the change was made under; join it to
`bc_grant.id`, and `bc_grant.grant_request_id` to `bc_grant_request.id`, for who
asked and who approved.

**Requests still pending:**

```sql
SELECT 'RUN' AS kind, id, job_full_name AS subject, requester, approvers, created_at
  FROM bc_run_request WHERE status = 'PENDING'
UNION ALL
SELECT 'GRANT', id, scope_full_name, requester, approvers, created_at
  FROM bc_grant_request WHERE status = 'PENDING'
UNION ALL
SELECT 'ACTIVATION', id, job_full_name, requester, approvers, created_at
  FROM bc_activation_request WHERE status = 'PENDING'
ORDER BY created_at;
```

**The raw events behind a current row:**

```sql
SELECT at, op, transition_from, transition_to, recovered, payload
FROM bc_event
WHERE entity = 'runRequest' AND entity_key = '4b58b0bc-6d14-48ef-a402-664300e11d7d'
ORDER BY at, stream_month, stream_offset;
```

**Join keys**, each together with `instance_id`:

| From | To |
|---|---|
| `bc_run.run_request_id` | `bc_run_request.id` |
| `bc_run_request.executed_run_id`, `bc_incident.run_id`, `bc_incident.resolved_by_run_id` | `bc_run.run_id` |
| `bc_run_request.incident_id` | `bc_incident.id` |
| `bc_grant.grant_request_id` | `bc_grant_request.id` |
| `bc_change.grant_id` | `bc_grant.id` |
| `bc_activation_state.request_id` | `bc_activation_request.id` |
| `bc_request_transition.request_id` | `bc_run_request.id`, `bc_grant_request.id` or `bc_activation_request.id`, by `request_kind` |
| `bc_incident_transition.incident_id` | `bc_incident.id` |
| `event_id` of a history row, `last_event_id` of a current row | `bc_event.event_id` |

A `run_id` (`<job>#<build>`) can match more than one `bc_run` row, when a job
was deleted and created again under the same name or its build numbers were
reset. Join a request to its run through `bc_run.run_request_id`, which a
single run carries, rather than through `executed_run_id`.

### Operating a target

Each saved target's block starts with its status:

| Status | Meaning |
|---|---|
| **Delivering** | "Last delivered" names the last batch confirmed; "Nothing unsent" or "Sending the newest records" follows. |
| **Sending past records** | A start point or a resend is in progress, with the month reached and, while the current states are sent, a count and a progress bar. |
| **Not delivered** | Since when, how many batches in a row failed, the last failure (an HTTP status, an SQL state, or a fixed failure kind such as "cannot connect"), and how long the batch now being retried has been failing ("Failing for 3 hr 12 min."), counted from its first failed attempt. |
| **Paused** | "Nothing is sent. The target keeps its position." |

Below that first line, each only when it applies:

- "The target is stopped: it makes no further attempt until Retry now, a
  configuration save or a restart of Jenkins. Update Batch Control to a version
  that knows these tables.", for a target stopped by tables of a newer version
  ([Troubleshooting record export](#troubleshooting-record-export)).
- "It lost its position, so it sends again from 2026-11, the oldest retained
  month.", when the first line does not already say so (the third warning
  below).
- "Holding retention for 2026-10.", the months older than the retention period
  that retention keeps for this target.
- "Since Jenkins started, 2 over-long records (larger than 1 MiB) were skipped
  and not sent. The controller log names the file and position of each."
  ([Limitations](LIMITATIONS.md#record-export) item 83).

The status never shows a password, a URL or a secret. Since when, the batches
in a row, "Failing for", "Last delivered" and the count of skipped records are
kept in memory: they start again when Jenkins restarts
([Limitations](LIMITATIONS.md#record-export) item 87).

![The audit-main block while its database is stopped. A frame surrounds the red status: Not delivered since 2026-12-21 13:30:47 KST (3 batches in a row). Last failure: SQL state 08001. Failing for 33 sec. Another frame surrounds the Retry now button, next to Resend…, below Test connection.](images/record-export-not-delivered.png)

- **Retry now** is shown while the target is not delivering. It sends the
  pending batch at once instead of waiting for the next attempt, which after a
  few failures is up to 5 minutes away. It changes nothing else and is not
  recorded. Right after a database comes back, connections can still fail for
  some seconds, and a failed retry waits for the next attempt again: choose
  **Test connection** first, and **Retry now** once it says "Connected". On a
  target stopped by tables of a newer version, Retry now makes exactly one
  attempt, and the target stops again if the tables are still newer
  ([Troubleshooting record export](#troubleshooting-record-export)).
- **Resend…** asks for a month among those still retained and sends that
  month onwards again, with the current state of every request, grant,
  activation state and incident. Events the target already has are ignored. It
  acts on the saved target, so save your changes first. Use it to fill the past
  of a category selected later, to give a target that started "From now" an
  earlier month, or to refill a database restored from an older backup. A
  resend is recorded as a `CONFIG_CHANGE` naming the target and the month.

![The dialog Resend records to audit-main?, with a From month list showing 2026-11 and the text: The target goes back to the beginning of that month and sends the current state of every entity again. Events the target already has are ignored. The resend is recorded in the change history. Below, the buttons Cancel and Resend.](images/record-export-resend.png)

- **Pausing.** Clear **Enabled** and save. A paused target sends nothing and
  keeps its position, so it resumes where it stopped when you enable it again.
  It keeps holding retention: what it has not received is not deleted, and the
  disk grows while it stays paused.
- **Changing a target.** A new host, port, database, schema, TLS mode,
  credential, URL or set of records keeps the target's position. A category
  selected later starts at the current position, and a target pointed at
  another database or schema sends it only what follows; **Resend** fills the
  past. The start point cannot be changed, and a new name makes a new target.
- **Removing a target.** Choose the block's **×** and save. When the target has
  records it has not received, or holds retention, a confirmation says that
  those records will not be sent and which months' hold is released at the next
  retention run. Its tables and rows in the database stay. Added again later,
  it is a new target with its own start point, and the events the copy already
  has are ignored.

**Manage Jenkins** shows administrators three warnings about targets, each with
a **Review record export** button that opens the configuration:

1. **A target is behind**: three batches in a row failed, a batch has been
   failing for more than an hour, counted from its first failed attempt (a
   restart counts again), or tables of a newer version stopped the target. A
   stopped target is listed at once, and its line ends "The target is stopped:
   it makes no further attempt until Retry now, a configuration save or a
   restart of Jenkins." Nothing is lost. Read the last failure in the target's
   status, fix the cause ([Troubleshooting record
   export](#troubleshooting-record-export)), then use **Test connection** and
   **Retry now**. The warning goes once the target delivers again.

   ![The warning on Manage Jenkins: Batch Control: these record export targets are behind, so the external copy is missing recent records. Nothing is lost: they are sent when the target accepts them again. A frame surrounds the first line: Target audit-main: not delivered since 2026-12-21 13:30:47 KST (3 batches in a row). Last failure: SQL state 08001. Failing for 32 sec. A second line says the same of target audit-diffs. A Review record export button and a close button (×) are on the right.](images/record-export-monitor-behind.png)

2. **Retention is held**: a target has not received something older than the
   retention period, so retention keeps it, and writes no `RETENTION` record
   for it, until the target has. What is kept: each month older than the
   period that holds records or an incident the target has not received (and,
   while the target is still sending current states after its start point or
   a resend, every month that holds an incident), and each closed request,
   grant or incident it has not received. The warning, and a line under
   **Retention period**, name each hold in the same words:

   - "Retention is keeping 2026-10 for record export target m-held, which has
     not received it yet."
   - "At its last run, retention kept 3 closed requests, grants or incidents
     for record export target m-held, which has not received them yet."

   The second line counts what the last retention run kept; retention runs
   once a day, and a target that has caught up since is left out
   ([Limitations](LIMITATIONS.md#record-export) item 86). Get the target
   delivering again, or enable it if it is paused. To accept the gap instead,
   remove the target; there is no "skip to now".

   ![The warning on Manage Jenkins: Batch Control: retention is keeping records that a record export target has not received, so disk use grows until it does. A frame surrounds the line: Retention is keeping 2026-10 for record export target m-held, which has not received it yet. Below: To accept the gap, remove the target. It can be added again later with its own start point. A Review record export button and a close button (×) are on the right.](images/record-export-monitor-held.png)

3. **A target lost its position**: the file on the controller that records how
   far the target has got is missing or unreadable, or no longer matches the
   record files, for example after `$JENKINS_HOME` was restored from a backup.
   The target then sends again from the oldest retained month, never from its
   start point, so nothing is skipped; the copy ignores what it already has.
   Nothing needs doing: expect a burst of sending, and retention held, until the
   target has caught up. No change record is written, since nobody changed the
   configuration.

   ![The warning on Manage Jenkins, framed: Batch Control: record export target k-lost lost its position, so it is sending again from 2026-11, the oldest retained month. Events it already has are ignored; nothing is skipped. A Review record export button and a close button (×) are on the right.](images/record-export-monitor-lost.png)

While a target is down, its records wait in Batch Control's own files, and the
disk grows with how long it stays down; the retention warning is the signal.
Keep the files under `$JENKINS_HOME/batch-control/export/` as they are: they
hold the targets' positions and the journal of entity changes. Sending resumes
by itself after a restart. Each failed batch is logged at `WARNING` (logger
`io.jenkins.plugins.batchcontrol.ops.export`) with the target and the failure,
never a password, URL or secret, and so is each skipped record, with its
stream, month and byte offset. The PostgreSQL driver logs under
`org.postgresql`, MariaDB Connector/J under `org.mariadb.jdbc`. To look into a
MySQL or MariaDB connection, add a log recorder for `org.mariadb.jdbc` at
`FINE`. Do not use `FINEST` or `ALL` there: at that level the driver writes
every packet it exchanges into the Jenkins log, so the content of the exported
records, for example the reason of a run request, ends up in the log (the
password does not). Remove the recorder when you are done.

### Record export in Configuration as Code

The targets round-trip through JCasC under `unclassified: batchControl:
exportTargets:`, one entry per target with the symbol `database` (PostgreSQL),
`mysql` (MySQL / MariaDB) or `webhook`.

| Field | Values |
|---|---|
| `name` | As in [step 3](#3-add-the-target) |
| `categories` | A list of `RUN`, `CHANGE`, `REQUEST`, `ENTITY`; all four when left out |
| `includeDiffs` | `true` or `false` (default) |
| `startPoint` | `ALL_RETAINED` (default), `FROM_MONTH` with `startMonth: "YYYY-MM"`, or `NOW` |
| `enabled` | `true` (default) or `false` |
| `host`, `port`, `database`, `schema`, `credentialsId` | `database` only; `port` defaults to 5432, `schema` to `batch_control` |
| `tlsMode` | `database` only: `VERIFY_FULL` (default), `VERIFY_CA`, `REQUIRE`, or `DISABLE` (loopback only) |
| `host`, `port`, `database`, `tlsMode`, `credentialsId` | `mysql` only, as for `database`; `port` defaults to 3306, and there is no `schema` |
| `credentialsId`, `signingCredentialsId` | `webhook` only: the URL and the signing secret, both Secret text |

```yaml
credentials:
  system:
    domainCredentials:
      - credentials:
          - usernamePassword:
              scope: SYSTEM
              id: "audit-db-writer"
              username: "bc_writer"
              password: "${AUDIT_DB_WRITER_PASSWORD}"
          - string:
              scope: SYSTEM
              id: "siem-export-url"
              secret: "${SIEM_EXPORT_URL}"
          - string:
              scope: SYSTEM
              id: "siem-export-hmac"
              secret: "${SIEM_EXPORT_HMAC}"
unclassified:
  batchControl:
    exportTargets:
      - database:
          name: "audit-main"
          host: "audit-db.example.com"
          database: "audit"
          schema: "batch_control"
          tlsMode: VERIFY_FULL
          credentialsId: "audit-db-writer"
          startPoint: ALL_RETAINED
      - webhook:
          name: "siem"
          credentialsId: "siem-export-url"
          signingCredentialsId: "siem-export-hmac"
          categories: [REQUEST, ENTITY]
          startPoint: NOW
```

The notes of the chat channels' [Configuration as
Code](#configuration-as-code) apply here too: the example is a fragment to merge
into your existing file, and `credentials: system: domainCredentials:` replaces
every credential of the system store. Besides:

- The form's rules apply to an import: a bad or duplicate name, `DISABLE` to a
  host that is not a loopback address, or a webhook without a signing secret
  makes the import fail and leaves the list unchanged.
- A file that declares `exportTargets` sets the list to exactly those targets:
  a target added in the UI and missing from the file is removed when the file
  is applied, with its position, and a target renamed in the file is a new
  target.
- The start point is applied once, by the import that adds the target. Applying
  the same file again, at every start for example, keeps the target's position
  and never applies its start point again.

### Troubleshooting record export

The target's status, and Test connection, name the failure: an HTTP status, an
SQL state (the database's five-character error code), or a fixed failure kind.
The rows that say "MySQL / MariaDB target" are for that kind; the other
database rows are for PostgreSQL.

| What you see | Cause | Fix |
|---|---|---|
| SQL state `28P01` | The server refused the user name or password. | Check the credential's username and password against the role, and that the role has a password stored for `scram-sha-256`. |
| SQL state `42501` | The role lacks a right: on the schema, on a table, or, with an empty schema, to create the tables. | **Test connection** names each missing right with its table; grant the rights of [step 1](#1-prepare-the-database), or create the tables as the owner. Then **Retry now**. |
| SQL state `08004`, "The server refused the connection: it may not offer TLS, or it asked for the password in clear text, ..." | The server has TLS off, or `pg_hba.conf` asks this role for `password`, GSSAPI or SSPI, which the plugin never answers. | Turn on `ssl` on the server, and use a `hostssl` line with `scram-sha-256` (or `md5`) for the role. |
| SQL state `08001`, or "cannot connect" | No connection: the server is down, or the host, the port, a firewall or a name lookup is wrong. Seen while the database is stopped. | Check that the controller reaches the host and port. Once the server is back, **Test connection**, then **Retry now**. |
| "Could not connect (TLS mode verify-full): SQL state 08006." with a `Server name validation failed` line from `org.postgresql` in the Jenkins log | The certificate does not name the host as entered. | Enter the host name the certificate names, or have the certificate reissued with this name. Do not fall back to `verify-ca` or `require` on a network you do not trust. |
| A verify mode cannot connect, while `require` can | The certificate's issuer is not in the Java trust store of the controller. | Add the authority to that trust store and restart Jenkins ([Before you start](#before-you-start)). A file under `~/.postgresql/` is not read. |
| "tables are version 2; this plugin knows 1", and "The target is stopped: it makes no further attempt until Retry now, a configuration save or a restart of Jenkins. Update Batch Control to a version that knows these tables." | The tables are newer than this plugin, for example because another controller writing to the same schema runs a newer Batch Control and migrated them. The target stops at once and is listed on the behind warning; its records wait on the controller ([Limitations](LIMITATIONS.md#record-export) item 88). | Upgrade Batch Control on this controller; the restart that completes the upgrade resumes the target. Or give this controller a schema of its own, as a new target: a changed schema keeps a target's position, so the new schema would get only what follows. |
| "the schema ... does not exist" | No schema of that name in the database. | Create it ([step 1](#1-prepare-the-database)) or correct **Schema**. |
| "the PostgreSQL API plugin is not installed" | The plugin that carries the driver was removed or never installed. The saved target stays in the list. | Install the PostgreSQL API plugin. |
| "the PostgreSQL driver cannot refuse a clear-text password (it needs 42.7.11 or later)" | The driver found is older than 42.7.11. No connection is made. | Update the PostgreSQL API plugin. |
| "the MariaDB API plugin is not installed" | MySQL / MariaDB target: the plugin that carries the driver was removed or never installed. The saved target stays in the list. | Install the MariaDB API plugin, 4.0.0 or later. |
| "the MariaDB API plugin 4.0.0 or later is required" | MySQL / MariaDB target: the installed MariaDB API plugin is older than 4.0.0. No connection is made. | Update the MariaDB API plugin. |
| "the server asked for caching_sha2_password, which this plugin allows only with verify-full or to a loopback address, so MySQL needs verify-full to this host" | MySQL target with verify-ca or require to a host that is not a loopback address. Nothing was sent. | Choose verify-full ([TLS modes and login methods](#tls-modes-and-login-methods)). |
| "the server asked for *method*, an authentication method this plugin does not allow" | MySQL / MariaDB account with a method the plugin never uses, such as `sha256_password` or PAM (`dialog`). Nothing was sent. | Give the account `caching_sha2_password` (MySQL, with verify-full), `mysql_native_password`, `ed25519` or `parsec`. |
| "the TLS handshake failed: the server's certificate is not trusted by the Java trust store of the controller, or the server's TLS is not usable" | MySQL / MariaDB target: the certificate does not name the host as entered, or its authority is not in the Java trust store. | As for PostgreSQL: enter the host name the certificate names, or add the authority to the trust store and restart Jenkins. |
| "credential not found", "not a Username with password credential" | The credential was deleted, or is of another kind. | Choose a Username with password credential with scope System. |
| Webhook `HTTP 401` (or `403`) | The receiver refused the signature: another signing secret, a signature computed over parsed JSON instead of the raw body, or a timestamp it found too old. | Compare the secret at both ends and check the receiver against the example above; **Send test batch** shows the answer at once. |
| Webhook `HTTP 429` | The receiver asks Jenkins to slow down. | Nothing: the batch is sent again after `Retry-After`, at most 5 minutes later. If it persists, give the receiver more capacity. |
| Webhook `HTTP 3xx` | Redirects are not followed. | Store the final URL in the URL credential. |
| "Since Jenkins started, 2 over-long records (larger than 1 MiB) were skipped and not sent." | A record line longer than 1 MiB, which the History screens and the CSV exports skip too. The target moves past it. | Nothing to fix in the target. The `WARNING` in the log names the stream, the month and the byte offset of each; read the line there if you need it ([Limitations](LIMITATIONS.md#record-export) item 83). |

## Limitations

The part that changes decisions; the complete list, with the reasoning, is in
[`LIMITATIONS.md`](LIMITATIONS.md).

### Administrators are recorded, not stopped

`Overall/Administer` implies every Batch Control permission, so an administrator
can approve their own requests (unless *Allow administrators to approve their
own requests* is off), switch either control off, clear a job's switches or
change the strategy; each is recorded, and stopping it is out of scope. The
gates do apply to them: on a job that requires approval their Direct Build, REST
build or Replay is refused, so they run it through a request too, and the
activation gate holds unattended runs of a job that is not activated.

### Turning change control off cuts off work in progress

Every open window is revoked at once (each revocation recorded), and a user
mid-change must request a new one once the control is back on ([step
1](#1-turn-on-what-you-need)).

### A refused configuration change still shows Jenkins' own 403

Without an active window, opening or saving a job configuration gives the stock
"missing the Job/Configure permission" page, which the plugin deliberately does
not intercept: it says nothing about windows, and looks the same to a user who
never had one and to one whose window just expired. The plugin instead puts
**Request Change Permission** on the job's sidebar before the 403, and keeps the
remaining time, expiry history and re-request link on the Grants screen.
Deleting is the exception: the plugin's own refusal says that an approved
`DELETE` window is needed, points a user who may request windows to the Grants
screen and tells anyone else to ask an administrator; for a folder, multibranch
project or organization folder it says that no window can allow it.

### A permission window covers one item

A window names one job or folder, so a change spanning several jobs needs a
window for each. `CREATE` never works at the Jenkins root, and no window can
delete or move a folder of any kind, because core deletes everything inside one
without checking it. A window follows its item ([Change
control](#change-control)), but:

- one that cannot follow for certain (its file cannot be updated with the new
  name, or another item took one of the names involved) ends, recorded with the
  reason "it could not follow its item", and its holder requests it again;
- the new name is shown only to users who may read the item where it is now;
  anyone else, the holder and the approvers included, sees the approved name
  marked "moved; its new location is not visible to you", as does the expiry
  e-mail;
- if, at startup, the change records written since the oldest open window was
  granted cannot all be read back (one damaged line is enough), every open
  window ends with the reason "its state could not be confirmed at startup";
- apart from Batch Control's storage refusing writes until a restart, one gap
  remains: an item replaced on disk outside Jenkins and then reloaded fires no
  item event, so a window naming it applies to the replacement. That needs
  file-system access; reloading a single item needs only `Item/Configure` on it,
  not `Overall/Administer` ([item
  11](LIMITATIONS.md#the-authorization-strategy)).

### A `CONFIGURE` window confers whatever Jenkins implies from `Item/Configure`

On the plugin set this project is built against: `Item/ExtendedRead` (which
reads `config.xml`), `Credentials/UseItem` and `Run/Replay`, and any installed
plugin can add a permission implied by `Item/Configure`. A standing matrix entry
confers the same, but a window is approved by a non-administrator shown only the
word `CONFIGURE`. Mind `Run/Replay`: run control still refuses a replay of a job
that requires approval, but on a job without run control a window holder can
replay a build with a modified Pipeline script.

### No window allows renaming a job or folder

Not a `CONFIGURE` window, not `DELETE` and `CREATE` windows combined (core's
other rename path), and not the Configure a `CREATE` window's holder keeps on
what they created. Otherwise, under role-strategy, whose item roles match full
names by pattern, a holder could rename a job or a folder and its contents into
one of their own patterns and keep that role after the window ended. The cost:
renaming needs an administrator or the user's own permissions ([Change
control](#change-control)). Jenkins still shows **Rename** to a window holder;
the refusal appears on the rename page for any URL form (encoded ones and core's
`doRename` included) and is recorded as a `GRANT_VIOLATION` (once per minute for
the same attempt).

### On an item a grant has touched, only an administrator can widen authorization

A Pipeline `properties` step saves authorization entries whatever account the
build runs as, so a `CONFIGURE` holder could keep access after the window ends.
While change control is on, Batch Control guards every item under an active
grant and every item changed under a grant (including a Pipeline job on which a
grant holder ran a Replay, a Pipeline Rebuild or a Restart from Stage), together
with everything below it.

- On a guarded item any change that widens access is put back and recorded,
  whoever makes it (an HTTP save gets a 403 message), except a save made over
  HTTP (web UI, `config.xml` POST, REST or CLI over HTTP) by an
  `Overall/Administer` holder. So a Jenkinsfile, Job DSL, JCasC or non-HTTP CLI
  change that widens authorization is put back even for an administrator (CLI
  over WebSocket or SSH included); use the web UI or the CLI over HTTP.
- A Pipeline build whose save was put back names the reverted entries in its
  log; a save whose build cannot be identified (a seed job saving another job, a
  Freestyle build) gets only the change record.
- A changed item stays guarded until **Mark as reviewed**: administrators use
  the Manage Jenkins monitor, which lists the waiting items; users with native
  Configure and `BatchControl/Request` use a job's Batch Control page (without
  `Request` it is not shown, so they ask an administrator). Folders, multibranch
  projects and organization folders have no such page, so only an administrator
  reviews them. A review writes `GUARD_REVIEWED`; an ordinary save is not one.
- Items no grant touched are unaffected; deleting a guarded item and re-creating
  it under the same name drops the guard.

### Run builds under a low-privilege account as well

A build running as SYSTEM or as an account with Configure can change whatever
that account may. Set Authorize Project's global default build authorization to
an account without Configure, for example **Run as Specific User** with a
dedicated build account that has neither `Overall/Administer` nor
`Item/Configure`, nor Configure on folders or jobs. **Run as the user who
triggered the build** is safe only with such a fallback, since timer and SCM
builds have no triggering user and would run as SYSTEM. A per-job strategy is
not enough: anyone who can configure the job, a window holder included, can
remove it. While change control is on and builds can run as SYSTEM or as an
account with Configure, the monitor says so, and a pending `CONFIGURE` request's
page warns its approvers and `BatchControl/Manage` holders. The check reads the
build account's permissions at the Jenkins root only (Configure on a folder or
job goes undetected), cannot judge authenticators that decide by job type,
folder or caller, and is cached for five minutes, except that replacing the
authenticators through the security configuration updates it at once.

### Grants work through Batch Control's own strategy variants

Any strategy other than the two variants ([step
2](#2-select-a-batch-control-authorization-strategy)) gets run control and
recording only, and a monitor says so. role-strategy must be 927 or newer, the
release with the redesigned **Assign Roles** page. The variant's descriptor
forwards to role-strategy's own methods instead of copying them, so validation
behaves as on the plain strategy, and a regression test fails Batch Control's
build if a later role-strategy release breaks it.

### Converting from the global matrix strategy turns on per-item permissions

The built-in global "Matrix-based security" ignores the authorization properties
saved on jobs, folders and agents. After converting to **Batch Control:
Project-based Matrix Authorization Strategy**, which grants need, all of them
take effect, stale ones included, and anyone with `Item/Configure` on an item
can edit its permissions. The monitor's **Install the Batch Control variant**
button, the explicit step, says the same. Review the properties first.

### A protected job refused at queue entry fails its caller

A Pipeline `build` step that hits the gate ends the upstream job as `FAILURE`,
even with `wait: false`. That is Jenkins' behaviour, not a choice made here.

### Plan for the new-job lock and activation before enabling run control

The lock overwrites what the creation payload supplied ([step
4](#4-configure-jobs)), so a Job DSL or JCasC definition pinning `blockTimer:
false` is not idempotent against a fresh creation and seems ignored, and the job
starts not activated, which only an approved `ACTIVATE` request changes. A
generated nightly job therefore misses its first night, but not silently: its
page says it is not activated (naming `blockTimer`/`blockUpstream` while a
switch is on), each refusal writes a `TRIGGER_BLOCKED` record, and the
controller log gets a line at most hourly per job. It needs a second pass to
clear the switches and an approver to activate it.

### Some re-run links stay visible on a job that requires approval

Jenkins' build link (relabelled **Direct Build (needs approval)**), Pipeline's
**Replay** and its own **Rebuild** on a build page, and naginator's **Retry**
are drawn for everyone with the underlying permission, and Batch Control cannot
remove them. A click is refused and nothing is queued; the job and build pages
explain why and point to **Request Run**, and a refused Pipeline **Rebuild**
shows the "Approval required" page and is recorded. On a job without parameters,
**Direct Build (needs approval)** gets only Jenkins' toast, which wrongly
suggests retrying, and that first click writes no record. The rebuild plugin's
**Rebuild**, a different link, is hidden.

### Other plugins' build buttons fail with their own generic message

A refused run from naginator's Retry, Rebuild or Rebuild Last where shown, or
from a button another plugin customised, gets that plugin's message ("Failed to
schedule build", "Failed.") with nothing about approval. Nothing was queued; the
job's page shows the reason: a notice that manual runs need an approved request,
linking **Request Run**, and the activation notice saying whether unattended
runs (an automatic retry among them) are allowed, with **Request activation**.

### Secrets survive only as far as detection reaches

An incident's stored log tail masks only the build's sensitive parameter values
and Jenkins `Secret` plaintexts; a token echoed by a script, a stack trace or a
third-party tool is kept and shown verbatim. Run request values are kept with
their types, so the approved run gets the original secret and file, for every
parameter type including core `file` and the file-parameters plugin's
`stashedFile` and `base64File`. Secrets are stored only in Jenkins' encrypted
form and shown as `********`, a file only as `[file] <original file name>`; an
incident rerun reuses only what the build still holds ([Incidents](#incidents)).
A run request submission is capped at 100 MB, but the instance-wide upload limit
is Jenkins' own ([Limitations](LIMITATIONS.md#records-and-screens) items 31 and
32).

### `BatchControl/ViewHistory` is an instance-wide audit read

The history screens, the dashboard and the CSV exports show every request and
run, with job names, parameter values, reasons and decision comments, to any
holder, with no `Item/Read` check. It also authorizes acknowledging and
resolving incidents, so a read-only auditor account can close them.

### A record export copy is outside Jenkins' control

Whoever can read a record export target's database or receiver reads every
exported record, whatever their Jenkins permissions. Rows written through the
writing role cannot be changed or deleted through it, but a Jenkins
administrator can read its credential and so could add rows
([Limitations](LIMITATIONS.md#record-export) items 75 and 78).

### Everyone in a chat channel reads its messages

A chat channel's membership is not governed by Jenkins permissions. Every
message names the job or scope, the requester and the approvers, and the reason
too when the channel includes it. Post to a private channel, and use the folder
filter so that a team's channel receives only that team's jobs
([Limitations](LIMITATIONS.md#chat-and-webhook-notifications) item 59).

### Out of scope by design

Bypass by `Overall/Administer`, detecting edits made directly on disk,
restarting or resuming a step *inside* the batch application, and controlling
changes to Pipeline scripts kept in Git.

## Compared with other approaches

- The Pipeline `input` step gates a point *inside* a run that has started, works
  for Pipeline jobs only, and keeps its record in the build. Batch Control gates
  the *start* of a run, for any job type, and keeps the record independently of
  build retention.
- Audit Trail, AuditFlow and Job Configuration History record what happened, and
  do it well (Job Configuration History keeps diffs with their author; AuditFlow
  adds a searchable store and an export), but none puts a control plane in front
  of the record: a request, a designated approver, a decision, and a permission
  that ends by itself.
- Matrix and role-based authorization decide by who you are, not for how long.
  Batch Control layers over matrix-auth or role-strategy and adds permissions
  that exist only inside an approved window.

## Roadmap

Deliberately not in this release: a REST API, and approval events exported to
the Audit Log plugin; sequential multi-stage approval chains (today's designated
set is decided by whichever member acts first); chat messages addressed to each
approver personally (a Slack direct message, or a mention of the person) rather
than to a shared channel. The global configuration and the authorization
strategy variants already round-trip through JCasC.
