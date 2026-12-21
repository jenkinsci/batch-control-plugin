# e2e environment

A real Jenkins in Docker with the built plugin installed, the accounts of
`CHECKLIST.md` section 1.2, the sample jobs of section 1.3 and a mail sink,
used for the end-to-end passes (`docs/reports/e2e-*.md`).

## Prerequisites

1. `docker` and `docker compose`.
2. The artifact: from the project root, `mvn -ntp clean package -DskipTests`
   leaves `target/batch-control.hpi`, which `docker-compose.yml` mounts.
3. `cp .env.example .env` and set the four passwords.
4. For the drivers: Python >= 3.10 with `ci/requirements.txt` (Playwright for Python, pytest); Google Chrome
   (`BC_BROWSER_CHANNEL=chrome`) or Playwright's Chromium. Node.js only for the contrast audit
   `legacy/extra/theme.mjs`, the last Node.js driver (see "Contrast audit").

## Lifecycle

```bash
scripts/up.sh      # build the image (first run), start Jenkins + mailpit, wait for /login
scripts/down.sh    # stop, keep JENKINS_HOME
scripts/reset.sh   # stop and delete JENKINS_HOME (accounts, jobs, store)
```

Jenkins: `http://localhost:${BC_PORT:-8080}/`. Mail sink UI and API (mailpit):
`http://localhost:${BC_MAIL_PORT:-8025}/`.

## CI runner and e2e coverage (`ci/`)

The scripted part of the e2e passes (the e2e-11 round-3 checks as `r14/round3.py`, the e2e-12 crawl with its dialog
cycles and targeted checks, the e2e-13 role-strategy profile as `r14/role/`, the e2e-14 DEF-07 recheck and the e2e-15
multibranch checks, the e2e-16..31 drivers) as ten independent shards, each a fixed, named group of units ("Units
and groups" below; the GitHub Actions jobs are named after the groups, `e2e (crawl and ui checks)` and so on). Each
shard runs on a fresh Jenkins with the JaCoCo agent in its JVM, so the run also records which plugin code it executed;
`ci/coverage-diff.py` then lists the lines a branch changed that no scenario executed. Made for GitHub Actions (one
shard per runner); it runs the same way locally.

### Run it locally

```bash
mvn -ntp clean package -DskipTests                     # target/batch-control.hpi and target/classes, one build
python3 -m venv venv && venv/bin/pip install -r e2e/ci/requirements.txt    # Python >= 3.10
venv/bin/python -m playwright install chromium         # or BC_BROWSER_CHANNEL=chrome for the installed Chrome
PY=$PWD/venv/bin/python e2e/ci/run.sh 1/10             # shard 1 of 10 = group 1; artefacts in e2e/ci/out/1/ (then 2/10 ... 10/10)
python3 e2e/ci/shard.py check                          # the groups: labels, units, minutes; fails on a bad GROUPS
python3 e2e/ci/shard.py plan 3/10                      # the steps shard 3 runs (setup, then its units)
BC_UNITS=round3,role PY=$PWD/venv/bin/python e2e/ci/run.sh 1/10    # the setup plus just these units
venv/bin/python e2e/ci/coverage-diff.py --exec 'e2e/ci/out/*/jacoco-*.exec' --base main   # -> e2e/ci/out/coverage/summary.md
venv/bin/python -m pytest e2e/ci/test_selftest_content.py --browser chromium   # the crawl's content checks on synthetic pages (no Jenkins)
venv/bin/python -m playwright show-trace e2e/ci/out/1/traces/<step>/<n>-<user>.zip    # the trace of a failed step
```

Against a stack that is already up (its setup done), one step or unit at a time:
`BC_BASE=http://localhost:18080/jenkins BC_UNITS=round3 BC_SKIP_SETUP=1 venv/bin/python -m pytest e2e/ci/test_shard.py
--bc-shard 1/10 --bc-out /tmp/out -s` (add `-k round3` to select steps by name; `<k>/<N>` must name a group, `N` = 10,
also with `BC_UNITS`, which then replaces that group's units).

`run.sh` uses its own compose project (`bc-cov-<k>`), its own container names and ports 18080/18025, so it can run
next to the regular stack; it never touches the `batch-control-e2e` volume and removes its own containers and volume
at the end (`BC_KEEP=1` keeps them). One shard per checkout at a time: the drivers write to `r14/out/`,
`r15/out/`, `r16/out/`, `r17/out/` and `screenshots/`, which `run.sh` moves into the shard's artefact directory (an earlier run's output is
moved to `ci/out/_previous/` first). For shards in parallel on one machine, use separate checkouts and different
`BC_PORT`, `BC_MAIL_PORT` and `BC_PROJECT`.

### What a shard does

1. Uses `target/batch-control.hpi` (builds it only when it is missing and `BC_BUILD` is not `never`) and writes its
   sha256 and the git HEAD to `build-info.txt`.
2. Writes `e2e/.env` with random passwords when there is none (CI; nothing secret is committed), masked in the log.
3. `ci/fetch-jacoco.sh`: verify both JaCoCo jars in `ci/.cache/jacoco/` against `ci/jacoco.env`.
   In CI the build job supplies the jars; locally the script downloads them if missing or invalid. Downloads retry
   transient failures, including 429, up to seven times, honoring `Retry-After` within a 180-second retry window
   (30-second timeout per attempt). A download with missing, empty, or mismatched content is not installed.
4. `docker compose -p bc-cov-<k> -f docker-compose.yml -f compose.prefix.yml -f compose.coverage.yml up -d --build`
   (plus the overlays the shard's units name, `ci/shard.py compose <k>/<N>`: `compose.export.yml` for `r32-export`)
   from an empty JENKINS_HOME, then waits for the login page, the admin API and `batch-control` active.
5. `python -m pytest ci/test_shard.py --bc-shard <k>/<N>` (e2e-20; `BC_RUNNER=legacy` runs `ci/shard.py run <k>/<N>`
   instead, with the same verdicts and summaries): one test per step, the setup (`r7/arrange.py`, `r8/arrange.py`,
   `r8/arrange_side.py`, `r12/arrange.py`, `r14/arrange_fast.py`, `ci/arrange_ci.py`, `r14/seed_fast.py`, `r14/seed.py`,
   `r14/seed_paging.py`, `ci/seed_markup.py`: the e2e-14 arrangement; then `ci/preconditions.py`, the fixture checks),
   then the shard's units in the e2e-14 order. One log per step in `logs/`, `summary.md` / `summary.json` with the
   verdicts and durations, `junit.xml` (one testcase per step with its seconds, log and traces as properties; a step
   after a failed setup step is skipped as BLOCKED), and `traces/<nn>-<step>/` with a Playwright trace per browser
   context, kept only for a step that did not pass (see "Traces, login reuse and waits" below).
6. Always, also after a failure: a coverage dump through the script console (`snapshot-before-stop.exec`), a graceful
   `docker compose stop -t 180` (JaCoCo writes the exec file when the JVM exits), the final `jacoco-<k>.exec`, the
   container log (`jenkins.log`, SEVERE count in `build-info.txt`), the drivers' logs and screenshots (`driver/`), then
   `down -v`.
7. Exit 1 when a step failed, 2 when the stack did not start, else 0.

A step fails when its driver exits non-zero or prints one of the drivers' own failure markers: a line starting with
`FAIL ` (`round3.py`, `def07.py`, the crawl's content checks) or `"EXCEPTION":` (`misc.py` logs a section's exception
that way). `def07.py`'s two console checks fail on every console entry (warnings too) except its own `KNOWN`
substrings (core's D-70 MIME line, core's model-link prefetch aborted by navigation) and core's breadcrumb page error
U-1, which they match as H1's `U-1-header` entry does (`is_u1_header` in `ci/h1_rules.py`: the exact message and the
leading stack frames `xmlEscape@header.js`, `menuItem@header.js`; the same message with another stack fails) and count
on the row as `known_core`. `r15/check.py` writes `"ok": false` as a hint for the reviewer (e2e-15 judged each row by
hand); the runner judges its rows from `r15/out/check.jsonl` and leaves out exactly the known or provoked items of e2e-13/14/15
(`r15_problems` in `ci/shard.py`: core's GET 405/404 links, the 400 of the deliberately empty submit, core's D-70 MIME line and core's breadcrumb `reading 'replace'` page error,
U-1); anything else fails. Repeated entries inside core's side-panel widgets (build history, Build Queue, Build
Executor Status) are not duplicates: `r15/check.py` records each element's enclosing widget and counts only the
others (`r15_duplicates` in `ci/h1_rules.py`); core's stop buttons in those widgets (a.stop-button-link on the pane's
own cancelItem / stopBuild / `<build>/stop` URL) answering 405 to the GET, or 404 for a one-off executor whose build
ended, are core's known GET 405/404 (`r15_core_stop`). The crawl, `actions.py`, `jobui.py`, `misc.py`, the targeted scripts (`errpages.py`,
`s_listpager.py`, `s_incident.py`, `helpcheck.py`, `helpcheck2.py`, `s_monitor.py`), `r14/role/*` and r15's
`side_dialog.py`, `folder_compare.py` and `menu.py` used to be observational; since H1 (2026-10-24) each judges its own
rows at its end with `ci/h1_rules.py` and prints `FAIL <driver> <check> <json>` for a finding no rule explains: a page
status other than the role's expectation table (in both directions: a 200 where the SPEC requires 404 fails too), a
broken link, a control that cannot be clicked or does nothing, a dialog that does not close, a state change that did not
happen, and every console error or page error that the keyed allowlist does not name (role list, anchored URL-pattern
regex, exact status or whole normalised message, a page error's leading stack frames; each entry names its triage
class and source). Warnings are never judged. An allowlist entry that applied and matched nothing prints
`STALE allow <id>`, a warning that `summary.md` lists. `python3 e2e/ci/selftest_h1.py` replays recorded rows and
synthetic findings through the rules without Jenkins and runs `def07.py`'s console filters, as the script writes them,
over U-1 and its look-alikes (`--def07 <file>` checks another copy of the script); it is also part of
`ci/test_selftest_content.py`. `summary.md` still
counts the notable rows of crawl, actions and jobui. Issue #31 moved checks that only the retired `r6`..`r11` drivers
made into these rules, each with a required measurement (a run that does not measure fails): the crawl's design
references (`design-ref`, `design-ref-measured`), `r21/reject_color.py` D (`destructive`), `r19/gate.py` L
(`rebuild-menu`) and `r14/round3.py` B (`badges`: on `/batch-control/` as admin, requester, approver-1, manager,
reqonly, approver-2, approver-unlisted and auditor, every shown tab badge carries a non-empty tooltip, core's
`l:badge` `tooltip` attribute, that contains its number, and a tab without a badge carries none; the wording is not
judged: `badge-tooltip`, `badge-tooltip-absent`, `badge-tooltip-measured`), `r14/round3.py` C (`tab-bar-narrow`: on
`/batch-control/` as admin and approver-1 at 1024 and 800 px the tab bar may wrap, but the page does not scroll
sideways, every tab is shown inside the viewport and the bar has no hidden overflow of its own:
`tab-bar-narrow-scroll`, `tab-bar-narrow-reach`, `tab-bar-narrow-measured`), `r14/round3.py` F (`grants-nowrap`: on
`/batch-control/grants/` at 1280 px, with pending, active and ended entries listed for admin and requester, every
header and every cell of a short column (ID, User, Requester, Duration, Names, Remaining, the button column) takes one
line and no other cell but Reason splits a word across lines: `grants-nowrap-header`, `grants-nowrap-short`,
`grants-nowrap-word`, `grants-nowrap-measured`), `r14/misc.py` K (`dark`: in the dark theme every Batch Control
table, every alert and the current tab paint the theme's own variables, read on the same page by probes styled with
`var(--x)`: `--table-background`, `--table-body-background`, `--text-color`, `--table-header-foreground`,
`--alert-<variant>-bg-color`/`-text-color`, `--button-background` on the tab's `::before`; the light variables are read
before the switch so the comparison is never light against light: `dark-table`, `dark-alert`, `dark-tab`,
`dark-measured`), `r14/role/manage_roles.py`'s second part (`role/manage_edit`, under the Batch Control role strategy
as admin: the Edit role dialog of an existing item role saves a new pattern, kept after a reload and on the server with
its permissions; the card's pattern button lists exactly the items the server matches for the shown pattern; Delete
role asks first, Cancel keeps and OK removes the role; the Permission Templates Add Template dialog creates a template
with the chosen permissions and its card's Delete template, confirmed, removes it; the strategy class is read after
every step: `role-edit`, `role-pattern-check`, `role-delete`, `template-add`, `template-delete`, `role-edit-measured`,
`role-edit-requests`), `r14/misc.py` H (`month-nav`: on Change Records and Incidents as approver-1 the "«" link opens
the previous month (`?month=<m-1>`, January to December of the year before) with its month field, saying the empty
month's sentence exactly when it lists nothing; a month without records, asked for by URL, lists nothing and says "No
change records in <m>." / "No incidents in <m>." without a footer; Change Records' shown month holds more than 50
records on the CI stack, so page 1 lists 50 with the footer "Page 1 (<n> records in <m>)" and Older opens page 2 with
the rest, its own footer, another first row and Newer: `month-nav-prev`, `month-nav-empty`, `month-nav-paging`,
`month-nav-measured`; Incidents' paging is a JenkinsRule row), `r14/round3.py` C (`detail-narrow`: a pending run
request's and a pending grant request's page as approver-1 at 1280 and 800 px do not scroll sideways, the summary table
has no hidden overflow, ends inside the viewport and is core's compact `jenkins-table--small`: `detail-narrow-scroll`,
`detail-narrow-compact`, `detail-narrow-measured`), `r14/round3.py` H (`request-dialog-cancel`: the Request Run dialog
on the new job page of batch-daily as requester and on the classic page of batch-pipeline as classic, filled with a
reason of its own and an approver: Cancel, the dialog's one Cancel button, closes it on the job page, posts nothing and
stores no request with that reason; the same dialog submitted stores exactly one PENDING request and lands on its page:
`request-dialog-cancel`, `request-dialog-cancel-guard`, `request-dialog-cancel-measured`; the page form's Cancel link is
a JenkinsRule row), `r14/role/manage_roles.py`'s third part (`role/manage_perms`, as admin under the Batch Control role
strategy: Global roles' Add Role offers all five Batch Control permissions and Item roles' offers BatchControl/Request,
core's Job/Read read in both as the reader's proof; the item role e2e31-bcreq saved there with Job/Read and
BatchControl/Request is listed after a reload and holds exactly those two on the server, then is removed:
`role-bc-perms`, `role-bc-save`, `role-bc-perms-measured`), `h3/deploy.py` (`deploy`, see "Deploy Plugin driver"), next
to #129's `helpcheck.py` layout and `s_monitor.py` DEF-04 rules.

Isolation between units: the admin crawl clicks every control it may, including the Dismiss of the strategy monitor on
`/manage/` (e2e-12 Known 5), which disables that monitor for good. `misc.py` S then reverts the strategy and finds no
"Install the Batch Control variant", and the rest of the shard would run without a Batch Control strategy (every grant
check failing for that reason alone). The `crawl-admin` unit therefore ends with `ci/arrange_ci.py monitors`, which
re-enables the plugin's monitors.

### Traces, login reuse, waits, fonts and retries (e2e-20)

Every CI driver gets its browser through `r6/lib.py`, so these apply to all of them without touching their assertions:

- **Traces.** With `BC_TRACE_DIR` set (the runner sets `traces/<nn>-<step>/` per step), every browser context records a
  Playwright trace (screenshots and DOM snapshots), started after the login so the typed password is not in it, and
  written when the context closes (`done()`, `close()`, or at interpreter exit after an exception). The runner deletes
  the directory when the step passed (retain-on-failure), so the artefact holds traces of failed steps only; open one
  with `python -m playwright show-trace <zip>` or https://trace.playwright.dev. `BC_TRACE=off` records none. Traces
  hold the pages and the session cookies of a throw-away Jenkins with random passwords (the stack is deleted after the
  shard); they never hold a password.
- **Login reuse.** The first browser context of an account in a shard logs in through the real login form and saves its
  `storage_state` to a private temporary directory (`BC_AUTH_DIR`, outside the artefacts, removed at the end); later
  contexts of that account, in any step of the shard, start from that state and confirm with `/whoAmI/api/json` that it
  still authenticates that account. A restart (the `last` units), a logout or a re-created account ends the session:
  the context then logs in again and saves the new state. Each `Session` is still its own browser context.
  `Session(user, fresh=True)` or `BC_LOGIN_REUSE=0` always logs in. `summary.md` shows logins vs reused sessions.
- **Condition waits.** `r6/lib.py` has `react()` (after a click: a dialog, a navigation or a new menu ends the wait,
  else it is observed for the same time as before and classified as before), `gone()` (a closed dialog has left the
  DOM), `submit_and_wait()` (a dialog form submitted: navigation, the form replaced by the server's re-rendered one,
  or closed) and `poll()` (server state through REST or the script console, with a timeout). e2e-20 replaced the
  fixed sleeps of the slowest drivers with them (`docs/reports/e2e-20.md` lists which and which remain: the
  negative windows such as "nothing was queued within 3 s", real cron ticks, and the one-minute expiry and D-73
  windows, where the plugin's `BatchClock.setForTest` cannot be used because `FileStore` tolerates only 60 s of
  out-of-order appends).
- **Fonts.** `.github/workflows/e2e.yml` installs `fonts-liberation` and copies `ci/fonts.conf` to
  `~/.config/fontconfig/` so that Chromium's `system-ui`/`sans-serif` is Liberation Sans (Arial metrics) instead of the
  runner's wider default; `r14/round3.py` compares the scroll width with the client width with a documented 2 px
  tolerance for sub-pixel rounding (`SCROLL_TOLERANCE_PX`). The one CI-only failure (round3 F "no h-scroll at 1280",
  admin's grants list 1295 px wide on 2026-10-06 and 08) came from the font.
- **Retries.** Only the steps in `ci/shard.py` `FLAKY` are retried, once (`pytest-rerunfailures`; `shard.py run` does the
  same). A step needs recorded evidence of an intermittent failure and a driver that is safe to run twice to be listed;
  the set is empty at e2e-20. A retry is listed in `summary.md` and keeps the failed attempt's log and traces.

### Units and groups

`ci/shard.py units` lists the units with their steps and groups. A unit is a group of driver invocations that must run
in order on one Jenkins (for example the crawl of one role on both job UIs, with the new job page flag set per account
in between). `role` (replaces the authorization strategy), `r16-durable` (restarts Jenkins; e2e-19 added
`r19/restart.py` to it rather than a fifth `last` unit), `r17-disk` (reloads and restarts Jenkins) and `r18-final`
(switches the switches and the strategy) are `last` units: each runs last in its shard, and never two in one shard
(the later ones, such as `r29-restart`, say so in their `doc`).

The units are split into fixed, named groups (`GROUPS` in `ci/shard.py`), one CI job each, named `e2e (<label>)`.
Shard k of N is group k, and N must be the number of groups (`run.sh 1/5` and `--bc-shard 1/5` stop with an error
before anything starts). A label is lower-case words of letters and digits separated by single spaces or `-`, at most
25 characters (the rule of `.github/test-shards.txt`), and says what the group tests. Each role's job-UI units stay in
one group, so a red job also tells whose screens broke. Minutes are the unit weights, minutes on the GitHub Actions
runner; job minutes add the setup (`SETUP_WEIGHT`, 3.4) and the runner's own steps (`JOB_OVERHEAD`, 3.2: checkout,
Python packages and Chromium, Jenkins' start, coverage dump and upload). The table is the seven groups as drawn on
2026-10-09, without the units and the three groups added since; `shard.py check` prints the current groups:

| Shard | Job label | Units (in run order) | Minutes | Job minutes | `last` unit |
|---|---|---|---:|---:|---|
| 1/7 | crawl and ui checks | `def07`, `crawl-requester`, `crawl-manager`, `actions`, `misc`, `targeted`, `round3`, `r21-reject-color` | 15.6 | 22.2 | none |
| 2/7 | crawls and multibranch | `crawl-admin`, `crawl-reqonly`, `crawl-approver-1`, `crawl-nobc`, `multibranch` | 13.1 | 19.7 | none |
| 3/7 | admin and role strategy | `jobui-new-admin`, `jobui-classic-admin`, `role` | 15.2 | 21.8 | `role` |
| 4/7 | job ui params and restart | `jobui-new-requester`, `jobui-classic-requester`, `r16-params`, `r16-durable` | 16.7 | 23.3 | `r16-durable` |
| 5/7 | job ui windows and disk | `jobui-new-reqonly`, `jobui-classic-reqonly`, `r16-items`, `r16-rename`, `r16-follow`, `r16-names`, `r17-s39`, `r19-kinds`, `r17-disk` | 13.9 | 20.5 | `r17-disk` |
| 6/7 | job ui other roles | `jobui-new-others` (approver-1, manager, nobc), `jobui-classic-others` | 16.6 | 23.2 | none |
| 7/7 | runs and switches | `r16-rerun`, `r16-d60`, `r19-gate`, `r19-plugins`, `r19-triggers`, `r19-lifecycle`, `r18-final` | 13.7 | 20.3 | `r18-final` |

The seven groups replaced (2026-10-09) five, which took 26.9, 26.8, 26.8, 19.8 and 35.0 minutes per job in run
37883661045 (E2E wall clock 36.7 min). The floor is group 6: approver-1, manager and nobc's job UI on both pages is
16.6 minutes and stays in one group; the others are kept close to it. An automatic (longest-processing-time) split of
the same weights into seven would have 15.1 minutes at most, but splits the roles' job UIs.

The eighth group, `core windows and runs` (2026-11-26, e2e-29), holds `r29-windows`, `r29-runs` and `r29-restart`
(`last`: it stops and starts Jenkins). Every other group already had its `last` unit and was at 19.4 to 22.0 minutes,
so the e2e-29 units would have taken any of them above the heaviest. The workflow builds its matrix from
`shard.py matrix`, so the new job needed no workflow change. `shard.py check` prints the current table.

The ninth group, `recovery and gap checks` (2026-12-17, e2e-30), holds the six `r30-*` units of the coverage-gap audit
(`docs/reports/e2e-21.md`), with `r30-restart` as its `last` unit (a graceful restart, then SIGKILLs). The reason is the
same as for the eighth: every group already had its `last` unit and was at 19.4 to 22.0 minutes.

The tenth group, `chat and webhook channels` (2026-12-18, e2e-31), holds `r31-channels`, the D-88 unit. It needs no
`last` unit, so only the minutes and the label decide. No label fitted it, and the two groups with room,
`core windows and runs` (13.7 minutes) and `recovery and gap checks` (12.3), against 19.4 to 22.0 for the others, say
something else; as its own job a red result also names the feature.

The eleventh group, `record export` (2026-12-21, e2e-32), holds `r32-export`, the D-89 unit. It is the only unit that
needs another stack: a PostgreSQL, a MySQL 8.4 and a MariaDB 11.4 with TLS, an https receiver and the PostgreSQL API and
MariaDB API plugins in Jenkins' image (`compose.export.yml`). A unit names the overlays it needs (`Unit(..., compose=[...])`), `shard.py compose <k>/<N>`
prints those of the shard's units and `ci/run.sh` adds them to its compose files, so the workflow needed no change and
no other shard's stack has the plugin or the two services. The unit restarts and kills Jenkins (`last`), and every
group already had its `last` unit.

The weights were calibrated against that run at the same time: the step seconds in each shard's `summary.json`, summed
per unit. Where the CI minutes differed from the weight by more than 0.3 min and more than 10%, the weight became the
CI minutes; `ci/shard.py` names those units (most of them: the local weights were off by factors from 0.17 to 3.2, in
both directions). With the new weights the five old groups would have been estimated at 27.2, 27.1, 27.0, 20.5 and
36.0 job minutes, against the measured 26.9, 26.8, 26.8, 19.8 and 35.0.

- `shard.py check` prints that table with the sums and fails (`::error::` lines, exit 1) when a unit is in no group or
  in two (or twice in one), when a group holds two `last` units, a name that is not a unit or no unit at all, or when
  a label is not valid or repeated. `shard.py matrix` (after the same check) prints the GitHub Actions matrix, one
  entry per group: `{"include":[{"shard":1,"of":10,"label":"crawl and ui checks"},...]}`; `shard.py label <k>/<N>`
  prints one label (`run.sh` uses it to fail early and names the JUnit suite after it).
- A new unit: add it to `UNITS` and to the group whose label it fits, then run `shard.py check`; it prints the heaviest
  group next to what an automatic split of the same weights would give, so the balance stays visible. If no label
  fits, rename the group (the label is only the job name; the artefacts and `ci/out/<k>/` keep the index).

The table below is the earlier automatic split, measured with the weights of that day.

Measured 2026-10-06 (e2e-17: MacBook, Docker Desktop with 8 GB, Playwright Chromium headless, four shards and one
supplementary run at a time on one machine; the image was cached, so no build time is included). Every shard: about
2.1 min until Jenkins is ready, 3.5 min setup (including `ci/preconditions.py`). The unit weights in `ci/shard.py` were
then still the e2e-16 ones (pessimistic on this run; the r16/r17 drivers ran in well under their weights).

| Shard of 5 | Units | Steps | Driver minutes (incl. setup) | Wall minutes |
|---|---|---:|---:|---:|
| 1/5 | `def07`, `jobui-new-requester`, `jobui-classic-reqonly`, `misc`, `r16-follow`, `r16-rerun`, `r17-s39` | 30 | 22.1 | 24.3 |
| 2/5 | `crawl-admin`, `jobui-new-admin`, `jobui-classic-others`, `round3`, `r16-items`, `r16-durable` | 28 | 30.8 | 33.0 |
| 3/5 | `crawl-requester`, `crawl-reqonly`, `crawl-nobc`, `r16-rename`, `multibranch`, `role` | 47 | 29.0 | 31.2 |
| 4/5 | `crawl-approver-1`, `crawl-manager`, `actions`, `jobui-classic-requester`, `jobui-classic-admin`, `targeted` | 34 | 28.6 | 30.7 |
| 5/5 | `jobui-new-reqonly`, `jobui-new-others`, `r16-params`, `r16-d60`, `r16-names`, `r17-disk` | 26 | 22.6 | 24.7 |

On the plugin built from bd449cd every step passed except two r17 steps that assert behaviour bd449cd does not have:
`r17-visibility` (D-75 (1), not implemented yet) in shard 1 and `r17-case` (e2e-17 DEF-E17-01) in shard 5
(docs/reports/e2e-17.md). The merged execution data of the five shards and two supplementary runs: **lines 72.4%
(7961/10999), instructions 72.4%, branches 57.3%, methods 82.5%** of `io.jenkins.plugins.batchcontrol`; changed lines
against cb5ad5d 73.8%. The crawls reported no content defect. Five shards keep every shard at about half an hour.

### Coverage

- `compose.coverage.yml` adds `-javaagent:...=includes=io.jenkins.plugins.batchcontrol.*,output=file,append=true,...`
  through `JAVA_TOOL_OPTIONS` (independent of the `JAVA_OPTS` of the other files). Groovy call-site classes that
  Groovy generates as `<PluginClass>$<method>` when the script console calls plugin code are excluded by class loader.
- Flush: `output=file` writes on a normal JVM exit. The file exists but is empty until then (JaCoCo opens it at
  startup); `docker compose stop` (SIGTERM, 180 s grace) lets Jenkins shut down and the shutdown hook write it. A
  SIGKILL would lose the data, which is why `run.sh` first dumps through the script console
  (`org.jacoco.agent.rt.RT.getAgent().dump(false)`); with `append=true` the final file then holds two sessions, the
  dump and the exit, and merging them is idempotent. `jacococli execinfo` shows the sessions.
- `ci/coverage-diff.py --exec <files or globs> --base <ref>` (Python 3.10+, no network): verifies the CLI jar's sha256,
  merges the exec files (`jacococli merge`), writes `jacoco.xml` and an HTML report (`jacococli report`), runs
  [diff-cover](https://github.com/Bachmann1234/diff_cover) on `git diff -U0 <base>...<head> -- src/main/java` and
  writes `summary.md`: overall e2e coverage per package; per changed file the changed executable lines, covered, and
  the line numbers not covered; changed Java files without an executable changed line; changed files JaCoCo cannot
  measure (Jelly, JavaScript, properties, help HTML under `src/main/resources` and `src/main/webapp`). Executability
  comes from JaCoCo: only lines with instructions (`<line nr mi ci>`) count, so comments, blank lines and declarations
  are never reported. With `--annotations on` (default under GitHub Actions): `::warning file=...,line=...,endLine=...`
  per not-covered range (at most `--max-annotations`, default 50, then one notice with the totals) and `summary.md`
  appended to `$GITHUB_STEP_SUMMARY`.
- Exit codes: 0 report written, whatever the coverage (non-blocking); 1 `--fail-under <pct>` given and the changed-line
  coverage is lower; 2 usage or tool error; **3 the execution data does not match the class files**: any JaCoCo
  "Execution data for class ... does not match" (class files of another build), a class in the exec that the given
  classes do not have, or no matched data at all. JaCoCo identifies a class by a checksum of its bytes, so the report
  must use the `target/classes` (or the `.hpi` itself, `--classes target/batch-control.hpi`) of the build whose hpi
  ran; a mismatch would otherwise show those lines as not covered.
- Another branch or checkout: `--repo <checkout>` (defaults for `--classes`/`--sources` follow it), `--base <any local
  ref or sha>`, `--head` (default `HEAD`), `--worktree` to count uncommitted edits too. The script and the JaCoCo
  jars come from this checkout, so it also works on a branch that does not have `e2e/ci/` yet, for example:
  `python3 e2e/ci/coverage-diff.py --repo ../r6-scope --base main --exec ../r6-scope/e2e/ci/out/*/jacoco-*.exec`.
  To record coverage in such a branch's own e2e run without `ci/run.sh`, add this checkout's overlay with an absolute
  agent path: `BC_JACOCO_AGENT=$PWD/e2e/ci/.cache/jacoco/jacocoagent.jar docker compose -p <p> -f <branch>/e2e/docker-compose.yml
  -f <branch>/e2e/compose.prefix.yml -f $PWD/e2e/compose.coverage.yml up -d`, stop it with `docker compose ... stop -t 180`
  and copy `/var/jenkins_home/jacoco/jacoco-local.exec` out of the container.

- How the tooling was checked (2026-10-05, the five exec files of the shard run above, `target/classes` of the same build):
  - Positive and negative control on existing code, in a scratch repository whose `ctl-head` is the source the hpi was
    built from and whose `ctl-base` differs from it only by a trailing `/* ctl */` on `RunRequestService.java` lines
    272 (a comment), 284 (the reason length check of every submit), 324 (`require(id)` of every approve), 291 (the
    `throw` for an undeclared parameter, which no scenario provokes) and 708 (the loop of `invalidateForJob`, which no
    scenario calls): `--base ctl-base --head ctl-head` reports 4 changed executable lines (272 is a comment), **284 and
    324 covered, 291 and 708 not covered**, two `::warning` annotations, exit 0.
  - Negative control on new code: a line added to `MoveRefusal.isCreateMissing` (recompiled; no scenario moves an item)
    is reported as not covered (line 71, one annotation).
  - Class mismatch: classes compiled from a slightly changed `store/Ids.java` exit 3 naming
    `io/jenkins/plugins/batchcontrol/store/Ids`; classes without `ui/DiffSummary` exit 3 naming that class; an empty exec
    exits 3 ("no execution data matches any class"). Each prints a `::error` under annotations.
  - Flush: every final exec holds two sessions, the script-console dump and the shutdown hook one second later (the
    second session exists only if the hook wrote), and both give the same coverage per shard. `jenkins_exit` 143 in
    `build-info.txt` is the JVM's normal exit status after SIGTERM, not a crash.
  - `--out` is emptied first (also because `jacococli merge` appends to an existing destfile); an `--out` that contains
    the `--exec` inputs is refused (exit 2).

### Content checks in the crawl

`r14/crawl.py` checks every page it reaches (status < 400, every role, both job UIs) and prints `FAIL content ...`
once per check, URL pattern and finding: an empty cell on a Batch Control page in a column whose value always exists
(`EXPECTED_COLUMNS`: ID, Job, Requester, Approvers, Created, Status, State, At, Scope, Action(s), Result, ...); a server
filesystem path in the visible text (`/var/`, `/tmp/`, `/home/`, `jenkins_home`, `JENKINS_HOME`, `StoreLocation=`,
`WEB-INF/`, `C:\`); an HTML entity shown as text (double escaping); `<script` shown as text; and the probe that
`ci/seed_markup.py` files as a run request and a grant request (reason and rejection comment
`bc-markup-probe <b>b</b> & "q" <img src=x onerror=window.__bcCanary=1>`) not reading exactly as typed, or its
`onerror` canary running; and (e2e-16) a scope written with a scope type that D-71 removed (`JOB:`, `FOLDER:`,
`FOLDER_ONLY:`). Text in `pre`, `code` and `textarea` is not checked. Empty cells in optional columns (Decided,
Aborted by, Comment, Parameters, ...) are logged once per pattern as `empty-optional` rows without a verdict.

Design references (#31, the check of the retired `r6/s6.py`): the same `CONTENT_JS` scans the whole body of each page
(shown or hidden text, `<template>` contents and the `title`, `tooltip`, `aria-label` and `placeholder` attributes; never
`pre`, `code` or `textarea`) for an internal design reference: `SPEC item`, `SPEC section`, `D-<nn>`, `DECISIONS.md`,
`TEST-MATRIX`. The page row (and the row of an Advanced expansion) carries the scan as `design` (`texts`, `skipped`,
`refs`), and `ci/h1_rules.py` judges it: each reference is a `FAIL crawl design-ref`, and a page below 400 without the
scan or with no text scanned a `FAIL crawl design-ref-measured` (the measurement is required). Text an e2e driver typed
(it contains `e2e-<digit>`, as the reason `e2e-17 D-75 (1): ...` of `r17/s39.py`) is user data: counted as `skipped`,
not judged.

Raw enum values (e2e-16): an UPPER_SNAKE_CASE constant (`GRANT_REVOKE`, `APPROVED_REQUEST`, ...), the scope prefix
`ITEM:` and the state and action words of the plugin's vocabulary (`PENDING`, `APPROVED`, ..., `CONFIGURE`, `CREATE`,
`DELETE`) shown as text are logged once per URL pattern and value as `raw-enum` rows with result INFO, without a
verdict: they are the known UX review items UX-4/UX-5, which the owner has deferred. `summary.md` lists them under
`raw_enum_values` (value: URL patterns) for the report's UX section.

`ci/selftest_content.py` checks the checks without Jenkins: it runs the crawl's own `CONTENT_JS` and `content_checks()`
(read from `r14/crawl.py`'s source) in headless Chromium on a synthetic page that plants each finding next to
look-alikes that must stay silent (a path in `<pre>`, a URL path, empty optional cells), and on a clean page with the
probe rendered correctly (also shortened with an ellipsis). Both must give exactly the expected findings and raw-enum
rows (2026-10-06: 9 defect findings and the raw-enum values `FOLDER_ONLY`, `GRANT_REVOKE`, `ITEM:`, `PENDING` on the
first page; no defect and only `JOB_NAME` on the second, where `GRANT_REVOKE` and `ITEM:` inside `<code>` and title-case
words must stay silent; the same on 2026-10-06 for e2e-17). Since #31 it also compares the design-reference scan that
`content_checks()` returns: `D-61`, `SPEC item` (a `title`), `D-59a` (hidden text) and `DECISIONS.md` (a `<template>`)
on the first page; none on the second, where `D-61` in `<code>`, `SPEC item` in `<pre>`, `D-59` in a `<textarea>`,
`ID-12`, `D-1`, lower case and a driver-typed reason (`e2e-17 D-75 ...`, one skipped text) must stay silent. Run it after
editing the checks; `.github/workflows/e2e.yml` runs it in the `coverage` job (22ed006).

### Fixture preconditions

The last setup step, `ci/preconditions.py`, asserts the seeded state the drivers assume before any unit runs (read-only:
REST and the script console): the plugins a scenario needs are active (`batch-control`, `file-parameters`, folders,
matrix-auth, Pipeline, multibranch, git, role-strategy, job-dsl); both switches on, `approver-1` listed, the Batch Control
strategy installed; each account's permission profile (`requester`, `reqonly`, `approver-1`, `manager`, `nobc`,
`configurer`, `auditor`, `admin`: what it must and must not hold, read on `batch-pipeline`, which no seeded window names);
the seed jobs and folders (`batch-daily` approval-required with DATE/MODE/SECRET, `batch-cron`'s timer, `batch-pipeline`,
`team-mb` a multibranch project); the ids of `r14/out/ids.json` resolving with the status their names say; the markup
probe stored. A failure fails the setup, and every unit of the shard is then BLOCKED rather than passing for the wrong
reason. `r16/arrange.py` ends the same way for the e2e-16 fixtures (parameter types of each r16 job, the window holders
holding Item/Read only after their leftover windows are revoked).

### CI contract (for `.github/workflows`)

Workflow `e2e.yml`. Pin every action by commit SHA as `build.yml` does; `permissions: contents: read` only (no PR
comments, no uploads to third parties), so fork pull requests work with the default read-only token. `e2e result` is
the one job meant to be a required status check on main (next to `build` from `build.yml` and ci.jenkins.io's
`Jenkins`); the other job names are kept distinct from every required check, because a required check is matched by
name.

The workflow runs on every `pull_request` and every `push` to main, with no workflow-level `paths` filter (a skipped
workflow would leave a required check pending). The first job, `changes`, decides from `git diff --name-only` whether an
input of the suite changed: `src/main/**`, `pom.xml`, `.mvn/**`, `e2e/**` or `.github/workflows/e2e.yml`. Pull request:
`base...head` (three-dot, from the merge base, as in the PR's "Files changed"); push to main: `before..after`;
`workflow_dispatch`, a new branch (all-zero `before`) or a diff that cannot be computed: the suite runs. `build` and
`groups` run only when `changes` says so, and with them the shards and `coverage`. A change to `e2e/ci/shard.py` (the
groups) is under `e2e/**`, so it runs the suite.

`e2e result` always runs last. It is green when the suite was not needed, or when `build`, `groups`, every shard and
`coverage` succeeded; red otherwise, including a job cancelled or skipped while the suite was needed, and when `changes`
itself did not succeed. Its log gives the reason in one line.

| Job | Runner and tools | Steps |
|---|---|---|
| `changes` (output `run` = `true`/`false`, `timeout-minutes: 5`) | `ubuntu-latest`; `actions/checkout` with `fetch-depth: 0` (the merge base and the previous tip must be present) | `git diff --name-only` over the range above, matched against `^(src/main/\|\.mvn/\|e2e/)\|^(pom\.xml\|\.github/workflows/e2e\.yml)$`; `echo "run=$run" >> "$GITHUB_OUTPUT"` |
| `build` (`needs: changes`, `if: needs.changes.outputs.run == 'true'`) | `ubuntu-latest`; step "Record the Maven line for the cache key" (`mvn -B -v` major.minor into `target/maven-line.txt`), then `actions/setup-java` (temurin 21, `cache: maven`, `cache-dependency-path` = `pom.xml`, `.mvn/extensions.xml`, `.mvn/maven.config`, `target/maven-line.txt`, `cache-read-only: true`): the same key as `build.yml`, whose checks jobs `build (jdk N)` save the cache; this job only restores it (#177) | Restore the JaCoCo cache; run `e2e/ci/fetch-jacoco.sh` and upload `e2e-jacoco`; `mvn -ntp -B clean package -DskipTests`; upload artifact `e2e-build` = `target/batch-control.hpi` + `target/classes/` (one build: the classes must be the ones in the hpi) |
| `groups` (`needs: changes`, same `if`, in parallel with `build`; output `matrix`) | `ubuntu-latest`; its `python3` (`shard.py` uses the standard library only) | `python3 e2e/ci/shard.py check` (fails the run on a bad `GROUPS`, writes the group table to the job summary), then `matrix="$(python3 e2e/ci/shard.py matrix)"` and `echo "matrix=$matrix" >> "$GITHUB_OUTPUT"` |
| `e2e` (`needs: [build, groups]`, `name: e2e (${{ matrix.label }})`, `matrix: ${{ fromJSON(needs.groups.outputs.matrix) }}`, `fail-fast: false`, `timeout-minutes: 90`) | `ubuntu-latest` (Docker and Compose v2 are preinstalled); `actions/setup-python` 3.12 | download `e2e-build` into `target/` and `e2e-jacoco` into `e2e/ci/.cache/jacoco/`; `pip install -r e2e/ci/requirements.txt`; `python -m playwright install --with-deps chromium`; `BC_BUILD=never PY=python e2e/ci/run.sh "$SHARD/$OF"` with `SHARD=${{ matrix.shard }}` and `OF=${{ matrix.of }}`; `if: always()`: `cat e2e/ci/out/${{ matrix.shard }}/summary.md >> "$GITHUB_STEP_SUMMARY"` and upload artifact `e2e-shard-${{ matrix.shard }}` = `e2e/ci/out/${{ matrix.shard }}/` (exec, summaries, step logs, `jenkins.log`, screenshots; keep 7-14 days). The artefacts and directories keep the shard index, so `coverage` does not depend on the labels |
| `coverage` (`needs: [build, e2e]`, `if: always() && needs.build.result == 'success'`) | `ubuntu-latest`; `actions/checkout` with `fetch-depth: 0` (the merge base must be present); setup-java 21 (to run the JaCoCo CLI) and setup-python 3.12 | download `e2e-build` into `target/` and `e2e-jacoco` into `e2e/ci/.cache/jacoco/`; download `pattern: e2e-shard-*` into `e2e/ci/out/` (without `merge-multiple`: one directory per artifact, `e2e/ci/out/e2e-shard-<k>/jacoco-<k>.exec`); `pip install -r e2e/ci/requirements.txt`; optionally `python -m playwright install --with-deps chromium` and `python e2e/ci/selftest_content.py` (about 10 s); Verify the JaCoCo jars (`e2e/ci/fetch-jacoco.sh`); `python e2e/ci/coverage-diff.py --exec 'e2e/ci/out/*/jacoco-*.exec' --base "$BASE" --annotations on` with `BASE=${{ github.event.pull_request.base.sha }}` on pull requests (`${{ github.event.before }}` on a push to main; skip the step when it is all zeros); upload `e2e/ci/out/coverage/` as `e2e-coverage` |
| `result` (`name: e2e result`, `needs: [changes, build, groups, e2e, coverage]`, `if: always()`, `timeout-minutes: 5`) | `ubuntu-latest`; no checkout | reads the `needs.*.result` values and `needs.changes.outputs.run`: exit 0 when `changes` succeeded and `run` is not `true`, or when `build`, `groups`, `e2e` and `coverage` are all `success`; otherwise `::error::` with every result, exit 1 |

- JaCoCo (#190): `build` restores the cache keyed by `e2e/ci/jacoco.env` and saves it on a miss
  after a successful job. Caches saved by a PR run are scoped to its merge ref; a run on `main` can warm
  the cache for later PRs. The `e2e-jacoco` artifact shares one verified pair within a run, so even a cold
  cache needs only two downloads before retries, instead of two per shard plus coverage. If those
  downloads still fail after backoff, the build fails before Maven packaging and no shard starts.
- Merging: `coverage-diff.py` merges whatever `--exec` matches (one exec per shard, each with two identical sessions)
  with `jacococli merge`; to merge by hand: `java -jar e2e/ci/.cache/jacoco/jacococli.jar merge e2e/ci/out/*/jacoco-*.exec
  --destfile merged.exec` into a file that does not exist yet (`merge` appends to an existing one). A missing shard
  (failed to start) only lowers the coverage; the report says how many exec files it merged.
- Exit codes: `run.sh` 1 = a scenario failed (red shard), 2 = the stack did not start, 64 = usage (`<k>/<N>` malformed
  or N not the number of groups); `shard.py check` and `matrix` 1 = `GROUPS` is inconsistent; `coverage-diff.py` 0 whatever
  the coverage, 3 = execution data and classes do not match (the build/download wiring is broken), 2 = tool error.
  Leave `--fail-under` off until the owner sets a threshold.
- Services and ports: none as workflow `services:`. `run.sh` starts Jenkins (`localhost:18080/jenkins`) and mailpit
  (`localhost:18025`) with `docker compose`, building `e2e/Dockerfile` (`jenkins/jenkins:2.568.3-lts-jdk21` plus the
  plugins of `e2e/plugins.txt` from the Jenkins update centre) and pulling `axllent/mailpit`. Network needed:
  Docker Hub, updates.jenkins.io / get.jenkins.io, Maven Central (JaCoCo), PyPI, the Playwright CDN. The unit
  `r26-store-force` (#34) also builds `r26/strace.Dockerfile` (`alpine:3.24` plus `strace` from the Alpine package
  mirror) and runs it as a sidecar in the Jenkins container's PID namespace with `--cap-add SYS_PTRACE` (the runner's
  Docker allows it; the Jenkins container gets no extra capability). The unit `h3-upgrade` (gap H3) starts a second
  controller from the same image on `localhost:$((BC_PORT + 100))` (18180) with its own compose project and volume, and
  downloads the released `batch-control.hpi` from updates.jenkins.io (redirected to a get.jenkins.io mirror) unless
  `BC_RELEASED_HPI` names a file with the pinned digest (a workflow may cache `e2e/ci/.cache/released/`). The unit
  `h3-deploy` (#31) starts a clean controller from the same image's `jenkins.war` on `localhost:$((BC_PORT + 200))`
  (18280), container `bc-h3-deploy-<shard>`, and resolves the plugin's required plugins from updates.jenkins.io and
  its mirrors.
- Secrets: none. `run.sh` writes `e2e/.env` with random passwords and masks them (`::add-mask::`).
- Durations: on the runner (run 37883661045, the five earlier groups) 19.8-35.0 min per shard job: about 3.2 min of
  the job's own steps (Jenkins ready after 2.4-2.6 min, image build included), 3.1 min setup, then the units. The ten
  groups are estimated at 10-29 min per job ("Job minutes", `shard.py check`), the ten in parallel after
  `e2e build` (under 1 min), then about 1 min for `coverage`. `timeout-minutes: 90` leaves room; `BC_STEP_TIMEOUT`
  (default 2700 s) bounds one step.
- Independence from the request form: `run.sh` and `shard.py` only start Jenkins, run the listed drivers and judge
  their output. The drivers that fill the grant form (`round3.py`, `actions.py`, `jobui.py`, the crawl's dialog
  cycles) post the D-71 form (one item name, no scope type field); `ci/seed_markup.py` goes on with the run request
  probe alone, printing a `WARN`, if its grant probe cannot be filed. `BC_UNITS` runs a subset while a driver is being updated.
- Tools chosen (and not chosen): changed-line coverage by [diff-cover](https://github.com/Bachmann1234/diff_cover)
  (reads JaCoCo XML; `coverage-diff.py` adds only the JaCoCo CLI calls, the class-mismatch check, the list of
  non-measurable files and the capped annotations). A PR-comment action such as `madrapps/jacoco-report` would need
  `pull-requests: write` and does not work for fork PRs with the default token; the job summary and annotations
  carry the same information read-only. Uploads to coverage services (Codecov, Coveralls) would publish data to a third
  party and need the owner's decision; they are not used.

### Portability changes to the drivers (2026-10-05)

- `r6/lib.py`: `BC_BROWSER_CHANNEL` (`chrome` default, `chromium` = Playwright's own Chromium), headless unless
  `BC_HEADED=1`.
- `r14/lib.py`: `jenkins_today()` / `month()` read the controller's date; `r14/def07.py` and `r14/round3.py` used the
  literal months of 2026-10-04 (`2026-10`, `2026-09`, `from=2026-09-05&to=2026-10-04`, `changes/2026-10.jsonl`,
  `runs.csv?from=2026-09-01&to=2026-10-31`) and now use the current ones. The checks are otherwise unchanged.
- `r14/crawl.py`: the content checks above, and `BC_CRAWL_LOG` names the log (`crawl-role` for the crawl under the
  role profile).
- Base URL, passwords and ports were already configurable (`BC_BASE`, `e2e/.env`, `BC_PORT`). The `mails()` helpers
  of the lib files still read mailpit on 8025; no driver of the CI set calls them. The Node drivers of e2e-01..05
  were removed (see "Removed drivers"); the one left, `legacy/extra/theme.mjs`, is not part of the CI set.

## How it is configured

| What | Where | When |
|---|---|---|
| Accounts (with `<id>@e2e.local` addresses), **Batch Control: Matrix-based security** with every entry, Batch Control global configuration, Mailer (`mailpit:1025`), Jenkins URL | `casc/jenkins.yaml` (JCasC) | every boot, before jobs load |
| Sample jobs, `team/` folder with per-item matrix, `agent-1`, `team-mb` multibranch over a local repository | `init.groovy.d/20-sample-jobs.groovy` | first boot only (existing items are left alone) |

Because JCasC re-applies on every boot, a global setting or strategy changed in
the UI is reset by a restart.

Other profiles:

| File | How | Used by |
|---|---|---|
| `casc/profile-role.yaml` | Manage Jenkins -> Configuration as Code -> Apply configuration -> `/var/jenkins_casc/profile-role.yaml`; back with `/var/jenkins_casc/jenkins.yaml` | Batch Control: Role-Based Strategy (B19-03) |
| `compose.locale-th-utc.yml` | `docker compose -f docker-compose.yml -f compose.locale-th-utc.yml up -d jenkins`; back with `docker compose up -d jenkins` | JVM locale th_TH_TH and zone UTC (B18-02/03) |
| `compose.ldap.yml` + `casc/profile-ldap.yaml` | `scripts/ldap-up.sh` (renders `out/ldap/bootstrap.ldif` from `ldap/bootstrap.ldif.template` with the `.env` passwords and starts `batch-control-e2e-ldap`), then Manage Jenkins -> Configuration as Code -> Apply configuration -> `/var/jenkins_casc/profile-ldap.yaml`; back with `/var/jenkins_casc/jenkins.yaml` (or a restart), then `scripts/ldap-down.sh` | LDAP realm (ldap plugin) with group entries: `bc-admins`, `bc-requesters`, `bc-approvers`, `bc-configurers`, `bc-auditors`; users `admin`, `lrequester`, `lapprover-1/2`, `lconfigurer`, `lauditor`, `lnobody` with `<id>@ldap.e2e.local` addresses (e2e-05) |
| `compose.prefix.yml` | `docker compose -f docker-compose.yml -f compose.prefix.yml up -d --build`; back with `docker compose up -d jenkins` | Jenkins under the context path `/jenkins` (`http://localhost:8080/jenkins/`, Jenkins URL set through `BC_JENKINS_URL`) with the new job page experiment on for every user (`-Dnew-job-page.flag.defaultValue=true`; a user can still turn it off on `/me/experiments/`) (e2e-06) |
| `compose.jdk25.yml` | `docker compose -f docker-compose.yml -f compose.prefix.yml -f compose.jdk25.yml up -d --build` | The same image built on `jenkins/jenkins:2.568.3-lts-jdk25` (Dockerfile `ARG JENKINS_TAG`), tagged `batch-control-e2e-jenkins:2.568.3-jdk25`; shares the JENKINS_HOME volume, so `down -v` first for a fresh home (e2e-11, R4-1) |
| `compose.ci-fs.yml` | `BC_CI_FS_DIR=<empty host directory>` with `BC_COMPOSE_EXTRA` (`ci/run.sh`) or as an extra `-f` | `JENKINS_HOME/batch-control` on the host's file system, case-insensitive on default macOS: the S-39-01 premise for `r17/s39.py` P (e2e-17) |
| `compose.permissions.yml` | extra overlay through `BC_COMPOSE_EXTRA` (`ci/run.sh`): `BC_COMPOSE_EXTRA=$PWD/e2e/compose.permissions.yml BC_UNITS=r27-revert-permissions e2e/ci/run.sh 3/10` | Overall/Manage and Overall/SystemRead switched on by their system properties (`JENKINS_JAVA_OPTS`), as an operator does; without it `r27/revert_permissions.py` switches on what is off through the script console for its pass and says so in its arrangement check (e2e-27) |
| `compose.export.yml` | added by `ci/run.sh` for the shard of `r32-export` (`shard.py compose`); by hand `docker compose -f docker-compose.yml -f compose.prefix.yml -f compose.export.yml up -d --build` | D-89 record export (e2e-32): Jenkins built from `r32/Dockerfile` (the e2e image plus the PostgreSQL API plugin and the MariaDB API plugin 4.0.0, tag `batch-control-e2e-jenkins:2.568.3-export`) with the stack's trust store as `javax.net.ssl.trustStore` (`JENKINS_JAVA_OPTS`) and a second, initially empty JCasC directory `/var/jenkins_export_casc`; `export-certs` (one-shot, `r32/certs.sh`: a CA made for the stack, the server certificates of `export-db` and `export-receiver`, the JDK's cacerts plus that CA); `export-db` (PostgreSQL 17 with `ssl=on`, `r32/pg_hba.conf`: TLS required for TCP, scram-sha-256 for every role but `bc_clear`, which is asked for its password in clear text, a second network alias `export-db-alias` that is not in the certificate, `log_connections`, no published port); `export-receiver` (`r32/ExportReceiver.java` on the e2e image's JDK: https 8443, control port 8001 published on a free 127.0.0.1 port); #220: `export-mysql` (MySQL 8.4.13: the stack's certificate for `export-mysql`, a second alias `export-mysql-alias` not in it, `require_secure_transport`, `mysql_native_password` enabled, the general log, root on the local socket only) and `export-mariadb` (MariaDB 11.4.14 the same way, the ed25519 and PAM plugins loaded, `r32/mariadb-pam` as the PAM service of `bc_pam`). Containers `<BC_CONTAINER>-export-db` / `-export-receiver` / `-export-mysql` / `-export-mariadb`; `down -v` removes the five volumes. Section W's smoke servers are no services (the driver starts and removes them; `ci/run.sh` removes leftovers) |
| `compose.coverage.yml` | last overlay, after `ci/fetch-jacoco.sh`; normally through `ci/run.sh` (section below) | JaCoCo agent in the Jenkins JVM (`JAVA_TOOL_OPTIONS`), exec file `/var/jenkins_home/jacoco/jacoco-${BC_SHARD}.exec`, own container names `${BC_CONTAINER}-jenkins` / `-mail` so it can run next to the regular stack (use another `-p` project and other `BC_PORT`/`BC_MAIL_PORT`); `BC_JACOCO_AGENT=<absolute path>` when used with another checkout's compose files |

The permission names in `casc/jenkins.yaml` are `BatchControl/<Name>`; if the
import works, the README's permission names are right.

## Accounts

| Account | Permissions | Purpose |
|---|---|---|
| `admin` | Overall/Administer | administration, self-approval |
| `manager` | Overall/Read, Job/Read, BatchControl/Manage | configuration and revocation without Administer |
| `requester` | Overall/Read, Job/Read, Job/Build, Request, RequestGrant. **No** Job/Configure | the normal requester |
| `approver-1`, `approver-2` | Overall/Read, Job/Read, Approve, ViewHistory | listed approvers |
| `approver-disc` | Overall/Read, Approve; Job/Discover on `team/` only | approver without job read access |
| `approver-unlisted` | Overall/Read, Job/Read, Approve | holds Approve, not on the Approvers list |
| `reqonly` | Overall/Read, Job/Read, Request (no Build) | D-38 refusal, section refusals |
| `auditor` | Overall/Read, ViewHistory | history family only |
| `nobc` | Overall/Read, Job/Read, Job/Build, no Batch Control permission | root action and job action absent |
| `configurer` | Overall/Read, Job/Read, Job/Configure (standing), Request | standing-permission monitor, delete veto |

Passwords: `admin` = `BC_ADMIN_PASSWORD`, `requester` = `BC_REQUESTER_PASSWORD`,
`approver-1`/`approver-2` = `BC_APPROVER_PASSWORD`, everyone else =
`BC_OTHER_PASSWORD`. Global Approvers list: `approver-1, approver-2,
approver-disc, admin`.

## Jobs and activation

Run control is already on when the seed creates the jobs, so every job starts
under the new-job lock (D-31/D-34) and **not activated** (SPEC 6a). The seed
replaces the lock with each job's intended property (see the header of
`20-sample-jobs.groovy`) but deliberately does not activate anything: nothing in
a job's configuration can. A job that must run unattended is activated through
the real ACTIVATE request flow (job page -> "Request activation" -> an approver
approves); the e2e-03 pre-flight did this for `batch-cron` (checklist E-10), and
CI does it for its own `r19-cron` (`r19/triggers.py` T).

The Section E jobs (`batch-cbn`, `batch-rebuild`, `batch-nag`, `batch-token`,
`batch-lock`, `batch-throttle`, `batch-authz`, `batch-jch`, `batch-up-target`,
`batch-pt-source`) are created empty; e2e-03 configured each plugin on them in the
browser, as an administrator would. CI checks the same plugins on the `r19-*` jobs
that `r19/arrange.py` configures (`r19/plugins.py`, `r19/triggers.py` U).

`init.groovy.d/20-sample-jobs.groovy` runs on the first boot only and leaves
existing items alone, so a fix to a seed job does not reach a kept `JENKINS_HOME`:
in the run-3 re-audit `batch-self` still had the pre-fix self-trigger guard and
looped until its hold was approved; it was corrected by posting the seed's script
to the existing job. After changing a seed job, either `scripts/reset.sh` or
update the existing item.

## Screenshots are local only

Screenshots are kept on the machine that ran the pass and are **never committed** (owner decision
2026-09-30): `e2e/.gitignore` ignores every `screenshots/` directory and image files. The reports
(`docs/reports/e2e-*.md`), `CHECKLIST.md` and `reaudit/results.jsonl` still name each capture
(for example `run-3-verify/B5-01-refusal-page.png`) so that it can be looked up on that machine.
The e2e-01/02 images that were committed earlier are no longer tracked.

## Removed drivers

Stage one of #31 removed 69 files that CI supersedes or that never gave a verdict: copies or older versions of CI
drivers (`r11`..`r15`, all of `r13/`), the REST scripts `scripts/rest-run-request.sh`, `rest-blocked-build.sh` and
`rest-csv-export.sh`, the scripts `approvers-clear.sh`, `approvers-restore.sh` and `executors.sh`, and ad-hoc
probes and screenshot helpers (some of them in `legacy/`). The reports in `docs/reports/` still name them. To read
one, find the removing commit with `git log --diff-filter=D --oneline -- e2e/<path>` and restore it with `git show <commit>^:e2e/<path>`.

Stage three of #31 removed 81 files from `scripts/` and `r6/`..`r11/`: 73 drivers whose every check a CI step or a
JenkinsRule test now asserts, SPEC/DECISIONS made obsolete, or that only printed what they saw (the per-check audit of
2026-11-05), and 8 arrangement helpers that only those drivers used. Where the checks live now ("h1" = a judge in
`ci/h1_rules.py`; `rN/x.py` = a CI driver; T-ids are JenkinsRule tests):

`scripts/`
- `rest-admin-screens.sh`: T-UI-288 ConfigPagePolishTest, T-02-197 PermissionsTest, T-CFG-15 ConfigUsabilityTest; the wrapping-strategy probe is obsolete (D-35a).
- `rest-dashboard.sh`: obsolete under D-67 (the 50 most recent runs, no paging, no 7-day window); the cap is T-UI-91 DashboardLimitTest.
- `rest-incident-flow.sh`: T-11-01 IncidentTest, T-11-38/39 IncidentStateMachineWebTest, T-11-26 IncidentAuthorizationTest, T-GAP-133, T-GAP-334; h1 targeted incident (`r14/s_incident.py`).
- `rest-kill-switch.sh`: T-08-14 GrantConfigureAccessTest, T-08-287 GrantKillSwitchAuditTest, T-GAP-230 WindowRequestGapTest; `r23/kill_switch.py`, `r28/grant_blocked.py`.
- `rest-marker-reuse.sh`: T-06-17/18 MarkerReuseAuditTest, T-06-111 RefusedMarkerReuseTest.
- `rest-monitor-misconfig.sh`: T-08-06/48 GrantMonitorsTest, T-08-14; h1 targeted monitor `warned` (`r14/s_monitor.py`).
- `rest-new-job-default.sh`: T-08-31/288/289 NewJobActivationLockTest; "the timer passes once blockTimer is cleared" is obsolete (SPEC 6a, D-46/D-59a).
- `rest-permission-denied.sh`: T-02-196 ActionVisibilityTest (404, not the script's 403: SPEC 2), T-12-37 CsvByteOrderMarkTest; `r27/decision_tables.py` O; h1 crawl viewhistory 403.

`r6/`
- `move.py` (and its byte-identical copies in `r7`..`r11`): MoveRefusalPageTest, MoveChangeControlTest; h1 misc R.
- `s2a.py`: `r14/role/manage_roles.py` (h1 manage_roles), `r14/role/grant_overlay.py`; T-02-88 RoleStrategySurfaceTest, T-02-33 StrategyMigrationTest.
- `s2c.py`: `r14/role/assign_roles.py` (h1 assign_roles).
- `s3.py` (and its copies `r7/s3.py`, `r9/s3.py`): h1 targeted monitor (before-install, install, install_gone); T-02-108 StrategyMonitorPerItemTest, T-02-30 StrategyMigrationTest, StrategyRoleSecurityPageGapTest.
- `s4b.py`: `r16/d60.py` N and R; T-06-89/90 RefusedBuildPrefillTest; h1 jobui.
- `s4d_req.py`: T-UI-111 ActivationPageLayoutTest, T-06-15 RunRequestWebTest, T-UI-10 JobGrantSidebarEntryTest.
- `s5c.py`: `r21/reject_color.py` D (h1 destructive); T-07-05 ExpiryAndCancelTest.
- `s6.py`: h1 crawl design references; MatrixStrategyTest, T-02-07 ActionVisibilityTest; `r19/guard.py`.

`r7/`
- `b_d38a.py`: T-05-07 RequesterBuildPermissionTest, T-05-21..24 RequesterBuildNoticeTest, T-05-25 RequestFolderScopeTest, T-02-09.
- `c_act.py`: T-06a-16/19/23 ActivationRequestTest, T-03-10 MultiApproverTest, T-UI-44 SectionTabsTest; `r19/triggers.py` T.
- `c_del.py`: h1 rebuild-menu (DEF-06); deleting a folder's child under a folder window is obsolete (D-71).
- `c_grant.py`: T-08-14, T-08-38/39/43 CreateNamePatternTest, T-09-93 ChangeRecordGrantExportTest; `r19/guard.py` F and X; the folder DELETE is obsolete (D-71).
- `c_run.py`: `r27/decision_tables.py` P; `r19/gate.py` L (h1 rebuild-menu-refused); T-06-111.
- `c_misc.py`: h1 targeted monitor_def04 and mark-reviewed, h1 destructive; T-02-64 AuthorizationEntryGuardTest, T-08-05 GrantWebTest, T-08-03 GrantServiceTest.
- `c_switch.py`: `r18/switches_off.py` (`r18/final.py` O), `r23/kill_switch.py`; T-01-01/02/06 GlobalSwitchTest, T-CFG-05 ConfigAuditTest, T-08-287.
- `r_role.py` (and its copies `r9/r_role.py`, `r11/r_role.py`): `r14/role/setup.py`, `grant_overlay.py`, `manage_roles.py`, `assign_roles.py` (h1 role); T-02-88/89/90 RoleStrategySurfaceTest.
- `grants.py` (helper): arranged windows for the removed scenarios only.

`r8/`
- `d38b.py` (and its copy `r9/d38b.py`): T-05-25..30 RequestFolderScopeTest, T-SEC-15 SecurityRegressionTest, T-02-09; h1 destructive.
- `mvstate.py`: T-SEC-65/66/67 MoveActivationLockTest, T-06a-29 ActivationLifecycleTest, MoveChangeControlTest.
- `rebuild.py`: `r19/gate.py` L (h1 rebuild-menu-offered, rebuild-menu-refused).
- `rebuild2.py`: `r19/gate.py` X (DEF-25); the menus of build-less jobs are the rebuild plugin's (LIMITATIONS 45).
- `smoke.py` (and its copies `r9/smoke.py`, `r10/smoke.py`): `r19/guard.py`, `r19/gate.py` P, `r27/decision_tables.py` P; T-08-03, T-08-49 GrantUsabilityTest, T-UI-44; h1 misc K.
- `activate.py`, `grants.py` (helpers): arranged activations and windows for the removed scenarios only.

`r9/`
- `ev.py`: T-02-195 StrategyMonitorGapTest (the rest was a screenshot).
- `c16.py`: `r16/d60.py` N; T-02-07.
- `s71.py` (and `r10/s71.py`): T-UI-70/71/72 JobUrlRoutingRealJenkinsTest, ActivationBreadcrumbTest, T-06-91 RefusedBuildPrefillTest.
- `s73.py`: `r14/jobui.py` view pages (h1 jobui); T-UI-15 JobGrantSidebarEntryTest.
- `s74.py`, `s74b.py` (and their copies in `r10/`): T-SEC-70/71 MoveDiscoverOnlyDestinationTest.
- `s75.py`: T-05-36/38/207 RequesterBuildNoticeCacheTest.
- `s76.py`: `r14/round3.py` B (h1 badges); T-UI-44.
- `s83.py` (and `r10/s83.py`): T-SEC-72, T-08-291 MoveRefusalPageTest.
- `s85.py` (and `r10/s85.py`): T-08-66 SwitchSaveFailureTest.
- `s87.py`: T-05-40 RequestFolderScopeTest; h1 reqonly-activations 404.
- `s88.py`: obsolete under D-67 (no count table on the overview; `r14/round3.py` B asserts there is none).
- `activate.py` (helper): arranged activations for the removed scenarios only.

`r10/`
- `d59b.py` (and its copy `r11/d59b.py`): T-SEC-73/75 MoveNamingStrategyTest.
- `s86b.py`: T-02-194 StrategyMonitorGapTest.
- `grants.py` (helper): arranged the window of the removed `smoke.py` only.

`r11/`
- `j25.py`: the `build` workflow runs the JenkinsRule suite on JDK 25 (InjectedTest, JobUrlRoutingRealJenkinsTest).
- `probe_tick2.py`, `s_width.py`: diagnostics; T-UI-13 JobGrantSidebarEntryTest, `r14/round3.py` F.
- `s_modellink.py`: `r14/round3.py` D.
- `s_revoke.py`, `s_revoke_holder.py`: `r14/round3.py` G, h1 destructive; T-UI-97 RequestLayoutTest, T-SEC-06 GrantWebTest.
- `s_lacks_build.py`: T-05-21/22 RequesterBuildNoticeTest, T-05-36 RequesterBuildNoticeCacheTest.
- `s_d38b.py`: T-05-26 RequestFolderScopeTest, T-UI-104/105 RequestDialogTest.
- `s_approve.py`: `r27/decision_tables.py` P, `r14/round3.py` A, `r14/role/grant_overlay.py`.
- `s_pages.py`: `r14/round3.py` B to F; T-UI-90 SectionTabsTest, T-UI-91.
- `s_classic.py`: `r14/jobui.py` classic and `r15/side_dialog.py` (h1 jobui), `r14/round3.py` A; T-UI-13/112; the folder DELETE is obsolete (D-71).
- `s_dialogs.py`: T-GAP-344 GrantPageGapTest, T-UI-99 RequestDialogTest, T-GAP-130; h1 jobui; `r16/d60.py` N; `r14/round3.py` I.
- `approve_api.py`, `grant_api.py`, `s_activation.py` (helpers): arranged grants and an activation for the removed scenarios only.
- (Earlier, e2e-16 removed `s_folder_only.py` and `s_folder_only_ui.py` with the D-65 folder-only window; their D-71
  counterparts are `r16/items.py` F and D and `r14/round3.py` A.)

Stage three then removed the last 28 drivers there and 11 files that only they used. Each of these drivers held a check
that nothing asserted at the audit (its 26 gaps); every gap now has a guard, a JenkinsRule row (`docs/TEST-MATRIX.md`
note 369) or a CI judge, and the drivers' other checks were already guarded. The first names below are the new guards:

`scripts/`
- `rest-approvers-empty.sh`: T-03-95 RequestScreenGuardTest (no approvers configured); T-03-08 MultiApproverTest.
- `rest-grant-configure.sh`: T-08-292 GrantConfigureAccessTest (a window holder's configure form); T-08-14/17, T-08-01/03 GrantServiceTest, T-09-93; `r27/titles_revert.py` W.
- `rest-screens-v2.sh`: T-UI-294/295 ApprovalScreenRecentRunsTest (the recent-runs columns and count), T-UI-296 GrantScreenPolishTest ("1 minute"); T-UI-01/02/05/06, T-UI-270 DecisionAreaTest, T-08-290; `r19/gate.py` A; h1 help.
- `rest-screens.sh`: T-06-112 JobRunSidebarEntryTest (an uncontrolled job keeps Build Now), T-05-208 RequestScreenGuardTest (the Requester row); T-UI-01, T-02-45; `r19/gate.py` B, `r22/nonascii_reason.py`, `r24/json_params.py` V, `r27/decision_tables.py` O, `r27/titles_revert.py` X.
- `grant-setup.sh` (helper): arranged the window of `rest-screens-v2.sh` only.

`r6/`
- `s2b.py`, `s2d.py`: `r14/role/manage_roles.py` second part (h1 role/manage_edit: role-edit, role-pattern-check, role-delete, template-add, template-delete); T-02-89..92 RoleStrategySurfaceTest.
- `s4a.py`: T-UI-297 NewJobPageEntriesTest (the grant dialog of a job two folders deep); T-UI-119; h1 jobui.
- `s4d.py`: T-UI-298 RequestScreenGuardTest (the Request Run form's title, heading and breadcrumb); T-UI-110/111 ActivationPageLayoutTest, T-06-15, T-UI-10.
- `s5a.py`: `r21/reject_color.py` D (h1 destructive, "configuration page"); T-UI-27/28 ConfigPagePolishTest, T-UI-52, RevertPlacementTest; `r27/titles_revert.py`.
- `s5b.py`: T-UI-299/300/301 SectionTabsPageMarkupTest (the current tab, compact tables, no back link); T-UI-40/42..45 SectionTabsTest; h1 badges, crawl design references.
- `arrange.py`, `grants.py`, `s2common.py` (helpers): the `mover1..3` accounts, `prod/` and windows of the removed scenarios (`r7/arrange.py` adds the same accounts and folder), and the shared check of `s2b.py` and `s2d.py`.

`r7/`
- `a_ui.py`, `n_newjob.py`: T-UI-297, T-UI-299; T-UI-55 RequestRunAppBarTest, T-UI-40/43, T-UI-27/28; `r14/round3.py` C, `r16/d60.py` N, `r27/titles_revert.py`.
- `b_rerun.py`: T-11-37 IncidentRerunGuidanceTest (already there: no rerun form for a ViewHistory holder without Request), T-GAP-132; T-05-09/10 RequesterBuildPermissionTest, T-05-21.
- `c_hist.py`: T-UI-300/301, T-UI-302 GrantScreenPolishTest (the grant form's dropdown); T-12-03/05 HistoryWebTest, T-GAP-170, T-09-21; h1 crawl, misc K; `r19/guard.py`.
- `e_dark.py`: `r14/misc.py` K (h1 dark: dark-table, dark-alert, dark-tab); `r14/round3.py` C.
- `n_classic.py`: T-UI-298; T-UI-10/15 JobGrantSidebarEntryTest, T-06-15; `r14/jobui.py` classic, `r15/side_dialog.py` (h1 jobui).

`r8/`
- `monitor.py`: T-UI-304 StrategyMonitorReviewAccessTest and StrategyMonitorUnresolvedItemTest (Mark as reviewed is a button); h1 targeted monitor_def04 and mark-reviewed; T-02-64.

`r9/`
- `s72.py`, `s72b.py`: T-UI-303 NewJobPageEntriesTest (the Batch Control card; core's Legacy card holds none of it); T-06-105, T-UI-111.
- `checklist.py`: T-UI-300/301/302; T-UI-27/28, T-UI-43, T-UI-50/51 PolishMarkupTest, T-02-07, MatrixStrategyTest; h1 destructive, crawl; `r16/d60.py` R.
- `s86.py`: T-02-198, T-UI-304 StrategyMonitorReviewAccessTest; T-02-194/195 StrategyMonitorGapTest.
- `s89.py`: `r14/round3.py` F (h1 grants-nowrap); T-UI-99; h1 destructive.
- `lib.py`, `grants.py` (helpers): used by the removed `r9/` scripts only.

`r10/`
- `s86.py`: T-02-198/199/200 StrategyMonitorReviewAccessTest (the reviewed page, the old monitor URL, markReviewed for BatchControl/Manage), T-UI-296; T-02-194/195.
- `s89.py`: `r14/round3.py` F (h1 grants-nowrap).
- `lib.py`, `setup_grants.py` (helpers): used by the removed `r10/` scripts only.

`r11/`
- `s_rundlg_err.py`: T-05-209 RequestScreenGuardTest (a refused Request Run keeps the ticked approver and the parameter); T-UI-105, T-GAP-130; h1 jobui.
- `s_tabs.py`: `r14/round3.py` C (h1 tab-bar-narrow, 1024 and 800 px).
- `s_dark_monitor.py`: `r14/misc.py` K (h1 dark); T-02-33; h1 targeted monitor.
- `s_newmenu.py`: T-UI-297; T-UI-119; h1 jobui.
- `lib.py`, `arrange.py` (helpers): `r12/arrange.py`, a CI setup step, arranges the same users and items.

`casc/`
- `profile-role-naming.yaml`: applied by hand for the removed `r10/d59b.py` (T-SEC-73/75 MoveNamingStrategyTest); `r19/naming.py` applies its own `profile-role-naming-window.yaml`.

What is left in these directories is used by other files; `r9/`, `r10/` and `r11/` are gone:
- `scripts/`: `up.sh`, `down.sh`, `reset.sh` ("Lifecycle"); `cli.sh` and the `lib.sh` it sources ("Older scenario
  scripts", `CHECKLIST.md` 1.5); `ldap-up.sh`, `ldap-down.sh` (the LDAP profile, "Other profiles").
- `r6/lib.py`: the shared browser driver; `r7/lib.py`, `r8/lib.py`, `r12/lib.py`, `r14/lib.py`, `r14/role/lib.py`,
  `r15/lib.py` and `r16/lib.py` load it by path, and the later `lib.py` files load one of those.
- `r7/arrange.py`, `r8/arrange.py`, `r8/arrange_side.py`: CI setup steps (`ci/shard.py` SETUP), with the `r7/lib.py` and
  `r8/lib.py` they import.
- `casc/`: `jenkins.yaml` (every boot), `profile-role.yaml` (`r14/role/setup.py`), `profile-role-naming-window.yaml`
  (`r19/naming.py`), `profile-ldap.yaml` (by hand, "Other profiles").

The same stage then removed 128 files from `legacy/` on the same terms (the per-check audit of 2026-11-06). The Node
drivers only logged; a check counted where the report or the checklist row that ran them judged it.

- `browser/` (39). Section A singles `a01`, `a06-a10-header-menu`, `a11-activation-crumbs`, `a13-nobc-direct-build`,
  `a15`, `a21`, `a22` (their rows are also in `section-a.mjs`, below): MatrixStrategyTest, T-02-07, T-SEC-77,
  ActivationBreadcrumbTest, T-06-90, StrategyMigrationTest, T-08-04/05; `r19/gate.py`, `r19/lifecycle.py` D (mails); h1
  crawl links. Section E, the pre-flight and the HOLD follow-up (`section-e`, `e01-direct-build-toast`, `preflight`,
  `hold-self`): `r19/plugins.py`, `r19/triggers.py`, the PluginInteraction*Test classes, T-06a-02/23/38; the plugin's
  Rebuild link is gone (LIMITATIONS 41). Other Section B rows (`b4b` and `b14b`, near-copies of `b4` and `b14`, below;
  `b5`, `b5-17b`, `b12`, `b13`, `b15`, `b17`, `b17-04`, `b17-ev`, `b18`, `b18b`, `b19`, `b20`): `r19/gate.py`,
  `r14/def07.py`, h1 H-kind, `r18/final.py` E (grant mail), `r16/rerun.py`, `r19/restart.py`, `r27/labels_filters.py`,
  `r23/kill_switch.py`, `r28/grant_blocked.py`; QueueBlockTest, HistoryWebTest, RestartRecoveryTest, DatesClockZoneTest,
  StrategyCascTest; obsolete D-37, D-38a, D-51, D-67, D-69, D-71. Strategy and window rows (`b7-typing`, `b8`, `b8-r2`,
  `b8-l3`, `b8-role-404`, `b9`, `b9b`, `b9c`, `b10-mb`): `r16/names.py`, `r19/naming.py`, `r19/guard.py`, `r17/s39.py`,
  `r14/s_monitor.py`, h1 role; GrantSelfGrantGuardTest, AuthorizationEntryGuardTest, RoleStrategyTest,
  ActivationComputedFolderTest; obsolete D-35a, D-48, D-71. Arrangement or prints only: `b-kickoff`, `b7-clean`,
  `offered`, `offered2`, `b8-role-arrange.groovy`.
- `browser/check30/` (3): `admin-rerun` (T-02-77/80, T-02-189); `rows` and `rows-recheck` only wrote the rubric rows
  that `reaudit/results.jsonl` keeps.
- `browser/audit/` (24) and `browser/verify/` (32): the run-3 re-audit and re-verification of the same rows (`a01`,
  `a01b`, `a02`, `a16`, `a20`, `a21`, `a22`, `b1c`, `b5`, `b521`, `b7`, `b8`, `b904`, `b12`, `b13`, `b15`, `e1`, `e10`,
  `pr25`, `pr349`; `c3`, `c3b`, `c8`, `c15b`, `c15c`, `c21`, `c23`, `c25`, `c26`, `c27`, `d12`, `docs`, `f5`, `role-r1`,
  `v1`, `v3`, `v4`, `v8`, `v8b`, `v9`, `v10`): the guards above, plus `r18/final.py` (change records),
  `r19/lifecycle.py` V (the 4,001-character reason), h1 H-kind, ChangeRecordTest, NotificationTest,
  GrantSelfGrantFeedbackTest, DecisionAreaTest; obsolete D-35e/g, D-38a, D-48, D-49, D-52, D-56, D-66, D-67, D-71/71c.
  Probes, dumps and hand-run helpers: `hold`, `pending-start`, `b1rest`, `exp` (expiry: RequestEndStateTest),
  `d05a`..`d05c`, `explore1`, `f4a`..`f4c`, `role-explore`, `v3b`, and `env.sh`/`env-final.sh` (they set `BC_SHOTS`
  and `BC_ROUND` for the verify and final rounds).
- `fresh/` (19) and `fresh/v/` (4): `s1-config`, `s1-install`, `s1-strategy`, `s2-create`, `s2-run`, `s2-expiry`,
  `s3-activation`, `s4-revoke`, `s5-incident`, `s6-refusals`, `s7-crawl`, `s7-visibility`, `s8-misc`, `rest-grants.sh`,
  `rest-refusals.sh`, `v/vb-requests`, `v/vb-wait`, `v/vf-misc`, `v/vg-rebuildlast`: `r19/gate.py`, `r19/lifecycle.py`,
  `r16/rerun.py`, `r16/names.py`, `r27/titles_revert.py`, `r28/rerun_followups.py`, h1 crawl, monitor and misc;
  ConfigUsabilityTest, ConfigAuditTest, NewJobActivationLockTest, ActivationRequestTest, GrantWebTest,
  RequestEndStateTest, XssEscapingTest, T-02-07, T-06-110, T-CFG-14; obsolete D-56, D-66, D-72. Also `evidence.mjs`
  (screenshots), `req-approve.mjs` (a helper) and the outputs `rest-grants.out.txt` and `rest-refusals.out.txt`, which
  `docs/reports/e2e-04.md` and `e2e-16.md` quote.
- `extra/` (7): `x1b`, `x1c` (T-03-94, `r28/rerun_followups.py` D), `diff` (a print), and the LDAP drivers `ldap`,
  `ldap-designate`, `ldap-down-check`, `ldap-down-approve` (T-CFG-07/12, T-GAP-250, GrantMonitorsTest, T-13-14,
  T-06a-20; staying usable while the directory is down is an accepted loss, #126 L19). The LDAP profile stays for checks
  by hand ("Other profiles"; `ci/shard.py` and `r22/approver_case.py` name it for R4-01 (b)).

Stage three then removed the last 70 files of `legacy/`, and `casc/profile-role-r3.yaml`, which only
`verify/role-r3.mjs` applied. Each of the 59 drivers among them held a check that nothing asserted at the audit (44
gaps); each gap now has a JenkinsRule row (`docs/TEST-MATRIX.md` notes 370 and 371 map each gap to its row), a CI judge
or a ruling, and the drivers' other checks were already guarded. The other 11 files were libraries, helpers and
arrangements that only these drivers used. The first names below are the new guards:

`browser/`
- `a04.mjs`: T-02-201 MonitorDismissTest (a dismissed monitor, re-enabled).
- `a19.mjs`: T-UI-307/308 OperatorTextReferenceTest (no internal reference in help texts, mails and CSV exports).
- `b1.mjs`: T-03-96 ApproverChoiceGuardTest (no approvers configured: the grant and activation forms), T-08-293
  GrantScreenGuardTest (the custom duration's maximum), T-10-15 RecordingSwitchesOffTest (no run record with both
  switches off).
- `b1-21.mjs`: T-01-21 SwitchSaveFailureReportTest (a failed save is logged).
- `b2.mjs`: T-UI-305 PermissionDescriptionTest.
- `b3.mjs`, `b6.mjs`: T-05-210 DecidedRequestGuardTest (a decided request offers no Change Approvers, Cancel or decision
  form).
- `b4.mjs`: T-UI-306 RequestListOrderTest (the ended lists show the newest first; the order of the pending lists is
  left to the maintainer, note 370 (4)).
- `b7.mjs`: T-08-294 GrantScreenGuardTest (reason and actions on the grant request page).
- `b8-role.mjs`: `r14/role/manage_roles.py` third part (h1 role/manage_perms: the five permissions in both Add Role
  dialogs).
- `b10.mjs`: T-08-296 CreationPayloadApproversTest (a REST createItem keeps `jobApprovers`, P-14), T-UI-307.
- `b11.mjs`: T-09-94 FolderRenameRecordTest (RENAME plus one MOVE per descendant); `r14/misc.py` H (h1 month-nav).
- `b14.mjs`: `r14/misc.py` H (h1 month-nav: the "«" link, the empty month, Changes paging), T-UI-316
  IncidentPagingTest.
- `b21.mjs`: `h3/deploy.py` (h1 deploy: Deploy Plugin on a clean controller resolves the dependencies).
- `section-a.mjs`: T-UI-309 EntryIconTest, T-UI-310 DetailPageBackLinkTest; `r14/round3.py` C (h1 detail-narrow).
- `check30/c08.mjs`: T-02-202 MarkedRunJobPageTest (the job page's "changed under a temporary permission window"
  alert).
- `check30/links.mjs`: no row: the rebuild plugin offers "Rebuild Last" on no Pipeline job page, and only a Pipeline run
  can be marked (note 370 (2)); the build page's Rebuild of a marked run stays T-02-83.
- `lib.mjs`, `package.json`, `package-lock.json`: the library of every driver below `browser/`.

`browser/audit/`
- `a03.mjs`, `a03b.mjs`, `a04c.mjs`: T-02-201; T-02-204 MatrixDeprecationLogTest (`a03`: no matrix-auth deprecation
  warning).
- `a07.mjs`: T-UI-313 RequestFormControlsTest (an action checkbox's label ticks it).
- `a19.mjs`: T-UI-307/308.
- `b1a.mjs`: T-10-15.
- `b1b.mjs`: T-03-98 ApproverChoiceGuardTest (a case-variant designated approver decides), T-03-97 (the administrator is
  offered only with self-approval on), T-03-96, T-08-293, T-UI-307.
- `b1d.mjs`: T-01-22 SwitchSaveFailureReportTest (a failed switch save), T-01-21.
- `b2.mjs`: T-UI-305.
- `b3.mjs`: T-UI-311 RequestFormControlsTest (the only approver is ticked), T-05-211 DecidedRequestGuardTest (the refusal
  names the status).
- `b4.mjs`: T-UI-315 RequestFormControlsTest and `r14/round3.py` H (h1 request-dialog-cancel): Cancel on the Request Run
  page and dialog stores nothing; T-05-210/211, T-UI-306.
- `b6.mjs`: T-07-17 QueuedApprovedRunExpiryTest.
- `b9.mjs`: T-02-205 PayloadViolationDetailTest.
- `b10.mjs`: T-08-296, T-06a-114 UncontrolledCreationRecordTest (one ACTIVATED by `(uncontrolled)`), T-UI-308.
- `b11.mjs`, `b14.mjs`: T-09-94; h1 month-nav, T-UI-316.
- `sa-read.mjs`: T-UI-309, T-UI-310; h1 detail-narrow.
- `rec.mjs`, `restsubmit.mjs`, `mail.mjs`, `helpers-e.mjs`, `b14-job.xml` (helpers): used by the removed `audit/`,
  `verify/` and `check30/` drivers only. `rec.mjs` wrote the rows `reaudit/results.jsonl` keeps (`{id, roles, V, G, R,
  C, E, note, defect, round}`; the last line per id wins).

`browser/verify/`
- `c1.mjs`: no row: the screens show a job's full name, never its display name (note 371 (2)).
- `c4.mjs`, `c11.mjs`: T-SEC-118 MonitorRefererRedirectTest.
- `c31.mjs`: T-05-211.
- `d.mjs`, `d10.mjs`: T-06a-115 ActivationDisableEnableTest.
- `f1.mjs`, `f2.mjs`, `v2.mjs`, `v2b.mjs`: T-06-113 PipelineRebuildRefusalTest.
- `f3.mjs`: T-02-203 ChangeControlOffAuthorizationTest.
- `role-r3.mjs` (with `casc/profile-role-r3.yaml`): no row: the standing-permissions monitor does not see permissions
  given per item, an item role's among them, a known limit (`docs/LIMITATIONS.md` item 12).
- `v5.mjs`: T-UI-315, h1 request-dialog-cancel.
- `v6.mjs`: T-UI-312 FolderCreateWindowNoticeTest; Rename still shown to a window holder is a known limit
  (LIMITATIONS item 33).
- `v7.mjs`: T-UI-310, T-UI-308.

`fresh/` and `fresh/v/`
- `s2-more.mjs`: T-05-210/211.
- `s4-grants.mjs`: T-08-295 GrantScreenGuardTest (a window request for a missing item through the form).
- `s5-history.mjs`, `v/vd-screens.mjs`: T-10-16 DashboardRequesterCellTest.
- `v/final-fd.mjs`, `v/ve-refusals.mjs`: T-06-113.
- `v/vh-expiry.mjs`, with its arrangement `v/setup-expiry.mjs`: T-07-18 ExpiredRequestReasonTest.
- `v/va-config.mjs`: T-UI-314 ConfigPageRecordingNoteTest (its wording awaits the owner's decision).
- `lib.mjs`, `.gitignore`: used by `fresh/` only. `s2-setjobs.mjs` moved to `extra/`: the contrast audit opens its jobs.

`extra/`
- `stale.mjs`: T-05-211.
- `race.mjs`: T-05-211, T-05-212 IdenticalRequestRaceTest (two identical run requests at the same moment make one).

What is left in `legacy/` is the contrast audit (next section).

## Contrast audit (`legacy/extra/`, #123)

`legacy/extra/theme.mjs` (e2e-05 check 1) is the last file of `legacy/` that holds a check: on every Batch Control
screen per role, in the light and the dark theme, it lists text and controls under 4.5:1 contrast (3:1 for large text)
and light panels left in a dark page. CI judges the dark palette, not the contrast (h1 dark), so it stays until #123
decides on a contrast check. With it: `lib.mjs` (a context per account through the login form, the `e2e/.env`
passwords, base URL `http://localhost:8080` without a context path, captures in `screenshots/run-5/`, logs in `out/`),
`package.json` and `package-lock.json` (Playwright; it drives the installed Google Chrome) and `s2-setjobs.mjs`, which
creates or updates the `fresh-*` jobs the screens open. Against the default stack (`scripts/up.sh`):

```bash
cd legacy/extra && npm install
node s2-setjobs.mjs fresh-daily fresh-secret
node theme.mjs setup              # requester files a pending run request and grant request -> out/theme-ids.json
node theme.mjs set dark           # admin picks the theme on Manage Jenkins -> Appearance; `set none` goes back
node theme.mjs audit dark admin   # also `audit dark requester`, and `audit light <user>` after `set none`
```

Each `audit` writes `out/theme-<theme>-<user>.json` (per screen: HTTP status, elements checked, the lowest pairs, light
boxes). It was written for the 2026-09 stack and runs only partly as written: `setup` stops at its grant step (it
looks for the form on `grants/`, now `grants/new`), and the screen list names record ids of that stack and the
configuration page at the root (now under `manage/`), so those screens do not resolve (the JSON keeps each status).
Until #123 settles it, write `out/theme-ids.json` (`{"run": "<id>", "grant": "<id>"}`) by hand for a pending run
request and grant request, then `set` and `audit`.

## e2e-06 driver (`r6/`, Python)

For a machine without Node.js: `r6/lib.py` is `legacy/extra/lib.mjs` ported to Python Playwright
(`python3 -m venv venv && venv/bin/pip install -r e2e/ci/requirements.txt`, Python >= 3.10, the
pinned set of the CI pass; it drives the installed
Google Chrome). Base URL `http://localhost:8080/jenkins` (override with `BC_BASE`), screenshots to
`screenshots/run-6/`, logs to `r6/out/` (git-ignored). It is the only file left in `r6/` (see "Removed drivers"):
every CI driver loads it, directly or through a later `lib.py`.

The `rebuild` plugin's "Rebuild Last" entry has a null URL on a job without builds, which makes
the new job page's "More actions" menu fail to open (core JS `menuItem` throws). For new job page
menu checks disable it: `docker exec batch-control-e2e touch /var/jenkins_home/plugins/rebuild.jpi.disabled`
and restart; remove the marker afterwards.

## e2e-07 driver (`r7/`, Python)

Round E2E-2 (full regression, 2026-10-03). `r7/lib.py` loads `r6/lib.py` and only moves the
screenshots to `screenshots/run-7/` and the logs to `r7/out/`. `arrange.py` adds `mover1..3`,
`folderreq` (BatchControl/Request only on the `team/` folder matrix), `reqhist` (Request +
ViewHistory, no Build), `team/sub/deep-job` and `prod/`; it is a CI setup step (`ci/shard.py` SETUP). The round's
scenarios were removed (see "Removed drivers"). JCasC re-applies the matrix on every boot, so re-run
`arrange.py` after a restart.

The e2e-09, e2e-10 and e2e-11 drivers (`r9/`, `r10/`, `r11/`) were removed (see "Removed drivers"); the e2e-11
arrangement lives on as `r12/arrange.py`.

## Older scenario scripts

`scripts/lib.sh` (curl with crumb and cookie jar, raw output to `out/`) is from e2e-01/e2e-02 and knows every account
above; a REST-path script sources it with `. "$(dirname "$0")/lib.sh"`. The `rest-*.sh` scripts that used it were
removed (see "Removed drivers"). `scripts/cli.sh <user> <command>` runs jenkins-cli inside the container (it needs
Java 21); under `compose.prefix.yml` it needs `BC_PREFIX=/jenkins`.

## Faked clock (`faketime/`)

`faketime/Dockerfile` builds a throwaway variant of the e2e image with libfaketime, used once for checklist D-05
(month boundary). Run it as a second, fresh Jenkins only while the main one is stopped, e.g. with
`-e LD_PRELOAD=/usr/local/lib/libfaketime.so.1 -e "FAKETIME=@2026-10-31 14:56:30" -e FAKETIME_DONT_FAKE_MONOTONIC=1
-e TZ=UTC` and `-Duser.timezone=Asia/Seoul` in `JAVA_OPTS` (the plugin clock is the JVM default zone), no volume for
JENKINS_HOME, and remove it with `docker rm -f -v`. With `@` each process starts at that time and the clock runs on.
`r29/faketime.sh` (e2e-29, local only) uses the same image through the overlay `r29/compose.faketime.yml`, with an
offset file instead of a fixed start time, to move a running controller's clock forward (see the e2e-29 section).

## e2e-08 driver (`r8/`)

Round E2E-3 (targeted, 2026-10-03). `r8/lib.py` is `r7/lib.py` with screenshots in
`screenshots/run-8/` and logs in `r8/out/`. `arrange.py` adds `opsreq` (Overall/Read globally;
BatchControl/Request + Item/Read only on folder `ops/`), `mover1`, and the one-minute timer jobs
`ops/cron-a`, `prod/mv-job`, `prod/mvf/inner-job`, `prod/adm-job`, `prod/admf/adm-inner` (timer not
blocked); `arrange_side.py` adds `side/job-b` where `opsreq` has Item/Read only. Both are CI setup steps
(`ci/shard.py` SETUP). The round's scenarios were removed (see "Removed drivers"). Run under
`compose.prefix.yml`; re-run `arrange.py` after a restart (JCasC drops the
added matrix entries).

## e2e-12 driver (`r12/`)

Round E2E-7 (every button, link and dialog, 2026-10-04). `r12/lib.py` loads `r6/lib.py` with screenshots in
`screenshots/run-12/` and logs in `r12/out/`. Fresh JENKINS_HOME under `compose.prefix.yml`, arranged with
`r7/arrange.py`, `r8/arrange.py`, `r8/arrange_side.py`, `r12/arrange.py`, then the seed scripts. Of the round's
scripts only `lib.py`, `arrange.py` and `s_monitor.py` stay here (`arrange.py` is the e2e-11 arrangement: users
`classic`, the requester's permissions with the new job page turned off, and `fonly`, Read+Move+RequestGrant; `ops/a`,
`ops/sub/b`, the multibranch `ops/mb`, the non-approval job `fast`); the crawl, seed, action, job-UI and targeted
scripts live on, extended, as their `r14/` counterparts, which CI runs (the older r12 versions were removed in stage one of
#31, see "Removed drivers").

## Gap H3 driver (`h3/`): upgrade from the released plugin

CI unit `h3-upgrade` (group "job ui params and restart", not `last`; weight in `ci/shard.py`). `h3/upgrade.py` upgrades a
real controller from batch-control `1414.vc347803c1997` to the `.hpi` of this build and asserts that the existing data
loads and keeps working. Verdicts `PASS h3 <check> {json}` / `FAIL h3 <check> {json}`, exit 1 on any FAIL; artefacts in
`h3/out/` (both snapshots as JSON, the controller log before and after the upgrade, `upgrade.jsonl`).

- **Its own controller.** `h3/compose.yml` is a stack of its own: compose project `bc-h3-<shard>` (`BC_H3_PROJECT`),
  container `<project>-jenkins`, JENKINS_HOME volume `<project>_h3_home`, port `BC_PORT + 100` (`BC_H3_PORT`; 18180
  under `ci/run.sh`), root context, no mail sink, no JaCoCo agent. It uses the image of `docker-compose.yml` (the core of
  `pom.xml`, the plugins of `plugins.txt`), so on CI it costs no image build. Nothing of the shard's Jenkins is touched,
  which is why the unit is not `last`. The driver removes the stack and its volume at its end (`BC_KEEP=1` keeps them);
  `ci/run.sh` removes a `bc-h3-<k>` stack left by a step killed by its timeout. Its JCasC profile `h3/casc/jenkins.yaml`
  holds only the accounts (admin, requester, approver-1, approver-2) and the URL: JCasC re-applies at every boot, so it
  must own nothing the upgrade has to carry over (the strategy, the Batch Control configuration, the executors).
- **The released `.hpi`.** Pinned by sha256 `9fabaa19a12b49864ccfb162c385849cd9abfea75bbe3690ab8db3f3bc6d3706` (computed
  from the download and equal to the `sha256` of the update center's `plugin-versions.json` entry for that version).
  `BC_RELEASED_HPI=<path>`: used when the file exists and matches, otherwise downloaded there; default path
  `ci/.cache/released/batch-control-1414.vc347803c1997.hpi` (git-ignored). The download follows the redirect from
  updates.jenkins.io to a mirror and retries up to six times with backoff on 429, 5xx and connection errors (honouring
  `Retry-After`); a file with another digest is a FAIL, never used.
- **The swap.** Both plugins are mounted, one at a time, as `/usr/share/jenkins/ref/plugins/batch-control.jpi.override`
  (as in `docker-compose.yml`). Phase B stops the controller cleanly (the queue is saved), then re-creates the container
  with `BC_H3_HPI` pointing at `target/batch-control.hpi` (`BC_H3_CURRENT_HPI`) on the same volume; `jenkins.sh` copies
  the override over `plugins/batch-control.jpi` at boot. `C-plugin-swapped` proves the swap: the active version is the
  build's (`Plugin-Version` of its manifest), not the release.
- **Phase A** (released plugin, fresh home): the Batch Control matrix strategy (script console), the Batch Control
  configuration saved on its page in a browser (both switches, approvers, non-default numbers, admin self-approval off),
  six jobs created and configured over REST plus one whose CREATE record is written with the plugin clock in last month
  (two month buckets), `h3-cron` (every minute) activated by an approved ACTIVATE request and running on its timer,
  `h3-held` (every minute) with only a pending ACTIVATE request, run requests EXECUTED, REJECTED, CANCELLED, PENDING and
  APPROVED-with-its-run-in-the-queue (executors 0), an approved CONFIGURE window on `h3-target` and a pending DELETE
  window request on `h3-other`, an incident (failing build) acknowledged. Then the snapshot: every entity loaded through
  the plugin's store (every getter of every request, window, grant, activation request and state, incident; the values
  files), each item page's status, the job pages' activation notices, the four History CSV exports, the configuration,
  the strategy class and entries, the active Batch Control monitors, the store's file names, queue and builds.
- **Phase C** checks: loading (`C-plugin-swapped`, `C-log-clean`: no XStream or class-loading error and no Batch Control
  WARNING/SEVERE line in the new boot's log, `C-old-data-monitor`, `C-monitors`); identical state (`C-strategy`,
  `C-config`, `C-entities-<kind>` for each entity kind with no entity missing, `C-approved-expiry-rebased`: the one value
  a restart legitimately moves, SPEC 7, later never earlier, `C-no-reseeding`, `C-pages`, `C-activation-notices`,
  `C-csv-<kind>`, `C-store-files`, `C-queue-restored`, `C-history-listings` with last month's record); still working
  (`C-queued-approved-runs-once`, `C-timer-fires-after-upgrade`: a timer build of `h3-cron` whose queue item was not
  restored from phase A, SPEC 6a, `C-held-timer-still-refused`, `C-pending-approved-runs`, `C-window-confers`: the
  requester changes `h3-target`'s config.xml (200, the CONFIGURE record names the window) and not `h3-other`'s (403),
  `C-pending-window-approved`, `C-pending-activation-approved`, `C-new-request`, `C-incident-resolved`,
  `C-log-clean-at-end`). Every wait is a bounded poll.
- **Proof hook.** `BC_H3_TAMPER='<sh>'` runs a shell snippet on the volume between the phases (throwaway container,
  working directory JENKINS_HOME, the phase A ids as variables `PENDING`, `APPROVED`, `GRANT`, `ACT_PENDING`, ...), to
  show that the checks go red; never set in CI. For example `rm batch-control/grants/$GRANT.xml` fails
  `C-entities-grants`, `C-store-files` and `C-window-confers`.

Alone, without a shard: `BC_RELEASED_HPI=... venv/bin/python e2e/h3/upgrade.py` (needs `e2e/.env` and
`target/batch-control.hpi`; about 2 to 2.5 minutes locally). In a shard: `BC_UNITS=h3-upgrade PY=$PWD/venv/bin/python
e2e/ci/run.sh 4/10`. Not covered: an upgrade between two different code bases (on 2026-10-31 the release and `main` had
the same `src/main`, so today the unit guards the next change), Pipeline jobs, folders, file and secret parameters
(`r19/restart.py` covers those across a restart), role-strategy, a JCasC-configured Batch Control, retention.

## Deploy Plugin driver (`h3/deploy.py`, #31)

CI unit `h3-deploy` (group "admin and role strategy", not `last`, weight 0.8 in `ci/shard.py`; the check of the retired
`legacy/` B/b21.mjs #1b, README "Installation"). A controller of its own next to the shard's: the image of
`docker-compose.yml` started with `--entrypoint java ... -jar /usr/share/jenkins/jenkins.war` and an empty JENKINS_HOME,
so none of the baked plugins of `plugins.txt` is copied in: core 2.568.3 without any plugin, without security and
without the setup wizard. The driver reads the plugin list and `/batch-control/` (404), presses Check now
(`pluginManager/checkUpdatesServer`, retried), uploads `target/batch-control.hpi` the way Advanced settings -> Deploy
Plugin posts it (`pluginManager/uploadPlugin`, file field `name`, empty `pluginUrl`), reads the update center's
installation jobs until none is pending, restarts (`safeRestart`) and reads the plugin list, `failedPlugins` and
`/batch-control/` again. Judged by `ci/h1_rules.py` `deploy`: `deploy-clean-before` (neither Batch Control nor
cloudbees-folder, ionicons-api, caffeine-api installed before), `deploy-installed` (Batch Control at the build's
`Plugin-Version`, enabled and active, the three required plugins active, no failed installation job or plugin,
`/batch-control/` 200), `deploy-measured`. Rows in `h3/out/deploy.json`, the controller log in
`h3/out/deploy-jenkins.log`. 27 to 40 s locally (boot 2 s, Check now 4 s, the upload with four plugins 8 to 20 s, the
restart 12 s). The container is removed at the end (`BC_KEEP=1` keeps it; `ci/run.sh` removes one a killed step left).
Proof hook `BC_H3_DEPLOY_HPI=<file>`: another `.hpi`, e.g. one whose manifest requires `caffeine-api:99.0` fails
`deploy-installed` ("Plugin is missing: caffeine-api (99.0)"); never set in CI. Alone: `venv/bin/python e2e/h3/deploy.py`
(needs Docker, the image and `target/batch-control.hpi`).

## e2e-21 driver (`r21/`): Reject button colour

CI unit `r21-reject-color` (weight 0.3, the lightest and listed last, so adding it left every other unit in its shard).
`r21/lib.py` loads `r16/lib.py` (screenshots in `screenshots/run-21/`, rows in `r21/out/`). `arrange.py` (idempotent)
creates the job `r21-reject` and asserts both switches on, an enabled `batch-daily`, `requester` may request and
`approver-1` may approve. `reject_color.py [RGA]`: the requester files over REST a pending run request (`batch-daily`),
permission window request and activation request (`r21-reject`), each naming `approver-1`. `approver-1` opens each detail
page in its own context, and the browser's computed styles are compared: the Reject button's `color` must equal that of
a probe inserted next to it with `style="color: var(--destructive-color)"` (the theme's red, not a hard-coded RGB). The
guards are: the probe differs from the surrounding text, the Reject button exists (missing is a FAIL) and the Approve
button exists and is not the probe colour. One screenshot per page (`R21-<R|G|A>-buttons.png`); the requester then cancels
the three requests. Light theme only.

Section `D` (#31, the check of the retired `r6/s5c.py`; the CI step runs `reject_color.py RGAD`): the requester opens
the three pending requests and measures "Cancel Request"; admin opens the grants list and the detail page of a window
the requester holds (CONFIGURE on `r21-reject`, approved over REST for D and revoked in the clean-up) and measures
"Revoke". Each control (core's `l:confirmationLink`, found by its `data-url`) is compared with the same probe, then
clicked: core's confirmation dialog must open, its OK button must be red (its computed colour, background or `::before`
background, where core paints a button's background, equal to a probe inside the dialog, also compared after a canvas
normalisation so `oklch(...)` and `rgb(...)` match: core's destructive dialog type) and its Cancel button not, and Cancel
must close it and change nothing (the request still pending, the window still conferring Configure). Since #31 (the
check of the retired `r6/s5a.py` #5) admin also opens `/manage/batch-control-configuration/`, presses the Advanced
button of the form item that holds "Revert to the plain strategy" (D1 #18.7 keeps the entry behind it) and measures
that entry the same way; Cancel must leave a Batch Control strategy installed (OK is pressed only by
`r27/titles_revert.py`). The rows are judged by `ci/h1_rules.py`
(driver `destructive`): `destructive-button`, `destructive-dialog`, and `destructive-measured` (each of the six
controls of `DESTRUCTIVE_CONTROLS` needs a row whose probe resolves). Screenshots `R21-D-<where>-control.png` and
`-dialog.png`. Alone: `BC_UNITS=r21-reject-color PY=$PWD/venv/bin/python e2e/ci/run.sh 1/10` (about 6 minutes, most of
it the shared setup).

## e2e-30 driver (`r30/`): coverage gaps

Written on 2026-12-17 from a coverage-gap audit of `main` a05f81ef (`docs/reports/e2e-21.md`): the plugin methods the
JaCoCo record of the whole CI suite showed no scenario executing were sorted into reachable by a user (each got a check
here), not reachable (the report names why and whether `src/test` covers it) and dead code. `r30/lib.py` loads
`r29/lib.py` with screenshots in `screenshots/run-30/` and rows in `r30/out/`, and adds readers of the store inside the
container (`records`, `container_file`, `container_ls`, through `docker cp`), the controller log since a moment
(`log_since`), the plugin's clock (`at_clock` fixes `BatchClock` for one function and always resets it) and the coverage
dump before a kill (`jacoco_dump`). Every check names its SPEC or decision row and has a guard; each driver arranges its
own `r30-*` items and accounts in section A and puts back what it changes globally.

| Driver | Unit (group `recovery and gap checks`) | What it proves | Real waits |
|---|---|---|---|
| `retention.py` | `r30-retention` | SPEC 12, 4, D-58a (5): retentionMonths 1 saved on the page; the daily work (run through the script console) deletes exactly the month M-2 (runs, changes, incident index and XML, diff patches) and the closed requests, ended windows and closed activation requests last active before M-1, keeps M-1, the current month and a window whose item is changed under it; exact RETENTION records; screens and summaries of both months; a second pass deletes nothing; after the review the window goes; the next run request runs | none: the history of M-2 and M-1 is made by the ordinary flows with the plugin clock fixed in that month |
| `guard.py` | `r30-guard` | D-58, D-58a (2) (3), D-48, T-GAP-320: a widening of a guarded item's authorization by a Configure holder over HTTP (403, undone, GRANT_VIOLATION) or by a Pipeline `properties` step (undone, notice in the build log) is undone; a widening of a property the item already has is narrowed back to it; the administrator's save stands; the changed items follow a move out of the folder, a save of the folder, its rename on the rename page and a move below it | none |
| `moves.py` | `r30-moves` | D-59, D-59a, D-40, D-40a, SPEC 9: a move on DELETE + name-restricted CREATE windows is allowed only for an admitted name (refusal names the window and the restriction, recorded) and starts over; CLI `create-job` and `copy-job` under a restricted CREATE window; a backtracking restriction is cut off at 50 ms and refuses (logged) | none |
| `surfaces.py` | `r30-surfaces` | SPEC 4 (405 for PUT, DELETE, PATCH on every record page, nothing changed), D-66 (the old grants prefill link), security-10 S-02 (a run with 20 parameters on History and in the CSV), D-43 (two long Hangul job names sharing the stored prefix keep their own history), SPEC 5/6 (a Pipeline `properties` step sets job approvers and allowed upstream jobs; section J is red on `main`, see the report), D-47/D-51 (a person's naginator Retry refused and recorded) | none |
| `role_form.py` | `r30-role-form` | SPEC 2, D-35a, T-GAP-260: "Batch Control: Role-Based Strategy" chosen and saved on Configure Global Security installs the variant with an admin role for the saver; a second save keeps every role and assignment; the strategy before is put back | none |
| `restart.py` | `r30-restart` (`last`, first step) | D-51a, S-22-03: 23 refused Retry attempts by one person give 20 records, one summary and, at a graceful shutdown, one closing count of the last two; D-58c, S-31-03: a run replayed under a window is listed under the job's new name after a rename and after the restart (together with a replay made after the restart before any page read the index), and stays refused to the requester | a graceful restart |
| `crash.py` | `r30-restart` (`last`, second step) | SPEC 4, 7 (#200, #202): SIGKILL within a second of an approval, before core saved `queue.xml`: the recovery queues the approved run once, its timeout counted from the recovery, and it runs once; a request whose queue item was cancelled is not resubmitted and expires (D-72b (7)); a kill around a build's start never runs it twice | 75 s of downtime per kill, three boots |

`crash.py` dumps the coverage through the script console before each kill (a killed JVM writes no exec file) and
retries the held case with a new job, at most three times, when core happened to save `queue.xml` before the kill.
`restart.py` adds the account `r30-rb` through the script console again after the restart (JCasC re-applies the
strategy at the start). `role_form.py` keeps the strategy before as XML in a system property and installs it again in
its cleanup, also after a failure. Alone, on a fresh stack: `BC_UNITS=r30-retention,r30-guard,r30-moves,r30-surfaces,
r30-role-form,r30-restart PY=$PWD/venv/bin/python e2e/ci/run.sh 9/10` (without spaces after the commas).

## e2e-29 driver (`r29/`): core-flow gaps

Written on 2026-11-26 from a coverage inventory of the CI suite against SPEC 5-8 and 6a (time-limited permission
windows T1-T10, run approval R1-R12, three more X1-X3): only the rows CI asserted in part or not at all got a check.
`r29/lib.py` loads `r24/lib.py` with screenshots in `screenshots/run-29/` and rows in `r29/out/`. Every check names its
inventory row (`[T2]`, `[R5]`) and has a guard. Each driver arranges its own items and accounts in its section A and
puts back the global settings it changes (lead time, approver list, admin self-approval, node label, switches).

| Driver | Unit (group `core windows and runs`) | Rows | Real waits |
|---|---|---|---|
| `windows.py` | `r29-windows` | T1 boundary (continuous checks across `expiresAt`), T2, T3 + X3 + R9 (a CREATE window's job: lock, timer never runs while not activated), T4 (revocation by the very next check, recorded), T6 (GRANT_EXPIRING not early, exactly once), T8 (self-approval rules of window requests; an administrator's self-approval recorded, #182), T10 (durations), #184 (an approval whose window file cannot be written leaves its request pending) | four one-minute windows together, the T6 timeline in a background thread (REST only), two cron ticks |
| `runs.py` | `r29-runs` | T7 (a running build survives switch toggles, a configuration save and a window's expiry), R4, X1 (approver with Discover or nothing), R5 (approve/approve and approve/cancel races, three rounds each), R12 + X2 (deleting a job with a queued approved run; the re-created job is not activated), R11 (an approved run held in the queue past the timeout runs once) | a 120 s build, the queue hold of 130 s, one pass after the build |
| `restart.py` | `r29-restart` (`last`) | T5: a window that expired while Jenkins was stopped is refused at the first check after the start; a running window still confers | the window's rest (about a minute) plus a boot |
| `faketime.py` | none: local only | T9, R7: pending run, window and activation requests expire after `pendingTimeoutHours` (1) on the real clock path | about four minutes plus a boot |

Section Y of `windows.py` (an administrator's self-approval of a window request stores `selfApproved=true` and its
request page shows the row "Self-approved" "Yes", SPEC 2; guard: a request approver-1 decides has neither) was red on
main until the fix of #182, which made it part of the unit `r29-windows`: the unit runs `windows.py` without arguments,
every section in the driver's order. `windows.py Y` runs it alone (section A first).
Section F (#184: an approval whose window cannot be written is all or nothing) makes `batch-control/grants/` and its
files unwritable around one approval at a time, as `r23/record_writes.py` does with `changes/`: `docker exec -u root`
chmod 555 on the directories and 444 on the files, proved by a new file and an append refused to user `jenkins`, the
exact modes put back after the approval (and in the cleanup). approver-1's REST approve of `w29`'s window request and
the administrator's Approve of its own (as Y) are then refused, and each request is still PENDING as stored before, with
no decider, comment, `selfApproved` or window, `w29` is refused the job's configure page and gets no APPROVED mail. The
guard approves both again once the directory is writable: APPROVED with the new comment, the window open (`w29`'s
configure page 200), one APPROVED mail, "Self-approved" "Yes". F was red on main until the fix of #184 (the request
stored APPROVED with no window and no longer approvable) and runs last, after Z has joined the T6 thread, which
approves windows and writes their files. `windows.py F` runs it alone (section A first).
`windows.py` adds the accounts `w29` (RequestGrant only) and `r29-dual` (Request, RequestGrant, Approve; on the approver
list only during its run) through the script console, so it must run before anything that restarts Jenkins in the
same shard. `runs.py` puts the label `r29-nowhere` on the built-in node for one section and takes it off again.
Alone, on a fresh stack: `BC_UNITS=r29-windows,r29-runs,r29-restart PY=$PWD/venv/bin/python e2e/ci/run.sh 8/10`.

`faketime.py` needs a controller whose clock it can move, so it is not a CI unit. `r29/faketime.sh` builds the e2e
image and its libfaketime variant (`faketime/Dockerfile`), starts a fresh stack with JCasC only (no CI setup, so
`pendingTimeoutHours` stays 1) as compose project `bc-r29-ft` on ports 18090/18035 (`BC_PORT`, `BC_MAIL_PORT`), runs
the driver and removes the stack and its volume (`BC_KEEP=1` keeps it):
`PY=$PWD/venv/bin/python e2e/r29/faketime.sh`. libfaketime reads the offset from `r29/out/faketime/rc`, re-read at most
once a second (`FAKETIME_CACHE_DURATION=1`); the driver writes `+3900` into it, so the controller's wall clock jumps 65
minutes while the monotonic clock (Jenkins' timers) stays real. Nothing in JENKINS_HOME is edited.

## e2e-32 driver (`r32/`): record export (D-89)

Written on 2026-12-21 for D-89 (SPEC 14, the nine "(D-89)" criteria; `docs/DESIGN-RECORD-EXPORT.md` sections 4 to 12;
report `docs/reports/e2e-24.md`), for what the JenkinsRule rows T-14-01..63 cannot show: a real PostgreSQL with TLS, a
real https receiver, real container stops, a SIGKILL and a person in the browser. Extended the same day for #220
(design 11a, sections P to W, the e2e-only rows T-14-125..128): real MySQL and MariaDB servers, which the JUnit rows
T-14-97..124 replace with an embedded MariaDB. `r32/export.py` loads `r30/lib.py`
through `r32/lib.py`, with screenshots in `screenshots/run-32/` and rows in `r32/out/export.jsonl`. It needs the stack
of `compose.export.yml` (table "Other profiles" above); `ci/run.sh` starts it for the `record export` group by itself.

Every verdict reads two sides. One is the database (`docker exec <container>-export-db psql -U postgres`, over the
local socket, reading only, so no connection of the driver counts as Jenkins') or the receiver's log
(`/_ctl/log`). The other is Jenkins' own files: every complete line of `runs/`, `changes/` and `export/outbox/` with
the event id that design section 6 gives it (`<stream>/<month>/<offset>-<sha256 of the line>[:8]`), and every entity
of the store, or the page as a person sees it. A target's rows are compared with the lines its start point puts in
scope: each line's event id once in `bc_event`, no row without a line, no stream position twice, every run and change
id in `bc_run` / `bc_change`, a `bc_run` row under each run line's event id (the table is keyed by event since e2e-24
F-2), and each entity's current row with the store's status (`compare` in `r32/lib.py`).

What is arranged through the script console or `psql` is said where it happens: the roles and schemas (as a DBA
would), the credentials (scope System, as USER-GUIDE step 2 says; one of scope Global for the warning), the jobs, the records of two earlier months (the plugin clock fixed in that month, as
`r30/retention.py` does), targets the browser does not add (`setExportTargets`, as a script or JCasC would), the
retention period and the retention work started at once.

| Section | What it checks |
|---|---|
| A | the "Record export" entry (Incidents and retention, after Retention period: the first D-89 check, red on `main`); no target: no export directory, no connection; Add target offers exactly Database (PostgreSQL), Database (MySQL / MariaDB) and Webhook, in that order (#220: the image has the MariaDB API plugin); the new block's defaults and its retained months; the Credentials field warns about a credential of scope Global and not about one of scope System (security-42); Test connection (verify-full, "Tables: none yet", nothing written); Save: the 13 tables of the shipped DDL at version 1, one CONFIG_CHANGE naming the target and its start point, no password or JDBC URL in the record, the page or the log, and no host, database or credential id in the record (design 8: "field names only"); every record in `bc_main` once; `bc_source`; the connections used TLS |
| B | requester, approver-1 in the browser: `bc_run_request`, `bc_request_transition` (PENDING by the requester, PENDING->APPROVED by approver-1, ->EXECUTED), `bc_run` joined by `run_request_id`, "who approved run X" in SQL; a rejection; a window approved and revoked (`bc_grant`); a job deleted and created again: both runs `#1` in `bc_event` and in `bc_run`, each under its own event id (`bc_run` keyed by `(instance_id, event_id)`) |
| C | a CONFIGURE with a password parameter default: `has_diff` true, `diff` NULL without the option; the masked diff and the console tails in a second schema with it; the whole database dump holds no password value, no encrypted secret and no database password |
| D | `docker stop` of PostgreSQL: a save and a run request as fast as with it up, a decision runs, "Not delivered" with a fixed failure kind after three batches and "Failing for <length>" (not stopped), the behind monitor's line; `docker start`, Retry now in the browser: caught up at once, every record exactly once |
| F | three targets added in one save (Everything retained, From M, From now): exactly the records and entities each must have; the radios gone after Save, the sentence names the start point |
| G | Test connection with the tables' owner (a warning naming DELETE and TRUNCATE on every table and UPDATE on `bc_event` and the history tables, security-42), a role without UPDATE (each of the seven current tables named) and one without CREATE on an empty schema; the latter saved: "Not delivered" (SQL state 42501), nothing lost, caught up after the DBA's GRANT; on tables made from the shipped DDL: `bc_writer` with exactly design section 11's rights (USAGE; SELECT on every table; INSERT on every table but `bc_schema_version`; UPDATE on the current tables): Test connection says it may write and it delivers exactly once (e2e-24 F-4, F-5); `bc_nover` (no SELECT on `bc_schema_version`): Test connection names it; `bc_nosel` (no SELECT on `bc_event`): Test connection names it, saved "Not delivered" (42501), after the DBA's GRANT Test connection says it may write and Retry now catches up exactly once |
| H | verify-full to `export-db-alias` (not in the certificate): SQL state 08006; verify-ca and require connect and deliver over TLS; `bc_clear`, whom `r32/pg_hba.conf` asks for a clear-text password: SQL state 08004 and no authorised connection (security-42); `disable` to a non-loopback host refused on Save with the reason shown, nothing stored |
| I | a target with its own role (`bc_i`, so the server log tells its connections apart), `bc_schema_version` 2: the target stops naming both versions and says it is stopped until Retry now, a save or a restart; the behind monitor lists it before three failures; nothing written; no connection of `bc_i` for 30 s (server log, `pg_stat_activity`); Retry now in the browser makes exactly one connection and the target is stopped again; back to 1: delivers exactly once |
| J | the webhook's credential checks warn about scope Global and accept scope System; a webhook target: refusals (no signing secret, `http` to a non-loopback host; names with a space, a leading `.`, a Windows device name, another target's name in other case); 401 with a wrong secret at the receiver, sent again, "Not delivered"; the body of design section 6 signed (checked by the receiver and by the driver); 503 then 204 after the 2 s backoff; 429 with `Retry-After: 7` honoured; Send test batch: `HTTP 204`, `export-test`, `"events": []`; no URL or secret on the page or in the log |
| L | the Resend dialog on a database target from M-1: one CONFIG_CHANGE "resend from M-1", no row rewritten or duplicated; `exportResend` over REST to the webhook: its M-1 events arrive; 400 and 404 refusals |
| N | `manager` (BatchControl/Manage): the read-only table (a PostgreSQL target's kind reads "Database (PostgreSQL)" since 3a2e9728), no input, no credential id or secret in the HTML; `exportRetry`, `exportResend`, `testConnection`, `sendTestBatch` answer 403 and change nothing; GET 405 and no crumb 403 for the administrator |
| M | a paused target that misses new M-2 records holds M-2 at retention 1: only M-2 is named held, and only once retention is 1 month (a month is named held only when it is older than the retention period, SG-D89-11); the block's "Holding retention for M-2.", and the line under Retention period and the monitor's item say the same sentence ("Retention is keeping M-2 for record export target m-held, which has not received it yet."); the retention work keeps M-2; removing it (the dialog names M-2 and says the tables stay) releases the hold at the next run, and the database keeps its M-2 rows |
| K | (graceful restart) a target's cursor file deleted and its role unable to log in while Jenkins is down, and a JCasC file (`/var/jenkins_export_casc/export.yaml`) adding `casc-db` From M: the position-lost monitor names the target and the oldest retained month, no CONFIG_CHANGE; read with the plugin clock fixed in M+1 at 1 month's retention (no retention work runs), every stored month before M is held for that target only; `casc-db` delivers without a UI save; every other target kept its start point; the role back: caught up without a duplicate |
| E | (SIGKILL) a burst of run requests while the targets deliver, `docker kill -s KILL`, `docker start`: every target caught up, every record exactly once, every accepted request in the database, `casc-db`'s start point not applied again |
| U | U+0000 in a build parameter: the stored run record keeps it (stored as before D-89, SG-D89-04); every database target delivers the run with U+FFFD in its place in `bc_run` and `bc_event`, under the event id of the line as stored (last: before security-42 it stops every database target) |
| P | (#220, design 11a) MySQL 8.4 and MariaDB 11.4, arranged as a DBA would (root over each server's local socket): on MySQL the tables of `bc_my84` made by the owner's run of the shipped `ops/sql/mysql/V1__tables.sql` (as the plugin in the controller carries it, `${collation}` = `utf8mb4_0900_bin`) and `bc_writer` (`caching_sha2_password`) with exactly design 11's rights; on MariaDB `bc_owner` with all rights on the empty `bc_mdb`. In the browser: the new block (title, "New target...", port 3306, verify-full, a Database field and no Schema field); Test connection for each ("Tables: version 1; this account may insert and update them, and may not delete or change past rows." / "Tables: none yet; this account may create them in database bc_mdb."), writing nothing; `my84`, `mdb114` and the PostgreSQL comparison target `pg-cmp` saved at once (Everything retained): one CONFIG_CHANGE naming the three and their start point and no setting value, "Delivering", no password or JDBC URL in the page or the log, 13 tables at version 1 on both servers, every login over TLS (the servers' general logs) |
| Q | an approval flow, a rejection and a configuration change: on both servers `bc_run_request`, the transitions with their actors, "who approved run X" in SQL, the rejection and `bc_change`; every table holds the same rows as `pg-cmp` (every column, times to the microsecond, JSON by value; left out: when a row was written, a snapshot's read time); every text column in `utf8mb4_0900_bin` (MySQL, T-14-125) or `utf8mb4_nopad_bin` (MariaDB); on MySQL a value differing only by case or by a trailing space is another value |
| R | `docker stop` of MySQL: a save, a run request and an approval; the block says "Not delivered ... Last failure: <fixed text> ..."; `docker start`, Retry now in the browser: caught up (the restarted server's empty `caching_sha2_password` cache makes it the full authentication, over verify-full), every record exactly once (`my_compare`), the same rows as `pg-cmp` |
| Y | (after e2e-24 "Not covered") with `my84`, `mdb114` and `pg-cmp`: `docker stop` of MariaDB (mdb114 "Not delivered" with a fixed text and not stopped; a run request filed, approved and run meanwhile reaches my84 and pg-cmp); `docker start`, Retry now: caught up with that request, the same rows as pg-cmp. A SIGKILL of Jenkins under a burst of run requests, with the JCasC file rewritten from the current targets first (so the boot applies `my84` and `mdb114` through the `mysql` symbol: the same settings and cursors, no CONFIG_CHANGE): all three caught up, every accepted request in both databases, exactly once, the same rows as pg-cmp. Resend from M-1 on all three: one CONFIG_CHANGE each; each server's general log shows an INSERT into `bc_event` for every M-1 and M line sent before (the history writes answered with 1062, "already there"); no event row rewritten (`written_at` kept) or added twice; the same rows as pg-cmp |
| T | (T-14-127, T-14-128, after e2e-24 F-10 and design 11a as amended in fbb5e46d) MySQL 8.4 with its default `authentication_policy` `*,,`: `caching_sha2_password` with require in the browser (the TLS mode field warns that MySQL needs verify-full; Test connection refused, naming `caching_sha2_password` and why); saved, it and the targets of `caching_sha2_password` with verify-ca and of `mysql_native_password` with require and verify-ca are "Not delivered" with that fixed text, make no table and no login (general log; a login counts when its thread then ran a statement: MariaDB logs every login it tries); Test connection of both accounts with verify-ca and require refused, with verify-full connected. Delivering: `mysql_native_password` with verify-full, the loopback twin (127.0.0.1 through `r32/Forward.java` in the Jenkins container, `caching_sha2_password`, require), MariaDB `ed25519` with require (Test connection in all three modes); MariaDB's `mysql_native_password` account connects with verify-ca and require. The PAM account (`r32/mariadb-pam`, whose `pam-log.sh` writes down every password a client sends; the server asks through `dialog`) in all three modes and MySQL's `sha256_password` are refused naming the method, a saved PAM target is "Not delivered" the same way, and the PAM server never receives the password (the server's own client's does appear: the probe works); verify-full to `export-mysql-alias` (not in the certificate): the fixed TLS text in Test connection and on the saved target |
| V | (T-14-126) another session holds `bc_event` (`LOCK TABLES ... WRITE`) for 45 s on both servers: each batch fails 30 to 42 s after the change (the session's 30 s limit, not the 60 s socket timeout or the server's default of a year), with a fixed text, is sent again once the lock is gone, and the change is in each database once |
| X | `manager`: the read-only table names "Database (MySQL / MariaDB)" for `my84` and `mdb114` and "Database (PostgreSQL)" for `pg-cmp`; no host, database, schema, credential id or password in the HTML |
| W | the short pass: MySQL 9.7 (`caching_sha2_password`, verify-full), MariaDB 10.11 (`mysql_native_password`, verify-full) and MariaDB 11.8 (`parsec`, require), started by the driver on the stack's network (`docker run`, data on tmpfs, the stack's certificates, label `bc-r32-smoke=1`): Test connection in the two other modes (MySQL 9.7 refused with verify-ca and require, naming `caching_sha2_password`; the MariaDB accounts connect); each target creates the 13 tables at version 1 in the flavour's collation and delivers a new run of `r32-cfg`; the containers are removed (also by the cleanup and by `ci/run.sh`) |
| Z | cleanup (always): W's containers first, retention 24, the plugin clock reset, pending r32 requests cancelled, open r32 windows revoked, the JCasC file, the targets and the r32 credentials removed, the forwarder stopped |

`export.py DL` runs the named sections (A first and the cleanup last are always added); the default order is
A B C D F G H I J L N M K E U P Q R T V X W (the restart and the kill near the end; U last of the PostgreSQL and webhook
part; the MySQL / MariaDB sections after it, P first: each later one needs P's targets). `export.py PQRTVXW` runs the
MySQL / MariaDB part alone (with A); under `ci/run.sh`, `BC_R32_SECTIONS=PQRTVXW` does the same on a fresh stack (it stands for the argument). With a build before D-89 (`main`), A's
first check fails, A stops and every other section is skipped at once with one FAIL line each. `BC_R32_DOC_IMAGES=1` (local, with
Pillow) also writes the `docs/images/record-export-*.png` images of the user guide. Alone, on a fresh stack:
`BC_UNITS=r32-export PY=$PWD/venv/bin/python e2e/ci/run.sh 11/11`. Again on a stack that run kept (`BC_KEEP=1`):
`BC_BASE=http://localhost:18080/jenkins BC_MAIL_PORT=18025 BC_CONTAINER=bc-cov-11 venv/bin/python e2e/r32/export.py`;
a rerun first removes the targets of the earlier run, so its A says "no export directory" is false there (the
directory stays from the first run).

`r32/guide.py` (#220, e2e-24 "USER-GUIDE MySQL steps, run as written") runs the setup of `docs/USER-GUIDE.md` "MySQL
and MariaDB targets" as an administrator copies it: it reads the section's code blocks and quoted answers at run time
(so the guide as it is now is what runs), substitutes only the guide's placeholders (host, `root` -> an administrator
`dba@'%'`, `203.0.113.10` -> the controller's address, `change-me`, `audit-db-ca.crt` -> the stack's CA), and runs
each server's lines with its own client (MySQL 8.4's `mysql`, MariaDB 11.4's `mariadb`, each in a container on the
stack's network) against `export-mysql` and `export-mariadb`: CREATE DATABASE, the bash block (unzip on the
controller, the guide's `sed` with GNU and the host's sed, the client lines with their TLS options, which must fail
with a wrong CA and with a host name outside the certificate), the script and its rerun, CREATE USER (MariaDB: ed25519
with INSTALL SONAME, also on a stock MariaDB 11.4 container), the 13 GRANTs and SHOW GRANTS; then in the browser the
targets with the guide's field values, Test connection against the answer table, the owner route's four steps, one
approved run into `bc_run`, and logger `org.mariadb.jdbc` at FINE and FINEST. It needs a stack without a database `audit` (fresh, or
after `down -v`), about 40 s: `BC_BASE=http://localhost:<port>/jenkins venv/bin/python e2e/r32/guide.py`. Rows in
`r32/out/guide.jsonl`, shots `screenshots/run-32/R32G-*.png`; it removes its client and stock containers, the targets
and the `r32g-` credentials, not the databases.

## e2e-31 driver (`r31/`): chat and webhook channels (D-88)

Written on 2026-12-18 for D-88 (issue #207, SPEC 13 criteria "(D-88)"), from what the JenkinsRule rows T-13-24..100
cannot show: a person driving the credentials UI and the channel list, the read-only view, the three roles' flow in a
browser, and what a receiver on another host gets from a real controller. `r31/channels.py` loads `r29/lib.py` with
screenshots in `screenshots/run-31/` and rows in `r31/out/r31.jsonl`; each check names the task item it covers (`[1]`
setup, `[2]` read-only, `[3]` flow, `[4]` injection, `[5]` failures, `[6]` no channel, `[JCasC]`).

The mock receiver (`r31/Receiver.java`) is a plain HTTP/1.1 server run by the e2e image's own JDK (`java
Receiver.java`), so no other image is pulled. The driver starts it as the container `<jenkins container>-r31-receiver`
on the Jenkins container's compose network under the alias `r31-receiver`, with its port published on a free
127.0.0.1 port for the control calls, and removes it at its end (`ci/run.sh` removes it too, before the network, when a
step was killed). It records every delivery (method, path, headers, the raw body) and every accepted TCP connection
with its remote address, and answers the status set per path prefix (200 by default; the Teams path 202, as Workflows
does; 500 on demand) with a body Jenkins must never show. A rule can also hold the answer (`hold`, in ms, until
`/_ctl/release`): the delivery is recorded and the connection stays open without an answer, a receiver that took the
request and does not answer (section K). Every webhook URL holds the marker `E2E31URL`, which no page, log line or
JENKINS_HOME file may contain.

| Section | What it checks |
|---|---|
| A | arrangement: the receiver, folders `r31-pay`, `r31-other`, `r31-flaky` with approval-required jobs, the account `r31-inj` (Request, no Build) |
| B | eight Secret text credentials created through Manage Jenkins > Credentials (seven System, one Global) |
| C | no channel configured: a request is created, mailed and cancelled, and the receiver sees no connection from the Jenkins container (green on `main` too: D-12) |
| D | six channels of the four types added on the Batch Control page; Escape closes the "Add channel" menu and leaves the focus on its button (T-E2E-90); the credential list names `<id> (<description>)`; the Global-scope warning; a credential added with the field's **Add** button and the dialog's default scope is offered, not selected, and warns at once, every fill and check call a POST (T-E2E-92); the event boxes carry the channel titles; Send test message per type (`HTTP 200`, Teams `HTTP 202` "accepted by Teams"); the generic sample signed; no `<events>` stored for a default subscription; a duplicate name marked under both Name fields while typed, refused (400) naming both positions, marked again on the re-shown page, cleared by deleting one (T-E2E-89); every field kept after a reload; Manage Jenkins > System shows the list and its unchanged save keeps it |
| E | `manager` (BatchControl/Manage): the read-only table with the channel titles, no inputs, names, ids and folders on one line at 1280 px and the table scrolling in its own box at 760 px (T-E2E-91); their save and a crafted POST of a changed list (Playwright rewrites the form's `json`) keep `<notificationChannels>` byte for byte; so does the administrator's partial `configSubmit` from `curl` (only `retentionMonths`) |
| F | requester, approver-1, approver-2 in the browser: create, approve, reject, cancel, and a re-route over REST (`changeApprover`); folder routing; one delivery per subscribed event; job, display names, decider or canceller, link, reason only where included; the channel titles ("New request awaiting a decision", "Request routed to new approvers") in each type's title place, none saying "your decision", while the e-mail keeps its own; the D-38a notice; the generic signature checked with the USER-GUIDE's own `is_authentic()` (read from `docs/USER-GUIDE.md`); the approved run executed |
| G | `r31-inj`'s full name and reason with `<!channel> @here <at>x</at> https://evil.example www.evil.example a@b.example` and U+202E, typed in the request form: Slack only `plain_text` and `rich_text` `text` elements (never the fallback), `unfurl_*` false; Teams `<` + U+2060; Google Chat HTML-escaped; U+2060 inside the addresses; no bidi control in the chat payloads; the raw values in the generic webhook |
| H | three deliveries answered 500 (three attempts each, 2 s and 10 s apart under one delivery id); the Manage Jenkins warning names the channel and `HTTP 500`, the page source has no URL, its time is in the plugin clock's zone with the same zone name as the request page; an unchanged save keeps the warning; the next success clears it; the container log has the WARNING lines and no URL |
| K | the receiver holds its answer on `r31-fail`'s path: one request gets exactly one attempt in 25 s (no retry after the 10 s request timeout) and the log says `timed out`; then three requests, the first held and two queued behind it, while the administrator re-points `r31-fail` to another credential under the same name and saves: neither URL receives the two queued ones, the log names each drop, and a later request reaches the new URL once |
| M | `r31-other-url` deleted on its credential page (More actions, Delete credential): `r31-other`'s list shows `r31-other-url (not found)` first and selected, with the "not found" warning; the credential is put back; then the administrator deletes every channel in the browser and saves: the page sends `notificationChannelsShown` without `notificationChannels`, and the list is empty |
| J | the USER-GUIDE's "Configuration as Code" block applied as written (the `${...}` values as system properties, through `ConfigurationAsCode.configureWith`, which merges it with the container's own `casc/jenkins.yaml`, as an operator's reload does): its credentials and channels, the other Batch Control settings as the merged files say, then a delivery to its unfiltered channels, signed with its secret. The re-applied container file resets the authorization strategy and the CI arrangement's `pendingTimeoutHours` 24, and the block replaces the system credentials: all three are put back after it |
| L | the container log and every JENKINS_HOME file (plugins, war, coverage data excluded) hold no URL marker and no signing secret (a negative check: green on `main` too) |
| Z | cleanup (always): channels emptied, credentials and retention put back, pending requests cancelled, receiver removed (`BC_R31_KEEP=1` keeps everything) |

Against `main` (no channel feature), A, B and C pass, and so do L, F's core-flow check (the approved run ran) and G's
premise; every D-88 check fails (2026-12-18: see `docs/reports/e2e-22.md`).

`channels.py DF` runs the named sections (A first and the cleanup last are always added); the default order is
A B C D E F G H K M J L. Sections D and later need B's credentials, and F to M need D's channels (K re-points
`r31-fail`, M deletes them all; J brings its own). `BC_R31_DOC_IMAGES=1` (local, with Pillow) also writes
`docs/images/chat-channel.png`, `chat-channels-read-only.png` and `chat-channel-warning.png` during D, E and H.
Alone, on a fresh stack: `BC_UNITS=r31-channels PY=$PWD/venv/bin/python e2e/ci/run.sh 10/10` (about 3 minutes after
the setup; against `main` about 13, because every delivery wait runs out). Again on a stack that run kept
(`BC_KEEP=1`): `BC_BASE=http://localhost:18080/jenkins BC_MAIL_PORT=18025 BC_CONTAINER=bc-cov-10 venv/bin/python
e2e/r31/channels.py` (without `BC_CONTAINER` on the plain `docker-compose.yml` stack, container `batch-control-e2e`).

Against `dabfb1ca`, the branch before the D-88 UX follow-up and the code-review fixes (2026-12-18, e2e-23), the new
checks fail where the old build does what they say it must not (PASS 71 / FAIL 34, about 7 minutes); the guards and
the D-88 checks of e2e-22 pass, apart from six in F that find a chat payload by the new event titles (see
`docs/reports/e2e-23.md`).

## e2e-16 driver (`r16/`)

Hosting review round 6 (D-71..D-74, 2026-10-05/06). `r16/lib.py` loads `r6/lib.py` (screenshots in
`screenshots/run-16/`, rows in `r16/out/<driver>.jsonl`); every assertion prints `PASS {...}` / `FAIL {...}` and a
driver exits non-zero on a FAIL, so `ci/shard.py` judges them directly. `arrange.py` (idempotent, run first by every r16
unit) creates the accounts `w16`, `w16b` (window holders: Item/Read and RequestGrant only) and `vh16` (Request and
ViewHistory, no Build), the folders and jobs (core `file`, `stashedFile`, `base64File` and password parameters; jobs
that fail once when armed), and ends with the fixture preconditions above. Drivers and sections:

- `items.py [JFMKLD]`: one-item windows (D-71): kind with icon and no scope selector, a job window reaches only the job,
  a folder window only the folder, CREATE directly in a regular folder only, CREATE/DELETE refused on a computed folder,
  legacy scope types not approvable, DELETE only on a job.
- `rename.py [UEGCA]`: no rename through any window (D-71c) by the Rename page and every URL form; allowed for an
  administrator and for standing Item/Configure.
- `follow.py [WOVMXCN]`: windows follow a rename by an administrator or by `configurer` (standing Item/Configure) and an administrator's move (job; folder with a nested job), a new item at
  the old name gets nothing (D-74 (3)); a folder deleted by the administrator: its items' DELETE records name the
  administrator, not SYSTEM, and the windows below it end (1864bdc); `configurer`'s Delete Folder is refused (D-71);
  refused moves recorded once per minute (D-73, waits 62 s); a CREATE window under core's pattern naming strategy
  (T-08-168, restored afterwards).
- `params.py [FDSEB413CRUXY]`: typed values through the Request Run page and the job-page dialog (core file, stashedFile,
  base64File, password); the values file `requests/run/<id>.values.xml` and its removal (D-74 (1)); 413 at both stages
  (declared length; a chunked body judged on its kept size); repeated name and U+0000 as 400 form errors; disposal of
  temporary files; the History, CSV and Dashboard surfaces.
- `rerun.py [PFSVI]`: incident rerun with a secret, a core file (direct) and a stashed file (validated fallback form,
  D-72a); the `fromRerun` reference validated (ViewHistory, same job, unknown and hostile values); incident actions need
  ViewHistory (SPEC 11).
- `d60.py [RNFB]`: a refused direct build leads to the prefilled Request Run form: a run parameter carried (T-06-103),
  from the new job page's parameters dialog too (G-M5); files and secrets never carried.
- `names.py`: the CREATE name restriction in the #107 optionalBlock.
- `durable.py`: a window's end survives a failed grant write (the grants directory made read-only) and a restart
  (`docker restart $BC_CONTAINER-jenkins`; 6325e85). JCasC re-applies the authorization strategy at boot and drops the
  arrangement's permissions, so the driver runs `arrange.py` again after the restart and checks a control window; in CI
  it is a `last` unit.

Against any running stack: `BC_BASE=http://localhost:<port>/jenkins BC_BROWSER_CHANNEL=chromium python r16/arrange.py`,
then the drivers (the setup of `ci/shard.py` must have run on that Jenkins for the seeded accounts and jobs).

## e2e-19 driver (`r19/`)

Gap audit (2026-10-08, docs/reports/e2e-19.md): SPEC acceptance lines that no CI step checked before. `r19/lib.py` loads
`r16/lib.py` (screenshots in `screenshots/run-19/`, rows in `r19/out/<driver>.jsonl`, the same PASS/FAIL/NOTE lines) and
adds the CLI (inside the Jenkins container), the mailpit sink (`BC_MAIL_PORT`), queue and change-record helpers.
`arrange.py` (idempotent, ends with its fixture check) creates the `r19-*` jobs (every one under run control, so each
starts with the D-31/D-34 lock and not activated), a username/password credential `r19-cred-id`, the lockable resource
`r19-res`, a multi-configuration project `r19-mx` and an organization folder `r19-org`. Accounts are JCasC's.

- `gate.py [BCPARXLM]` (unit `r19-gate`): the job page offers Request Run and the approval notice (link only for those who
  may request); REST `build`/`buildWithParameters`, the CLI `build`, the build token on core's endpoint and on
  build-token-root, a Pipeline Replay and the rebuild plugin's Rebuild are refused, nothing is queued, the refusals are
  recorded; an approved request runs exactly once with exactly its values, the build page names request, requester and
  approver, the request links the build; a consumed approval marker presented again is MARKER_REUSE_BLOCKED (Changes,
  `changes.csv`). Section L (#31, the check of the retired `r8/rebuild.py`; e2e-07 DEF-06): `nobc` (another user than
  X's requester, so its attempt on the same build is not merged into X's record, D-51) opens the new job page's "More
  actions" menu of `r19-gate`: it must list "Rebuild Last" with the rebuild URL of the last completed build (DEF-06: a
  null URL left the whole menu empty), the entry must open the rebuild form, and its submission must be refused (4xx,
  the approval message) with nothing queued and a TRIGGER_BLOCKED record naming `nobc` and the build. Judged by
  `ci/h1_rules.py` (driver `rebuild-menu`: `rebuild-menu-offered`, `rebuild-menu-refused`; a missing row fails).
- `plugins.py [NCLZHI]` (unit `r19-plugins`): naginator's retry of an approved run refused and recorded;
  customize-build-now keeps Request Run; lockable-resources and authorize-project ("Run as Specific User" admin; the
  project default authenticator is added and removed again) with an approved run; jobConfigHistory and the CLI
  `update-job` each give exactly one CONFIGURE record.
- `triggers.py [TU]` (unit `r19-triggers`, about 6 minutes: it waits for real cron ticks): blockTimer, the trigger-lock
  notice, one TRIGGER_BLOCKED record per hour, clearing blockTimer is not activation, ACTIVATE and HOLD approved in the
  browser; parameterized-trigger upstream with blockUpstream, the allow list and activation.
- `lifecycle.py [VDCSEXBF]` (unit `r19-lifecycle`): form validation, the decision rules (non-designated approver, empty
  rejection comment), approver change, cancel through the confirmation dialog, admin self-approval, approved-run expiry
  (a queued approved run is not expired by design; the job is disabled to cancel its queue item), the disabled-job
  decision form, the missing-Build notice, `requests.csv` formula prefix and columns, and the mails of each step.
- `kinds.py [KMCRFT]` and `guard.py [XF]` (unit `r19-kinds`): kinds and windows of the matrix project and the
  organization folder, credentials and run parameters through an approved run, the rerun of a deleted build, the log tail
  masking; the self-grant guard's 403 (config.xml and matrix-auth's real form).
- `restart.py` (a step of the `last` unit `r16-durable`: restarts Jenkins): a pending and a queued approved request with
  a core file and a password survive a restart; the queued one runs exactly once with its own bytes and secret.
- `naming.py` (G-27, step `role-naming` of the `role` unit): applies `casc/profile-role-naming-window.yaml` and
  role-strategy's `RoleBasedProjectNamingStrategy`; a CREATE window (with and without a name restriction) does not get
  past the naming strategy, and the restriction still refuses and records; restores `profile-role.yaml` at its end.

## e2e-17 driver (`r17/`)

Security-39 fixes and D-75 (2026-10-06). `r17/lib.py` loads `r16/lib.py` (screenshots in `screenshots/run-17/`, rows in
`r17/out/<driver>.jsonl`, the same PASS/FAIL/NOTE lines). `arrange.py` (idempotent; `R17_RESET=1` first deletes what an
earlier run renamed or created; `R17_PERMS_ONLY=1` only puts the account's permissions back) creates the window holder
`w17` (Item/Read and RequestGrant only), the folder `r17` with its jobs, the folder `r17-vault` whose matrix blocks
inheritance (administrators only) and the top-level jobs the disk scenarios remove, and ends with its fixture check.

- `s39.py [PRDH]`: P, S-39-01: requester, approver-1 and admin get 404 (never 500) for `<id>.VALUES/`, `<id>.Values/`,
  `<id>.values/`, the id in upper case, `x.y/`, `<id>~1/` and `no-such-id.VALUES/` under `requests/`, and the same shapes
  under `grants/`, `activations/`, `incidents/` (a requester without ViewHistory gets the section's 403 for every incident
  URL alike); the request stays PENDING with its values file, nothing is logged. The rows record whether
  `<id>.VALUES.xml` resolves to the values file on the store's file system (the S-39-01 premise): false on the Linux
  volume, true with `compose.ci-fs.yml` on macOS. R: a window follows two renames by the administrator and the grant
  pages show the current name; new jobs at the earlier names give nothing; a case-only rename (allowed by core only after
  a restart, see C below) keeps the window. D: deleting a windowed job (its Delete page) and creating a new one at the name
  (New Item page; at the root under another letter case) gives the holder 403, the windows are listed under Ended as
  "Revoked (its item was deleted) by admin". H: D-75 (1), the followed name hidden from a holder and an approver who cannot
  read the item's new folder (its own CI step; red until the D-75 (1) fix).
- `disk.py [GFBUC]` (a `last` unit: reloads and restarts Jenkins): G, the documented gap path without any fault: two jobs
  removed on disk, Reload Configuration from Disk, then a job renamed onto one stale name (another letter case) and a new
  job at the other: 403 for both, the windows end with "it could not follow its item" and "its item was deleted". F, the
  same reason through a failed grant write (grants directory read-only during an administrator's rename, as in
  `r16/durable.py`), then a job renamed onto the old name gets nothing (S-39-02 probe F3) and the end is written by the
  periodic work. B, the startup end of a window whose job vanished before a restart (revoked by SYSTEM, "its item no longer
  exists"; a control window still confers). U, fail-closed restart re-end: every change log month file unreadable across a
  restart, every open window ends "its state could not be confirmed at startup" (S-39-03, D-75 (2)). C (own step): after a
  restart the folders plugin looks a folder's children up case-sensitively, so `r17/CTL` can be created next to `r17/ctl`;
  the window on `r17/ctl` must stay open (e2e-17 DEF-E17-01: it ends).

`compose.ci-fs.yml` puts `JENKINS_HOME/batch-control` on a host directory (`BC_CI_FS_DIR`, empty at the start), which on
macOS with Docker Desktop is case-insensitive, for the S-39-01 premise:
`BC_CI_FS_DIR=<empty dir> BC_COMPOSE_EXTRA=$PWD/e2e/compose.ci-fs.yml BC_UNITS=r17-s39 e2e/ci/run.sh 1/10`.

## e2e-15 driver (`r15/`)

Multibranch activation page after the DEF-08 fix (2026-10-04). `r15/lib.py` is `r14/lib.py` with screenshots in
`screenshots/run-15/` and logs in `r15/out/`. Fresh JENKINS_HOME under its own compose project:
`docker compose -p bc-e2e15 -f docker-compose.yml -f compose.prefix.yml up -d --build` (no extra plugins: the image
already has `workflow-multibranch` and `git`). `arrange.py` adds "Discover branches" to `team-mb` if missing (homes
seeded before the e2e-15 seed fix) and indexes it (`main`, `feature-1`). `check.py crawl` (requester and admin, new job
page on and off: every side-panel, app-bar, breadcrumb and main-panel control on the activation pages of `team-mb`, its
two branch jobs, `batch-pipeline` and `batch-daily`; approver-1 404), `check.py submit <flag> <page> <user>`, `menu.py`
(app-bar More actions on each job page vs its activation sub-page; disable `rebuild` first for `batch-daily`, see the
e2e-06 note), `side_dialog.py` and `folder_compare.py`. Stop with
`docker compose -p bc-e2e15 -f docker-compose.yml -f compose.prefix.yml down -v`.

## e2e-14 driver (`r14/`)

Final check of `main` after rounds 3 and 4 (2026-10-04). `r14/lib.py` is `r12/lib.py` with screenshots in
`screenshots/run-14/` and logs in `r14/out/`; the r12 scripts were copied here and have since been extended (H1
judging, M4), so the r14 versions are the current ones.
Fresh JENKINS_HOME under its own compose project:
`docker compose -p bc-e2e14 -f docker-compose.yml -f compose.prefix.yml up -d --build`, then the r12 arrangement plus
`arrange_fast.py` (removes the new-job lock from `fast`, which the script console creates while run control is on)
before `seed_fast.py`. New scripts: `def07.py <new|classic> [role ...]` (e2e-12 DEF-07 recheck: filter URLs, pager and
export links keep the filter), `round3.py [ABCDEFGHI]` (the e2e-11 round-3 checks with assertions). `role/` holds the e2e-13 role-strategy drivers with `BC_BASE` defaulting to the `/jenkins` prefix;
`grant_overlay.py` now opens the grants page dialog (D-66). Run `role/` last: `setup.py` replaces the matrix profile.
Stop with `docker compose -p bc-e2e14 down -v`.

## e2e-13 driver (`r13/`)

role-strategy 927 forwarding check (D-35g, 2026-10-04). The `r13/` scripts were removed in stage one of #31 (see
"Removed drivers"): `r14/role/` holds their successors, run by CI under the `/jenkins` prefix (`setup.py` applies
`casc/profile-role.yaml`; then `manage_roles.py`, `assign_roles.py`, `grant_overlay.py`, `endpoints.py`).
`manage_roles.py` adds e2e13-global and e2e13-team in the browser (kept for the later scripts), then (#31, the checks
of the retired `r6/s2b.py` and `r6/s2d.py`) edits, pattern-checks and deletes its own item role e2e31-prod and adds and
deletes the permission template e2e31-tpl, leaving neither behind (screenshots `RS-31-01`..`RS-31-05`), and (#31, the
check of the retired `legacy/` B/b8-role.mjs #1) reads the permissions both Add Role dialogs offer and adds the item role
e2e31-bcreq with Job/Read and BatchControl/Request, removed again over REST (screenshot `RS-31-06`).
