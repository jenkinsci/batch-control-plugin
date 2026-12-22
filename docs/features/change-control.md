# Change control and permission windows

> **Who uses it:** administrators (set up), requesters, approvers, auditors
> **Turned on by:** **Manage Jenkins** > **System** > **Batch Control** > **Switches** > **Enable change control**

Change control replaces standing change permissions with temporary, approved ones. A user who must
create, configure or delete a job asks for a *permission window*: one job or folder, one or more of
the actions `CREATE`, `CONFIGURE` and `DELETE`, a duration and a reason. A designated approver
approves it, the user makes the change under their own account while the window is open, and the
window closes by itself when its time is up.

- A requester asks for a window, works in it, and requests it again when it has ended.
- An approver decides *who* may change *what* and *for how long*. The change itself does not exist
  yet; what was changed is answered afterwards by the [change records](change-records.md) and their
  diffs.
- An administrator configures the durations, revokes a window early, and reads the monitors that
  name accounts which bypass change control.
- An auditor reads every window, its decision and the changes made under it.

## How it works

### Permission windows

A permission window names exactly one item: a job or a folder of any kind (a Pipeline, a Freestyle
project, a folder, a Multibranch Pipeline, an organization folder). It grants nothing on any other
item, not even on the jobs and folders inside a folder it names. To change a job in a folder, you
request a window for that job (SPEC item 8, decision D-71).

While the window is open, Batch Control's authorization strategy *adds* the window's permissions to
what the holder already has. It never takes a permission away, and with no open window it decides
exactly like the plain strategy it is based on. This works only while a Batch Control authorization
strategy is installed and change control is on; see
[Authorization strategies](authorization-strategies.md).

| Action | Applies to | Confers while the window is open |
|---|---|---|
| `CONFIGURE` | Any job or folder | `Item/Configure` on that item only, together with the permissions Jenkins implies from it (for example `Item/ExtendedRead`, which opens `config.xml`). For a folder, that is the folder's own settings. |
| `CREATE` | A regular folder only (not a job, a Multibranch Pipeline or an organization folder) | `Item/Create` directly inside that folder, never inside a folder nested in it and never at the Jenkins root. |
| `DELETE` | A job only, including multi-configuration and Maven projects | `Item/Delete` on that job. No window lets anyone delete a folder, a Multibranch Pipeline or an organization folder, because deleting one deletes everything inside it. |

A folder's settings still reach the items inside it: a folder-level Pipeline library marked "Load
implicitly" changes what every Pipeline in the folder runs, and reconfiguring a Multibranch Pipeline
or an organization folder can create or delete the items it generates. The page of a `CONFIGURE`
request on such an item states both points to the approver
([Limitations](../LIMITATIONS.md#the-authorization-strategy) item 11).

A `CONFIGURE` window confers everything Jenkins implies from `Item/Configure`, which depends on the
installed plugins. In the reference environment that is `Item/ExtendedRead`, `Credentials/UseItem`
and `Run/Replay` ([Limitations](../LIMITATIONS.md#before-you-switch-either-control-on) item 33).

#### Items created through a CREATE window

The holder of a `CREATE` window keeps `Item/Read` and `Item/Configure` on each item they created
directly inside the window's folder, until the window ends (decision D-35c). This lets them finish
configuring what they created. It does not extend to deleting those items, to creating anything
inside a folder they created, or to renaming them.

While run control is also on, every job created through a window starts locked and not activated,
like any other job created under run control. Creating a job and putting it into service are two
separate acts; see [Job activation](job-activation.md).

### Lifecycle

A window request and the window it becomes have their own states.

| Object | State | Meaning |
|---|---|---|
| Window request | `PENDING` | Waiting for one of the designated approvers. |
| Window request | `APPROVED` | An approver approved it; the window opened at that moment. |
| Window request | `REJECTED` | An approver rejected it with a comment. Final. |
| Window request | `CANCELLED` | The requester, or a `BatchControl/Manage` holder, withdrew it while it was pending. |
| Window request | `EXPIRED` | Nobody decided within **Pending request timeout (hours)**. |
| Window | Open | Between approval and approval plus the requested duration. |
| Window | Expired | The duration has passed. |
| Window | Revoked | A `BatchControl/Manage` holder revoked it, or it ended early: its item was deleted, it could not follow its item, or change control was turned off. |

### Expiry

Expiry is a clock comparison made at every permission check. From the first check after the
expiry time the window confers nothing; no timer has to run first (decision D-08). A restart does
not change this: an open window is still open after a restart if its time has not passed, and gone
if it has (SPEC item 8; tests T-08-03, T-08-04, T-08-07). Nothing that ends a window stops a build
that is already running (decision D-27).

The holder receives a `GRANT_EXPIRING` notification **Notify before expiry (minutes)** before the
window expires, if notifications are set up ([Mail notifications](mail-notifications.md)).

### A window follows its item

A window applies to its item, not to a name (SPEC item 8, decision D-74). When an administrator or
a user with their own permissions renames or moves the item, the window follows it, and the windows
on the items inside a renamed or moved folder follow too. Deleting the item ends its windows. So
does creating a fresh item at a window's name, and starting Jenkins after the item has vanished.
Renaming, moving, swapping or re-creating items therefore never makes a window reach an item nobody
approved.

When a window has followed its item somewhere the viewer may not read, the Grants screen shows the
approved name with the note "moved; its new location is not visible to you" instead of the
current name (decision D-75).

### What change control refuses

While change control is on:

- **Deleting needs a `DELETE` window.** Deleting a job needs an open `DELETE` window on it, even
  from a user whose standing permissions allow the deletion. Only administrators are exempt
  (test T-08-124). Deleting a folder, a Multibranch Pipeline or an organization folder needs an
  administrator.
- **No window allows a rename.** Neither a `CONFIGURE` window, nor `DELETE` and `CREATE` windows
  together, nor the Configure a `CREATE` window's holder keeps on what they created, is enough to
  rename a job or folder. A rename needs an administrator, or the user's own `Item/Configure` on the
  item, or their own `Item/Delete` on it plus `Item/Create` in its parent (decision D-71c). Jenkins
  still shows **Rename** in the sidebar; the refusal appears on the rename page.
- **Moving counts as deleting here and creating there.** A user without `Overall/Administer` needs
  `Item/Delete` on the item and `Item/Create` at the destination, each standing or from an open
  window. A `CREATE` window's name restriction is matched against the moved item's name, and the
  installed project naming strategy must accept the name at the destination (decisions D-59,
  D-59b). See [Limitations](../LIMITATIONS.md#moving-items) item 44.
- **A `CREATE` window with a name restriction admits only matching names**
  ([Restrict the name a CREATE window may create](#restrict-the-name-a-create-window-may-create)).
- **A request for an action that cannot apply is refused at submission**: `CREATE` on anything but
  a regular folder, `DELETE` on anything but a job, and any window on a part of a job (a
  configuration of a multi-configuration project, a Maven module).

A refused rename, move or name is recorded as `GRANT_VIOLATION`. The same refusal by the same user
for the same item within one minute is recorded once; repeats go to the Jenkins log (decision
D-73).

### What change control does not stop

> [!WARNING]
> Administrators are recorded, not stopped. `Overall/Administer` passes every check, and change
> control never vetoes an administrator's change; their changes are recorded like anyone else's
> ([Limitations](../LIMITATIONS.md#scope-of-control) item 1).

- **Standing holders.** A user who holds `Item/Configure` or `Item/Create` natively still uses it
  without a window; only deletion is vetoed for them. The **Batch Control: standing change
  permissions bypass change control** monitor on **Manage Jenkins** names such accounts, but it sees
  only permissions granted on the whole controller
  ([Limitations](../LIMITATIONS.md#the-authorization-strategy) item 12).
- **Builds that run as SYSTEM.** A build whose identity is SYSTEM, or an account that holds
  Configure, can change a job's permissions permanently. The approval page of a `CONFIGURE` request
  warns the approver when builds on the instance can run that way; see
  [Authorization strategies](authorization-strategies.md).
- **Pipeline script sources.** A change to a `Jenkinsfile` in source control is out of scope
  (SPEC section 1).
- **Running builds.** Expiry or revocation never interrupts a build (decision D-27).

## Prerequisites

- To set up change control: `Overall/Administer` (to install the authorization strategy) and
  `BatchControl/Manage` (to edit the Batch Control configuration).
- A Batch Control authorization strategy installed: **Batch Control: Project-based Matrix
  Authorization Strategy** or **Batch Control: Role-Based Strategy**
  ([Authorization strategies](authorization-strategies.md)). Without one, approved windows confer
  nothing.
- At least one approver id on the **Approvers** list ([Global settings](global-settings.md)). An
  empty list is refused while either switch is on.
- For requesters: `Overall/Read`, `Item/Read` on the items they need, and `BatchControl/RequestGrant`.
- For approvers: `BatchControl/Approve`, `Item/Read` on the items they decide about, and a place on
  the **Approvers** list.

See [Permissions](reference/permissions.md) for every Batch Control permission.

## Set up change control

To set up change control:

1. Go to **Manage Jenkins** > **Security**, then under **Authorization** select **Batch Control:
   Project-based Matrix Authorization Strategy** or **Batch Control: Role-Based Strategy**. If a
   plain matrix-auth or role-strategy configuration is installed, you can instead turn change
   control on first and use the monitor's install action, which keeps every entry
   ([Authorization strategies](authorization-strategies.md)).
1. Go to **Manage Jenkins** > **System**, then find the **Batch Control** section.
1. Under **Approval**, in **Approvers**, enter the user ids that may be designated as approvers.
1. Under **Permission windows**, in **Grant duration options (minutes, comma-separated)**, enter the
   durations the request form offers.
1. In **Maximum grant duration (minutes)**, enter the longest duration a request may ask for.
1. Under **Switches**, select **Enable change control**.
1. Select **Save**.
1. Grant `BatchControl/RequestGrant` to the people who request windows and `BatchControl/Approve`
   to the approvers.

Change control is on. Turning the switch on writes a `CONFIG_TOGGLE` change record.

A `BatchControl/Manage` holder who cannot open **Manage Jenkins** edits the same fields on the
configuration page at `/batch-control-configuration/`, which the **Batch Control** page links to.

### Verify the setup

Sign in as a requester and open a job they may read but not configure. The sidebar shows
**Request Change Permission**. On **Batch Control**, the **Grants** tab is present. If an
administrator sees the **Batch Control: grants need a Batch Control authorization strategy**
monitor on **Manage Jenkins**, step 1 is not done.

## Use permission windows

### As a requester

#### Request a permission window

You can start from the item or from the Grants screen. The form is the same.

To request a permission window:

1. Go to the job or folder, then select **Request Change Permission** in the sidebar. The entry is
   shown only while you cannot already make the change yourself.

   Alternatively, go to **Batch Control** > **Grants**, then select **Request Change Permission**.
1. In **Job or folder (full name)**, enter the item's full name, for example `team/nightly-report`.
   The field suggests the full names of jobs and folders you may read, and shows the item's kind
   once it recognises the name.
1. Under **Actions**, select **Create**, **Configure**, **Delete**, or a combination.
1. Optional. If you selected **Create**, enter a **New job name restriction**.
1. In **Duration**, select a duration, or enter a **Custom duration (minutes)**.
1. In **Reason**, explain the change. The approvers decide on it.
1. Under **Approvers**, select one or more approvers. Any one of them may decide.
1. Select **Request Grant**.

The request is created and you land on its page, **Grant request: \<item\>**. The designated
approvers are notified if notifications are set up.

![The Request Change Permission form, filled in for a Configure window on a Freestyle project.](../images/permission-window.png)

#### Follow your request and your windows

The **Grants** screen (`/batch-control/grants/`) lists:

- **Pending Requests**: your requests that await a decision.
- **Active**: your open windows, with **Granted**, **Expires** and **Remaining**. The remaining time
  is measured when the page is rendered; reload to refresh it.
- **Ended**: your ended windows and the requests that never became one, with **How** they ended:
  `Expired`, `Revoked by <user>`, `Revoked (<reason>) by <user>`, `Rejected by <approver>`,
  `Cancelled by <user>` or `Expired without a decision`.

Each row links to the request's page, which shows the request and, once approved, a **Permission
Window** section with **Holder**, **Granted**, **Expires** and **State** (`Open, <time> left`, or how
it ended).

On a folder where you hold a `CREATE` window, the folder page shows "Batch Control: you hold a Create
permission window here." with the names the window allows and its expiry time.

Active windows are visible only to their holder and to `BatchControl/Manage` holders.

> [!NOTE]
> This is the current behaviour; the decision is open (P-09, see
> [Limitations](../LIMITATIONS.md#visibility-and-permissions) item 24) and it may change.

#### Work in the window

Make the change with Jenkins' own screens or tools, under your own account: the configuration page,
**New Item**, **Delete**, a `config.xml` POST, the CLI. Every change is recorded with the window's id
([Change records](change-records.md)).

When the window has expired, a save gets Jenkins' own 403 page, which says only "missing the
Job/Configure permission". The values you were editing are not kept
([Limitations](../LIMITATIONS.md#records-and-screens) item 27). Watch **Remaining** and request the
window again before it runs out.

#### Request an ended window again

To request an ended window again:

1. Go to **Batch Control** > **Grants**.
1. In the **Ended** list, find the window, then select **Request again**.
1. Check the actions and the duration, enter a reason, and select the approvers.
1. Select **Request Grant**.

The form starts with the ended window's item and actions. A fresh request is created; the ended
window is not reopened.

#### Change the approvers of a pending request

To change the approvers of a pending request:

1. Go to the request's page.
1. Under **Change Approvers**, select the approvers you want.
1. Select **Change Approvers**.

The change is listed under **Approver Changes** with the previous and the selected set, who changed
it and when. Only the requester can change the approvers.

#### Cancel a pending request

To cancel a pending request:

1. Go to the request's page.
1. Under **Cancel**, select **Cancel Request**.
1. In the confirmation, select **Withdraw request**.

The request ends as `CANCELLED`. A `BatchControl/Manage` holder can cancel a pending request too.

### As an approver

#### Approve or reject a window request

Only the designated approvers of a request may decide it; another listed approver or an
administrator outside the set cannot (decisions D-29, D-37).

To approve or reject a window request:

1. Go to **Batch Control** > **Grants**. The tab badge counts the requests that await your
   decision.
1. Under **Pending Requests**, select the request's id.
1. Read the **Scope** (the item and its kind), **Actions**, **New job name** if present,
   **Duration** and **Reason**, and any warning on the page.
1. Do one of the following:
   - To approve, optionally enter a **Comment (optional)**, then select **Approve**.
   - To reject, enter a **Rejection comment (required)**, then select **Reject**.

On approval the window opens at once for the requested duration, and the requester is notified. A
rejection is final.

![The page of a pending window request, with the approver's Decision section.](../images/permission-window-approval.png)

Approval is refused when the item no longer exists at the requested name, when its kind has changed
since the request, or when you cannot read the item (tests T-08-116, T-08-117, T-SEC-18).

### As an administrator

#### Revoke a window

To revoke a window:

1. Go to **Batch Control** > **Grants**.
1. In the **Active** list, find the window, then select **Revoke**. You can also select **Revoke**
   on the request's page.
1. In the confirmation **Revoke this grant?**, select **Revoke**.

The holder loses the window's permissions immediately, and a `GRANT_REVOKE` record names you.
Revoking needs `BatchControl/Manage`.

#### Restrict the name a CREATE window may create

A `CREATE` request may carry a name restriction in **New job name restriction** (SPEC item 8,
decision D-40):

- An exact item name, for example `nightly-report`. Only an item with exactly that name can be
  created.
- A Java regular expression between slashes, for example `/report-[0-9]+/`. It must match the
  whole item name, not the folder path.

Leave it empty to allow any name directly inside the folder. The restriction is validated when the
request is submitted (an invalid expression is refused), shown to the approver as **New job name**,
and shown in the **Names** column of the Grants screen. With a restriction:

- Creating an item with another name is refused with an explanation, creates nothing, and is
  recorded as `GRANT_VIOLATION` (tests T-08-37, T-08-38, T-08-39).
- A name longer than 255 characters never matches, and one regular-expression match may run at most
  50 milliseconds, so no pattern can stall the instance.
- A validation request while you type a name is refused without a record.
- The restriction does not affect `CONFIGURE` or `DELETE`.
- The project naming strategy still applies on top of the restriction.
- Children that a Multibranch Pipeline or organization folder creates while indexing are not
  restricted ([Limitations](../LIMITATIONS.md#notifications-and-computed-folders) item 37).

## Settings

All settings are global, on the **Batch Control** section of **Manage Jenkins** > **System**.

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Enable change control** | `changeControlEnabled` | `false` | Optional. Turns permission windows, the delete veto and the standing-permission monitor on. Default `false`. |
| **Approvers** | `approvers` | empty | Required while either switch is on. The user ids that may be designated as approvers. |
| **Allow administrators to approve their own requests** | `allowAdminSelfApproval` | `true` | Optional. When cleared, an administrator cannot approve their own window request either. Default `true`. |
| **Pending request timeout (hours)** | `pendingTimeoutHours` | `72` | Optional. A pending window request expires after this many hours. Default `72`. |
| **Grant duration options (minutes, comma-separated)** | `grantDurationOptions` | `15, 30, 60` | Optional. The durations the request form offers. Default `15, 30, 60`. |
| **Maximum grant duration (minutes)** | `maxGrantMinutes` | `240` | Optional. The longest duration a request may ask for, preset or custom. Default `240`. |
| **Notify before expiry (minutes)** | `notifyBeforeExpiryMinutes` | `10` | Optional. How long before expiry the holder of an open window, and the requester of a pending request, is notified. Default `10`. |

See [Global settings](global-settings.md) for the other fields.

## What is recorded

Recording is on while either switch is on. Change control writes these change records, shown on
the **Change Records** screen, the **Changes** tab of **History** and `changes.csv`, to
`BatchControl/ViewHistory` holders ([Change records](change-records.md)):

| Record type | Written when |
|---|---|
| `CONFIG_TOGGLE` | **Enable change control** is turned on or off. |
| `CREATE`, `CONFIGURE`, `DELETE`, `RENAME`, `MOVE` | An item changes. The `grantId` names the window the change was made under, or is empty for a change without one. |
| `GRANT_REVOKE` | A window is revoked or ends early, naming who ended it and why. |
| `GRANT_VIOLATION` | A refused rename, move or restricted name, or an authorization change that Batch Control reverted. |

The window requests themselves, their decisions and the windows are kept under
`$JENKINS_HOME/batch-control/` and listed on the Grants screen. Notifications for window requests
(`REQUEST_CREATED`, `APPROVERS_CHANGED`, `APPROVED`, `REJECTED`, `EXPIRING`, `CANCELLED`,
`EXPIRED`) and for open windows (`GRANT_EXPIRING`) are described in
[Mail notifications](mail-notifications.md) and
[Chat and webhook notifications](chat-and-webhook-notifications.md).

## Configuration as Code

Change control and its window settings are part of `unclassified: batchControl:`. This slice is
copied from the end-to-end environment (`e2e/casc/jenkins.yaml`), which uses a 1-minute duration
option to test expiry:

```yaml
unclassified:
  batchControl:
    changeControlEnabled: true
    approvers:
      - approver-1
      - approver-2
      - approver-disc
      - admin
    grantDurationOptions:
      - 1
      - 15
      - 30
      - 60
    maxGrantMinutes: 240
```

The authorization strategy and the permissions are configured under `jenkins: authorizationStrategy:`.
See [Configuration as Code](configuration-as-code.md) and the
[Configuration as Code reference](reference/casc.md).

## Limitations

### A window covers one item

A change that spans several jobs needs a window for each, each decided on its own. There is no
window for a folder and everything below it, and none for the whole instance
([Limitations](../LIMITATIONS.md#the-authorization-strategy) item 11).

### Turning change control off cuts off work in progress

Turning the switch off revokes every open window, one `GRANT_REVOKE` record each naming who turned
it off (decisions D-42, D-63; [Limitations](../LIMITATIONS.md#before-you-switch-either-control-on)
item 34). Turn it off only when nobody is mid-change.

While it is off, the Grants screen is closed and requesting or approving a window is refused.

> [!NOTE]
> Closing the Grants screen and refusing requests is the current behaviour; the decision is open
> (P-15, see [Limitations](../LIMITATIONS.md#records-and-screens) item 29) and it may change.

### Change control depends on the authorization strategy

Jenkins offers no hook on the configuration "Save" itself, so change control works through
permissions. If a plain strategy is installed, windows are approved and confer nothing; only the
monitor says so ([Limitations](../LIMITATIONS.md#the-authorization-strategy) item 10).

### A refused save after expiry shows Jenkins' own page

The 403 page does not name windows, and the values you were editing are lost
([Limitations](../LIMITATIONS.md#records-and-screens) item 27).

### Generated children are not change-controlled

The jobs a Multibranch Pipeline or organization folder generates are not change-controlled; only
their runs are recorded ([Limitations](../LIMITATIONS.md#scope-of-control) item 6).

## Troubleshooting

When working with permission windows, you might encounter the following issues.

### An approved window has no effect

This issue occurs when no Batch Control authorization strategy is installed. The **Batch Control:
grants need a Batch Control authorization strategy** monitor on **Manage Jenkins** says so.
To resolve it, install the Batch Control variant of your strategy
([Authorization strategies](authorization-strategies.md)).

### `No such item`

This issue occurs when the name in **Job or folder (full name)** names no item, or an item you
cannot read.
To resolve it, enter the full name with every folder, for example `team/nightly-report`, or ask for
`Item/Read` on the item.

### `The Create action applies only to a folder, not to <kind> '<name>'. To create an item, request Create on the folder that should contain it.`

This issue occurs when you request `CREATE` on a job, a Multibranch Pipeline or an organization
folder.
To resolve it, request `CREATE` on the regular folder that should contain the item.

### `The Delete action applies only to a job, not to <kind> '<name>': deleting it would also delete every item inside it. Ask an administrator to delete it.`

This issue occurs when you request `DELETE` on a folder of any kind.
To resolve it, ask an administrator to delete the folder.

### `The grant duration must not exceed <n> minutes (maxGrantMinutes).`

This issue occurs when the custom duration is longer than **Maximum grant duration (minutes)**.
To resolve it, enter a shorter duration, or ask an administrator to raise the maximum.

### `Change control: deleting '<name>' needs an approved Delete permission window, and you do not hold one.`

This issue occurs when you delete a job without an open `DELETE` window on it, even if your own
permissions allow the deletion. The message goes on to tell you where to request the window, or whom
to ask if you may not request windows (decision D-78).
To resolve it, request a `DELETE` window on the job and delete it once the window is approved.

### `'<name>' is not allowed here: your permission window for '<folder>' (grant <id>) only allows <names>.`

This issue occurs when you create an item whose name is outside the `CREATE` window's name
restriction.
To resolve it, choose a name within the restriction, or request a window for that name.

### `Renaming '<name>' (<kind>) is not allowed: while change control is on, a permission window does not allow renaming a job or folder`

This issue occurs when the rename would rest on a window. No window allows a rename.
To resolve it, ask an administrator, or a user who holds the needed permissions natively, to rename
the item.

### `Grant request <id> cannot be approved: no item named '<name>' exists any more, or you cannot see it.`

This issue occurs when the item was deleted after the request was made, or when the approver cannot
read it.
To resolve it, the requester requests a window on the item as it exists now; or the approver gets
`Item/Read` on the item.

### `Grant request <id> cannot be approved: the item '<name>' is now of kind <kind>, not <kind> as when the window was requested.`

This issue occurs when the item was replaced by an item of another kind after the request was made.
To resolve it, the requester requests a window on the item as it exists now.

### The Grants screen says change control is off

This issue occurs when **Enable change control** is cleared. While it is off the Grants screen
answers with an explanation instead of the lists.
To resolve it, ask an administrator to turn change control on.

> [!NOTE]
> This is the current behaviour; the decision is open (P-15, see
> [Limitations](../LIMITATIONS.md#records-and-screens) item 29) and it may change.

## Related topics

- [Concepts](concepts.md)
- [Authorization strategies](authorization-strategies.md)
- [Change records](change-records.md)
- [Job activation](job-activation.md)
- [Approver sets](approver-sets.md)
- [Global settings](global-settings.md)
- [Permissions](reference/permissions.md)
- [Mail notifications](mail-notifications.md)
