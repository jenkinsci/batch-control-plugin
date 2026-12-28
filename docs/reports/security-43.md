# Security Review 43

Scope: the MySQL / MariaDB record export target of D-89b (#220),
`git diff feat/record-export...feat/export-mysql -- src/main` (merge base `08acf303`). Read at
`b2067f91`. While I reviewed, the branch moved from `fbb5e46d` through `1fc3eff2` (the F-10
texts and `refusedMethod`) to `b2067f91` (help texts), and both commits are covered. D-89 itself
is not reviewed again (security-42). The shared code that moved into `PostgresDialect` and
`DatabaseForms` was checked only to confirm the move kept its checks.

Standards: HOSTING-CHECKLIST section B, the CLAUDE.md code conventions,
`docs/DESIGN-RECORD-EXPORT.md` sections 8, 11a (with the amended "Passwords" paragraph) and 12, and
the driver research (`mysql-findings.md` sections 1.6 and 2).

Method:
- I read every changed file under `src/main` in full: `MariadbConnector`, `MysqlDialect`,
  `MysqlExportTarget`, `SqlDialect`, `DatabaseForms`, the `DatabaseWriter`, `RecordExporter` and
  `ExportScreens` diffs, the jelly and help files, and `ops/sql/mysql/V1__tables.sql`.
- I checked the driver's side against the MariaDB Connector/J 4.0.0 sources in the research
  scratchpad (`mysqlres/src/mdb-4.0.0`):
  - `Configuration` (URL and property parsing, masking);
  - `AuthenticationPluginLoader`, `StandardClient` and `CachingSha2PasswordPlugin`;
  - `DefaultTlsSocketPlugin`, `ClientMessage`, `NonRegisteringDriver` and `VersionFactory`;
  - the client-side escaping in `ClientPreparedStatement` and `StringCodec`.
- I checked the contents of the 3.5.10, 3.5.11 and 4.0.0 driver jars.
- One timing probe ran from the scratchpad (`sec43/LikeProbe.java`, a copy of `Grants.like`). It
  did not touch the worktree.
- As instructed, I ran no Maven and no Docker in the worktree, so SpotBugs was not refreshed.

## Summary: BLOCKER 0 / HIGH 0 / MEDIUM 0 / LOW 2 / INFO 1

No path sends the password in clear text outside `verify-full` or a loopback address.
- The URL takes no parameter.
- No property carries a user value except the credential's own user and password.
- The driver floor is checked before any credential is read or any socket is opened.
- Every new web method has POST and an Overall/Administer check first.

The two LOW findings are robustness issues in Test connection and in the floor check.

## BLOCKER (grounds for hosting rejection)

None.

## HIGH

None.

## MEDIUM

None.

## LOW

- [S-43-01] `ops/export/MysqlDialect.java:966-981` (`Grants.like`), called from `:943-962`
  (`may`) and `:887-888` (`GRANT`) on the lines of `SHOW GRANTS` (`:899`, called from `test` at
  `:765` and `:782`).
  **A database pattern in a grant line can hold the Test connection request thread for hours.**
  - `like` turns each `%` of a pattern that the server sent into `.*` and runs it with
    `java.util.regex`. A pattern of many `%` followed by a character the name does not contain
    backtracks exponentially.
  - Measured with a copy of `like` and a 40-character database name: 7 `%` took 214 ms and 8 `%`
    took 1.1 s, about 5 times longer for each extra `%`. Sixteen `%` (a valid MySQL database
    pattern, for example `GRANT CREATE ON `%%%%%%%%%%%%%%%%x`.* TO ...`) would take days.
  - This is CPU in the controller, so `socketTimeout` does not bound it.
  - Who can trigger it:
    - the database server the administrator points Test connection at;
    - with `require` or `verify-ca`, anyone in the middle, who can accept any login and answer
      `SHOW GRANTS` itself.
    - The writer never parses grants, so delivery is not affected.
  - `GRANT`'s lazy `(.+?)` over an unbounded line is polynomial at worst, but it is unbounded too.
  - Basis: checklist B (input from another system is validated before use); design 12 (Test
    connection is a read-only check). Severity LOW: Test connection is started by an
    administrator, and it costs one request thread per click.
  - Fix direction (core-dev):
    - Match a grant's database pattern with a linear wildcard matcher instead of a regex. The
      usual two-pointer match with one backtrack point for `%`, where `_` is one character and
      `\` escapes, is O(name × pattern).
    - Ignore a `SHOW GRANTS` line longer than a fixed bound (for example 4096 characters) before
      `GRANT` runs.
  - Proposed regression test (test-author):
    - Given an embedded MariaDB account with `GRANT CREATE, DROP ON `%%%%%%%%%%%%%%%%x`.*` and no
      tables in its 64-character database `aaaa…a`,
    - When Test connection runs,
    - Then it answers within 10 s and says that the account may not create the tables.
    - Unit form: `Grants.parse` of that line, then `may("CREATE", "a".repeat(64), null)`, is
      `false` under `assertTimeoutPreemptively(1 s)`. `like("a_b", "a\\_b")` is true and
      `like("axb", "a\\_b")` is false.

- [S-43-02] `ops/export/MariadbConnector.java:232-245` (`driver`, `driver.getMajorVersion() <
  DRIVER_FLOOR`).
  **The 4.0.0 floor depends on a resource file. When that file is not visible, any driver passes.**
  - `NonRegisteringDriver.getMajorVersion()` returns `VersionFactory.getInstance()`. That reads
    `mariadb.properties` through the driver's class loader. If the file is not found, it prints a
    line and assumes `"5.5.0"` (`util/VersionFactory.java:18-31`). The research (section 2.7)
    warned about exactly this.
  - With the official jars the floor works, and both refusals come before the credential is read:
    - 3.5.10 has no `NonRegisteringDriver`, so the plugin gives `OLD_DRIVER`;
    - 3.5.11 has the class, and its `mariadb.properties` says `3.5.11`, so it is refused.
  - A 3.5.11 build repackaged without that file, for example a shaded jar on the servlet
    container's class path, would pass the floor. That driver puts the unknown
    `deferCertificateValidation` into `nonMappedOptions`, and it always defers certificate
    validation (research section 1.6). This weakens the trust-store-only promise of design 11a.
  - PostgreSQL does not have this weakness: `PostgresConnector.knows("requireAuth")` detects the
    feature instead of reading a version number.
  - Basis: design 11a "Driver" (below 4.0.0 no connection is made); checklist B (security
    properties must not be silently ignored). Severity LOW: it needs a non-standard driver jar on
    the controller.
  - Fix direction (core-dev): keep the major-version check, and also detect the feature.
    - Call `driver.getPropertyInfo(url, fixedPropertiesWithoutUserAndPassword)`. It only parses,
      opens no socket, and lists every option of the driver's own `Configuration.Builder` with
      its effective value.
    - Refuse with `OLD_DRIVER` unless `deferCertificateValidation` is listed as `false` and
      `restrictedAuth` is listed with the mode's list.
    - Do this still before `DatabaseWriter.credentials`.
    - This also catches a misspelt fixed key, which the driver would otherwise ignore silently.
  - Proposed regression test (unit, core-dev or test-author):
    - Given a `java.sql.Driver` stub that reports major version 5 and whose `getPropertyInfo`
      has no `deferCertificateValidation`,
    - When the connector checks it,
    - Then the result is "the MariaDB API plugin 4.0.0 or later is required", and no credential
      is looked up.
    - With the test-scoped 4.0.0 driver, `getPropertyInfo` shows the fixed values:
      `deferCertificateValidation=false`, `fallbackToSystemKeyStore=false`,
      `allowLocalInfile=false` and `permitRedirect=false`.

## INFO

- [S-43-03] `MysqlExportTarget/help-tlsMode.html` (and, the same, `DatabaseExportTarget/help-tlsMode.html`).
  - With `require` or `verify-ca`, the help says a machine in the middle "can pose as the
    database server, and the records it accepts count as delivered".
  - It can also do two more things:
    - relay the allowed challenge-response login (`mysql_native_password`, `ed25519`, `parsec`,
      none of them bound to the TLS channel) to the real server, and then write rows into the
      real copy as this account, within its INSERT and UPDATE rights;
    - for `mysql_native_password`, try the password offline against a scramble made with a
      nonce it chose.
  - This is the same as PostgreSQL's SCRAM and `md5` under `require` (security-42 S-42-02 closed
    only the clear-text part), and "only on a network you trust" already covers it.
  - If wanted (ui-dev, both kinds): add "and can log in to the real database as this account".
    No code change.

## Checked and found to be fine

Web methods and permissions (`MysqlExportTarget.java`):
- The 7 web methods of the new descriptor were found by grep.
  - `doTestConnection` (`:291-295`) has `@RequirePOST`, and
    `Jenkins.get().checkPermission(Jenkins.ADMINISTER)` is its first statement.
  - `doFillTlsModeItems`, `doFillCredentialsIdItems`, `doCheckHost`, `doCheckDatabase`,
    `doCheckTlsMode` and `doCheckCredentialsId` (`:194-281`) are `@POST`.
    - Each tests `hasPermission(ADMINISTER)` before doing anything, itself or in `DatabaseForms`.
    - Without it they answer an empty list, OK, or the submitted credential id only.
    - `doCheckTlsMode` adds its warning only after that check.
  - None of them resolves a name: `validHost` is a regex and `LoopbackHost.is` does no lookup.
    So the checks give no SSRF.
- `DatabaseForms` is the code that moved out of `DatabaseExportTarget`. Its checks, its
  `ACL.SYSTEM2` comment and its credential listing are unchanged.

Driver loading and the floor (`MariadbConnector.java`):
- The driver class is the constant `org.mariadb.jdbc.NonRegisteringDriver`, loaded through
  batch-control's own class loader. `DriverManager` is never used, and `org.mariadb.jdbc.Driver`
  is never touched.
- The order in `connect` (`:252-262`) is:
  1. `pluginInstalled`;
  2. `url` (validation);
  3. `driver` (the class and the major version);
  4. only then `DatabaseWriter.credentials` and `driver.connect`.
- Test connection (`MysqlDialect.test`) and the writer (`MysqlDialect.open`) both go through
  `connect`.

URL and properties:
- The URL is `jdbc:mariadb://<host>:<port>/<database>` and has no `?`.
  - `HOST` excludes `? & ; ( = / ,` and the space.
  - `DATABASE` is `[A-Za-z_][A-Za-z0-9_]{0,63}`.
  - An IPv6 literal without brackets gets brackets.
  - The 4.0.0 parser reads properties only after a `?`, and treats only `address=(` specially, so
    no URL parameter can override a fixed property.
  - `url` validates again at connect time, so a value from JCasC or `config.xml` cannot bypass it.
- The `Properties` object is new for every connection, and it has 16 keys.
  - Only `user` and `password` (from the credential) carry a value that is not a constant.
  - `restrictedAuth` is one of two constant lists. It is chosen by the mode and `LoopbackHost.is`.
  - Each key is a field of the 4.0.0 `Configuration.Builder`, checked against the source. A
    misspelt key would have fallen into `nonMappedOptions`.
  - The four `sslMode` strings are accepted by `SslMode.from`.
  - None of these is set: `trustStore`, `serverSslCert`, `keyStore`, `socketFactory`,
    `tlsSocketType`, `credentialType`, `sessionVariables`, `initSql` or `codecs`. Without a
    `credentialType`, the driver's environment and system-property credential plugins are never
    used.

TLS and the password:
- `restrictedAuth` is enforced for the greeting's method and for every authentication switch
  (`AuthenticationPluginLoader.get`, from `StandardClient:418` and `:566`). Its list has no spaces.
  - The list never contains `mysql_clear_password`, `dialog` or `auth_gssapi_client`.
  - It contains `caching_sha2_password` only for `verify-full` or a loopback host.
- `CachingSha2PasswordPlugin` sends the password in clear only when TLS is active.
  - With `disable` (loopback only) and `allowPublicKeyRetrieval=false`, the full authentication
    fails before anything is sent ("RSA public key is not available").
- `LoopbackHost.is` judges every non-canonical form as not loopback, which is the safe direction:
  `127.1`, `2130706433`, `0.0.0.0`, `::ffff:127.0.0.1` and `::7f00:1`.
- Certificates:
  - `deferCertificateValidation=false` gives `CachedTrust(manager, false)`
    (`DefaultTlsSocketPlugin:290`).
  - The trust cache key includes that flag, so other plugins' connections with the default do
    not share our trust manager.
  - `fallbackToSystemKeyStore=false` with no `keyStore` means no client certificate.
- `permitRedirect=false` means no redirect.
- `allowLocalInfile=false` means the driver does not advertise LOCAL INFILE and refuses a server
  request for it (`ClientMessage:320`).
- `ALLOW` (the 4.0.0 mode that allows both TLS and plain text) is never used.

Secrets in logs, texts and the page:
- The driver's `Configuration.toString` masks the password. The unmasked `initialUrl` is used only
  for `equals` and `hashCode`.
- The plugin never logs or shows a driver message.
  - `describeFailure` gives a fixed text or an SQL state.
  - `refusedMethod` (new in `1fc3eff2`) returns only an entry of the fixed `REFUSED_METHODS` list,
    and its regex is linear. A hostile server can choose which listed name the status shows,
    since it names the method itself. That affects the diagnosis only.
  - `DatabaseWriter` logs the fixed text or the exception's class name.
- `describe` and `typeSettings` hold host, port, database, TLS mode and credential id, and no
  secret. `CONFIG_CHANGE` names fields only (S-42-04).
- The read-only table shows the kind only (`ExportScreens.getKindLabel`). Block titles are
  constants.
- `FormValidation.ok/warning/error(String)` escape their text, and the database in it is a
  validated identifier. The jelly files have `escape-by-default`.

SQL:
- Identifiers go through `q`, which uses `DatabaseWriter.identifier` (`[a-z_][a-z0-9_]{0,62}`).
  The tables are the plugin's own. The database never appears in SQL text.
- Every value is bound. The statements are prepared on the client side.
  - `StringCodec` escapes by the current `NO_BACKSLASH_ESCAPES` status.
  - The connection uses `utf8mb4`, so a multibyte escape bypass is not possible.
- `${collation}` comes from the `Flavour` enum and is checked against
  `utf8mb4_0900_bin|utf8mb4_nopad_bin`. A leftover `${` is refused. The script is a plugin
  resource with 13 `CREATE TABLE IF NOT EXISTS` statements and one `INSERT`: no grant, view,
  trigger or definer.
- `GET_LOCK` and `RELEASE_LOCK` take bound parameters. The lock name is
  `batch_control_tables_` plus 40 hex characters of the SHA-256 of the database name.
- The probes are `SELECT … WHERE 1 = 0` and `EXPLAIN` on constant tables, and write nothing.
  Test connection never calls `migrate`.

`SHOW GRANTS`:
- It is read only by Test connection.
- Each line is parsed in memory into privilege names, a database and a table.
  - `(.+?)` ends at the first `ON <db>.<table> TO`, so the `IDENTIFIED BY PASSWORD` part is not
    even kept.
  - No line, `Grant` or match is logged, put in an exception or put in a `FormValidation`.

Stored targets:
- `disable` to a host that is not loopback is refused at save, for the form and for JCasC
  (`exportTargetsProblem`, `BatchControlGlobalConfiguration.java:283` and `:956`).
- `connect` does not check it again. PostgreSQL does not either (D-89), so only a `config.xml`
  edited on disk could bypass it.
- The fields are `String`, `int` and an enum, with no dangerous type for XStream. `readResolve`
  defaults `tlsMode` to `verify-full`.

## Unconfirmed

- SpotBugs: not refreshed. Maven was not run, as instructed, and the worktree has no
  `target/spotbugsXml.xml`.
- I ran nothing against real servers. For that I rely on:
  - e2e-24, including F-10 and the PAM service that writes down any password it receives;
  - `ExportMysqlTlsTest` T-14-121 (an untrusted certificate is refused at the handshake) and
    T-14-123 (the allow-list is enforced).
- S-43-01: the time for 16 `%` is extrapolated from the 2 to 8 `%` measurements. It was not run
  through Test connection.
- How Java resolves `localhost`: unchanged since security-42 (S-42-07), and not checked again.

## Request: src/main/java/io/jenkins/plugins/batchcontrol/ops/export/MysqlDialect.java, MariadbConnector.java (core-dev) S-43-01 linear LIKE matcher and a line-length bound for `SHOW GRANTS`; S-43-02 feature detection of the fixed properties through `getPropertyInfo`, before the credential is read
## Request: src/test/**, docs/TEST-MATRIX.md (test-author) the regression tests proposed for S-43-01 and S-43-02
## Request: src/main/resources/io/jenkins/plugins/batchcontrol/ops/export/{MysqlExportTarget,DatabaseExportTarget}/help-tlsMode.html (ui-dev, optional) S-43-03 wording: under `require`/`verify-ca`, someone in the middle can also log in to the real database as this account
