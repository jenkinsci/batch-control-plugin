# Change records

> **Who uses it:** auditors, administrators, approvers
> **Turned on by:** **Manage Jenkins** > **System** > **Batch Control** > **Switches** > **Enable run control** or **Enable change control**. Records are written while at least one of them is on.

Batch Control records every creation, configuration change, deletion, rename and move of a job or
folder, whatever path made it: the web UI, a `config.xml` POST, the CLI, Job DSL or a script. Each
record says who made the change, when, and under which permission window, and a configuration
change keeps a diff of the item's `config.xml` with secret values masked. Changes to the plugin's own
settings, revocations, refusals and retention are recorded the same way.

- An auditor reads who changed what and when, compares configurations before and after, and finds
  changes made without a permission window.
- An administrator sees every switch flip, setting change and strategy change.
- An approver checks what was done under a window they approved.

## How it works

### When records are written

Recording is on while either switch, run control or change control, is on, and off while both are
off (SPEC item 9, decision D-13; tests T-09-10, T-09-11). Recording does not depend on which control
is on: with only run control on, configuration changes are still recorded.

> [!NOTE]
> One record type is written whatever the switches: `ACTIVATED`. A job created while run control is
> off gets an `ACTIVATED` record ("Activated at creation"), and every job that exists when Batch
> Control is first installed gets one ("Activated by upgrade"), even with both switches off
> (decision D-45). This is the current behaviour; how it fits "no records while both switches are
> off" is an open question and it may change. Records are
append-only; no screen or API edits or deletes one, and only retention removes them (SPEC item 4).

The records live under `$JENKINS_HOME/batch-control/changes/`, one file per month, with each diff in
a file of its own. They are independent of builds, so they survive build rotation.

### What a change record holds

| Field | Content |
|---|---|
| `id` | The record's identifier. |
| `type` | What happened (see [Record types](#record-types)). |
| `target` | The item's full name, or for a record that is not about an item, what it is about (a setting name, a month). |
| `user` | The account that made the change. `SYSTEM` for work Jenkins did on its own, or a build that ran without a user identity. |
| `at` | When the change was recorded. |
| `grantId` | The permission window the change was made under; empty for a change made without one. |
| `detail` | A sentence about the change: the old and new name of a rename, the windows a move used, why a window ended, or why a `CONFIGURE` record has no diff. |
| `diff` | For a `CONFIGURE` record: the unified diff of the item's `config.xml`, secrets masked. |

### Item changes

| Type | Written when | `grantId` |
|---|---|---|
| `CREATE` | An item is created, by any path, including a copy (test T-09-07). | The `CREATE` window on the parent folder through which it was created. |
| `CONFIGURE` | An item's saved configuration changes (tests T-09-01, T-09-02, T-09-05, T-09-06). | The `CONFIGURE` window on the item, or the `CREATE` window the user created the item through (test T-09-19). |
| `DELETE` | An item is deleted (test T-09-07). | The `DELETE` window on the job. |
| `RENAME` | An item is renamed. The detail reads `Renamed from '<old>' to '<new>'`. | An open window the user holds on the item, if any. |
| `MOVE` | An item moves to another folder. The detail reads `Moved from '<old>' to '<new>'` and, when windows allowed it, names each one (test T-09-24). | The `CREATE` window at the destination, else the `DELETE` window on the item. |

A change made without a window has an empty `grantId`. The **Change Records** screen marks it with
a **no grant** label (test T-09-09).

Some cases produce more than one record:

- Renaming a folder writes one `RENAME` for the folder and one `MOVE` for every job below it,
  because each full name changed ([Limitations](../LIMITATIONS.md#records-and-screens) item 26).
- Deleting a folder writes a `DELETE` for the folder and for each item inside it. Each names the
  user who deleted the folder, not `SYSTEM`, when Jenkins deletes the items as part of the folder
  (test T-09-25; [Limitations](../LIMITATIONS.md#records-and-screens) item 52).

### When a save writes no CONFIGURE record

A `CONFIGURE` record stands for a change, not for a save (SPEC item 9):

- A save that changes no user-editable configuration writes nothing. The comparison ignores the
  `plugin="name@version"` attributes, so saving an unchanged job after a plugin upgrade records
  nothing (tests T-09-12, T-09-13).
- A Multibranch Pipeline or organization folder that saves itself while indexing writes nothing
  unless its user-editable configuration changed (test T-09-14). The configuration of the items it
  generates is not recorded while indexing makes it.
- The saves that make up the creation of an item are part of its `CREATE` record, not separate
  `CONFIGURE` records (decision D-76 (2);
  [Limitations](../LIMITATIONS.md#records-and-screens) item 55).
- With the Job Configuration History plugin installed, each save still produces exactly one
  `CONFIGURE` record (test T-09-16).
- A change written on disk and loaded with **Reload Configuration from Disk** is not recorded,
  because Jenkins reports it as a load
  ([Limitations](../LIMITATIONS.md#scope-of-control) item 5).

### The configuration diff

A `CONFIGURE` record compares the saved `config.xml` with the item's last recorded configuration, a
snapshot under `$JENKINS_HOME/batch-control/snapshots/`. The diff is a unified diff with a
`--- before` and `+++ after` header, `@@` hunk headers and three lines of context. The snapshot is
then replaced by the saved configuration, so the next diff starts from it.

When recording is turned on, every item's snapshot is refreshed to its current configuration first,
so changes made while recording was off are never shown as the change of whoever saves next
(decision D-76 (1); test T-GAP-424).

A `CONFIGURE` record keeps a short note instead of a diff in these cases:

| Note (in the diff or the detail) | Cause |
|---|---|
| `No diff: no earlier configuration of this item was recorded.` | The item has no snapshot yet. |
| `No diff: change recording had just been turned on, and the configuration of this item before this change was not recorded yet.` | The refresh after turning recording on has not reached the item. |
| `No diff: the previous configuration of this item could not be read from its snapshot.` | The snapshot exists but cannot be read. |
| `No diff: the secret values in the configuration of this item could not be redacted.` | A redaction rule failed, so no diff is stored. |
| `Diff too large to store (<n> lines); the change was recorded without the full diff.` | The diff would exceed 2,000 lines, or the configuration is too large to compare (test T-09-92). |
| `Only secret values changed; secrets are stored as ******** and never in plaintext.` | Both sides are identical after masking. |

See [Limitations](../LIMITATIONS.md#records-and-screens) item 53 for when the first three occur.

### Masking of secrets

Both sides of a diff are masked before they are compared, so no hunk can carry a secret (SPEC item
9):

1. The redaction rules that plugins register for `config.xml` (the same ones that hide values from
   users with `Item/ExtendedRead`) replace those values with `********` (test T-09-95).
1. The text of every element whose tag name contains `password`, `secret`, `token` or `passphrase`,
   in any letter case, is replaced with `********`.
1. Anything shaped like an encrypted Jenkins secret (`{AQ...}`) is replaced with `********`, wherever
   it appears.

A change of a secret parameter's default value therefore shows no secret (test T-09-04). The snapshot
itself is the raw `config.xml`, encrypted secrets included, with the same protection as the job's
own `config.xml` ([Limitations](../LIMITATIONS.md#secrets) item 17).

### Record types

Besides the item changes above, the change records hold these types.

| Type | `target` | Written when |
|---|---|---|
| `CONFIG_TOGGLE` | `runControlEnabled` or `changeControlEnabled` | A switch is turned on or off, by any path, the configuration page or JCasC included. The detail is `false -> true` or `true -> false` (SPEC item 1; tests T-01-02, T-01-12). |
| `CONFIG_CHANGE` | `batch-control-configuration` | A save of the Batch Control configuration page changes any other field. The detail reads `Batch Control configuration changed: <field>: <old> -> <new>` for each field, the approver list in full; channels and record export targets are described without URLs or secrets (decision D-52; tests T-CFG-05, T-13-43, T-14-52). |
| `STRATEGY_CHANGE` | `authorization-strategy` | Batch Control's own install or revert action changes the authorization strategy (decision D-52; test T-CFG-06). Choosing a strategy on **Manage Jenkins** > **Security** writes none ([Limitations](../LIMITATIONS.md#records-from-development-builds-and-strategy-changes) item 43). |
| `GRANT_REVOKE` | The window's item | A permission window is revoked or ends early. The detail starts `Grant <id> for user '<holder>'` and gives the reason: revoked, change control turned off, its item was deleted, it could not follow its item, or its state could not be confirmed at startup (decision D-63; test T-08-66). |
| `GRANT_VIOLATION` | The item | A refused rename, move or name outside a `CREATE` window's restriction, or an authorization change Batch Control reverted because the saving user's Configure came only from a window (SPEC items 2 and 8). |
| `GUARD_REVIEWED` | The item | An administrator or a native `Item/Configure` holder marked an item changed under a window as reviewed (decision D-58b). |
| `REPLAY_UNDER_GRANT` | The job | A Replay, Pipeline Rebuild or Restart from Stage was accepted from a user whose permission came only from a window (decision D-58c). |
| `ACTIVATED`, `HELD` | The job | A job was put into service or on hold ([Job activation](job-activation.md)). |
| `TRIGGER_BLOCKED` | The job | The queue refused a timer, upstream or Replay submission, or a re-run. The detail starts `cause=<KIND> switch=<name>` (SPEC item 6). Unattended refusals are merged to one record per hour for the same job, cause kind, blocking switch and hold state, so a refusal for another reason, or after the state behind the switch changed, gets its own record ([Run approval](run-approval.md)). |
| `MARKER_REUSE_BLOCKED` | The job | An approved run's one-time marker was presented again. `user` is the account that tried (SPEC item 6, decision D-30). |
| `REMOTE_RUN_BLOCKED` | The job | A build started with a build token (`?token=`) was refused at queue entry (test T-GAP-267). |
| `GRANT_REQUEST_BLOCKED` | The item | A window was requested or approved while change control was off. Written only while run control is on. This is the current behaviour; the decision is open (P-15, see [Limitations](../LIMITATIONS.md#records-and-screens) item 29) and it may change. |
| `RETENTION` | A month (`YYYY-MM`), or `requests` | Retention deleted a month of records, or closed requests and ended windows (SPEC item 12; test T-12-02). |

## Prerequisites

- To read change records: `BatchControl/ViewHistory`. It shows every record of every item, with no
  per-job filter ([Limitations](../LIMITATIONS.md#visibility-and-permissions) item 19).
- For records to be written: run control or change control on.

## Set up change records

To turn on recording:

1. Go to **Manage Jenkins** > **System**, then find the **Batch Control** section.
1. Under **Switches**, select **Enable run control**, **Enable change control**, or both.
1. Select **Save**.

Recording is on. Every item's snapshot is refreshed, and the switch change itself is recorded as
`CONFIG_TOGGLE`.

### Verify the setup

Change the description of a job and save it. On **Batch Control** > **Changes**, the current month
lists a `CONFIGURE` record for the job under your user id, with a **Diff** you can expand.

## Use change records

### As an auditor

#### Read the change records of a month

To read the change records of a month:

1. Go to **Batch Control**, then select the **Changes** tab. The **Change Records** screen shows the
   current month.
1. To see another month, enter it in the month field, then select **Show**. You can also select the
   previous or next month next to the field.
1. Select **Older** or **Newer** to page through the month, 50 records per page.

Each row shows **Type**, **Target**, **User**, **At**, **Grant** and **Detail**. **Grant** links the
window's page when you may open it, and shows **no grant** for a change made without a window.

#### Compare a configuration before and after

To compare a configuration before and after a change:

1. On **Change Records**, find the `CONFIGURE` record.
1. In **Detail**, select **Diff**. The label gives the size of the change, for example
   **Diff (+3 / -1 lines)**.

The unified diff opens below. Lines starting with `-` were removed and lines starting with `+` were
added.

#### Filter change records by job, user and period

To filter change records:

1. Go to **Batch Control** > **History**.
1. Select **Changes**.
1. Enter **From**, **To**, **Job** or **User**, then apply the filter.

The **Changes** tab lists the matching records without their diffs. See
[Audit history](audit-history.md) for the filter syntax.

#### Export change records

To export change records:

1. Go to **Batch Control** > **History**, select **Changes** and set the filter.
1. Select **changes.csv**.

The file has the columns `id`, `type`, `target`, `user`, `at`, `grantId` and `detail`. Diffs are not
exported. On **Change Records**, the warning about a period too large to scan links the CSV for that
month. See [CSV exports and monthly summaries](csv-and-monthly-summaries.md).

#### Find changes made without a permission window

On **Change Records**, look for **no grant** in the **Grant** column. In `changes.csv`, look for an
empty `grantId`. With change control on, such a change was made by an administrator or by a user
with a standing permission ([Change control](change-control.md#what-change-control-does-not-stop)).

## Settings

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Enable run control** | `runControlEnabled` | `false` | Optional. Either switch turns recording on. Default `false`. |
| **Enable change control** | `changeControlEnabled` | `false` | Optional. Either switch turns recording on. Default `false`. |
| **Retention period (months)** | `retentionMonths` | `24` | Optional. Month files older than this are deleted and the deletion is recorded as `RETENTION`. Default `24`. |

All three are global ([Global settings](global-settings.md)).

## Where change records are shown

| Place | Who | What |
|---|---|---|
| **Change Records** (`/batch-control/changes/`) | `BatchControl/ViewHistory` | One month, 50 records per page, with diffs. |
| **History** > **Changes** (`/batch-control/history/?kind=changes`) | `BatchControl/ViewHistory` | Filtered by period, job and user, without diffs. |
| `changes.csv` | `BatchControl/ViewHistory` | The filtered records, without diffs. |
| [Record export](record-export.md) | The target's readers | Every change record when the target selects `CHANGE`; diffs only when the target has `includeDiffs`. |

## Configuration as Code

Recording follows the switches. This document, from the tests of the start-up refresh
(`SnapshotRefreshCascStartupGapTest`) and the switch save (`SwitchSaveFailureTest`), turns recording
on; the switch change is recorded as `CONFIG_TOGGLE`:

```yaml
unclassified:
  batchControl:
    changeControlEnabled: true
```

See the [Configuration as Code reference](reference/casc.md).

## Limitations

### Changes made outside Jenkins are not recorded

Editing `config.xml` on disk and reloading writes no record, and the next recorded diff includes
that edit ([Limitations](../LIMITATIONS.md#scope-of-control) item 5).

### Snapshots are not masked

The diff is masked; the stored snapshot is the raw `config.xml`, with Jenkins-encrypted secrets
([Limitations](../LIMITATIONS.md#secrets) item 17).

### One folder rename writes many records

A rename of a large folder writes one `MOVE` per job inside it
([Limitations](../LIMITATIONS.md#records-and-screens) item 26).

### Some CONFIGURE records have no diff

See [The configuration diff](#the-configuration-diff) and
[Limitations](../LIMITATIONS.md#records-and-screens) item 53.

### Recording turned on while Jenkins is stopped is not detected

If the saved configuration is edited to turn a switch on while Jenkins is stopped, snapshots are not
refreshed, and the first diff after the start includes older changes
([Limitations](../LIMITATIONS.md#records-and-screens) item 54).

### Code running inside an item's creation can change another item unrecorded

A plugin that changes an existing item from inside core's item-building code leaves that change
unrecorded ([Limitations](../LIMITATIONS.md#records-and-screens) item 55).

### Administrators are recorded, not stopped

Administrators' changes are recorded like anyone else's; nothing stops them
([Limitations](../LIMITATIONS.md#scope-of-control) item 1).

## Troubleshooting

When working with change records, you might encounter the following issues.

### A save shows no record

This issue occurs when both switches are off, when the save changed nothing that a user can edit,
or when the save was part of creating the item.
To resolve it, check the switches and compare the saved configuration with the previous one. See
[When a save writes no CONFIGURE record](#when-a-save-writes-no-configure-record).

### `No diff: no earlier configuration of this item was recorded.`

This issue occurs when the item was saved before its snapshot was written, for example right after
a start, or when the snapshots directory refuses writes.
To resolve it, check that `$JENKINS_HOME/batch-control/snapshots/` is writable. The same save writes
the snapshot, so the next change has a diff again.

### `No diff: change recording had just been turned on, and the configuration of this item before this change was not recorded yet.`

This issue occurs when the item was saved right after recording was turned on, before the refresh
reached it.
To resolve it, wait for the refresh to finish; the next change of the item has a diff.

### `Diff too large to store (<n> lines); the change was recorded without the full diff.`

This issue occurs when the change spans more than 2,000 diff lines or the configuration is very
large.
To resolve it, compare the item's configuration with your own copy or with another plugin's history.

### `<n> over-long record(s) (larger than 1 MiB) were skipped while reading this period`

This issue occurs when a record in the month is longer than 1 MiB. It is skipped on every read path,
including the CSV export.
To resolve it, look in the controller log, which names the file that holds it.

### `This period holds more records than one screen can scan`

This issue occurs when a month holds more than 50,000 records.
To resolve it, select **download it** in the message to get the complete CSV for the month.

## Related topics

- [Change control](change-control.md)
- [Audit history](audit-history.md)
- [CSV exports and monthly summaries](csv-and-monthly-summaries.md)
- [Record export](record-export.md)
- [Global settings](global-settings.md)
- [Job activation](job-activation.md)
- [Run approval](run-approval.md)
