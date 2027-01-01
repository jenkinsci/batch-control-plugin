# Authorization strategies

> **Who uses it:** administrators
> **Turned on by:** **Manage Jenkins** > **Security** > **Authorization**, or the **Install the Batch Control variant** button on **Manage Jenkins**

Change control works by adding a Jenkins permission to a user for the length of an approved permission
window. Jenkins asks the installed authorization strategy for every permission, so the window must be
part of that strategy. Batch Control ships two strategies for this purpose, each a variant of a widely
used authorization plugin:

| Strategy (as listed on the Security page) | Based on | Configuration as Code symbol |
|---|---|---|
| **Batch Control: Project-based Matrix Authorization Strategy** | [Matrix Authorization Strategy](https://plugins.jenkins.io/matrix-auth/) (matrix-auth) 3.3 or newer, project-based matrix | `batchControlProjectMatrix` |
| **Batch Control: Role-Based Strategy** | [Role-based Authorization Strategy](https://plugins.jenkins.io/role-strategy/) (role-strategy) 927.v9cf5527c4085 or newer | `batchControlRoleBased` |

You need one of them only for change control. Run control, activation and recording work with any
strategy on which you can assign the Batch Control permissions.

## How it works

Each variant is a subclass of the upstream strategy. It keeps everything the upstream strategy does
and adds one thing on top: while change control is on, a user's active permission window answers the
permission it grants on the one item it names (SPEC item 8, decision D-35a).

- **With no active window, the variant behaves exactly like its parent.** Every permission decision is
  the parent strategy's. The same holds for every user while change control is off.
- **Per-item configuration keeps working.** Under the matrix variant, the authorization properties of
  folders, jobs and agents stay configurable and effective. Under the role variant, **Manage Roles**,
  **Assign Roles**, item and agent roles, pattern-based creation and the role-based naming strategy
  keep working (SPEC item 2).
- **A window adds, it never removes.** It adds `Job/Configure` on its item, `Job/Delete` on a job, or
  `Job/Create` directly inside a regular folder. It confers nothing on agents, on the Jenkins root or on
  any other item.
- **Permissions are resolved as Jenkins resolves them.** A window answers a permission that Jenkins
  derives from the granted one, the same way a standing matrix entry does
  ([item 33](../LIMITATIONS.md#before-you-switch-either-control-on)).
- **The variant survives a restart and a configuration export.** It is stored in Jenkins'
  `config.xml` in the same format as its parent, and it round-trips through Configuration as Code.

The variant also guards authorization data against a window holder. A user whose `Job/Configure` comes
only from a window cannot add permanent authorization entries to the item: the change is reverted and
recorded as `GRANT_VIOLATION`, and the user is told why (SPEC item 2, decisions D-35b and D-48). See
[Change control](change-control.md).

### Manage Roles and Assign Roles under the role variant

With role-strategy 927 or newer, the **Manage Roles** and **Assign Roles** pages and the permission
template pages edit the installed strategy in place. Saving them keeps the Batch Control variant
installed, with every role and assignment (decisions D-35f and D-35g). The variant forwards the
pages' validation to role-strategy's own code, so the pages behave as they do on the plain
role-based strategy. Batch Control does not load next to an older role-strategy.

> [!NOTE]
> Available since 1963.ve560ed762ecd: role-strategy 928 and newer add a user and group search to **Assign Roles**. The
> variant forwards the search to role-strategy, so it works as on the plain strategy for users who
> may manage roles (test T-02-221, issue #166). With role-strategy 927, which has no search, the page
> has none under either strategy.

## Prerequisites

- `Overall/Administer`.
- matrix-auth 3.3 or newer, or role-strategy 927.v9cf5527c4085 or newer, installed.
- For the conversion button: **Enable change control** turned on in the
  [global settings](global-settings.md), because the button belongs to a monitor that appears only
  while change control is on.

## Choose how to install a variant

| Your current authorization strategy | What to do |
|---|---|
| None you need to keep, for example **Logged-in users can do anything** | [Select a variant on the Security page](#select-a-variant-on-the-security-page). |
| matrix-auth's **Project-based Matrix Authorization Strategy** | [Convert the installed strategy](#convert-the-installed-strategy). Every entry is kept. |
| matrix-auth's global **Matrix-based security** | Read [Convert from the global matrix strategy](#convert-from-the-global-matrix-strategy) first. |
| role-strategy's **Role-Based Strategy** | [Convert the installed strategy](#convert-the-installed-strategy). Every role, assignment and permission template is kept. |
| Any other strategy | Change control is not available. Run control and recording work if the strategy lets you assign the Batch Control permissions. |

## Select a variant on the Security page

To select a variant on the Security page:

1. Go to **Manage Jenkins** > **Security**.
1. Under **Authorization**, select **Batch Control: Project-based Matrix Authorization Strategy** or
   **Batch Control: Role-Based Strategy**.
1. For the matrix variant, fill in the matrix as you would for matrix-auth, and give your own account
   `Overall/Administer`.
1. Select **Save**.
1. For the role variant, define and assign the roles on role-strategy's **Manage Roles** and
   **Assign Roles** pages, as you would for the plain role-based strategy.

The variant is installed. A strategy selected on the Security page writes no Batch Control record
([item 43](../LIMITATIONS.md#records-from-development-builds-and-strategy-changes)).

## Convert the installed strategy

The administrative monitor **Batch Control: grants need a Batch Control authorization strategy**
converts an installed matrix-auth or role-strategy configuration into the matching variant in one step,
with every entry kept. It is the only path that converts an existing configuration; nothing converts
one automatically (decision D-35e).

> [!WARNING]
> While change control is on and no variant is installed, permission windows confer nothing and the
> delete veto applies. Convert right after you turn change control on.

To convert the installed strategy:

1. Turn on **Enable change control** in the [global settings](global-settings.md).
1. Go to **Manage Jenkins**.
1. In the warning that starts with **Batch Control:** change control is enabled, but the installed
   authorization strategy, select **Install the Batch Control variant**.

The matching variant is installed with every entry of the previous strategy, and a `STRATEGY_CHANGE`
change record names you and both strategies. Jenkins returns to the page you came from.

### Convert from the global matrix strategy

matrix-auth's global **Matrix-based security** ignores the authorization properties saved on jobs,
folders and agents. The Batch Control matrix variant is project-based, so converting makes every such
property effective at that moment, including old ones nobody has reviewed, and from then on a holder of
`Job/Configure` on an item can edit that item's permissions
([item 36](../LIMITATIONS.md#system-builds-and-the-global-matrix-upgrade)).

To convert from the global matrix strategy:

1. Review the authorization properties of your folders, jobs and agents, and remove the ones you do
   not want to take effect.
1. Follow [Convert the installed strategy](#convert-the-installed-strategy). The warning starts with
   **Before you install:** and the button asks for confirmation.
1. In the **Install the Batch Control variant?** dialog, select **Install**.

## Revert to the plain strategy

Reverting installs the plain parent strategy with every entry kept. It is the way back before you
uninstall Batch Control.

> [!CAUTION]
> Active permission windows stop conferring any permission immediately.

To revert to the plain strategy:

1. Go to **Manage Jenkins** > **System**.
1. In the **Batch Control** section, under **Notifications and strategy**, select **Advanced**.
1. Under **Batch Control strategy**, select **Revert to the plain strategy**.
1. In the **Revert to the plain strategy?** dialog, select **Revert to plain strategy**.

The plain matrix-auth or role-strategy strategy is installed, and a `STRATEGY_CHANGE` record names you
and both strategies.

## Verify the setup

1. Go to **Manage Jenkins** > **Security** and check that **Authorization** shows the Batch Control
   variant.
1. With change control on, check that **Manage Jenkins** shows no warning that starts with
   **Batch Control:** change control is enabled, but the installed authorization strategy.

## Administrative monitors

While change control is on, the monitor **Batch Control: grants need a Batch Control authorization
strategy** warns about each of these conditions on **Manage Jenkins**:

| Warning begins with | Condition | Remedy |
|---|---|---|
| change control is enabled, but the installed authorization strategy (...) is not a Batch Control strategy | No variant is installed, so windows confer nothing. | Install a variant with the monitor's button, or select one on the Security page. |
| change control is enabled, but no build authenticator is configured | Builds run as `SYSTEM`, so a build can change authorization outside Batch Control's guard. | Configure [Authorize Project](https://plugins.jenkins.io/authorize-project/) under **Manage Jenkins** > **Security**. |
| builds on this instance can run as SYSTEM or as an account that already has Configure permission | A holder of a `CONFIGURE` window can make a build change a job's permissions permanently. | Set a global default build authorization that runs every build as an account without `Job/Configure`. |
| these items were saved or created by a user whose permission came only from a temporary permission window | Items changed under a window that nobody has reviewed yet. | Check the changes, then select **Mark as reviewed** for each item. |

The build-identity warnings and the review list are described in
[SYSTEM builds and the global-matrix upgrade](../LIMITATIONS.md#system-builds-and-the-global-matrix-upgrade)
and in [Change control](change-control.md).

A second monitor, **Batch Control: standing change permissions bypass change control**, lists the users
and groups that hold `Job/Create`, `Job/Configure`, `Job/Delete` or `Job/Move` directly from the
strategy, outside permission windows. It reads only global matrix entries and global roles
([item 12](../LIMITATIONS.md#the-authorization-strategy)).

### Administrator checks on the Batch Control page

> **Available since:** 1963.ve560ed762ecd

Holders of `Overall/Administer` see an **Administrator checks** section on the Batch Control overview
(`/batch-control/`). It repeats what the two monitors above report, each in its own box titled with the
monitor's name and with the same buttons, such as **Mark as reviewed**. A monitor dismissed on
**Manage Jenkins** is still listed here, with the note *This monitor is dismissed on Manage Jenkins.*,
so dismissing a monitor never hides its remedy. With nothing to report, the section says
*No findings: the Batch Control monitors under Manage Jenkins have nothing to report.*

- Nobody else sees the section, including holders of `BatchControl/Manage` without
  `Overall/Administer`.
- While no Batch Control strategy is installed, only the strategy monitor's box is shown: the warning
  about the missing strategy comes from that monitor alone.
- The section adds no tab and no count; the tabs and their badges are unchanged.

## What is recorded

| Event | Record |
|---|---|
| A variant installed with **Install the Batch Control variant** | `STRATEGY_CHANGE`, target `authorization-strategy`, detail naming both strategies |
| The plain strategy restored with **Revert to the plain strategy** | `STRATEGY_CHANGE` |
| A window holder's authorization change reverted | `GRANT_VIOLATION` |
| A strategy selected on **Manage Jenkins** > **Security** | Nothing |

## Configuration as Code

Each variant takes the same schema as its parent under its own symbol. Permission names for Batch
Control use the form `BatchControl/<Name>`.

The matrix variant, from the reference configuration of the end-to-end suite (`e2e/casc/jenkins.yaml`,
two of its entries):

```yaml
jenkins:
  authorizationStrategy:
    batchControlProjectMatrix:
      entries:
        - user:
            name: admin
            permissions:
              - Overall/Administer
        - user:
            name: requester
            permissions:
              - Overall/Read
              - Job/Read
              - View/Read
              - Job/Build
              - BatchControl/Request
              - BatchControl/RequestGrant
```

The role variant, as applied in the Configuration as Code test of the plugin:

```yaml
jenkins:
  authorizationStrategy:
    batchControlRoleBased:
      roles:
        global:
          - name: admin
            permissions:
              - Overall/Administer
            entries:
              - user: admin
        items:
          - name: team
            pattern: team-.*
            permissions:
              - Job/Configure
            entries:
              - user: bob
```

matrix-auth's own `projectMatrix` symbol still installs the plain matrix-auth strategy. See [CasC reference](reference/casc.md).

## Limitations

### Only the two variants confer permission windows

Any other strategy, including Jenkins' built-in global matrix, gives run control and recording only,
and the monitor says so ([item 8](../LIMITATIONS.md#the-authorization-strategy)).

### Change control cannot intercept a save

If no variant is installed, change control has no effect on configuration changes, and only the
monitor tells you ([item 10](../LIMITATIONS.md#the-authorization-strategy)).

### Installing a plain strategy on the Security page turns windows off

Selecting a plain matrix-auth or role-strategy strategy on the Security page replaces the variant.
Open windows stop conferring until a variant is installed again; the monitor offers the conversion
([item 9](../LIMITATIONS.md#the-authorization-strategy)).

### The standing-permission monitor sees global entries only

Per-item matrix properties and item roles that grant change permissions are not listed
([item 12](../LIMITATIONS.md#the-authorization-strategy)).

## Troubleshooting

When working with the authorization strategies, you might encounter the following issues.

### An approved window has no effect

This issue occurs when change control is on but no Batch Control variant is installed. The monitor on
**Manage Jenkins** says that active grants do not confer any permission.

To resolve it, [convert the installed strategy](#convert-the-installed-strategy).

### `The installed authorization strategy (<class>) has no Batch Control variant, or its plugin is not installed.`

This issue occurs when **Install the Batch Control variant** is used on a strategy other than
matrix-auth's project-based or global matrix or role-strategy's role-based strategy.

To resolve it, select a variant on the Security page and configure it from scratch.

### `The installed authorization strategy is not a Batch Control strategy; there is nothing to revert.`

This issue occurs when the revert action is used while no variant is installed.

To resolve it, no action is needed.

### Batch Control does not load after you install role-strategy

This issue occurs when the installed role-strategy is older than 927.v9cf5527c4085.

To resolve it, upgrade role-strategy from **Manage Jenkins** > **Plugins** > **Available plugins**.

## Related topics

- [Concepts](concepts.md)
- [Change control](change-control.md)
- [Global settings](global-settings.md)
- [Permissions](reference/permissions.md)
- [Configuration as Code](configuration-as-code.md)
- [Known limitations: the authorization strategy](../LIMITATIONS.md#the-authorization-strategy)
