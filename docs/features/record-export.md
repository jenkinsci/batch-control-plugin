# Record export

> **Who uses it:** administrators (set up), auditors
> **Turned on by:** adding a target under **Manage Jenkins** > **Batch Control** > **Incidents and retention** > **Record export**

Record export keeps a continuous copy of the Batch Control records outside Jenkins, in a store you
control: a PostgreSQL, MySQL or MariaDB database that Jenkins writes into directly, or a receiver of
signed JSON batches (a webhook). It is meant for audits, and for keeping records longer than the plugin's
retention period in a place where nobody can rewrite them by editing files on the controller.

- Auditors answer "who approved this run" with SQL, on tables whose layout is the same on every
  installation.
- Administrators keep records past **Retention period (months)** without keeping them on the controller.

## How it works

- **Off until an administrator adds a target.** The list is empty by default. With no target nothing is
  written, no thread runs and no connection is made, so installing or upgrading the plugin changes
  nothing.
- **Nothing is lost; an event may arrive twice.** Every run record and change record, and every change of
  a run, grant or activation request, a grant, an activation state or an incident, becomes an event with
  a stable id. A batch counts as delivered only when the database commits it or the webhook answers
  `2xx`; anything else is sent again, without limit. The database tables ignore an event they already
  have, and a webhook receiver must do the same.
- **A copy of the records, not a backup.** It holds what the History screens show, not `$JENKINS_HOME`:
  no job configurations, build logs, configuration snapshots or typed parameter values.
- **Masked as on the screens.** Parameters are the masked text the plugin shows, secrets `********`.
  Configuration diffs and console tails are left out unless a target includes them.
- **Jenkins does not wait for the copy.** A target that is down never slows or fails a save, a request or
  the queue gate. Its records wait on the controller's disk until it is back.
- **Not analytics.** The plugin fixes the tables, but offers no reports or aggregates on top of them.

### Target kinds

| Kind (in **Add target**) | Writes to | Needs | JCasC symbol |
|---|---|---|---|
| **Database (PostgreSQL)** | 13 `bc_*` tables in a schema | The [PostgreSQL API plugin](https://plugins.jenkins.io/postgresql-api/), driver 42.7.11 or later | `database` |
| **Database (MySQL / MariaDB)** | The same 13 tables in a database | The [MariaDB API plugin](https://plugins.jenkins.io/mariadb-api/) 4.0.0 or later | `mysql` |
| **Webhook** | Your receiver, as signed JSON batches | A receiver reachable over `https` | `webhook` |

Batch Control bundles no database driver. **Add target** offers a database kind only while the plugin
that carries its driver is installed. Other databases, SQL Server among them, are not supported: use a
webhook target and a receiver that writes the tables
([Limitations](../LIMITATIONS.md#record-export) item 84).

### What a target receives

Each target chooses its categories under **Records to send**:

| Category (check box) | JCasC name | Events |
|---|---|---|
| **Run records** | `RUN` | One per build Batch Control records |
| **Change records** | `CHANGE` | One per change record, `CONFIG_CHANGE` and `RETENTION` included |
| **Request state changes** | `REQUEST` | Run, grant and activation requests, each time they are created or their status changes, with the transition |
| **Grants, activation states and incidents** | `ENTITY` | Each change of a permission window, a job's activation state or an incident |

Requests are sent with what they keep about themselves (when created and decided, by whom, approver
changes); incidents with their transitions. A request decision carries its transition, for example
`PENDING` to `APPROVED`, and the decider in `decidedBy`.

### The start point

A target's start point decides what it receives first. It is applied once, by the save that adds the
target, and cannot be changed afterwards.

| Start point | Run and change records | Current state sent |
|---|---|---|
| **Everything retained** (default) | Every record still kept, from the oldest retained month | Every stored request, grant, activation state and incident |
| **From a month** | From the beginning of that month, or of the oldest retained month if that is later | Every activation state, the open requests, grants and incidents, and those whose last activity is in that month or later |
| **From now** | Only records written after the save | Every activation state, and the open requests, grants and incidents |

Pending requests, active grants, activation states and open incidents are always sent, whatever the
start point, so the copy knows about them before they next change. History older than the target is not
replayed step by step: each request, grant, activation state and incident is sent once in its current
state.

### Delivery

- Each target reads the run records, the change records and a journal of entity changes, in order, and
  sends batches of up to 100 events.
- A batch that fails is sent again after 2 seconds, 10 seconds, 1 minute and then every 5 minutes,
  without limit. A webhook's `429` with `Retry-After` is honoured up to 5 minutes.
- Each target keeps its position in a file under `$JENKINS_HOME/batch-control/export/`. Sending resumes
  by itself after a restart.
- Retention does not delete what a target has not received: a month or a closed request, grant or
  incident stays on the controller until every target has it.

## Prerequisites

- `Overall/Administer`, to add, change, remove, test, retry or resend a target. A target sends what a
  `BatchControl/ViewHistory` holder can see out of Jenkins, beyond the reach of Jenkins permissions. A
  `BatchControl/Manage` holder without `Overall/Administer` sees the targets as a read-only table.
- For a database target, the driver plugin of its kind (above), and a server reachable from the Jenkins
  controller. Jenkins writes from the controller, not from an agent.
- For a webhook target, a receiver at an `https` URL. `http` is accepted only to a loopback address.

> [!WARNING]
> Whoever can read the database or the receiver reads every exported record, with job names, masked
> parameters, reasons and decision comments, whatever their Jenkins permissions. The copy is protected
> from the role Jenkins writes with, not from Jenkins administrators, who can read any credential
> ([Limitations](../LIMITATIONS.md#record-export) item 78).

## Set up a PostgreSQL target

### Prepare TLS on the server

A connection must use TLS, except to a loopback address (`localhost`, `127.0.0.0/8`, `::1`). The server
needs `ssl = on` and a certificate that names the host as Jenkins connects to it and is issued by an
authority in the **Java trust store of the Jenkins controller**. The plugin checks the certificate
there, as every other `https` connection of Jenkins does, and not in `~/.postgresql/root.crt`.

If the certificate comes from a private certificate authority, add that authority to a trust store
Jenkins is started with. A trust store given with `javax.net.ssl.trustStore` replaces the default one for
every `https` connection Jenkins makes, so start from a copy of the JDK's own:

```shell
keytool -importkeystore -noprompt -srckeystore "$JAVA_HOME/lib/security/cacerts" -srcstorepass changeit \
  -destkeystore /var/lib/jenkins/truststore.p12 -deststoretype PKCS12 -deststorepass changeit
keytool -importcert -noprompt -alias audit-db-ca -file audit-db-ca.crt \
  -keystore /var/lib/jenkins/truststore.p12 -storetype PKCS12 -storepass changeit
```

Then start Jenkins with the Java options
`-Djavax.net.ssl.trustStore=/var/lib/jenkins/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit
-Djavax.net.ssl.trustStoreType=PKCS12`, and restart it.

The role Jenkins writes with must log in with `scram-sha-256` (recommended) or `md5`. The plugin never
sends the password in clear text: a server that asks for a clear-text password (method `password`),
GSSAPI or SSPI gets no answer, and the connection is refused
([Limitations](../LIMITATIONS.md#record-export) item 81).

### Prepare the database

Use two roles, so that the role Jenkins writes with cannot change past rows: an **owner** (`bc_owner`)
that a database administrator uses to create the tables, and a **writer** (`bc_writer`) that Jenkins logs
in as.

To prepare the database:

1. As a superuser, connected with `psql` to the database (`audit` here), create the roles and the schema:

   ```sql
   SET password_encryption = 'scram-sha-256';
   CREATE ROLE bc_owner LOGIN;
   CREATE ROLE bc_writer LOGIN;
   \password bc_owner
   \password bc_writer
   CREATE SCHEMA batch_control AUTHORIZATION bc_owner;
   ```

1. Take the table script `V1__tables.sql` from the release you run, fill in the schema name and run it as
   the owner. In the plugin it is inside `WEB-INF/lib/batch-control.jar`; in the repository it is
   [`src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V1__tables.sql`](../../src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V1__tables.sql)
   (use the tag of your release):

   ```shell
   unzip -p "$JENKINS_HOME/plugins/batch-control/WEB-INF/lib/batch-control.jar" \
     io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V1__tables.sql > V1__tables.sql
   sed 's/\${schema}/batch_control/g' V1__tables.sql > V1__batch_control.sql
   psql -h audit-db.example.com -d audit -U bc_owner -v ON_ERROR_STOP=1 -f V1__batch_control.sql
   ```

   The script creates the 13 tables and records version 1 in `bc_schema_version`. Running it again
   changes nothing.

1. As the owner, grant the writer its rights:

   ```sql
   SET search_path TO batch_control;

   GRANT USAGE ON SCHEMA batch_control TO bc_writer;

   GRANT SELECT ON bc_schema_version, bc_event, bc_source,
     bc_run, bc_change, bc_request_transition, bc_incident_transition,
     bc_run_request, bc_grant_request, bc_activation_request,
     bc_grant, bc_activation_state, bc_incident
     TO bc_writer;

   GRANT INSERT ON bc_event, bc_source,
     bc_run, bc_change, bc_request_transition, bc_incident_transition,
     bc_run_request, bc_grant_request, bc_activation_request,
     bc_grant, bc_activation_state, bc_incident
     TO bc_writer;

   GRANT UPDATE ON bc_source,
     bc_run_request, bc_grant_request, bc_activation_request,
     bc_grant, bc_activation_state, bc_incident
     TO bc_writer;
   ```

1. Let the writer log in over TLS only, from the controller's address, in `pg_hba.conf`, then reload the
   configuration with `SELECT pg_reload_conf();`. `203.0.113.10` stands for the controller's address:

   ```text
   # TYPE   DATABASE  USER       ADDRESS            METHOD
   hostssl  audit     bc_writer  203.0.113.10/32    scram-sha-256
   ```

Never give the writer `DELETE` or `TRUNCATE` on any table, `UPDATE` on `bc_event` or the history tables
(`bc_run`, `bc_change`, `bc_request_transition`, `bc_incident_transition`), or ownership of the tables.
With any of these, past rows could be changed or removed through the credential Jenkins holds, and **Test
connection** warns.

### Store the role's password as a credential

Jenkins logs in with a **Username with password** credential of the system store: username `bc_writer`
and its password. Add it with **Add** next to the target's **Credentials** field, or beforehand under
**Manage Jenkins** > **Credentials**, and set **Scope** to **System (Jenkins and nodes only)**. With scope
Global, any job can read the password and write rows of its own as this role; the field warns about it,
and about a credential that cannot be found or is of another kind.

### Add the target

To add the target:

1. Go to **Manage Jenkins** > **Batch Control**. A holder of `Overall/Administer` can also use **Batch
   Control** > **Configuration**.
1. Under **Incidents and retention** > **Record export**, select **Add target**, then **Database
   (PostgreSQL)**.
1. Enter a **Name**, for example `audit-main`.
1. Enter the **Host**, the **Port** (default `5432`), the **Database** and the **Schema** (default
   `batch_control`).
1. In **TLS mode**, keep **verify-full** unless you have a reason to change it.
1. In **Credentials**, select the writer's credential.
1. Under **Records to send**, clear the categories the target should not receive.
1. Optional: select **Include configuration diffs and console tails**.
1. Select **Test connection**, and check the answer (next section).
1. Under **Start point**, select **Everything retained**, **From a month** with a month, or **From now**.
1. Select **Save**.

The block's status changes to **Sending past records**, then **Delivering**. Nothing is sent before the
save. A save is refused, with what you entered shown again and `Nothing was saved. Record export: ...` at
the top, when a target breaks a rule, for example a connection without TLS to a host that is not a
loopback address.

![The Add target button of Record export, with its menu open above it: a Filter field, then three entries, Database (PostgreSQL), Database (MySQL / MariaDB) and Webhook, framed.](../images/record-export-add-menu.png)

### Test the connection

**Test connection** connects with the values in the block, saved or not, and writes nothing. It reports
the TLS mode and the table version, checks `USAGE` on the schema and then the rights on every `bc_*`
table, and names each right the role lacks and each right it should not have.

| Answer | Meaning |
|---|---|
| `Connected (TLS mode verify-full). Tables: version 1; this role may insert and update them, and may not delete or change past rows.` | Ready. Save. |
| `... This role lacks SELECT on bc_event, bc_run; INSERT on bc_source, which the plugin needs to write.` | A grant is missing. A target saved like this stays **Not delivered**, and nothing is lost meanwhile. |
| `... This role may also <right> on <tables>, so past rows could be changed or removed through it. ...` | The role can write, but the copy is not protected, for example because it owns the tables. Use the writer, or revoke those rights. |
| `... Missing tables: <tables>.` | Only some of the 13 tables exist. Run the script again as the owner; it creates only what is missing. |
| `Connected (...). This role lacks USAGE on schema <schema>, which the plugin needs to reach its tables. ...` | `GRANT USAGE ON SCHEMA` is missing. |
| `Connected (...). Tables: none yet; this role may create them in schema <schema>.` | The plugin creates the tables at the first connection after the save. The role then owns them, which suits a trial, not an audit copy. |
| `Connected (...). Tables: none yet, and this role may not create them in schema <schema>. ...` | Create the tables as the owner. |
| `Connected (...), but the schema <schema> does not exist. ...` | Create the schema, or correct **Schema**. |
| `Connected (...), but the tables are version 2; this plugin knows 1.` | See [Troubleshooting](#tables-are-version-2-this-plugin-knows-1). |
| `Could not connect (TLS mode <mode>): ...` | No connection was made; the SQL state or failure kind says why ([Troubleshooting](#troubleshooting)). |

![A new Database target (PostgreSQL) block. Its status reads New target. Nothing is sent until you save. The fields hold Name audit-main, Host export-db, Port 5432, Database audit, Schema bc_main, TLS mode verify-full (default): encrypted, the certificate and host name are checked, and Credentials r32-pg-owner (e2e-32 PostgreSQL role bc_owner), with an Add button. Under Records to send, Run records, Change records, Request state changes and Grants, activation states and incidents are checked. Include configuration diffs and console tails is unchecked, with the note: Their masking is best effort. Leave this off unless the database is as protected as Jenkins. Enabled is checked. Start point offers Everything retained (2026-10 to now), selected, From a month and From now, with the note: Pending requests, active grants, activation states and open incidents are always sent. The start point cannot be changed after saving; Resend sends an earlier month later. A frame surrounds the Test connection button and its answer: Connected (TLS mode verify-full). Tables: none yet; this role may create them in schema bc_main.](../images/record-export-new-database.png)

The screenshot comes from a test installation whose credential belongs to the tables' owner. Use the
writer instead.

## Set up a MySQL or MariaDB target

A **Database (MySQL / MariaDB)** target writes the same 13 `bc_*` tables as a PostgreSQL target, with the
same names, columns and rules. MySQL and MariaDB have no schemas: the tables go directly into the
database, so give the copy a database of its own. The driver is MariaDB Connector/J from the MariaDB API
plugin 4.0.0 or later, which connects to MySQL servers as well; the MySQL API plugin is not used.

Tested end to end with MySQL 8.4 and MariaDB 11.4, and by a shorter run with MySQL 9.7, MariaDB 10.11 and
MariaDB 11.8. Other versions are not tested.

### Choose a TLS mode and a login method

The TLS modes are those of the PostgreSQL target, and the certificate is checked against the Java trust
store of the controller in the same way. The plugin sends the password itself only inside TLS to a
server whose host name was checked, or to a loopback address, so the login method matters:

| Server and login method | verify-full | verify-ca, require | disable |
|---|---|---|---|
| MySQL 8.4 or 9, any account (`caching_sha2_password` or `mysql_native_password`) | Works | Refused to a host that is not a loopback address | Loopback address only |
| MariaDB, `mysql_native_password`, `ed25519` or `parsec` | Works | Works | Loopback address only |
| `mysql_clear_password`, `sha256_password`, PAM (`dialog`), Kerberos, GSSAPI, Windows logins | Refused | Refused | Refused |

A MySQL server asks every account to log in with `caching_sha2_password` first, which can send the
password itself, so MySQL needs **verify-full** to any host that is not a loopback address
([Limitations](../LIMITATIONS.md#record-export) item 89).

### Prepare the database

To prepare the database:

1. With an administrative account, create the database (`audit` here). Its name is a letter or `_`
   followed by up to 63 letters, digits or `_`:

   ```sql
   CREATE DATABASE audit;
   ```

1. Take the table script from the release you run, fill in the binary collation of your server, and run
   only the two lines for your server. The collation is `utf8mb4_0900_bin` on MySQL and
   `utf8mb4_nopad_bin` on MariaDB. In the repository the script is
   [`src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/mysql/V1__tables.sql`](../../src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/mysql/V1__tables.sql):

   ```shell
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

   The script creates the 13 tables and records version 1 in `bc_schema_version`. Run again after it
   completed, it stops at that last statement with a duplicate-key error, which changes nothing.

1. After the tables exist, create the writer and grant its rights. `203.0.113.10` stands for the
   controller's address, and `REQUIRE SSL` refuses the account's logins without TLS:

   ```sql
   -- MySQL: caching_sha2_password, the default method. Needs verify-full.
   CREATE USER 'bc_writer'@'203.0.113.10' IDENTIFIED BY 'change-me' REQUIRE SSL;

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

   Replace `change-me` with the password, or set it afterwards with `ALTER USER`. On MariaDB the default
   method is `mysql_native_password`; `ed25519` works too.

`SELECT` and `INSERT` may be granted on the whole database (`ON audit.*`); `UPDATE` may not, because on
the database it covers `bc_event` and the history tables too. Never give the writer `DELETE`, `DROP` or
`UPDATE` on `bc_event`, `bc_run`, `bc_change`, `bc_request_transition` or `bc_incident_transition`.

### Add the target

Store the writer's user name and password as a **Username with password** credential with scope
**System**, as for PostgreSQL. Then follow the PostgreSQL steps under [Add the target](#add-the-target)
with **Add target** > **Database (MySQL / MariaDB)**. The block differs in these fields:

| Field | Default | Description |
|---|---|---|
| **Host** | none | A host name or IP address; an IPv6 address is written as it is, for example `2001:db8::5`. |
| **Port** | `3306` | 1 to 65535. |
| **Database** | none | The database that holds the tables. It must exist. |
| **Schema** | none | Not present: the database holds the tables. |

**Test connection** gives the same answers as for PostgreSQL, with "this account" in place of "this
role", and these as well:

| Answer | Meaning |
|---|---|
| `Could not connect (...): ... The server refused the user name or the password.` | Check the credential against the account, including the account's host part. |
| `Could not connect (...): ... The database does not exist; ask a database administrator to create it.` | Create the database, or correct **Database**. |
| `Could not connect (...): ... This account has no right on the database.` | The grants are missing. |
| `Could not connect (TLS mode verify-full): the TLS handshake failed: the server's certificate is not trusted by the Java trust store of the controller, or the server's TLS is not usable.` | The certificate does not name the host as entered, or its authority is not in the Java trust store. |
| `Could not connect (...): the server does not offer TLS.` | Turn on TLS on the server. |
| `Could not connect (TLS mode require): the server asked for caching_sha2_password, which this plugin allows only with verify-full or to a loopback address, so MySQL needs verify-full to this host. ...` | Choose **verify-full**. |
| `Could not connect (...): the MariaDB API plugin 4.0.0 or later is required.` | Update the MariaDB API plugin. |

![A saved Database target (MySQL / MariaDB) block. A frame surrounds its status: Delivering. Last delivered 2026-12-21 18:33:20 KST. Nothing unsent. The fields hold Name my84, Host export-mysql, Port 3306, Database bc_my84, TLS mode verify-full (default): encrypted, the certificate and host name are checked, and Credentials r32-my-writer (e2e-32 MySQL account bc_writer), with an Add button; there is no Schema field. Under Records to send, Run records, Change records, Request state changes and Grants, activation states and incidents are checked. Include configuration diffs and console tails is unchecked, with the note: Their masking is best effort. Leave this off unless the database is as protected as Jenkins. Enabled is checked, with the note: A paused target sends nothing and keeps its position. Retention stays held for the months it has not received; removing the target releases them. Start point reads: Everything retained, chosen when the target was added. The start point cannot be changed; use Resend to send an earlier month again. The buttons Test connection and Resend… follow.](../images/record-export-mysql.png)

## Set up a webhook target

A webhook target suits a store that is not PostgreSQL, MySQL or MariaDB, or a pipeline of your own.
Jenkins posts the events as signed JSON batches; the receiver stores them. The batch format, the headers
and a receiver example are in [Webhook payloads](reference/webhook-payloads.md#export-batch-body-schema-1).

To add a webhook target:

1. Create two **Secret text** credentials with scope **System**: one whose value is the receiver's URL,
   and one whose value is a signing secret, for example the output of `openssl rand -hex 32`.
1. Go to **Manage Jenkins** > **Batch Control**.
1. Under **Incidents and retention** > **Record export**, select **Add target**, then **Webhook**.
1. Enter a **Name**, then select the **URL credential** and the **Signing secret credential**.
1. Under **Records to send**, clear the categories the target should not receive.
1. Select **Send test batch**.
1. Under **Start point**, choose where the target starts.
1. Select **Save**.

The URL must use `https`; `http` is accepted only to a loopback address. The signing secret is required:
the copy is an audit record only if the receiver can tell that a batch came from this Jenkins. A URL to a
loopback host is posted directly, never through the Jenkins proxy; any other host goes through the proxy
configured in Jenkins, unless it is in its no-proxy list.

**Send test batch** signs and sends a batch with no events, with `X-Batch-Control-Event: export-test`,
through the credentials chosen in the block, saved or not. It shows only the HTTP status, for example
`HTTP 204: the receiver accepted the test batch.`, or why nothing could be sent.

### Verify the setup

After the save, the target's block shows **Delivering**, `Last delivered <time>.` and `Nothing unsent.`
In a database, `SELECT count(*) FROM batch_control.bc_event;` (PostgreSQL) or
`SELECT count(*) FROM audit.bc_event;` (MySQL, MariaDB) returns more than zero once a record exists.

![The same target after saving. A frame surrounds its status: Delivering. Last delivered 2026-12-21 10:56:28 KST. Nothing unsent. The fields keep their values, and Start point now reads: Everything retained, chosen when the target was added. The start point cannot be changed; use Resend to send an earlier month again. The buttons Test connection and Resend… follow, and Add target is below the block.](../images/record-export-entry.png)

## Use the copy

### As an auditor

The database kinds write 13 tables whose names start with `bc_`. Their columns are the plugin's field
names in snake case, and every table except `bc_schema_version` has `instance_id`, the controller the row came from.
`bc_schema_version` has only `version`. The full list
of columns is in [`DESIGN-RECORD-EXPORT.md` section 11](../DESIGN-RECORD-EXPORT.md#11-the-tables).

| Table | Kind | One row per |
|---|---|---|
| `bc_event` | raw, insert only | event received, the event itself in `payload` |
| `bc_source` | current | controller (`root_url`, first and last seen) |
| `bc_run` | history | run record |
| `bc_change` | history | change record |
| `bc_request_transition` | history | status change of a run, grant or activation request, with its `actor` |
| `bc_incident_transition` | history | incident status change |
| `bc_run_request`, `bc_grant_request`, `bc_activation_request` | current | request |
| `bc_grant` | current | permission window |
| `bc_activation_state` | current | job |
| `bc_incident` | current | incident |
| `bc_schema_version` | meta | applied table version |

- **History tables only grow.** Each record and status change is one row, never changed.
- **Current tables hold the latest state.** An event replaces a row only when it is newer than the event
  the row came from, so batches sent again, in any order, leave the same rows.
- **Nothing is deleted.** An entity removed in Jenkins gets `deleted_at`; a renamed job gets a row under
  the name it has after the change, with `previous_key`. Records that retention deletes in Jenkins stay in the copy.
- **Times** are `timestamptz` in PostgreSQL and `DATETIME(6)` in UTC in MySQL and MariaDB.

To find who approved run 42 of `etl/nightly`:

```sql
SET search_path TO batch_control;

SELECT r.run_id, r.started_at, r.result, r.started_by,
       q.requester, q.reason, q.decided_by, q.decided_at, q.decision_comment
FROM bc_run r
LEFT JOIN bc_run_request q ON q.instance_id = r.instance_id AND q.id = r.run_request_id
WHERE r.job_full_name = 'etl/nightly' AND r.build_number = 42
ORDER BY r.started_at;
```

A run with an empty `requester` was not started through an approved run request.

To follow one request step by step:

```sql
SELECT at, from_status, to_status, actor, recovered
FROM bc_request_transition
WHERE request_kind = 'RUN' AND request_id = '4b58b0bc-6d14-48ef-a402-664300e11d7d'
ORDER BY at;
```

To list the change records of a job, with the permission window each was made under:

```sql
SELECT at, change_type, changed_by, grant_id, detail, has_diff
FROM bc_change
WHERE target = 'etl/nightly'
ORDER BY at;
```

On MySQL and MariaDB, run the queries after `USE audit;` instead of `SET search_path`. With several
controllers in one database, add `instance_id` to every join and filter.

## Operate a target

Each saved target's block starts with its status:

| Status | Meaning |
|---|---|
| **Delivering** | `Last delivered <time>.` (or `Nothing delivered yet.`), then `Nothing unsent.` or `Sending the newest records.` |
| **Sending past records** | A start point or a resend is in progress, with the month reached and, while current states are sent, a count. |
| **Not delivered** | Since when, how many batches in a row failed, the last failure (an HTTP status, an SQL state, or a failure kind such as `cannot connect`), and how long the batch now being retried has been failing. |
| **Paused** | `Nothing is sent. The target keeps its position.` |

The status never shows a password, a URL or a secret. The failure details and the count of skipped
records are kept in memory and start again at a restart.

![The audit-main block while its database is stopped. A frame surrounds the red status: Not delivered since 2026-12-21 13:30:47 KST (3 batches in a row). Last failure: SQL state 08001. Failing for 33 sec. Another frame surrounds the Retry now button, next to Resend…, below Test connection.](../images/record-export-not-delivered.png)

### Retry a target now

1. In the target's block, select **Test connection**, and wait until it says `Connected`.
1. Select **Retry now**.

**Retry now** is shown while the target is not delivering. It sends the pending batch at once instead of
waiting for the next attempt, which after a few failures is up to 5 minutes away. It changes nothing else
and is not recorded.

### Resend from a month

1. Save any pending changes to the target. **Resend…** acts on the saved target.
1. In the target's block, select **Resend…**.
1. In the dialog, select a month under **From month**, then select **Resend**.

The target goes back to the beginning of that month and sends the current state of every entity again.
Events the target already has are ignored. Use it to fill the past of a category selected later, to give
a **From now** target an earlier month, or to refill a database restored from an older backup. A resend is
recorded as a `CONFIG_CHANGE` with the detail `Record export target <name>: resend from <month>`.

### Pause, change or remove a target

- **Pause:** clear **Enabled** and save. A paused target sends nothing and keeps its position. It keeps
  holding retention, so the disk grows while it stays paused.
- **Change:** a different host, port, database, schema, TLS mode, credential, URL or set of records keeps the
  target's position. A category selected later starts at the current position; **Resend…** fills its
  past. The start point cannot be changed, and a different name makes a different target.
- **Remove:** select the block's **×** and save. When the target has records it has not received, or
  holds retention, a confirmation says so. Its tables and rows in the database stay. To accept a gap, this
  is the only way: there is no "skip to now".

### Warnings on Manage Jenkins

**Manage Jenkins** shows administrators three warnings about targets, each with a **Review record
export** button:

| Warning | Shown when | What to do |
|---|---|---|
| `Batch Control: these record export targets are behind, so the external copy is missing recent records. ...` | Three batches in a row failed, a batch has been failing for more than an hour, or tables of a newer version stopped the target | Fix the cause in the target's status, then **Test connection** and **Retry now**. Nothing is lost |
| `Batch Control: retention is keeping records that a record export target has not received, so disk use grows until it does.` | Retention keeps a month or closed entities for a target | Get the target delivering again, or remove it to accept the gap |
| `Batch Control: record export target <name> lost its position, so it is sending again from <month>, the oldest retained month. ...` | The file that holds the target's position is missing, unreadable or no longer matches the record files, for example after a restore | Nothing: expect a burst of sending until the target has caught up |

The hour of the "behind" warning is the system property
`io.jenkins.plugins.batchcontrol.ops.export.RecordExporter.behindWarningMinutes` (default `60`).

## Settings

Targets are global, part of the Batch Control configuration. Every kind has these fields:

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Name** | `name` | none | Required. 1 to 64 letters, digits, `.`, `-` or `_`, not starting with `.`, not a Windows device name (`CON`, `PRN`, `AUX`, `NUL`, `COM1` to `COM9`, `LPT1` to `LPT9`). Unique without letter case. Renaming a target makes it a different target. |
| **Records to send** | `categories` | all four | Optional. `RUN`, `CHANGE`, `REQUEST`, `ENTITY`; at least one. |
| **Include configuration diffs and console tails** | `includeDiffs` | `false` | Optional. Change records carry the configuration diff and incidents the console tail, masked as on the History screens. Their masking is best effort ([Limitations](../LIMITATIONS.md#record-export) item 75). |
| **Enabled** | `enabled` | `true` | Optional. Clear to pause the target. |
| **Start point** | `startPoint`, `startMonth` | `ALL_RETAINED` | Optional. `ALL_RETAINED`, `FROM_MONTH` with `startMonth: "YYYY-MM"`, or `NOW`. Applied once, by the save that adds the target. |

Database fields:

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **Host** | `host` | none | Required. A host name or an IP address. There is no JDBC URL and no driver setting. |
| **Port** | `port` | `5432` (PostgreSQL), `3306` (MySQL / MariaDB) | Optional. 1 to 65535. |
| **Database** | `database` | none | Required. |
| **Schema** | `schema` | `batch_control` | Optional, PostgreSQL only. A lower-case letter or `_` followed by up to 62 lower-case letters, digits or `_`. It must exist. |
| **TLS mode** | `tlsMode` | `VERIFY_FULL` | Optional. `VERIFY_FULL`, `VERIFY_CA`, `REQUIRE`, or `DISABLE` (loopback addresses only). |
| **Credentials** | `credentialsId` | none | Required. A Username with password credential of the system store. |

The TLS modes:

| Mode | What is checked |
|---|---|
| **verify-full** | Encrypted; the certificate must be issued by an authority in the Java trust store, and must name the host. |
| **verify-ca** | Encrypted; the certificate must be issued by an authority in the Java trust store, but the host name is not checked. |
| **require** | Encrypted; the certificate is not checked. |
| **disable** | Not encrypted. Accepted only to a loopback address. |

Use **verify-ca** and **require** only on a network you trust: a machine in the middle can pose as the
database, and the records it accepts count as delivered
([Limitations](../LIMITATIONS.md#record-export) item 82).

Webhook fields:

| Setting (UI label) | CasC key | Default | Description |
|---|---|---|---|
| **URL credential** | `credentialsId` | none | Required. A Secret text credential holding the URL: `https`, or `http` to a loopback address. |
| **Signing secret credential** | `signingCredentialsId` | none | Required. A Secret text credential whose value signs every batch. |

## What is recorded

Every saved change to the list writes one `CONFIG_CHANGE` record naming each target added, changed or
removed by kind and name, with the start point of an added target and the names of the fields that
changed, never their values, for example `exportTargets: added database target audit-main (start point
ALL_RETAINED)`. A resend is recorded too. **Retry now** and **Test connection** are not recorded.

Each failed batch is logged at `WARNING` (logger `io.jenkins.plugins.batchcontrol.ops.export`) with the
target and the failure, never a password, URL or secret.

A `BatchControl/Manage` holder without `Overall/Administer` sees the targets as a read-only table with
the columns **Name**, **Kind**, **Status**, **Records**, **Diffs and console tails**, **Start point** and
**Last delivered**, without hosts, credentials or failure details.

![The Record export entry as a BatchControl/Manage holder without Overall/Administer sees it, framed: a table with the columns Name, Kind, Status, Records, Diffs and console tails, Start point and Last delivered. It lists seven targets, six of kind Database and one Webhook named hook, each with the status Delivering and the records All. audit-diffs has its diffs and console tails Included, the others Not included. The start points are Everything retained, From 2026-12 for f-month, and From now for f-now and hook. Every target was last delivered 2026-12-21 10:58:40 KST. Below the table: Only a Jenkins administrator (Overall/Administer) can add, change, remove or resend record export targets.](../images/record-export-read-only.png)

## Configuration as Code

The targets round-trip through JCasC under `unclassified: batchControl: exportTargets:`. These items are
the ones the plugin's JCasC tests apply (tests T-14-62 and T-14-100), with every field set away from its
default:

```yaml
unclassified:
  batchControl:
    exportTargets:
      - database:
          name: audit-copy
          host: db.example.com
          port: 6543
          database: audit
          schema: bc_audit
          tlsMode: REQUIRE
          credentialsId: db
          categories: [RUN, CHANGE]
          includeDiffs: true
          startPoint: FROM_MONTH
          startMonth: "2026-01"
          enabled: false
      - webhook:
          name: siem
          credentialsId: hook
          signingCredentialsId: sig
          categories: [REQUEST, ENTITY]
          startPoint: NOW
          enabled: false
      - mysql:
          name: audit-my
          host: db.example.com
          port: 3307
          database: Audit_DB
          tlsMode: REQUIRE
          credentialsId: my
          categories: [RUN, ENTITY]
          includeDiffs: true
          startPoint: FROM_MONTH
          startMonth: "2026-01"
          enabled: false
```

- The form's rules apply to an import: a bad or duplicate name, `DISABLE` to a host that is not a
  loopback address, or a webhook without a signing secret makes the import fail and leaves the list
  unchanged.
- A file that declares `exportTargets` sets the list to exactly those targets: a target added in the UI
  and missing from the file is removed when the file is applied, with its position.
- The start point is applied once, by the import that adds the target. Applying the same file again, at
  every start for example, keeps the target's position.
- `credentials: system: domainCredentials:` replaces every credential of the system store when it is
  applied. Declare the target's credentials there only together with all the others.

See [Configuration as Code reference](reference/casc.md) for the full schema.

## Limitations

### A crash at the wrong moment can cost the copy one intermediate state

The final state still arrives, marked `recovered` ([Limitations](../LIMITATIONS.md#record-export) item
73).

### Order is exact within a stream, and best effort across streams

Run records, change records and entity changes are three streams (item 74).

### A target that is not receiving holds retention, and the disk grows

Retention keeps what a target has not received until it has, or until the target is removed (items 76
and 86).

### A target that lost its position sends everything retained again

The copy ignores what it already has; expect a burst of sending (item 77).

### Records longer than 1 MiB are skipped

They are skipped as every reader of the record files skips them, logged and counted in the status
(item 83).

### PostgreSQL, MySQL and MariaDB are the only databases

SQL Server and other databases are not supported. Use a webhook target and a receiver of your own
(item 84).

### Controllers that share tables must run compatible versions

A controller whose Batch Control does not know the tables' version stops writing to them (item 88).

### U+0000 is stored as U+FFFD

PostgreSQL cannot store the character U+0000; the database kinds write U+FFFD and keep the event's id
(item 79).

## Troubleshooting

When working with record export, you might encounter the following issues. The target's status and
**Test connection** name the failure: an HTTP status, an SQL state (the database's five-character error
code) or a fixed failure kind.

### SQL state `28P01`

This issue occurs when the PostgreSQL server refused the user name or password.
To resolve it, check the credential's username and password against the role, and that the role has a
password stored for `scram-sha-256`.

### SQL state `42501`

This issue occurs when the role lacks a right: on the schema, on a table, or, with an empty schema, to
create the tables.
To resolve it, select **Test connection**, which names each missing right, grant it, then select **Retry
now**.

### SQL state `08004` or `The server refused the connection: it may not offer TLS, or it asked for the password in clear text, ...`

This issue occurs when the server has TLS off, or `pg_hba.conf` asks the role for `password`, GSSAPI or
SSPI.
To resolve it, turn on `ssl` on the server, and use a `hostssl` line with `scram-sha-256` or `md5`.

### SQL state `08001` or `cannot connect`

This issue occurs when there is no connection: the server is down, or the host, the port, a firewall or
a name lookup is wrong.
To resolve it, check that the controller reaches the host and port, then select **Test connection** and
**Retry now**.

### A verify mode cannot connect, while `require` can

This issue occurs when the certificate's issuer is not in the Java trust store of the controller, or the
certificate does not name the host as entered.
To resolve it, add the authority to the trust store and restart Jenkins, or enter the host name the
certificate names. A file under `~/.postgresql/` is not read.

### `tables are version 2; this plugin knows 1`

This issue occurs when the tables are newer than this plugin, for example because another controller
writing to the same tables runs a newer Batch Control. The target stops and is listed on the behind
warning; its records wait on the controller.
To resolve it, update Batch Control on this controller. The restart that completes the update resumes
the target.

### `the PostgreSQL API plugin is not installed` or `the MariaDB API plugin is not installed`

This issue occurs when the plugin that carries the driver was removed or never installed. The saved
target stays in the list.
To resolve it, install the plugin. Its records are sent once it is back.

### `the PostgreSQL driver cannot refuse a clear-text password (it needs 42.7.11 or later)`

This issue occurs when the PostgreSQL API plugin carries an older driver. No connection is made.
To resolve it, update the PostgreSQL API plugin.

### `the MariaDB API plugin 4.0.0 or later is required`

This issue occurs when the installed MariaDB API plugin is older than 4.0.0. No connection is made.
To resolve it, update the MariaDB API plugin.

### `the server asked for <method>, an authentication method this plugin does not allow`

This issue occurs when a MySQL or MariaDB account uses a method the plugin never uses, such as
`sha256_password` or PAM (`dialog`). Nothing was sent.
To resolve it, give the account `caching_sha2_password` (MySQL, with verify-full),
`mysql_native_password`, `ed25519` or `parsec`.

### Webhook `HTTP 401` or `HTTP 403`

This issue occurs when the receiver refused the signature: another signing secret, a signature computed
over parsed JSON instead of the raw body, or a timestamp it found too old.
To resolve it, compare the secret at both ends and check the receiver against
[Verify a signature](reference/webhook-payloads.md#verify-a-signature). **Send test batch** shows the
answer at once.

### Webhook `HTTP 3xx`

This issue occurs because redirects are not followed.
To resolve it, store the final URL in the URL credential.

### `Since Jenkins started, <n> over-long records (larger than 1 MiB) were skipped and not sent.`

This issue occurs when a record line is longer than 1 MiB. The target moves past it.
To resolve it, nothing in the target needs fixing. The `WARNING` in the log names the stream, the month
and the byte offset of each line.

## Related topics

- [Webhook payloads](reference/webhook-payloads.md)
- [Audit history](audit-history.md)
- [CSV exports and monthly summaries](csv-and-monthly-summaries.md)
- [Global settings](global-settings.md)
- [REST API and external integration](rest-api.md)
- [Configuration as Code reference](reference/casc.md)
