"""e2e-32 (D-89 record export, SPEC item 14's nine (D-89) lines, docs/DESIGN-RECORD-EXPORT.md sections 4-12; report
docs/reports/e2e-24.md): record export against a real PostgreSQL 17 with TLS and a real https webhook receiver
(compose.export.yml), through the real screens, with real container stops and a SIGKILL.

usage: python r32/export.py [ABCDFGHIJLNMKEU]   rows: r32/out/export.jsonl, shots: screenshots/run-32/R32-*.png
(BC_R32_DOC_IMAGES=1 also writes docs/images/record-export-*.png). Needs the stack of compose.export.yml.

Every verdict reads two sides: the rows in PostgreSQL (`docker exec psql` as the superuser, reading only) or the
receiver's log, and Jenkins' own files (the stream files line by line with the event id design section 6 gives each
line, the entities of the store) or the page as a person sees it. What is arranged through the script console is said
where it happens: the database roles, schemas and grants (as a DBA would, with psql), the credentials, the jobs, the
records of two earlier months (the plugin clock fixed in that month, as r30/retention.py does), the targets the
browser does not add (as a script or JCasC would), the retention period and the daily retention work started at once
(r30/retention.py). Months: M (now, plugin clock zone), M-1, M-2.

A  arrangement: roles bc_owner (owns every schema), bc_writer (exactly the rights of design section 11 as amended
   after e2e-24 F-4/F-5, on tables made from the shipped DDL), bc_nosel (those without SELECT on bc_event), bc_nover
   (those without SELECT on bc_schema_version), bc_noupdate (SELECT and INSERT, no UPDATE), bc_nocreate (USAGE on the
   empty schema bc_g2), bc_k and bc_i (each owns its own schema), bc_clear (asked for its password in clear text by
   pg_hba); their credentials (scope System, as USER-GUIDE step 2 says, and r32-pg-global of scope Global); jobs
   r32-pay (approval required; DATE, SECRET password parameter) and r32-cfg; in M-2 and M-1 an administrator's save
   of r32-cfg, a rejected run request and a run record. [no target: no outbox, no connection]. Then, as the
   administrator in the browser: the "Record export" entry (Incidents and retention, after Retention period), Add
   target lists exactly Database (PostgreSQL) and Webhook, the new block, the Credentials field warns about scope
   Global and not about System, Test connection says TLS mode verify-full and "Tables: none yet" and writes nothing,
   Save: the 13 tables with bc_schema_version 1, the CONFIG_CHANGE names the target and its start point, no password
   or JDBC URL in the record, the page or the log, and no host, database or credential id in the record (design 8:
   field names only); every record in bc_main exactly once; the connections used TLS.
B  requester asks, approver-1 approves in the browser, the build runs: bc_run_request (decided_by, status EXECUTED),
   bc_request_transition (PENDING by requester, PENDING->APPROVED by approver-1, ...->EXECUTED), bc_run joined by
   run_request_id, "who approved run X" in SQL; a rejection; a window requested, approved and revoked (bc_grant). An
   open request and an active window stay for F. A job deleted and created again: both runs "#1" in bc_event and
   bc_run, each under its own event id (bc_run is keyed by event since e2e-24 F-2).
C  an administrator's CONFIGURE of r32-cfg with a password parameter: bc_main has has_diff true, diff NULL, no logTail;
   the second target audit-diffs (includeDiffs) has the masked diff and the incidents' log tails; the database dump
   holds no password parameter value, no encrypted secret, no database password.
D  docker stop of PostgreSQL: "Not delivered" with a fixed failure kind, three failed batches, "Failing for <length>",
   not stopped, the behind monitor; a save and a run request as fast as with the database up; a decision runs; docker
   start, Retry now in the browser: caught up, every record exactly once.
F  three blocks added in one save (Everything retained / From M / From now), schemas bc_f_*: exactly the records
   each must have; the open request and window in all three; the radios gone, the sentence names the start point.
G  Test connection with the owner of the tables (warns: DELETE and TRUNCATE on every table, UPDATE on bc_event and
   the history tables), a role without UPDATE (each table named) and one without CREATE on an empty schema; the latter
   saved: "Not delivered" (SQL state 42501), nothing lost; the DBA grants CREATE, Retry now: caught up. bc_writer
   (design 11's list): Test connection says it may write, and it delivers exactly once (F-4, F-5). bc_nover: Test
   connection names SELECT on bc_schema_version. bc_nosel: Test connection names SELECT on bc_event; saved, "Not
   delivered" (42501); the DBA grants it, Test connection says it may write, Retry now: caught up exactly once.
H  verify-full to export-db-alias (not in the certificate): SQL state 08006, "Not delivered"; require and verify-ca
   to it work; a server asking for a clear-text password gets none (08004, no authorised connection); disable to a
   non-loopback host is refused on Save with the reason shown, nothing stored.
I  the target i-newer (its own role bc_i, so the server log tells its connections apart): bc_schema_version 2 in
   bc_i: the target stops at once, the status names both versions and says it is stopped until Retry now, a save or a
   restart, the behind monitor lists it before three failures, nothing written; it opens no connection while stopped
   (server log, pg_stat_activity); Retry now in the browser makes exactly one attempt and it is stopped again; back to
   1, Retry now: caught up exactly once.
J  webhook target: refusals (no signing secret, http to a non-loopback host; names with a space, a leading '.', a
   Windows device name or another target's name in other case); the receiver with a wrong secret:
   401, sent again, "Not delivered"; the right secret: 204, the body of design section 6, the signature verified
   here too; 503 then 204; 429 with Retry-After 7 honoured; Send test batch in the browser: HTTP 204, export-test,
   "events": [].
L  Resend... dialog on audit-main from M-1: the CONFIG_CHANGE "resend from M-1", no row duplicated, no history row
   added for a line sent before; Resend over REST to the webhook target from M-1: its M-1 events arrive; 400 and
   404 refusals.
N  manager (BatchControl/Manage only): the read-only table, no input, no secret in the HTML; exportRetry,
   exportResend, testConnection and sendTestBatch answer 403 and change nothing; GET answers 405; no crumb 403.
M  m-held paused in the browser, new records in M-2 that it has not received; at 24 months nothing is named held, at
   retentionMonths 1 only M-2 by m-held: its block's "Holding retention for M-2.", the line under Retention period and
   the monitor name m-held and M-2; the retention work keeps M-2; removing m-held (the dialog
   names M-2 and says the tables stay) releases the hold at the next run; the database keeps its rows.
K  (restart) Jenkins stopped, export/targets/k-lost.xml deleted, its role unable to log in, a JCasC file adding casc-db
   (From M) in the boot-time JCasC directory; started: the position-lost monitor names k-lost and the oldest retained
   month, no CONFIG_CHANGE for it; casc-db delivers without any UI save and every other target kept its start point;
   read a month later (plugin clock fixed in M+1, retention 1 month, no retention work), every stored month before M is
   held for k-lost only;
   the role may log in again: k-lost catches up without a duplicate.
E  (SIGKILL) a burst of run requests while the targets deliver, docker kill -s KILL, docker start: every target
   caught up, every record exactly once, every entity in its current state, every request Jenkins accepted is in the
   database; casc-db's start point is not applied again (cursor createdAt kept, no new CONFIG_CHANGE).
U  U+0000 in a build parameter: the stored run record keeps it (stored as before D-89, SG-D89-04), every database
   target delivers it with U+FFFD in its place (design 11 rule 6) under the event id of the line as stored (last:
   before security-42 it stops every database target).
Z  cleanup: retention 24, the plugin clock reset, pending r32 requests cancelled, open r32 windows revoked, the JCasC
   file removed, the targets and the r32 credentials removed (a dev stack keeps working).
"""
import json
import re
import subprocess
import sys
import threading
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, J, Session, psql, qj, q1, gv, facts  # noqa: E402

lib.LOGNAME[0] = "export"
R, A1, MGR = "requester", "approver-1", "manager"
PAY, CFGJOB, OLD, AGAIN = "r32-pay", "r32-cfg", "r32-old", "r32-again"
SCHEMAS = ["bc_main", "bc_diffs", "bc_f_all", "bc_f_month", "bc_f_now", "bc_g1", "bc_g2", "bc_writer", "bc_nosel",
           "bc_h", "bc_i", "bc_m", "bc_k", "bc_casc"]
ROLES = ["bc_owner", "bc_writer", "bc_nosel", "bc_nover", "bc_noupdate", "bc_nocreate", "bc_k", "bc_i", "bc_clear"]
OWN_SCHEMA = {"bc_k": "bc_k", "bc_i": "bc_i"}  # schemas owned by their target's own role; every other one by bc_owner
CRED = {r: "r32-pg-" + r[3:] for r in ROLES}  # scope System, as USER-GUIDE step 2 says
GLOBAL_CRED = "r32-pg-global"
DB_GLOBAL_WARNING = ("This credential has scope Global, so any job can read the database password and write to the copy "
                     "as this role. Use a credential with scope System.")
HOOK_GLOBAL_WARNING = "This credential has scope Global, so any job can read it. Use a credential with scope System."
HIST = ["bc_event", "bc_run", "bc_change", "bc_request_transition", "bc_incident_transition"]
CUR = ["bc_run_request", "bc_grant_request", "bc_activation_request", "bc_grant", "bc_activation_state", "bc_incident"]
H_XML = {"Content-Type": "application/xml"}
FIXED_KIND = re.compile(r"^(SQL state [0-9A-Z]{5}|cannot connect)$")
# a length as Jenkins' Util.getTimeSpanString writes it (ui.Dates.span): "33 sec", "0.26 sec", "3 hr 12 min"
SPAN = r"\d+(\.\d+)? (ms|sec|min|hr|days?|mo|yr)( \d+ (ms|sec|min|hr|days?|mo))?"
CASC_FILE = "/var/jenkins_export_casc/export.yaml"
S = {"pw": {}, "secrets": []}


# ---------------------------------------------------------------- helpers
def months():
    return facts(lib.CLOCK + """def z = bc.clock().zone; def m = java.time.YearMonth.now(bc.clock())
def at = { ym -> ym.atDay(15).atTime(12, 0).atZone(z).toInstant().toEpochMilli() }
return groovy.json.JsonOutput.toJson([zone: z.id, m: m.toString(), m1: m.minusMonths(1).toString(),
  m2: m.minusMonths(2).toString(), t1: at(m.minusMonths(1)), t2: at(m.minusMonths(2)), tn: at(m.plusMonths(1))])""")


def stored_months():
    return facts(f"""return groovy.json.JsonOutput.toJson(jenkins.model.Jenkins.get().pluginManager.uberClassLoader
  .loadClass('{lib.BC}.store.Store').getMethod('get').invoke(null).listStoredMonths()*.toString().sort())""")


def append_run(job, number, at_ms, param_groovy=None):
    """One run record of `job` #number started at `at_ms`, through the plugin's store (filed in that month), as
    r30/retention.py makes the run record of an earlier month. `param_groovy`: a Groovy expression for the value of a
    parameter P (section U)."""
    params = f"r.setParameters(['P': {param_groovy}])\n" if param_groovy else ""
    return gv(f"""def cl = jenkins.model.Jenkins.get().pluginManager.uberClassLoader
def RR = cl.loadClass('{lib.BC}.model.RunRecord'); def CT = cl.loadClass('{lib.BC}.model.CauseType')
def r = RR.getConstructor(String, String, int.class, CT, String, java.time.Instant, long.class)
  .newInstance('{job}#{number}', '{job}', {number}, Enum.valueOf(CT, 'USER'), 'SUCCESS', java.time.Instant.ofEpochMilli({at_ms}L), 1000L)
{params}cl.loadClass('{lib.BC}.store.Store').getMethod('get').invoke(null).appendRunRecord(r)
return 'appended'""")


def raw_run_line(run_id):
    """The run record line of `run_id` as Jenkins stored it (the text of the line, JSON escapes as written)."""
    return gv(f"""def d = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control/runs'); def hit = ''
(d.listFiles() ?: []).findAll {{ it.name.endsWith('.jsonl') }}.sort().each {{ f -> f.eachLine('UTF-8') {{ l ->
  try {{ if (new groovy.json.JsonSlurper().parseText(l).runId == {json.dumps(run_id)}) hit = l }} catch (e) {{ }} }} }}
return hit""")


def run_retention():
    return gv(f"""def w = hudson.ExtensionList.lookupSingleton(jenkins.model.Jenkins.get().pluginManager.uberClassLoader
  .loadClass('{lib.BC}.ops.RetentionPeriodicWork'))
w.run(); return 'ran'""")


def save_job(job, description, extra_params="", secret_default=None):
    """The administrator's save of `job`'s config.xml over REST (a CONFIGURE change record with a diff). With
    `secret_default` the job gets a password parameter SECRET_DEFAULT with that default (Jenkins stores it encrypted)."""
    params = extra_params
    if secret_default is not None:
        params += ("<hudson.model.PasswordParameterDefinition><name>SECRET_DEFAULT</name><defaultValue>"
                   + secret_default + "</defaultValue></hudson.model.PasswordParameterDefinition>")
    xml = lib.fs_xml(description=description, shell="echo r32", params=params)
    t0 = time.time()
    st = api("admin", J(job) + "/config.xml", "POST", data=xml.encode(), headers=H_XML).status_code
    return st, round(time.time() - t0, 3)


def pay_xml(description="e2e-32 run gate"):
    return lib.fs_xml(description=description, shell="echo r32-pay", approval=True, timer=False, upstream=False,
                      params=lib.string_p("DATE") + lib.L19.password_p("SECRET"))


def timed_request(reason, secret=None, date="2026-12-21"):
    """requester's run request on r32-pay over REST, as the form posts it; returns (status, id, seconds)."""
    t0 = time.time()
    st, rid, r = lib.run_req(R, PAY, reason, params={"DATE": date, "SECRET": secret or "r32-not-a-secret"})
    return st, rid, round(time.time() - t0, 3)


def all_caught_up(names=None, timeout=150):
    """Waits until every target of `names` (default: all) is caught up, `timeout` seconds for all of them together."""
    names = names or [t["name"] for t in lib.targets()]
    out = {}
    end = time.time() + timeout
    for n in names:
        st = lib.caught_up(n, max(2, end - time.time()))
        out[n] = (st.get("kind"), st.get("caughtUp"), st.get("lastFailure"))
    return out


def cfg_changes_since(since, needle=None):
    return [r for r in lib.records(["CONFIG_CHANGE"], since=since) if needle is None or needle in r["detail"]]


def target_changes(detail):
    """What a CONFIG_CHANGE detail says about the export targets: {name: {"op": added|removed|changed, "kind",
    "start": "ALL_RETAINED" | "FROM_MONTH YYYY-MM" | "NOW" | None, "fields": [...]}}. Reads both forms: the field-name
    form of security-42 S-42-04 ("exportTargets: added database target x (start point NOW); changed webhook target y:
    credentialsId; removed ...") and the earlier one, which listed every target with its settings before and after
    ("exportTargets: [database(name=x, ..., startPoint=NOW, enabled=true)] -> [...]")."""
    out = {}
    for op, kind, name, start, month, fields in re.findall(
            r"(added|removed|changed) (database|webhook) target ([A-Za-z0-9._-]+)"
            r"(?: \(start point ([A-Z_]+)(?: (\d{4}-\d{2}))?\))?(?:: ([A-Za-z, ]+?))?(?=; |$)", detail or ""):
        out[name] = {"op": op, "kind": kind, "start": (start + (" " + month if month else "")) or None,
                     "fields": [f.strip() for f in fields.split(",") if f.strip()]}
    m = re.search(r"exportTargets: \[(.*)\] -> \[(.*)\]", detail or "")
    if not out and m:
        def entries(text):
            got = {}
            for kind, name, rest in re.findall(r"(database|webhook)\(name=([A-Za-z0-9._ -]+?), ([^()]*)\)", text):
                sp = re.search(r"startPoint=([A-Z_]+)", rest)
                sm = re.search(r"startMonth=(\d{4}-\d{2})", rest)
                got[name] = {"kind": kind, "rest": rest,
                             "start": (sp.group(1) + (" " + sm.group(1) if sm else "")) if sp else None}
            return got
        before, after = entries(m.group(1)), entries(m.group(2))
        for n, e in after.items():
            if n not in before:
                out[n] = {"op": "added", "kind": e["kind"], "start": e["start"], "fields": []}
            elif before[n]["rest"] != e["rest"]:
                out[n] = {"op": "changed", "kind": e["kind"], "start": None, "fields": ["?"]}
        for n, e in before.items():
            if n not in after:
                out[n] = {"op": "removed", "kind": e["kind"], "start": None, "fields": []}
    return out


def secrets_in(text):
    """The run's secrets (database passwords, webhook secret and URL, password parameter values) found in `text`."""
    return [n for n, v in S["secrets"] if v and v in (text or "")]


def pg_dump():
    p = subprocess.run(["docker", "exec", lib.DB, "pg_dump", "-U", "postgres", "audit"], capture_output=True, text=True,
                       timeout=300)
    return p.stdout


def jenkins_log():
    return lib.docker("logs", lib.CONTAINER, timeout=120)[1]


def scope_all(entities_after):
    return {"runs": "0000-00", "changes": "0000-00", "entities_after": entities_after, "entities": "all"}


def outbox_mark():
    return {k.split("/", 1)[1]: v for k, v in lib.stream_sizes().items() if k.startswith("entities/")}


def stream_mark():
    """{stream: {month: bytes}} of the three streams now."""
    out = {}
    for k, v in lib.stream_sizes().items():
        s, m = k.split("/", 1)
        out.setdefault(s, {})[m] = v
    return out


def rows_before(schema, mark, months_before=None):
    """The stream event rows of `schema` at positions before `mark` ({stream: {month: bytes}}) or in a month before
    `months_before` (YYYY-MM)."""
    out = []
    for r in lib.db_events(schema):
        if not r["stream"]:
            continue
        if months_before and r["month"] < months_before:
            out.append(r["id"])
        elif mark is not None and r["offset"] < mark.get(r["stream"], {}).get(r["month"], 0):
            out.append(r["id"])
    return out


def volume_of(container, dest):
    rc, out = lib.docker("inspect", "-f", "{{range .Mounts}}{{if eq .Destination \"" + dest + "\"}}{{.Name}}{{end}}{{end}}",
                         container)
    return out.strip()


# ---------------------------------------------------------------- A: arrangement and the first target in the browser
def arrange():
    mo = S["mo"] = months()
    note("A", "months", **mo)
    left = lib.targets()
    if left:  # a stack used before (a local rerun): its targets go first, so the run starts from no target
        gv(lib.CFG + "cfg.setExportTargets([]); cfg.save(); return 'ok'")
        note("A", "targets of an earlier run removed", names=[t["name"] for t in left])
    # the database side, as a DBA does it with psql: roles with fresh passwords, every schema owned by bc_owner
    sql = []
    for r in ROLES:
        pw = S["pw"][r] = lib.secret_token()
        S["secrets"].append((f"password of {r}", pw))
        sql.append(f"DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '{r}') THEN CREATE ROLE {r} LOGIN;"
                   f" END IF; END $$;\nALTER ROLE {r} LOGIN PASSWORD '{pw}';")
    for s in SCHEMAS:
        owner = OWN_SCHEMA.get(s, "bc_owner")
        sql.append(f"DROP SCHEMA IF EXISTS {s} CASCADE;\nCREATE SCHEMA {s} AUTHORIZATION {owner};")
    sql.append("GRANT USAGE ON SCHEMA bc_g2 TO bc_nocreate;")
    rc, out = psql("\n".join(sql))
    assert rc == 0, out
    for r in ROLES:
        lib.ensure_userpass(CRED[r], r, S["pw"][r], f"e2e-32 PostgreSQL role {r}")
    # the same owner role in a credential of scope Global, which the field must warn about (security-42 S-42-05)
    lib.ensure_userpass(GLOBAL_CRED, "bc_owner", S["pw"]["bc_owner"], "e2e-32 bc_owner, scope Global", scope="GLOBAL")
    # the jobs
    for job, xml in ((PAY, pay_xml()), (CFGJOB, lib.fs_xml(description="e2e-32 config target", shell="echo r32"))):
        lib.delete(job)
        assert lib.create(job, xml) == 200, job
    lib.set_property(PAY, approval=True, timer=False, upstream=False)
    lib.set_property(CFGJOB, approval=False, timer=False, upstream=False)
    # the records of two earlier months, the plugin clock fixed in each (r30/retention.py)
    S["old"] = {}
    for key, t, n in (("m2", mo["t2"], 1), ("m1", mo["t1"], 2)):
        def flows(key=key, t=t, n=n):
            st = save_job(CFGJOB, f"e2e-32 {key} fixture")[0]
            st2, rid, _ = timed_request(f"r32 {key} request", date=key)
            d = lib.decide(A1, "requests", rid, "reject", f"r32 {key} rejected")
            ap = append_run(OLD, n, t + 60000)
            return {"save": st, "request": st2, "rid": rid, "reject": d, "run": ap}
        S["old"][key] = lib.at_clock(t, flows)
    note("A", "earlier-month fixtures", old=S["old"])


def sec_A():
    lib.reset_clock()
    has = lib.has_export()
    # the first D-89 check: the page as the administrator sees it (on main, before D-89, there is no such entry)
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    entry = p.locator(".jenkins-form-item:has([data-batch-control-export-list])")
    order = p.evaluate("() => [...document.querySelectorAll('.jenkins-section__title, .jenkins-form-label')]"
                       ".map(e => [e.classList.contains('jenkins-section__title'), e.textContent.trim().replace(/[?]$/, '')])")
    idx = lambda pred: next((i for i, (t, x) in enumerate(order) if pred(t, x)), -1)  # noqa: E731
    i_grp = idx(lambda t, x: t and x == "Incidents and retention")
    i_ret = idx(lambda t, x: not t and x.startswith("Retention period"))
    i_exp = idx(lambda t, x: not t and x == "Record export")
    nxt = next((i for i, (t, x) in enumerate(order) if t and i > i_grp), len(order))
    check("A", "[D-89, design 8] the Batch Control configuration page has the entry 'Record export' in the group "
               "'Incidents and retention', after 'Retention period'", entry.count() == 1 and 0 <= i_grp < i_ret < i_exp < nxt,
          has_export=has, positions={"group": i_grp, "retention": i_ret, "export": i_exp, "next group": nxt})
    if not has:
        s.done()
        S["no_export"] = True
        raise RuntimeError("the installed plugin has no record export (RecordExporter missing): nothing further to test")
    arrange()
    mo = S["mo"]
    # [SPEC: no target, no outbox, no connection]
    tree = lib.L30.container_ls("/var/jenkins_home/batch-control/export")
    # the driver itself connects only as postgres over the local socket; a bc_* role's connection is Jenkins'
    jconn = [l for l in lib.pg_log("2000-01-01T00:00:00Z").splitlines() if "connection authorized" in l and "user=bc_" in l]
    check("A", "[SPEC 14 D-89 #1] with no target configured there is no export directory (no outbox) and Jenkins has "
               "made no connection to the database", not lib.targets() and tree is None and not jconn,
          targets=lib.targets(), export_dir=tree, jenkins_connections=len(jconn))
    sm = stored_months()
    files = {k: v for k, v in lib.stream_sizes().items()}
    check("A", "precondition: Jenkins has records in M-2, M-1 and M (runs and changes files of each month)",
          all(f"{st}/{m}" in files for st in ("runs", "changes") for m in (mo["m2"], mo["m1"], mo["m"])),
          stored=sm, files=sorted(files))
    s.go(lib.CONFIG)
    p = s.page
    entry = p.locator(".jenkins-form-item:has([data-batch-control-export-list])")
    blocks0 = lib.chunks(p).count()
    items = lib.menu_open(p)
    lib.shoot(s, ".jenkins-dropdown", "R32-A-add-menu")
    if lib.DOC_IMAGES:
        menu = p.locator(".jenkins-dropdown:visible").first
        lib.frame_and_write(p, "record-export-add-menu", [menu], [menu, entry.first], pad=(110, 24))
    check("A", "[design 8] 'Add target' offers exactly the two kinds: Database (PostgreSQL) and Webhook",
          items == ["Database (PostgreSQL)", "Webhook"] and blocks0 == 0, items=items, blocks_before=blocks0)
    p.keyboard.press("Escape")
    p.wait_for_timeout(300)
    blk = lib.add_block(p, "Database (PostgreSQL)")
    title = blk.locator(".repeated-chunk__header").first.inner_text().strip()
    st_new = blk.locator("[data-batch-control-export-status]").first.inner_text().strip()
    defaults = {"port": blk.locator("input[name='_.port']").input_value(),
                "schema": blk.locator("input[name='_.schema']").input_value(),
                "tls": blk.locator("select[name='_.tlsMode']").input_value(),
                "cats": [b.get_attribute("json") for b in blk.locator("input[name=categories][type=checkbox]").all()
                         if b.is_checked()],
                "diffs": blk.locator("input[name='_.includeDiffs']").is_checked(),
                "enabled": blk.locator("input[name='_.enabled']").is_checked(),
                "start": [r.get_attribute("value") for r in blk.locator("input[type=radio]").all() if r.is_checked()],
                "months": [o for o in blk.locator("select[name='_.startMonth'] option").all_inner_texts()]}
    creds = blk.locator("select[name='_.credentialsId'] option").evaluate_all("os => os.map(o => o.value)")
    actions = {b: blk.get_by_role("button", name=b).count() for b in ("Resend…", "Retry now", "Test connection")}
    check("A", "[design 8] the new block: title 'Database target (PostgreSQL)', status 'New target. Nothing is sent "
               "until you save.', defaults port 5432, schema batch_control, TLS verify-full, every category, diffs off, "
               "enabled; the credential list offers the Username with password credentials (not Secret text); Test "
               "connection but no Resend... (it acts on the saved target) and no Retry now",
          title.startswith("Database target (PostgreSQL)") and st_new == "New target. Nothing is sent until you save."
          and defaults["port"] == "5432" and defaults["schema"] == "batch_control" and defaults["tls"] == "VERIFY_FULL"
          and defaults["cats"] == ["RUN", "CHANGE", "REQUEST", "ENTITY"] and not defaults["diffs"] and defaults["enabled"]
          and CRED["bc_owner"] in creds and not any(c.startswith("r32-hook") for c in creds)
          and actions == {"Resend…": 0, "Retry now": 0, "Test connection": 1},
          title=title, status=st_new, defaults=defaults, credentials=creds, buttons=actions)
    check("A", "[design 9] the Start month list offers the retained months M-2, M-1 and M",
          all(m in defaults["months"] for m in (mo["m2"], mo["m1"], mo["m"])), months=defaults["months"])
    # the credential's scope (security-42 S-42-05; USER-GUIDE step 2): Global warns, System does not
    lib.pick(blk, "credentialsId", GLOBAL_CRED)
    w_global = lib.field_message(blk, "credentialsId", p, re.escape(DB_GLOBAL_WARNING))
    lib.fill_db_block(blk, "audit-main", "bc_main", CRED["bc_owner"])
    w_system = lib.field_message(blk, "credentialsId", p)
    check("A", "[security-42 S-42-05; USER-GUIDE step 2] the Credentials field warns about a credential of scope Global "
               "('This credential has scope Global, so any job can read the database password and write to the copy as "
               "this role. Use a credential with scope System.') and says nothing about one of scope System",
          w_global == DB_GLOBAL_WARNING and w_system == "", global_scope=w_global, system_scope=w_system)
    radio = lib.start_radio(blk, "ALL_RETAINED")
    S["iso_A"] = lib.L30.docker_now_iso()
    answer = lib.button_answer(blk, p, "Test connection", r"Connected|Could not connect")
    lib.shoot(s, blk, "R32-A-test-connection")
    if lib.DOC_IMAGES:
        lib.frame_and_write(p, "record-export-new-database", [blk.get_by_role("button", name="Test connection")
                                                              .locator("xpath=ancestor::*[contains(@class,'validate-button')][1]/..")],
                            blk, pad=(16, 16))
    check("A", "[design 8] Test connection (owner role, empty schema) answers 'Connected (TLS mode verify-full). "
               "Tables: none yet; this role may create them in schema bc_main.' and writes nothing",
          answer == "Connected (TLS mode verify-full). Tables: none yet; this role may create them in schema bc_main."
          and lib.tables_of("bc_main") == [] and radio, answer=answer, tables=lib.tables_of("bc_main"))
    S["mark_A"] = outbox_mark()
    since = lib.now_ms()
    t_save = time.time()
    lib.save_config(p)
    S["t_save_A"] = round(time.time() - t_save, 2)
    S["created"] = {"audit-main": since}
    lib.poll(lambda: len(lib.tables_of("bc_main")) == 13, timeout=60, interval=1, what="13 tables in bc_main")
    tabs = lib.tables_of("bc_main")
    ver = qj("SELECT version FROM bc_main.bc_schema_version")
    check("A", "[SPEC 14 D-89 #9] after Save the target created the 13 tables of the shipped DDL in bc_main, with "
               "bc_schema_version 1", sorted(tabs) == sorted(lib.TABLES) and ver == [{"version": 1}], tables=tabs,
          version=ver)
    recs = cfg_changes_since(since, "audit-main")
    detail = recs[-1]["detail"] if recs else ""
    tc_a = target_changes(detail)
    check("A", "[design 9] one CONFIG_CHANGE by admin names the new target and its start point (added database target "
               "audit-main, Everything retained) and no other target; it holds no password and no JDBC URL",
          len(recs) == 1 and recs[0]["user"] == "admin"
          and tc_a == {"audit-main": {"op": "added", "kind": "database", "start": "ALL_RETAINED", "fields": []}}
          and not secrets_in(detail) and "jdbc:" not in detail,
          records=[(r["user"], r["detail"][:400]) for r in recs], targets=tc_a)
    values = {"host": "export-db", "database": "database=audit", "credential id": CRED["bc_owner"], "schema": "bc_main",
              "TLS mode": "VERIFY_FULL", "port": "5432"}
    check("A", "[design 8 'Recording': CONFIG_CHANGE 'with field names only'; T-14-52 'no URL, address or secret'; "
               "security-42 S-42-04] the record of the new target holds no setting value: not the host, port, database, "
               "schema, TLS mode or credential id",
          recs and not [k for k, v in values.items() if v in detail],
          found=[k for k, v in values.items() if v in detail], detail=detail[:400])
    st = lib.caught_up("audit-main", 150)
    s.go(lib.CONFIG)
    p = s.page
    kind, text = lib.status_box(p, "audit-main")
    sentence = lib.chunk_of(p, "audit-main").inner_text()
    radios = lib.chunk_of(p, "audit-main").locator("input[type=radio]").count()
    saved_actions = {b: lib.chunk_of(p, "audit-main").get_by_role("button", name=b).count()
                     for b in ("Resend…", "Retry now", "Test connection")}
    html = p.content()
    lib.shoot(s, lib.chunk_of(p, "audit-main"), "R32-A-delivering")
    check("A", "[design 8, 9] the saved block: 'Delivering. Last delivered <time>. Nothing unsent.', no start point "
               "radios, the sentence 'Everything retained, chosen when the target was added. The start point cannot be "
               "changed; use Resend to send an earlier month again.'; Test connection and Resend..., no Retry now "
               "while delivering",
          kind == "DELIVERING" and re.match(r"^Delivering\. Last delivered .+\. Nothing unsent\.$", text) is not None
          and radios == 0 and "Everything retained, chosen when the target was added. The start point cannot be changed;"
          " use Resend to send an earlier month again." in sentence
          and saved_actions == {"Resend…": 1, "Retry now": 0, "Test connection": 1},
          kind=kind, text=text, radios=radios, buttons=saved_actions, status=st)
    if lib.DOC_IMAGES:
        lib.frame_and_write(p, "record-export-entry", [p.locator("[data-batch-control-export-status]").first],
                            p.locator(".jenkins-form-item:has([data-batch-control-export-list])").first, pad=(16, 16))
    log = jenkins_log()
    check("A", "[SPEC 14 D-89 #8] no database password and no JDBC URL in the configuration page or the Jenkins log",
          not secrets_in(html) and "jdbc:" not in html and not secrets_in(log) and "jdbc:postgresql" not in log,
          page=secrets_in(html), log=secrets_in(log), jdbc_in_log="jdbc:postgresql" in log)
    s.done()
    lib.compare("A", "audit-main", "bc_main", scope_all(S["mark_A"]))
    src = qj("SELECT instance_id, root_url FROM bc_main.bc_source")
    inst = gv("return jenkins.model.Jenkins.get().legacyInstanceId")
    root = gv("return jenkins.model.Jenkins.get().rootUrl")
    check("A", "[design 11] bc_source: one row with Jenkins' instance id and root URL", src == [{"instance_id": inst,
          "root_url": root}], rows=src, instance=inst, root=root)
    conns = [l for l in lib.pg_log(S["iso_A"]).splitlines() if "connection authorized" in l and "user=bc_" in l]
    act = qj("SELECT a.usename, a.application_name, s.ssl, s.version FROM pg_stat_activity a JOIN pg_stat_ssl s"
             " USING (pid) WHERE a.usename LIKE 'bc\\_%'")
    check("A", "[design 8] Jenkins' connections use TLS: every connection of a bc_* role since the Test connection was "
               "authorised with SSL enabled (the server's log), and the open one is bc_owner's with application_name "
               "'Jenkins Batch Control' and ssl true (pg_stat_activity, pg_stat_ssl)",
          conns and all("SSL enabled" in l and "user=bc_owner" in l for l in conns) and act
          and all(r["usename"] == "bc_owner" and r["application_name"] == "Jenkins Batch Control" and r["ssl"] for r in act),
          connections=len(conns), sample=conns[:1], activity=act)


# ---------------------------------------------------------------- B: approval flow end to end
def sec_B():
    pw = "r32-Pw-" + lib.secret_token(9)
    S["secrets"].append(("SECRET parameter value", pw))
    st, rid, secs = timed_request("r32 approval flow", secret=pw)
    S["t_request_up"] = [secs]
    assert rid, ("request", st)
    form, dst, text = lib.L30.browser_decide(A1, rid, "approve", "r32 go ahead", shot="R32-B-approve")
    end = lib.L30.L29.wait_status(rid, ["EXECUTED"], timeout=180)
    builds = lib.L30.runs_of_request(rid).get("builds", [])
    check("B", "precondition: approver-1 approved in the browser and the build ran (request EXECUTED, one build)",
          form and end.get("status") == "EXECUTED" and len(builds) == 1, decision=dst, status=end.get("status"),
          builds=builds)
    run_id = builds[0] if builds else None
    lib.caught_up("audit-main")
    rr = qj(f"SELECT requester, decided_by, status, job_full_name, reason, executed_run_id, decision_comment"
            f" FROM bc_main.bc_run_request WHERE id = '{rid}'")
    check("B", "[design 11] bc_run_request: requester, decided_by approver-1, status EXECUTED, the job, the reason, the "
               "comment and the executed run", rr == [{"requester": R, "decided_by": A1, "status": "EXECUTED",
                                                       "job_full_name": PAY, "reason": "r32 approval flow",
                                                       "executed_run_id": run_id, "decision_comment": "r32 go ahead"}],
          rows=rr, run=run_id)
    tr = qj(f"SELECT from_status, to_status, actor, request_kind FROM bc_main.bc_request_transition"
            f" WHERE request_id = '{rid}' ORDER BY at, event_id")
    chain = all(tr[i]["from_status"] == tr[i - 1]["to_status"] for i in range(1, len(tr)))
    check("B", "[SPEC 14 D-89 #1, design 11] bc_request_transition: created PENDING (actor requester), PENDING->APPROVED "
               "(actor approver-1), last ->EXECUTED; each from_status the previous to_status, kind RUN",
          len(tr) >= 3 and tr[0]["from_status"] is None and tr[0]["to_status"] == "PENDING" and tr[0]["actor"] == R
          and tr[1] == {"from_status": "PENDING", "to_status": "APPROVED", "actor": A1, "request_kind": "RUN"}
          and tr[-1]["to_status"] == "EXECUTED" and chain and all(t["request_kind"] == "RUN" for t in tr), rows=tr)
    run = qj(f"SELECT run_id, job_full_name, build_number, result, run_request_id, cause_type FROM bc_main.bc_run"
             f" WHERE run_id = '{run_id}'")
    check("B", "[design 11] bc_run: the build's row with run_request_id = the request", len(run) == 1
          and run[0]["run_request_id"] == rid and run[0]["job_full_name"] == PAY and run[0]["result"] == "SUCCESS",
          rows=run)
    who = qj(f"SELECT rr.decided_by FROM bc_main.bc_run r JOIN bc_main.bc_run_request rr ON rr.instance_id = r.instance_id"
             f" AND rr.id = r.run_request_id WHERE r.run_id = '{run_id}'")
    check("B", "[design 11] SQL 'who approved run X' (bc_run joined to bc_run_request) answers approver-1",
          who == [{"decided_by": A1}], rows=who, run=run_id)
    S["rid_exec"], S["run_exec"] = rid, run_id
    # a job deleted and created again under the same name: its builds start at #1 again, so its new run record has the
    # runId of the old one ("r32-again#1"); design 11 rule 2: every APPEND inserts a bc_run row
    starts = []
    for i in range(2):
        lib.delete(AGAIN)
        lib.create(AGAIN, lib.fs_xml(description=f"e2e-32 B: created again ({i})", shell="echo r32-again"))
        lib.set_property(AGAIN, approval=False, timer=False, upstream=False)
        b = api("admin", J(AGAIN) + "/build", "POST").status_code
        res, _ = lib.wait_build(AGAIN, 1, timeout=120)
        if b not in (200, 201) or res != "SUCCESS":
            raise RuntimeError(f"precondition: {AGAIN}#1 ({i}) did not run: build {b}, result {res}")
        starts.append(int(gv(f"return jenkins.model.Jenkins.get().getItemByFullName('{AGAIN}').getBuildByNumber(1).startTimeInMillis")))
    lib.caught_up("audit-main")
    ev = qj(f"SELECT event_id, (payload->'data'->>'startedAt') AS started FROM bc_main.bc_event WHERE entity = 'runRecord'"
            f" AND entity_key = '{AGAIN}#1' ORDER BY stream_offset")
    rows = qj(f"SELECT run_id, event_id, (extract(epoch FROM started_at) * 1000)::bigint AS started FROM bc_main.bc_run"
              f" WHERE run_id = '{AGAIN}#1'")
    pk = q1("SELECT string_agg(a.attname, ',' ORDER BY array_position(i.indkey::int2[], a.attnum)) FROM pg_index i"
            " JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey)"
            " WHERE i.indrelid = 'bc_main.bc_run'::regclass AND i.indisprimary")
    check("B", "[design 11 as amended (e2e-24 F-2): bc_run keyed by (instance_id, event_id), one row per run record; "
               "rule 2 'APPEND inserts a bc_run row'] a job deleted and created again under the same name: both runs "
               "'#1' arrive as events (bc_event), and bc_run has one row per event, each with its own event id and start "
               "time (both runs' start times are in bc_run)",
          len(ev) >= 2 and len(rows) == len(ev) and {r["event_id"] for r in rows} == {e["event_id"] for e in ev}
          and set(starts) <= {r["started"] for r in rows} and pk == "instance_id,event_id",
          events=ev, bc_run=rows, jenkins_starts=starts, bc_run_primary_key=pk)
    # a rejection
    st, rid2, _ = timed_request("r32 to be rejected")
    d = lib.decide(A1, "requests", rid2, "reject", "r32 not today")
    lib.caught_up("audit-main")
    rj = qj(f"SELECT status, decided_by, decision_comment FROM bc_main.bc_run_request WHERE id = '{rid2}'")
    tj = qj(f"SELECT from_status, to_status, actor FROM bc_main.bc_request_transition WHERE request_id = '{rid2}' ORDER BY at")
    check("B", "[design 11] a rejection: bc_run_request REJECTED by approver-1 with the comment; transitions PENDING "
               "(requester) then PENDING->REJECTED (approver-1)", d in (200, 302) and rj == [{"status": "REJECTED",
               "decided_by": A1, "decision_comment": "r32 not today"}] and [(t["from_status"], t["to_status"], t["actor"])
                                                                        for t in tj] == [(None, "PENDING", R),
                                                                                         ("PENDING", "REJECTED", A1)],
          decision=d, request=rj, transitions=tj)
    S["rid_rej"] = rid2
    # a window: requested, approved, revoked
    r, gid = lib.L30.L19._l.grant_req(R, CFGJOB, ["CONFIGURE"], 15, "r32 window to revoke")
    d = lib.decide(A1, "grants", gid, "approve", "r32 window ok")
    lib.caught_up("audit-main")
    g1 = qj(f"SELECT holder, scope_full_name, actions, revoked_at, grant_request_id FROM bc_main.bc_grant WHERE id = '{gid}'")
    gr = qj(f"SELECT status, decided_by, requester FROM bc_main.bc_grant_request WHERE id = '{gid}'")
    rv = api(MGR, f"/batch-control/grants/{gid}/revoke", "POST").status_code
    lib.caught_up("audit-main")
    g2 = qj(f"SELECT revoked_at IS NOT NULL AS revoked, revoked_by FROM bc_main.bc_grant WHERE id = '{gid}'")
    gt = qj(f"SELECT from_status, to_status, actor FROM bc_main.bc_request_transition WHERE request_id = '{gid}' ORDER BY at")
    check("B", "[design 11] a window: bc_grant_request APPROVED by approver-1 (transitions PENDING by requester, "
               "PENDING->APPROVED by approver-1, kind GRANT), bc_grant for requester on r32-cfg with CONFIGURE, then "
               "revoked by manager (revoked_at, revoked_by)",
          d in (200, 302) and rv in (200, 302) and gr == [{"status": "APPROVED", "decided_by": A1, "requester": R}]
          and len(g1) == 1 and g1[0]["holder"] == R and g1[0]["scope_full_name"] == CFGJOB
          and g1[0]["actions"] == ["CONFIGURE"] and g1[0]["revoked_at"] is None
          and g2 == [{"revoked": True, "revoked_by": MGR}]
          and [(t["from_status"], t["to_status"], t["actor"]) for t in gt][:2] == [(None, "PENDING", R), ("PENDING", "APPROVED", A1)],
          approve=d, revoke=rv, grant_request=gr, grant=g1, after_revoke=g2, transitions=gt)
    S["gid_revoked"] = gid
    # open entities for F: a pending request and an active window
    st, S["rid_open"], _ = timed_request("r32 left pending")
    r, gid2 = lib.L30.L19._l.grant_req(R, CFGJOB, ["CONFIGURE"], 60, "r32 window left open")
    lib.decide(A1, "grants", gid2, "approve", "r32 open window")
    S["gid_open"] = gid2
    lib.caught_up("audit-main")
    op = qj(f"SELECT id, status FROM bc_main.bc_run_request WHERE id = '{S['rid_open']}' UNION ALL "
            f"SELECT id, CASE WHEN revoked_at IS NULL AND expires_at > now() THEN 'OPEN' ELSE 'ENDED' END"
            f" FROM bc_main.bc_grant WHERE id = '{gid2}'")
    check("B", "the pending request and the open window are in bc_main as PENDING and open", sorted(x["status"] for x in op)
          == ["OPEN", "PENDING"], rows=op)


# ---------------------------------------------------------------- C: change records, diffs and masking
def sec_C():
    plain = "r32-Default-" + lib.secret_token(9)
    S["secrets"].append(("SECRET_DEFAULT plain value", plain))
    since = lib.now_ms()
    st, _ = save_job(CFGJOB, "e2e-32 C: a password parameter added", secret_default=plain)
    enc = re.search(r"\{AQ[A-Za-z0-9+/=]+\}", lib.container_file(f"/var/jenkins_home/jobs/{CFGJOB}/config.xml") or "")
    if enc:
        S["secrets"].append(("SECRET_DEFAULT encrypted", enc.group(0)))
    rec = [r for r in lib.records(["CONFIGURE"], since=since, target=CFGJOB)]
    check("C", "precondition: the administrator's save wrote one CONFIGURE record of r32-cfg and Jenkins stored the "
               "default encrypted", st == 200 and len(rec) == 1 and enc is not None, status=st, records=rec,
          encrypted=bool(enc))
    cid = rec[0]["id"] if rec else "none"
    S["cid_C"] = cid
    lib.caught_up("audit-main")
    row = qj(f"SELECT change_type, target, changed_by, has_diff, diff, diff_truncated FROM bc_main.bc_change"
             f" WHERE change_id = '{cid}'")
    ev = qj(f"SELECT payload->'data' ? 'diff' AS has_diff_key, payload->'data'->>'hasDiff' AS hd FROM bc_main.bc_event"
            f" WHERE entity = 'changeRecord' AND entity_key = '{cid}'")
    check("C", "[SPEC 14 D-89 #5, design 6] diffs off: bc_change CONFIGURE by admin with has_diff true and diff NULL; "
               "the event's data has hasDiff true and no diff", row == [{"change_type": "CONFIGURE", "target": CFGJOB,
               "changed_by": "admin", "has_diff": True, "diff": None, "diff_truncated": False}]
          and ev == [{"has_diff_key": False, "hd": "true"}], row=row, event=ev)
    tails = qj("SELECT count(*) AS n FROM bc_main.bc_incident WHERE log_tail IS NOT NULL")
    ptails = qj("SELECT count(*) AS n FROM bc_main.bc_event WHERE payload->'data' ? 'logTail'")
    check("C", "[design 6] diffs off: no incident row and no event carries a console tail", tails == [{"n": 0}]
          and ptails == [{"n": 0}], incidents_with_tail=tails, events_with_tail=ptails)
    # the second target with diffs, added as a script would
    mark = outbox_mark()
    res = lib.put_target({"name": "audit-diffs", "schema": "bc_diffs", "credentialsId": CRED["bc_owner"], "includeDiffs": True})
    lib.caught_up("audit-diffs", 180)
    d = qj(f"SELECT has_diff, diff FROM bc_diffs.bc_change WHERE change_id = '{cid}'")
    diff = d[0]["diff"] if d else ""
    check("C", "[SPEC 14 D-89 #5, design 6] diffs on (audit-diffs): the same change has the masked diff: it shows the "
               "description change and SECRET_DEFAULT, the value masked as ********, neither the plain nor the encrypted "
               "value", "audit-diffs" in res and d and d[0]["has_diff"] and diff and "e2e-32 C: a password parameter added"
          in diff and "SECRET_DEFAULT" in diff and "********" in diff and not secrets_in(diff),
          added=res, diff=(diff or "")[:1200], leaked=secrets_in(diff or ""))
    inc = facts("""def d = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control/incidents'); def out = []
(d.listFiles() ?: []).findAll { it.name.endsWith('.xml') }.each { f -> def x = new XmlSlurper().parse(f)
  out << [id: x.id.text(), tail: x.logTail.text().size()] }
return groovy.json.JsonOutput.toJson(out)""")
    with_tail = [i["id"] for i in inc if i["tail"]]
    dt = {r["id"]: r["n"] for r in qj("SELECT id, length(log_tail) AS n FROM bc_diffs.bc_incident")}
    check("C", "[design 6] diffs on: every incident whose record has a console tail has it in bc_diffs.bc_incident.log_tail",
          with_tail and all(dt.get(i) for i in with_tail), incidents=inc, db=dt)
    lib.compare("C", "audit-diffs", "bc_diffs", scope_all(mark))
    dump = pg_dump()
    found = secrets_in(dump)
    check("C", "[SPEC 14 D-89 #5, #8] the dump of the whole database holds no password parameter value (typed by the "
               "requester or as a default), no encrypted secret and no database password", dump and not found,
          dump_bytes=len(dump), found=found, secrets_checked=[n for n, _ in S["secrets"]])
    vals = facts("""def out = []; new File(jenkins.model.Jenkins.get().rootDir, 'batch-control').eachFileRecurse { f ->
  if (f.name.endsWith('.values.xml')) out << f.name }
return groovy.json.JsonOutput.toJson(out)""")
    check("C", "[design 6] the run requests' typed values (*.values.xml) are not exported: the masked parameter map of "
               "the approved request has SECRET masked", not found and "r32-Pw-" not in dump,
          values_files=len(vals), params=qj(f"SELECT parameters FROM bc_main.bc_run_request WHERE id = '{S['rid_exec']}'"))


# ---------------------------------------------------------------- D: the database down
def sec_D():
    names = [t["name"] for t in lib.targets()]
    pre = all_caught_up(names)
    check("D", "precondition: every target is delivering with nothing unsent", all(v[0] == "DELIVERING" and v[1]
                                                                                for v in pre.values()), targets=pre)
    base_save = [save_job(CFGJOB, f"e2e-32 D baseline {i}")[1] for i in range(2)]
    base_req = [timed_request(f"r32 D baseline {i}")[2] for i in range(2)]
    stop_t = time.time()
    rc, out = lib.docker("stop", "-t", "10", lib.DB)
    down = [save_job(CFGJOB, f"e2e-32 D while down {i}")[1] for i in range(2)]
    reqs = [timed_request(f"r32 D while down {i}") for i in range(2)]
    down_req = [r[2] for r in reqs]
    t0 = time.time()
    dec = lib.decide(A1, "requests", reqs[0][1], "approve", "r32 approve while the database is down")
    t_dec = round(time.time() - t0, 3)
    end = lib.L30.L29.wait_status(reqs[0][1], ["EXECUTED"], timeout=120)
    S["rid_D_open"] = reqs[1][1]
    limit = max(3.0, 2 * max(base_save + base_req) + 1.0)
    check("D", "[SPEC 14 D-89 #4, design 7] with the database stopped a job save and a run request take no longer than "
               f"with it up (each at most max(3 s, 2 x baseline + 1 s) = {limit:.1f} s, well under the 10 s connect "
               "timeout), and an approval is decided and its build runs",
          rc == 0 and max(down + down_req + [t_dec]) <= limit and dec in (200, 302) and end.get("status") == "EXECUTED",
          baseline_save=base_save, baseline_request=base_req, down_save=down, down_request=down_req, decision_s=t_dec,
          executed=end.get("status"), stop=out)
    st = {}

    def three():
        nonlocal st
        st = lib.status("audit-main")
        return st.get("kind") == "NOT_DELIVERED" and (st.get("failures") or 0) >= 3
    lib.poll(three, timeout=60, interval=1, what="three failed batches")
    S["t_three"] = round(time.time() - stop_t, 1)
    check("D", "[design 7] the target is 'Not delivered' after three failed batches with a fixed failure kind",
          st.get("kind") == "NOT_DELIVERED" and (st.get("failures") or 0) >= 3 and FIXED_KIND.match(st.get("lastFailure") or ""),
          status=st, seconds_after_stop=S["t_three"])
    s = Session("admin", fresh=True)
    s.go("/manage/")
    mon = s.page.locator(".jenkins-alert, .alert").filter(has_text="these record export targets are behind")
    mtext = mon.first.inner_text() if mon.count() else ""
    lib.shoot(s, mon.first if mon.count() else "#main-panel", "R32-D-monitor-behind")
    if lib.DOC_IMAGES and mon.count():
        lib.frame_and_write(s.page, "record-export-monitor-behind", [mon.first.get_by_text("Target audit-main")], mon.first,
                            pad=(16, 16))
    line_m = re.search(r"Target audit-main: (not delivered since [^\n]*)", mtext)
    check("D", "[design 7 as amended (SG-D89-10)] Manage Jenkins warns: the behind monitor's line 'Target audit-main: not "
               "delivered since <time> (N batches in a row). Last failure: <kind>. Failing for <length>.', not stopped, "
               "with 'Review record export'; no secret",
          line_m is not None and re.match(r"^not delivered since .+ \(\d+ batches in a row\)\. Last failure: "
                                          + re.escape(st.get("lastFailure") or "?") + r"\. Failing for " + SPAN + r"\.$",
                                          line_m.group(1).strip()) is not None
          and "stopped" not in line_m.group(1) and "Review record export" in mtext and not secrets_in(mtext),
          line=line_m.group(1) if line_m else None, monitor=mtext[:600])
    s.go(lib.CONFIG)
    p = s.page
    kind, text = lib.status_box(p, "audit-main")
    retry = lib.chunk_of(p, "audit-main").get_by_role("button", name="Retry now")
    lib.shoot(s, lib.chunk_of(p, "audit-main"), "R32-D-not-delivered")
    if lib.DOC_IMAGES:
        lib.frame_and_write(p, "record-export-not-delivered", [p.locator("[data-batch-control-export-status]").first,
                                                               retry], lib.chunk_of(p, "audit-main"), pad=(16, 16))
    check("D", "[design 7, 8 as amended (SG-D89-10)] the block says 'Not delivered since <time> (N batches in a row). "
               "Last failure: <kind>. Failing for <length>.' (how long the batch now retried has been failing), no "
               "word of a stopped target (a database that is down is retried), and offers Retry now",
          kind == "NOT_DELIVERED"
          and re.match(r"^Not delivered since .+ \(\d+ batches in a row\)\. Last failure: (SQL state [0-9A-Z]{5}|cannot connect)\."
                       r" Failing for " + SPAN + r"\.$", text) is not None
          and "Oldest unsent" not in text and "stopped" not in text and st.get("stopped") is False
          and retry.count() == 1 and not secrets_in(text),
          kind=kind, text=text, retry=retry.count(), stopped=st.get("stopped"))
    lib.docker("start", lib.DB)
    lib.wait_db()
    t_up = time.time()
    S["t_down"] = round(t_up - stop_t, 1)
    tests = []

    def reachable():
        r = api("admin", f"/descriptorByName/{lib.EX}.DatabaseExportTarget/testConnection", "POST",
                data={"host": "export-db", "port": "5432", "database": "audit", "schema": "bc_main",
                      "tlsMode": "VERIFY_FULL", "credentialsId": CRED["bc_owner"]})
        tests.append(lib.text_of(r.text).strip())
        return tests[-1].startswith("Connected")
    lib.poll(reachable, timeout=90, interval=2, what="Test connection says Connected")
    S["t_reachable"] = round(time.time() - t_up, 1)
    note("D", "after docker start: the database answers its own socket at once; Test connection from Jenkins said "
              "Connected after this many seconds", seconds=S["t_reachable"], answers=tests[:3] + tests[-1:])
    with p.expect_navigation(timeout=30000):
        retry.click()
    p.wait_for_load_state("load")
    t_r = time.time()
    st2 = lib.caught_up("audit-main", 60)
    S["t_catchup_D"] = round(time.time() - t_r, 1)
    check("D", "[design 7, 8] after docker start, Retry now in the browser: the target catches up at once (no wait for "
               "the backoff) and the page came back", st2.get("kind") == "DELIVERING" and st2.get("caughtUp")
          and S["t_catchup_D"] < 50 and p.url.rstrip("/").endswith("batch-control-configuration"),
          status=st2, seconds=S["t_catchup_D"], url=p.url)
    s.done()
    for n in names:
        if n != "audit-main":
            lib.retry_now(n)
    all_caught_up(names)
    lib.compare("D", "audit-main", "bc_main", scope_all(S["mark_A"]))
    lib.compare("D", "audit-diffs", "bc_diffs", {"runs": "0000-00", "changes": "0000-00", "entities_after": None,
                                                 "entities": "all"})
    mon2 = lib.monitor_text()
    check("D", "[design 7] the behind monitor is gone once the target caught up", "these record export targets are behind"
          not in mon2, monitor_has_behind="these record export targets are behind" in mon2)


# ---------------------------------------------------------------- F: start points
def sec_F():
    mo = S["mo"]
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    spec = [("f-all", "bc_f_all", "ALL_RETAINED"), ("f-month", "bc_f_month", "FROM_MONTH"), ("f-now", "bc_f_now", "NOW")]
    for name, schema, sp in spec:
        blk = lib.add_block(p, "Database (PostgreSQL)")
        lib.fill_db_block(blk, name, schema, CRED["bc_owner"])
        lib.start_radio(blk, sp)
        if sp == "FROM_MONTH":
            blk.locator("select[name='_.startMonth']").select_option(mo["m"])
    mark = stream_mark()
    since = lib.now_ms()
    lib.save_config(p)
    mark2 = stream_mark()
    for name, _, _ in spec:
        lib.caught_up(name, 180)
    s.go(lib.CONFIG)
    p = s.page
    texts = {n: lib.chunk_of(p, n).inner_text() for n, _, _ in spec}
    radios = {n: lib.chunk_of(p, n).locator("input[type=radio]").count() for n, _, _ in spec}
    lib.shoot(s, ".jenkins-form-item:has([data-batch-control-export-list])", "R32-F-saved")
    s.done()
    sentences = {"f-all": "Everything retained, chosen when the target was added.",
                 "f-month": f"From {mo['m']}, chosen when the target was added.",
                 "f-now": "From now, chosen when the target was added."}
    check("F", "[design 9] after Save the three blocks have no start point radios and the sentence names each start "
               "point", all(radios[n] == 0 and sentences[n] in texts[n] for n in sentences), radios=radios,
          sentences={n: re.findall(r"(?:Everything retained|From [^,]+), chosen when the target was added\.", t) for n, t
                     in texts.items()})
    recs = cfg_changes_since(since, "f-month")
    det = recs[-1]["detail"] if recs else ""
    tc_f = target_changes(det)
    check("F", "[design 9] one CONFIG_CHANGE names the three new targets with their start points and changes no other "
               "target", len(recs) == 1 and {n: (c["op"], c["start"]) for n, c in tc_f.items()} == {
              "f-all": ("added", "ALL_RETAINED"), "f-month": ("added", f"FROM_MONTH {mo['m']}"), "f-now": ("added", "NOW")},
          targets=tc_f, detail=det[-900:])
    out_after = mark2.get("entities", {})
    lib.compare("F", "f-all (Everything retained)", "bc_f_all", scope_all(out_after))
    lib.compare("F", "f-month (From M)", "bc_f_month", {"runs": mo["m"], "changes": mo["m"], "entities_after": out_after,
                                                        "entities": "open"})
    early = rows_before("bc_f_month", None, months_before=mo["m"])
    check("F", "[SPEC 14 D-89 #3] f-month has no run or change record of a month before M", not early,
          rows_before_M=early[:8])
    after = {st: dict(v) for st, v in mark2.items() if st in ("runs", "changes")}
    lib.compare("F", "f-now (From now)", "bc_f_now", {"runs": after.get("runs", {}), "changes": after.get("changes", {}),
                                                     "entities_after": out_after, "entities": "open"})
    before_now = rows_before("bc_f_now", {k: v for k, v in mark.items() if k in ("runs", "changes")})
    check("F", "[SPEC 14 D-89 #3] f-now has no run or change record appended before the Save was pressed",
          not before_now, rows=before_now[:8])
    out_mark = {"entities": mark.get("entities", {})}
    old_outbox = {sch: rows_before(sch, out_mark) for sch in ("bc_f_all", "bc_f_month", "bc_f_now")}
    check("F", "[design 9 'The outbox cursor starts where the outbox stood when the target was created'] none of the "
               "three has an event of an outbox line written before the Save (the entities' state came as snapshots), "
               "though the outbox had such lines", sum(out_mark["entities"].values()) > 0
          and not any(old_outbox.values()), outbox_before=out_mark["entities"],
          rows={k: v[:5] for k, v in old_outbox.items()})
    ids = {"M-2 rejected": S["old"]["m2"]["rid"], "M-1 rejected": S["old"]["m1"]["rid"], "M rejected": S["rid_rej"],
           "M executed": S["rid_exec"], "open request": S["rid_open"]}
    have = {}
    for sch in ("bc_f_all", "bc_f_month", "bc_f_now"):
        rows = {r["id"] for r in qj(f"SELECT id FROM {sch}.bc_run_request")}
        g = {r["id"] for r in qj(f"SELECT id FROM {sch}.bc_grant")}
        have[sch] = {k: v in rows for k, v in ids.items()}
        have[sch]["open window"] = S["gid_open"] in g
        have[sch]["revoked window"] = S["gid_revoked"] in g
    want = {"bc_f_all": dict.fromkeys(list(ids) + ["open window", "revoked window"], True),
            "bc_f_month": {"M-2 rejected": False, "M-1 rejected": False, "M rejected": True, "M executed": True,
                           "open request": True, "open window": True, "revoked window": True},
            "bc_f_now": {"M-2 rejected": False, "M-1 rejected": False, "M rejected": False, "M executed": False,
                         "open request": True, "open window": True, "revoked window": False}}
    check("F", "[SPEC 14 D-89 #3, design 9] the entities each start point sends: everything to f-all; to f-month the "
               "open ones and those active since M; to f-now only the open ones (the pending request and the open "
               "window are in all three)", have == want, have=have, want=want)


# ---------------------------------------------------------------- G: privileges
def writer_grants(schema, role, without=()):
    """Design section 11's list as amended after e2e-24 F-4/F-5, for `role` on `schema`: USAGE on the schema, SELECT on
    every bc_* table, INSERT on every bc_* table except bc_schema_version, UPDATE on the current tables (bc_source among
    them), and nothing else; `without`: (right, table) pairs left out."""
    g = [f"GRANT USAGE ON SCHEMA {schema} TO {role};"]
    for t in lib.TABLES:
        rights = ["SELECT"] + (["INSERT"] if t != "bc_schema_version" else []) + (["UPDATE"] if t in UPDATED else [])
        rights = [r for r in rights if (r, t) not in without]
        if rights:
            g.append(f"GRANT {', '.join(rights)} ON {schema}.{t} TO {role};")
    return g


# the tables whose rows are updated in place: the current tables of design section 11, bc_source among them
UPDATED = CUR + ["bc_source"]
MAY_WRITE = ("Connected (TLS mode verify-full). Tables: version 1; this role may insert and update them, and may not "
             "delete or change past rows.")


def test_connection(schema, role, host="export-db", tls="VERIFY_FULL"):
    r = api("admin", f"/descriptorByName/{lib.EX}.DatabaseExportTarget/testConnection", "POST",
            data={"host": host, "port": "5432", "database": "audit", "schema": schema, "tlsMode": tls,
                  "credentialsId": CRED[role]})
    return r.status_code, lib.text_of(r.text).strip()


def writes_ok(answer):
    """Test connection's answer for a role that may write and may not change past rows."""
    return answer.startswith("Connected (") and "this role may insert and update them" in answer \
        and "lacks" not in answer and "may also" not in answer and "check failed" not in answer


def rights_named(answer, lead):
    """The rights a Test connection answer names after `lead` ("This role lacks " or "This role may also "), as
    {right: set of tables}: "This role lacks SELECT on bc_event; UPDATE on bc_grant, bc_source, which ..."."""
    m = re.search(re.escape(lead) + r"(.+?), (?:which the plugin needs|so past rows)", answer)
    out = {}
    for part in (m.group(1).split("; ") if m else []):
        right, _, tables = part.partition(" on ")
        out[right] = set(tables.split(", "))
    return out


def settle(name, timeout=60):
    st = {}

    def done():
        nonlocal st
        st = lib.status(name)
        return (st.get("kind") == "DELIVERING" and st.get("caughtUp")) or (st.get("failures") or 0) >= 2
    lib.poll(done, timeout=timeout, interval=1, what=f"{name} settles")
    return st


def denied_since(since_iso, schema):
    """PostgreSQL's 'permission denied' errors since `since_iso` and the statement each refused (server log), for the
    report: which right a role lacked."""
    try:
        lines = lib.pg_log(since_iso).splitlines()
    except Exception as e:  # noqa: BLE001 (diagnostic only)
        return [repr(e)]
    out = []
    for i, l in enumerate(lines):
        if "permission denied" in l:
            stmt = next((x.split("STATEMENT:", 1)[1].strip() for x in lines[i + 1:i + 3] if "STATEMENT:" in x), "")
            out.append((l.split("ERROR:", 1)[-1].strip(), stmt[:160]))
    return [o for o in out if schema in o[1] or not o[1]][:6]


def role_rights(role):
    return {r["table_name"]: r["p"] for r in qj(
        "SELECT table_name, string_agg(privilege_type, ',' ORDER BY privilege_type) AS p FROM "
        f"information_schema.role_table_grants WHERE grantee = '{role}' GROUP BY 1 ORDER BY 1")}


def sec_G():
    ddl, sql_g1 = lib.shipped_ddl("bc_g1")
    sqls = "".join(lib.shipped_ddl(sch)[1] for sch in ("bc_writer", "bc_nosel"))
    rc, out = psql("SET ROLE bc_owner;\n" + sql_g1 + sqls)
    g = ["SET ROLE bc_owner;", "GRANT USAGE ON SCHEMA bc_g1 TO bc_noupdate;",
         "GRANT SELECT, INSERT ON ALL TABLES IN SCHEMA bc_g1 TO bc_noupdate;"]
    g += writer_grants("bc_writer", "bc_writer")
    g += writer_grants("bc_nosel", "bc_nosel", without={("SELECT", "bc_event")})
    g += writer_grants("bc_nosel", "bc_nover", without={("SELECT", "bc_schema_version")})
    rc2, out2 = psql("\n".join(g))
    check("G", "precondition: the owner created the tables of bc_g1, bc_writer and bc_nosel from the shipped DDL; "
               "bc_noupdate has SELECT and INSERT on bc_g1 (no UPDATE); bc_writer has exactly the rights of design "
               "section 11 as amended (USAGE; SELECT on every table; INSERT on every table but bc_schema_version; "
               "UPDATE on the current tables); bc_nosel those without SELECT on bc_event, bc_nover those without SELECT "
               "on bc_schema_version (both on bc_nosel)",
          rc == 0 and rc2 == 0 and all(len(lib.tables_of(x)) == 13 for x in ("bc_g1", "bc_writer", "bc_nosel")),
          ddl_error=out[:300], grant_error=out2[:300], bc_writer=role_rights("bc_writer"))
    # the owner of the tables (security-42 S-42-05): it may delete and truncate, so it should not be the writing role
    st_o, a_o = test_connection("bc_g1", "bc_owner")
    excess = rights_named(a_o, "This role may also ")
    check("G", "[design 11 'Privileges', 12; security-42 S-42-05] Test connection with the role that owns the tables "
               "warns that it may also DELETE and TRUNCATE every bc_* table and UPDATE bc_event and the history tables "
               "(past rows could be changed through it), and asks for them to be revoked, instead of saying it may write",
          st_o == 200 and a_o.startswith("Connected (TLS mode verify-full). Tables: version 1.")
          and excess == {"DELETE": set(lib.TABLES), "TRUNCATE": set(lib.TABLES), "UPDATE": set(HIST)}
          and "ask a database administrator to revoke these rights." in a_o and "lacks" not in a_o and not writes_ok(a_o),
          answer=a_o, named=excess)
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    blk = lib.add_block(p, "Database (PostgreSQL)")
    lib.fill_db_block(blk, "g-nocreate", "bc_g1", CRED["bc_noupdate"])
    a1 = lib.button_answer(blk, p, "Test connection", r"Connected|Could not connect")
    lib.shoot(s, blk, "R32-G-noupdate")
    check("G", "[design 8, 11 as amended] Test connection with a role that has SELECT and INSERT but no UPDATE names "
               "UPDATE on each of the seven current tables, and nothing else: 'Connected (TLS mode verify-full). Tables: "
               "version 1. This role lacks UPDATE on bc_run_request, ..., bc_source, which the plugin needs to write.'",
          a1.startswith("Connected (TLS mode verify-full). Tables: version 1. This role lacks UPDATE on ")
          and a1.endswith(", which the plugin needs to write.") and rights_named(a1, "This role lacks ") == {"UPDATE": set(UPDATED)}
          and "may also" not in a1, answer=a1, named=rights_named(a1, "This role lacks "))
    blk.locator("input[name='_.schema']").fill("bc_g2")
    lib.pick(blk, "credentialsId", CRED["bc_nocreate"])
    a2 = lib.button_answer(blk, p, "Test connection", r"Connected|Could not connect")
    lib.shoot(s, blk, "R32-G-nocreate")
    check("G", "[design 8] Test connection with a role without CREATE on the empty schema: 'Tables: none yet, and this "
               "role may not create them in schema bc_g2. Ask a database administrator ...'",
          a2 == "Connected (TLS mode verify-full). Tables: none yet, and this role may not create them in schema bc_g2."
                " Ask a database administrator to create the tables, or to grant CREATE on the schema.", answer=a2)
    lib.start_radio(blk, "ALL_RETAINED")
    mark = outbox_mark()
    lib.save_config(p)
    st = {}

    def failing():
        nonlocal st
        st = lib.status("g-nocreate")
        return st.get("kind") == "NOT_DELIVERED"
    lib.poll(failing, timeout=60, interval=1, what="g-nocreate not delivered")
    kind, text = lib.page_status("g-nocreate")[0]
    check("G", "[design 7, 11] saved, the target is 'Not delivered' with SQL state 42501; no table was created; the "
               "status names no held month (it lists only months older than the retention period, 24 months here: design "
               "8 and 10 as amended by SG-D89-11; that nothing is lost is the compare after the grant)",
          st.get("kind") == "NOT_DELIVERED" and st.get("lastFailure") == "SQL state 42501" and kind == "NOT_DELIVERED"
          and "Last failure: SQL state 42501." in text and lib.tables_of("bc_g2") == [] and st.get("held") == []
          and "Holding retention" not in text, status=st, page=text)
    s.done()
    rc, out = psql("GRANT CREATE ON SCHEMA bc_g2 TO bc_nocreate;")
    lib.retry_now("g-nocreate")
    st2 = lib.caught_up("g-nocreate", 120)
    check("G", "[design 7] once the DBA grants CREATE on the schema, Retry now: the tables are created and the target "
               "catches up", rc == 0 and st2.get("caughtUp") and len(lib.tables_of("bc_g2")) == 13, status=st2)
    lib.compare("G", "g-nocreate", "bc_g2", scope_all(mark))
    # e2e-24 F-4 and F-5: the role with exactly design section 11's list (as amended) is the one Test connection calls
    # able to write, and it delivers
    st_w, a_w = test_connection("bc_writer", "bc_writer")
    check("G", "[design 8, 11 as amended; e2e-24 F-5] Test connection with bc_writer, exactly the rights design section "
               "11 names, answers 'Connected (TLS mode verify-full). Tables: version 1; this role may insert and update "
               "them, and may not delete or change past rows.'", st_w == 200 and a_w == MAY_WRITE, answer=a_w)
    since_w = lib.L30.docker_now_iso()
    mark_w = outbox_mark()
    lib.put_target({"name": "g-writer", "schema": "bc_writer", "credentialsId": CRED["bc_writer"]})
    try:
        st3 = settle("g-writer", 90)
        n = q1("SELECT count(*) FROM bc_writer.bc_event")
        check("G", "[design 11 'Privileges' as amended; e2e-24 F-4] the role with exactly design section 11's rights "
                   "delivers: the target catches up and bc_writer has the events", st3.get("kind") == "DELIVERING"
              and st3.get("caughtUp") and n, status=st3, events=n, refused=denied_since(since_w, "bc_writer"))
        if st3.get("caughtUp"):
            lib.compare("G", "g-writer (bc_writer)", "bc_writer", scope_all(mark_w))
    finally:
        lib.remove_target("g-writer")  # it must not hold retention for M
    # a role without SELECT on the version table: named, not "the check failed: SQL state 42501" (e2e-24 UX-4)
    st_v, a_v = test_connection("bc_nosel", "bc_nover")
    check("G", "[design 8, 11 as amended; e2e-24 UX-4] Test connection with a role that lacks only SELECT on "
               "bc_schema_version names it: 'Connected (TLS mode verify-full). Tables: present, version not readable. "
               "This role lacks SELECT on bc_schema_version, which the plugin needs to write.'",
          st_v == 200 and a_v == "Connected (TLS mode verify-full). Tables: present, version not readable. This role "
                                 "lacks SELECT on bc_schema_version, which the plugin needs to write.", answer=a_v)
    # a role without SELECT on bc_event: named by Test connection, not delivered, caught up after the DBA's grant
    st_n, a_n = test_connection("bc_nosel", "bc_nosel")
    check("G", "[design 8, 11 as amended; e2e-24 F-5] Test connection with a role that lacks only SELECT on bc_event "
               "names it: 'Connected (TLS mode verify-full). Tables: version 1. This role lacks SELECT on bc_event, "
               "which the plugin needs to write.'",
          st_n == 200 and a_n == "Connected (TLS mode verify-full). Tables: version 1. This role lacks SELECT on "
                                 "bc_event, which the plugin needs to write.", answer=a_n)
    since_n = lib.L30.docker_now_iso()
    mark_n = outbox_mark()
    lib.put_target({"name": "g-nosel", "schema": "bc_nosel", "credentialsId": CRED["bc_nosel"]})
    try:
        st4 = {}

        def nosel_failing():
            nonlocal st4
            st4 = lib.status("g-nosel")
            return st4.get("kind") == "NOT_DELIVERED"
        lib.poll(nosel_failing, timeout=60, interval=1, what="g-nosel not delivered")
        kind4, text4 = lib.page_status("g-nosel")[0]
        n4 = q1("SELECT count(*) FROM bc_nosel.bc_event")
        check("G", "[design 7, 11] saved with that role, the target is 'Not delivered' with SQL state 42501 and writes no "
                   "event (the server refused the insert into bc_event)",
              st4.get("lastFailure") == "SQL state 42501" and kind4 == "NOT_DELIVERED" and "Last failure: SQL state 42501."
              in text4 and n4 == 0, status=st4, page=text4, events=n4, refused=denied_since(since_n, "bc_nosel"))
        rc5, out5 = psql("GRANT SELECT ON bc_nosel.bc_event TO bc_nosel;")
        st_n2, a_n2 = test_connection("bc_nosel", "bc_nosel")
        lib.retry_now("g-nosel")
        st5 = lib.caught_up("g-nosel", 120)
        check("G", "[design 7, 8; e2e-24 F-5] once the DBA grants SELECT on bc_event, Test connection says the role may "
                   "write, and Retry now: the target catches up",
              rc5 == 0 and a_n2 == MAY_WRITE and st5.get("caughtUp"), answer=a_n2, status=st5)
        lib.compare("G", "g-nosel (after the grant)", "bc_nosel", scope_all(mark_n))
    finally:
        lib.remove_target("g-nosel")


# ---------------------------------------------------------------- H: TLS
def sec_H():
    def tc(host, tls, schema="bc_h"):
        r = api("admin", f"/descriptorByName/{lib.EX}.DatabaseExportTarget/testConnection", "POST",
                data={"host": host, "port": "5432", "database": "audit", "schema": schema, "tlsMode": tls,
                      "credentialsId": CRED["bc_owner"]})
        return lib.text_of(r.text).strip()
    a = {m: tc("export-db-alias", m) for m in ("VERIFY_FULL", "VERIFY_CA", "REQUIRE")}
    check("H", "[design 8] Test connection to export-db-alias (a name not in the server certificate): verify-full "
               "'Could not connect (TLS mode verify-full): SQL state 08006.'; verify-ca and require connect",
          a["VERIFY_FULL"] == "Could not connect (TLS mode verify-full): SQL state 08006."
          and a["VERIFY_CA"].startswith("Connected (TLS mode verify-ca).") and a["REQUIRE"].startswith("Connected (TLS mode require)."),
          answers=a)
    since_c = lib.L30.docker_now_iso()
    st_c, a_c = test_connection("bc_h", "bc_clear")
    time.sleep(1)
    auth = [l for l in lib.pg_log(since_c).splitlines() if "connection authorized" in l and "user=bc_clear" in l]
    check("H", "[design 8, security-42 S-42-02: the password is never sent in clear text] a server that asks bc_clear for "
               "its password in clear text (pg_hba method 'password', over TLS) gets none: Test connection answers "
               "'Could not connect (TLS mode verify-full): SQL state 08004. ...' and the server authorised no connection "
               "of bc_clear", st_c == 200 and a_c.startswith("Could not connect (TLS mode verify-full): SQL state 08004.")
          and not auth, answer=a_c, authorised=auth[:2])
    since_iso = lib.L30.docker_now_iso()
    lib.put_target({"name": "h-alias", "host": "export-db-alias", "schema": "bc_h", "credentialsId": CRED["bc_owner"]})
    st = {}

    def failing():
        nonlocal st
        st = lib.status("h-alias")
        return st.get("kind") == "NOT_DELIVERED"
    lib.poll(failing, timeout=60, interval=1, what="h-alias not delivered")
    kind, text = lib.page_status("h-alias")[0]
    check("H", "[design 7, 8] the verify-full target to the alias is 'Not delivered', last failure SQL state 08006 "
               "(a fixed kind, no certificate text), nothing written", st.get("lastFailure") == "SQL state 08006"
          and "Last failure: SQL state 08006." in text and lib.tables_of("bc_h") == [], status=st, page=text)
    lib.put_target({"name": "h-alias", "host": "export-db-alias", "schema": "bc_h", "credentialsId": CRED["bc_owner"],
                    "tlsMode": "REQUIRE"})
    lib.retry_now("h-alias")
    st2 = lib.caught_up("h-alias", 120)
    conns = [l for l in lib.pg_log(since_iso).splitlines() if "connection authorized" in l and "user=bc_owner" in l]
    check("H", "[design 8] the same target with TLS mode require delivers, and every connection of the owner role "
               "since the target was added used TLS (the server's log)", st2.get("caughtUp") and len(lib.tables_of("bc_h")) == 13 and conns and all("SSL enabled" in l
                                                                                              for l in conns),
          status=st2, connections=conns[:3])
    lib.remove_target("h-alias")
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    before = lib.targets()
    since = lib.now_ms()
    blk = lib.add_block(p, "Database (PostgreSQL)")
    lib.fill_db_block(blk, "h-plain", "bc_h", CRED["bc_owner"], tls="DISABLE")
    check_text = lib.button_answer(blk, p, "Test connection", r"loopback|Connected|Could not")
    lib.start_radio(blk, "NOW")
    p.locator("form[name=config] button[name=Submit]").first.click()
    p.wait_for_load_state("load")
    p.wait_for_timeout(1500)
    body = s.text()
    lib.shoot(s, "#main-panel", "R32-H-disable-refused")
    note("H", "UX: the page shown after the refusal (does it keep the block the administrator typed?)",
         typed_block_shown=p.locator("input[name='_.name'][value='h-plain']").count(),
         blocks_shown=lib.chunks(p).count(), stored_targets=len(lib.targets()),
         banner=re.findall(r"Nothing was saved[^\n]*", body)[:1])
    after = lib.targets()
    cur = lib.cursor_xml("h-plain")
    recs = cfg_changes_since(since, "h-plain")
    reason = "a connection without TLS is accepted only to a loopback address (localhost, 127.0.0.0/8, ::1)"
    check("H", "[SPEC 14 D-89 #2] 'disable' to a non-loopback host: Save is refused with the reason shown "
               "(Record export target 'h-plain': ... loopback ...), nothing stored (no target, no cursor, no record)",
          reason in body and "h-plain" in body and [t["name"] for t in after] == [t["name"] for t in before]
          and cur is None and not recs, shown=re.findall(r"[^\n]*loopback[^\n]*", body)[:2], field_check=check_text,
          targets=[t["name"] for t in after], cursor=cur, records=len(recs))
    s.done()


# ---------------------------------------------------------------- I: newer tables
STOPPED = ("The target is stopped: it makes no further attempt until Retry now, a configuration save or a restart of "
           "Jenkins.")
NEWER = "tables are version 2; this plugin knows 1"


def sec_I():
    """Design section 7 as amended (spec-review-d89 SG-D89-06): a newer bc_schema_version stops the target; it makes no
    further attempt until Retry now, a configuration save or a restart. The target i-newer writes with its own role
    bc_i, so the server log's 'connection authorized: user=bc_i' lines are its attempts and nobody else's: the writer
    opens a connection per attempt after a failure (DatabaseWriter closes it on every failure)."""
    mark = outbox_mark()
    lib.put_target({"name": "i-newer", "schema": "bc_i", "credentialsId": CRED["bc_i"]})
    try:
        lib.caught_up("i-newer", 180)
        psql("INSERT INTO bc_i.bc_schema_version VALUES (2);\n"
             "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'bc_i';")
        # counted after the open connection is gone: every connection after it meets version 2
        time.sleep(1)
        counts0 = lib.counts("bc_i")
        save_job(CFGJOB, "e2e-32 I: a record while the tables are version 2")
        st = {}
        seen = []

        def stopped():
            # the batch on the terminated connection fails first (SQL state 08006 or 57P01); the next attempt connects
            # again and meets the version check
            nonlocal st
            st = lib.status("i-newer")
            if st.get("lastFailure") and st["lastFailure"] not in seen:
                seen.append(st["lastFailure"])
            return st.get("lastFailure") == NEWER and st.get("stopped")
        try:
            lib.poll(stopped, timeout=90, interval=0.5, what="i-newer stopped on the table version")
        except Exception:  # noqa: the checks below say what was seen
            pass
        clock0 = lib.pg_clock()
        failures0 = st.get("failures")
        s = Session("admin", fresh=True)
        s.go(lib.CONFIG)
        p = s.page
        kind, text = lib.status_box(p, "i-newer")
        stop_line = lib.chunk_of(p, "i-newer").locator("[data-batch-control-export-stopped]")
        stop_text = stop_line.first.inner_text().strip() if stop_line.count() else ""
        lib.shoot(s, lib.chunk_of(p, "i-newer"), "R32-I-stopped")
        n1 = lib.counts("bc_i")
        check("I", "[SPEC 14 D-89 #9, design 7 as amended (SG-D89-06)] tables of version 2: the target stops; its block "
                   "says 'Not delivered ... Last failure: tables are version 2; this plugin knows 1.' and, on its own line, "
                   "'The target is stopped: it makes no further attempt until Retry now, a configuration save or a restart "
                   "of Jenkins. Update Batch Control to a version that knows these tables.'; nothing is written (every "
                   "table but the version row the test added keeps its row count)",
              st.get("stopped") is True and st.get("stopReason") == "NEWER_TABLES" and st.get("lastFailure") == NEWER
              and kind == "NOT_DELIVERED" and f"Last failure: {NEWER}." in text
              and stop_text == STOPPED + " Update Batch Control to a version that knows these tables."
              and {k: v for k, v in n1.items() if k != "bc_schema_version"} == {k: v for k, v in counts0.items() if k != "bc_schema_version"},
              status=st, page=text, stopped_line=stop_text, failures_seen=seen, counts_before=counts0, counts_after=n1)
        s.go("/manage/")
        mon = s.page.locator(".jenkins-alert, .alert").filter(has_text="these record export targets are behind")
        items = [" ".join(t.split()) for t in mon.first.locator("li").all_inner_texts()] if mon.count() else []
        mine = [t for t in items if t.startswith("Target i-newer:")]
        lib.shoot(s, mon.first if mon.count() else "#main-panel", "R32-I-monitor-stopped")
        check("I", "[design 7 'Warning' as amended (SG-D89-06)] the behind warning lists the stopped target at once, before "
                   "three batches fail in a row: 'Target i-newer: not delivered since <time> (N batches in a row). Last "
                   "failure: tables are version 2; this plugin knows 1. Failing for <length>. The target is stopped: ...'",
              (failures0 or 0) < 3 and len(mine) == 1
              and re.match(r"^Target i-newer: not delivered since .+ \((1 batch failed|\d+ batches in a row)\)\. Last failure: "
                           + re.escape(NEWER) + r"\.( Failing for " + SPAN + r"\.)? " + re.escape(STOPPED) + "$", mine[0])
              is not None, failures=failures0, line=mine[0] if mine else None, items=items)
        # no attempt while stopped: a writer that only backed off would try again within 2 s (after one failure) or 10 s
        # (after two), and within 1 min after three; the window covers the next step with room to spare
        window = 30 if (failures0 or 0) <= 2 else 75
        time.sleep(window)
        clock1 = lib.pg_clock()
        logins = lib.pg_logins("bc_i", clock0, clock1)
        act = qj("SELECT pid, state FROM pg_stat_activity WHERE usename = 'bc_i'")
        st1 = lib.status("i-newer")
        check("I", f"[design 7 as amended (SG-D89-06)] while stopped the target makes no attempt: in {window} s after it "
                   "stopped the server authorised no connection of bc_i (its log), bc_i has no open connection "
                   "(pg_stat_activity), and the status still counts the same failures",
              not logins and not act and st1.get("stopped") is True and st1.get("failures") == failures0,
              window_s=window, logins=logins[:3], activity=act, failures_before=failures0, failures_after=st1.get("failures"),
              clock=[clock0, clock1])
        # Retry now in the browser: exactly one attempt, then stopped again
        s.go(lib.CONFIG)
        p = s.page
        retry = lib.chunk_of(p, "i-newer").get_by_role("button", name="Retry now")
        clock2 = lib.pg_clock()
        with p.expect_navigation(timeout=30000):
            retry.click()
        p.wait_for_load_state("load")
        st2 = {}

        def again():
            nonlocal st2
            st2 = lib.status("i-newer")
            return st2.get("stopped") and (st2.get("failures") or 0) > (failures0 or 0)
        try:
            lib.poll(again, timeout=30, interval=0.5, what="i-newer stopped again after Retry now")
        except Exception:  # noqa: the check below says what was seen
            pass
        time.sleep(15)
        clock3 = lib.pg_clock()
        logins2 = lib.pg_logins("bc_i", clock2, clock3)
        st3 = lib.status("i-newer")
        kind3, text3 = lib.page_status("i-newer")[0]
        check("I", "[design 7 as amended (SG-D89-06)] Retry now in the browser makes exactly one attempt: the server "
                   "authorised exactly one connection of bc_i from the press until 15 s after the target stopped again, the "
                   "failures in a row went up by one, and the target is stopped again with the same sentence",
              len(logins2) == 1 and st3.get("stopped") is True and st3.get("failures") == (failures0 or 0) + 1
              and st3.get("lastFailure") == NEWER and STOPPED in text3,
              logins=logins2[:3], failures_before=failures0, status=st3, page=text3, clock=[clock2, clock3])
        s.done()
        psql("DELETE FROM bc_i.bc_schema_version WHERE version = 2;")
        lib.retry_now("i-newer")
        st4 = lib.caught_up("i-newer", 60)
        kind4, text4 = lib.page_status("i-newer")[0]
        check("I", "back to version 1, Retry now: the target delivers again and no longer says it is stopped",
              st4.get("caughtUp") and not st4.get("stopped") and kind4 == "DELIVERING" and "stopped" not in text4,
              status=st4, page=text4)
        lib.compare("I", "i-newer (after)", "bc_i", scope_all(mark))
    finally:
        lib.remove_target("i-newer")


# ---------------------------------------------------------------- J: webhook
def sec_J():
    good = lib.secret_token()
    url = "https://export-receiver:8443/export/main"
    S["secrets"] += [("webhook signing secret", good)]
    lib.ensure_secret_text("r32-hook-url", url, "e2e-32 webhook URL")
    lib.ensure_secret_text("r32-hook-secret", good, "e2e-32 webhook signing secret")
    lib.ensure_secret_text("r32-hook-plain", "http://export-receiver:8001/export/plain", "e2e-32 plain http URL")
    lib.ensure_secret_text("r32-hook-global", url, "e2e-32 webhook URL, scope Global", scope="GLOBAL")
    chk = {f"{m} {v}": lib.text_of(api("admin", f"/descriptorByName/{lib.EX}.WebhookExportTarget/{m}", "POST",
                                        data={"value": v}).text).strip()
           for m, v in (("checkCredentialsId", "r32-hook-global"), ("checkCredentialsId", "r32-hook-url"),
                        ("checkSigningCredentialsId", "r32-hook-secret"))}
    check("J", "[security-42 S-42-05] the webhook's credential fields warn about a credential of scope Global ('This "
               "credential has scope Global, so any job can read it. Use a credential with scope System.') and accept "
               "the URL and the signing secret of scope System without a word",
          chk["checkCredentialsId r32-hook-global"] == HOOK_GLOBAL_WARNING and chk["checkCredentialsId r32-hook-url"] == ""
          and chk["checkSigningCredentialsId r32-hook-secret"] == "", answers=chk)
    r1 = lib.put_target({"kind": "webhook", "name": "hook-nosig", "credentialsId": "r32-hook-url",
                         "signingCredentialsId": None})
    r2 = lib.put_target({"kind": "webhook", "name": "hook-plain", "credentialsId": "r32-hook-plain",
                         "signingCredentialsId": "r32-hook-secret"})
    check("J", "[SPEC 14 D-89 #2] a webhook target without a signing secret and one whose URL is http to a "
               "non-loopback host are refused (nothing stored)", r1.startswith("REFUSED") and r2.startswith("REFUSED")
          and not any(t["name"].startswith("hook-") for t in lib.targets()), no_signing=r1, plain_http=r2)
    # the name names the cursor file (design 8; security-42 S-42-03): letters, digits, '.', '-', '_', no leading '.',
    # no Windows device name, unique without case
    bad = {n: lib.put_target({"kind": "webhook", "name": n, "credentialsId": "r32-hook-url",
                              "signingCredentialsId": "r32-hook-secret", "enabled": False, "startPoint": "NOW"})
           for n in ("r32 space", ".r32-dot", "CON", "nul.r32", "AUDIT-MAIN")}
    names_after = [t["name"] for t in lib.targets()]
    for n in bad:
        if n in names_after:  # a build that accepted it: it must not stay (a paused target holds retention)
            lib.remove_target(n)
    check("J", "[design 8 'Name: unique, ASCII. It names the cursor file'; security-42 S-42-03] names with a space, a "
               "leading '.', a Windows device name (CON, nul.r32) or another target's name in other case are refused, "
               "nothing stored", all(v.startswith("REFUSED") for v in bad.values())
          and not [n for n in names_after if n in bad], answers={k: v[:160] for k, v in bad.items()})
    lib.rctl("reset", "POST")
    lib.rctl("secret", "POST", value="wrong-" + lib.secret_token(6))
    lib.rctl("default", "POST", code="204")
    since = lib.now_ms()
    res = lib.put_target({"kind": "webhook", "name": "hook", "credentialsId": "r32-hook-url",
                          "signingCredentialsId": "r32-hook-secret", "startPoint": "NOW"})
    S["created"]["hook"] = since
    mark = stream_mark()
    st = {}

    def failing():
        nonlocal st
        st = lib.status("hook")
        return st.get("kind") == "NOT_DELIVERED" and (st.get("failures") or 0) >= 2
    lib.poll(failing, timeout=60, interval=1, what="hook: two 401s")
    d = lib.deliveries()
    ids = [[e["eventId"] for e in (x["body"] or {}).get("events", [])] for x in d]
    check("J", "[design 7] the receiver with another secret: every POST failed its check (401), the same batch was "
               "sent again, the target is 'Not delivered' with 'HTTP 401'",
          "hook" in res and len(d) >= 2 and all(not x["verified"] and x["answered"] == 401 for x in d)
          and ids[0] and ids[0] == ids[1] and st.get("lastFailure") == "HTTP 401", posts=len(d),
          status=st, first_ids=ids[0][:3] if ids else None, gaps=[round((d[i]["t"] - d[i - 1]["t"]) / 1000, 1)
                                                                  for i in range(1, len(d))])
    lib.rctl("secret", "POST", value=good)
    lib.retry_now("hook")
    st2 = lib.caught_up("hook", 120)
    d = lib.deliveries()
    ok = [x for x in d if x["answered"] == 204]
    inst = gv("return jenkins.model.Jenkins.get().legacyInstanceId")
    root = gv("return jenkins.model.Jenkins.get().rootUrl")
    bad_shape = []
    for x in ok:
        b = x["body"] or {}
        if set(b) != {"schema", "source", "target", "events"} or b.get("schema") != 1 or b.get("target") != "hook" \
                or b.get("source") != {"instanceId": inst, "rootUrl": root}:
            bad_shape.append({k: b.get(k) for k in ("schema", "source", "target")})
        for e in b.get("events", []):
            if not {"eventId", "category", "entity", "key", "op", "at", "data"} <= set(e) \
                    or e["category"] not in ("RUN", "CHANGE", "REQUEST", "ENTITY") \
                    or e["op"] not in ("APPEND", "UPSERT", "DELETE", "SNAPSHOT") \
                    or not re.match(r"^((runs|changes|entities)/\d{4}-\d{2}/\d{12}-[0-9a-f]{8}|snapshot/[A-Za-z]+/.+/[0-9a-f]{16})$",
                                    e["eventId"]):
                bad_shape.append(e.get("eventId"))
    hdr = ok[0]["h"] if ok else {}
    check("J", "[design 6, 7] with the right secret: delivered (204), each body {schema 1, source {instanceId, rootUrl}, "
               "target, events} with the fields of design 6, headers Event export, a Delivery uuid, a Timestamp; every "
               "signature verified by the receiver and here (HMAC-SHA256 over timestamp.body)",
          st2.get("caughtUp") and ok and not bad_shape and all(x["verified"] and lib.hmac_ok(good, x) for x in ok)
          and hdr.get("x-batch-control-event") == "export"
          and re.match(r"^[0-9a-f-]{36}$", hdr.get("x-batch-control-delivery", "")) is not None
          and re.match(r"^\d+$", hdr.get("x-batch-control-timestamp", "")) is not None,
          delivered_posts=len(ok), events=sum(len(x["body"]["events"]) for x in ok), bad=bad_shape[:5],
          headers={k: v for k, v in hdr.items() if k.startswith("x-batch")}, status=st2)
    sent = {e["eventId"] for x in ok for e in x["body"]["events"]}
    lines = [l for l in lib.stream_lines() if l["offset"] >= mark.get(l["stream"], {}).get(l["month"], 0)
             or l["month"] not in mark.get(l["stream"], {})]
    miss = [l["id"] for l in lines if l["id"] not in sent]
    snaps = [i for i in sent if i.startswith("snapshot/")]
    opens = [e for e in lib.entities_now() if e["open"]]
    snap_keys = {i.split("/", 2)[2].rsplit("/", 1)[0] for i in snaps}  # snapshot/<entity>/<key, may hold '/'>/<hash>
    check("J", "[SPEC 14 D-89 #1, #3] the webhook (From now) received every record appended since it was added and a "
               "snapshot of every open entity", not miss and all(e["key"] in snap_keys for e in opens),
          lines=len(lines), missing=miss[:5], snapshots=len(snaps), open_entities=len(opens),
          open_missing=[e["key"] for e in opens if e["key"] not in snap_keys][:5])
    # 503 then 204
    for code, extra in (("503", {}), ("429", {"retryAfter": "7"})):
        lib.caught_up("hook", 60)
        lib.rctl("reset", "POST")
        lib.rctl("queue", "POST", codes=code, **extra)
        save_job(CFGJOB, f"e2e-32 J: a record for the {code}")
        lib.poll(lambda: [x for x in lib.deliveries() if x["answered"] == 204], timeout=60, interval=1,
                 what=f"delivered after {code}")
        d = lib.deliveries()
        first = [x for x in d if x["answered"] == int(code)]
        then = [x for x in d if x["answered"] == 204]
        gap = round((then[0]["t"] - first[0]["t"]) / 1000, 2) if first and then else None
        same = first and then and [e["eventId"] for e in first[0]["body"]["events"]] == \
            [e["eventId"] for e in then[0]["body"]["events"]][:len(first[0]["body"]["events"])]
        if code == "503":
            check("J", "[design 7] a 503 is sent again (the same batch) after the first backoff (2 s) and then delivered",
                  first and then and same and 1.5 <= gap <= 15, gap_s=gap, posts=[(x["answered"], len(x["body"]["events"]))
                                                                                   for x in d])
        else:
            check("J", "[design 7] a 429 with Retry-After 7 is sent again only after the 7 seconds (the backoff alone "
                       "would be 2 s) and then delivered", first and then and same and 6.5 <= gap <= 20,
                  gap_s=gap, posts=[(x["answered"], x["retry_after"]) for x in d])
    # Send test batch in the browser
    lib.rctl("reset", "POST")
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    blk = lib.chunk_of(p, "hook")
    ans = lib.button_answer(blk, p, "Send test batch", r"HTTP|Could not send")
    lib.shoot(s, blk, "R32-J-test-batch")
    s.done()
    d = lib.deliveries()
    t = [x for x in d if x["h"].get("x-batch-control-event") == "export-test"]
    check("J", "[design 8] Send test batch shows 'HTTP 204: the receiver accepted the test batch.'; the receiver got one "
               "signed POST with X-Batch-Control-Event export-test and \"events\": []",
          ans == "HTTP 204: the receiver accepted the test batch." and len(t) == 1 and t[0]["body"]["events"] == []
          and t[0]["body"]["schema"] == 1 and t[0]["verified"] and lib.hmac_ok(good, t[0]), answer=ans,
          body=t[0]["body"] if t else None)
    log = jenkins_log()
    check("J", "[SPEC 14 D-89 #8] the webhook URL and the signing secret appear neither on the configuration page nor "
               "in the Jenkins log", url not in api("admin", lib.CONFIG).text and url not in log and not secrets_in(log),
          url_in_log=url in log, secrets=secrets_in(log))
    S["secrets"].append(("webhook URL", url))


# ---------------------------------------------------------------- L: resend
def sec_L():
    mo = S["mo"]
    lib.caught_up("audit-main")
    mark = stream_mark()
    lib.caught_up("audit-main")
    before = {r["id"]: r for r in qj("SELECT event_id AS id, written_at FROM bc_main.bc_event")}
    hist0 = {t: q1(f"SELECT count(*) FROM bc_main.{t}") for t in ("bc_run", "bc_change", "bc_request_transition")}
    cur0 = {t: qj(f"SELECT {'job_full_name' if t == 'bc_activation_state' else 'id'} AS k, "
                  f"{'activated::text' if t == 'bc_activation_state' else ('(revoked_at IS NOT NULL)::text' if t == 'bc_grant' else 'status')} AS v"
                  f" FROM bc_main.{t}") for t in CUR}
    since = lib.now_ms()
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    lib.chunk_of(p, "audit-main").get_by_role("button", name="Resend…").click()
    dlg = p.locator("dialog[open]")
    dlg.wait_for(state="visible")
    title = dlg.locator(".jenkins-dialog__title").first.inner_text().strip() if dlg.locator(".jenkins-dialog__title").count() \
        else dlg.inner_text().split("\n")[0]
    opts = dlg.locator("select[name=month] option").evaluate_all("os => os.map(o => o.value)")
    dlg.locator("select[name=month]").select_option(mo["m1"])
    lib.shoot(s, dlg, "R32-L-resend-dialog")
    if lib.DOC_IMAGES:
        lib.frame_and_write(p, "record-export-resend", [dlg.locator("select[name=month]")], dlg, pad=(24, 24))
    with p.expect_navigation(timeout=30000):
        dlg.get_by_role("button", name="Resend").click()
    p.wait_for_load_state("load")
    s.done()
    check("L", "[design 9] the Resend dialog: title 'Resend records to audit-main?', the retained months to choose from",
          title == "Resend records to audit-main?" and all(m in opts for m in (mo["m2"], mo["m1"], mo["m"])),
          title=title, months=opts)
    recs = cfg_changes_since(since, "resend from")
    check("L", "[design 9] one CONFIG_CHANGE by admin: 'Record export target audit-main: resend from M-1'",
          [(r["user"], r["target"], r["detail"]) for r in recs] == [("admin", "batch-control-configuration",
                                                                     f"Record export target audit-main: resend from {mo['m1']}")],
          records=[(r["user"], r["target"], r["detail"]) for r in recs])
    lib.poll(lambda: lib.status("audit-main").get("kind") == "DELIVERING" and lib.status("audit-main").get("caughtUp")
             and not lib.status("audit-main").get("backfill"), timeout=150, interval=2, what="resend done")
    after = {r["id"]: r for r in qj("SELECT event_id AS id, written_at FROM bc_main.bc_event")}
    changed = [i for i in before if i not in after or after[i]["written_at"] != before[i]["written_at"]]
    lines = {l["id"]: l for l in lib.stream_lines()}
    new = [i for i in after if i not in before]
    mark_a = S["mark_A"]  # the outbox when audit-main was added: its outbox cursor started there (design 9)

    def sent_before(line):
        if line["stream"] != "entities":
            return True  # Everything retained: every run and change line was in scope
        if line["month"] in mark_a:
            return line["offset"] >= mark_a[line["month"]]
        return not mark_a or line["month"] > max(mark_a)
    # a resend rewinds the outbox cursor too (design 9 step 1), so outbox lines from before the target existed arrive now
    new_old_lines = [i for i in new if i in lines and sent_before(lines[i])
                     and lines[i]["offset"] < mark.get(lines[i]["stream"], {}).get(lines[i]["month"], 0)]
    new_other = [i for i in new if i not in lines and not i.startswith("snapshot/")]
    check("L", "[SPEC 14 D-89 #9, design 9, 11] after the resend no row is duplicated or rewritten: every event row "
               "kept its written_at, no new row for a line sent before the resend; new rows only for lines appended "
               "since and for snapshots of entities that changed since their last snapshot",
          not changed and not new_old_lines and not new_other, changed=changed[:5], new_rows=len(new),
          new_for_old_lines=new_old_lines[:5], unexplained=new_other[:5])
    lib.compare("L", "audit-main", "bc_main", scope_all(S["mark_A"]))
    cur1 = {t: qj(f"SELECT {'job_full_name' if t == 'bc_activation_state' else 'id'} AS k, "
                  f"{'activated::text' if t == 'bc_activation_state' else ('(revoked_at IS NOT NULL)::text' if t == 'bc_grant' else 'status')} AS v"
                  f" FROM bc_main.{t}") for t in CUR}
    lost = {t: [r for r in cur0[t] if r not in cur1[t]] for t in CUR}
    check("L", "[design 11] the current tables kept every row with its state (rows may only be added for entities "
               "created since)", not any(lost.values()), lost={t: v[:3] for t, v in lost.items() if v},
          history_before=hist0)
    # the webhook over REST: its M-1 events arrive (it started From now, so it never had them)
    lib.caught_up("hook", 60)
    lib.rctl("reset", "POST")
    r400 = api("admin", lib.CONFIG + "exportResend", "POST", data={"target": "hook", "month": "2026-13"})
    r400b = api("admin", lib.CONFIG + "exportResend", "POST", data={"target": "hook", "month": "2001-01"})
    r404 = api("admin", lib.CONFIG + "exportResend", "POST", data={"target": "no-such-target", "month": mo["m1"]})
    r302 = api("admin", lib.CONFIG + "exportResend", "POST", data={"target": "hook", "month": mo["m1"]})
    check("L", "[design 9] exportResend refuses a malformed and a non-retained month (400 'Choose a retained month, "
               "written YYYY-MM.') and an unknown target (404); a retained month is accepted (redirect)",
          r400.status_code == 400 and r400b.status_code == 400 and "Choose a retained month, written YYYY-MM." in r400.text
          and r404.status_code == 404 and r302.status_code in (302, 303),
          codes=[r400.status_code, r400b.status_code, r404.status_code, r302.status_code])
    lib.poll(lambda: lib.status("hook").get("caughtUp") and not lib.status("hook").get("backfill")
             and lib.deliveries(), timeout=150, interval=2, what="hook resend done")
    got = {e["eventId"] for x in lib.deliveries() if x["answered"] == 204 for e in x["body"]["events"]}
    m1 = [l["id"] for l in lib.stream_lines() if l["month"] == mo["m1"]]
    check("L", "[design 9] the webhook target resent from M-1 receives every record of M-1 (which its start point "
               "'From now' had left out)", m1 and all(i in got for i in m1), m1_lines=len(m1),
          missing=[i for i in m1 if i not in got][:5], received=len(got))


# ---------------------------------------------------------------- N: permissions
def sec_N():
    s = Session(MGR, fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    table = p.locator("[data-batch-control-export-targets=read-only]")
    entry = table.locator("xpath=ancestor::div[contains(@class,'jenkins-form-item')][1]")
    heads = table.locator("th").all_inner_texts() if table.count() else []
    rows = table.locator("tbody tr").evaluate_all("rs => rs.map(r => [...r.cells].map(c => c.innerText.trim()))") \
        if table.count() else []
    inputs = entry.locator("input, select, textarea, button").count() if entry.count() else -1
    html = p.content()
    lib.shoot(s, entry.first if entry.count() else "#main-panel", "R32-N-read-only")
    if lib.DOC_IMAGES and entry.count():
        lib.frame_and_write(p, "record-export-read-only", [table], entry.first, pad=(16, 16))
    names = {t["name"]: t for t in lib.targets()}
    byname = {r[0]: r for r in rows}
    hint = "Only a Jenkins administrator (Overall/Administer) can add, change, remove or resend record export targets."
    check("N", "[SPEC 14 D-89 #8, design 8] a BatchControl/Manage holder sees the read-only table (Name, Kind, Status, "
               "Records, Diffs and console tails, Start point, Last delivered), one row per target with its kind and "
               "start point, the administrator-only sentence, no input or button, no credential, URL or secret",
          heads == ["Name", "Kind", "Status", "Records", "Diffs and console tails", "Start point", "Last delivered"]
          and set(byname) == set(names) and byname.get("audit-main", [None] * 7)[1] == "Database"
          and byname.get("hook", [None] * 7)[1] == "Webhook" and byname.get("audit-main", [None] * 7)[5] == "Everything retained"
          and ("f-now" not in names or byname.get("f-now", [None] * 7)[5] == "From now")
          and ("audit-diffs" not in names or byname.get("audit-diffs", [None] * 7)[4] == "Included")
          and hint in entry.first.inner_text() and inputs == 0 and not secrets_in(html)
          and not any(c in html for c in list(CRED.values()) + [GLOBAL_CRED, "r32-hook-url", "r32-hook-secret"]),
          headers=heads, rows=rows, inputs=inputs, secrets=secrets_in(html),
          hint_shown=hint in (entry.first.inner_text() if entry.count() else ""))
    s.done()
    since = lib.now_ms()
    lib.rctl("reset", "POST")
    codes = {
        "exportRetry": api(MGR, lib.CONFIG + "exportRetry", "POST", data={"target": "audit-main"}).status_code,
        "exportResend": api(MGR, lib.CONFIG + "exportResend", "POST", data={"target": "audit-main",
                                                                             "month": S["mo"]["m1"]}).status_code,
        "testConnection": api(MGR, f"/descriptorByName/{lib.EX}.DatabaseExportTarget/testConnection", "POST",
                              data={"host": "export-db", "port": "5432", "database": "audit", "schema": "bc_main",
                                    "tlsMode": "VERIFY_FULL", "credentialsId": CRED["bc_owner"]}).status_code,
        "sendTestBatch": api(MGR, f"/descriptorByName/{lib.EX}.WebhookExportTarget/sendTestBatch", "POST",
                             data={"credentialsId": "r32-hook-url", "signingCredentialsId": "r32-hook-secret"}).status_code,
    }
    time.sleep(2)
    check("N", "[SPEC 14 D-89 #8] as manager, exportRetry, exportResend, testConnection and sendTestBatch answer 403 and "
               "change nothing (no resend record, no POST at the receiver)", set(codes.values()) == {403}
          and not cfg_changes_since(since, "resend from") and not lib.deliveries(), codes=codes)
    gets = {"exportRetry": api("admin", lib.CONFIG + "exportRetry?target=audit-main").status_code,
            "exportResend": api("admin", lib.CONFIG + f"exportResend?target=audit-main&month={S['mo']['m1']}").status_code,
            "testConnection": api("admin", f"/descriptorByName/{lib.EX}.DatabaseExportTarget/testConnection").status_code,
            "sendTestBatch": api("admin", f"/descriptorByName/{lib.EX}.WebhookExportTarget/sendTestBatch").status_code}
    nocrumb = {"exportRetry": api("admin", lib.CONFIG + "exportRetry", "POST", data={"target": "audit-main"},
                                  crumb=False).status_code,
               "exportResend": api("admin", lib.CONFIG + "exportResend", "POST", data={"target": "audit-main",
                                   "month": S["mo"]["m1"]}, crumb=False).status_code}
    check("N", "[CLAUDE.md, design 12] as admin, GET answers 405 and a POST without a crumb 403; nothing was resent",
          set(gets.values()) == {405} and set(nocrumb.values()) == {403} and not cfg_changes_since(since, "resend from"),
          get=gets, no_crumb=nocrumb)


# ---------------------------------------------------------------- M: retention hold
def sec_M():
    mo = S["mo"]
    mark = outbox_mark()
    lib.put_target({"name": "m-held", "schema": "bc_m", "credentialsId": CRED["bc_owner"]})
    lib.caught_up("m-held", 180)
    lib.compare("M", "m-held", "bc_m", scope_all(mark))
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    blk = lib.chunk_of(p, "m-held")
    box = blk.locator("input[name='_.enabled']")
    if box.is_checked():
        box.locator("xpath=following-sibling::label").first.click()
    lib.save_config(p)
    s.go(lib.CONFIG)
    kind, text = lib.status_box(s.page, "m-held")
    check("M", "[design 8] unticking Enabled and saving pauses m-held: 'Paused. Nothing is sent. The target keeps its "
               "position.'", kind == "PAUSED" and text.startswith("Paused.") and "Nothing is sent. The target keeps its "
          "position." in text, kind=kind, text=text, enabled=[t["enabled"] for t in lib.targets() if t["name"] == "m-held"])
    s.done()
    counts_m = lib.counts("bc_m")

    def flows():
        st = save_job(CFGJOB, "e2e-32 M: a late record of M-2")[0]
        ap = append_run(OLD, 3, mo["t2"] + 120000)
        return st, ap
    lib.at_clock(mo["t2"] + 3600000, flows)
    others = [t["name"] for t in lib.targets() if t["name"] != "m-held"]
    ups = all_caught_up(others)
    held24 = lib.held_months()
    set_config_retention(1)
    held = lib.held_months()
    st_h = lib.status("m-held")
    check("M", "precondition: new records in M-2 that every other target received; at 24 months' retention no month is "
               "named held (none is older than the period: design 10 as amended, SG-D89-11); at 1 month exactly M-2 is "
               "held, by m-held only",
          all(v[1] for v in ups.values()) and held24 == {} and held == {mo["m2"]: ["m-held"]}
          and st_h.get("held") == [mo["m2"]], held_at_24=held24, held_at_1=held, status_held=st_h.get("held"), others=ups)
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    line = s.page.locator("[data-batch-control-export-held]")
    ltext = line.first.inner_text().strip() if line.count() else ""
    kind_h, text_h = lib.status_box(s.page, "m-held")
    check("M", "[design 8 as amended; USER-GUIDE 'Holding retention for 2026-10.'] the paused target's block adds the line "
               "'Holding retention for M-2.' (the months older than the retention period it keeps)",
          kind_h == "PAUSED" and f"Holding retention for {mo['m2']}." in text_h, kind=kind_h, text=text_h)
    s.go("/manage/")
    mon = s.page.locator(".jenkins-alert, .alert").filter(has_text="retention is keeping records")
    mtext = mon.first.inner_text() if mon.count() else ""
    items = [" ".join(t.split()) for t in mon.first.locator("li").all_inner_texts()] if mon.count() else []
    lib.shoot(s, mon.first if mon.count() else "#main-panel", "R32-M-monitor-held")
    if lib.DOC_IMAGES and mon.count():
        lib.frame_and_write(s.page, "record-export-monitor-held",
                            [mon.first.locator("li").filter(has_text=f"Retention is keeping {mo['m2']}")],
                            mon.first, pad=(16, 16))
    s.done()
    sentence = f"Retention is keeping {mo['m2']} for record export target m-held, which has not received it yet."
    check("M", "[SPEC 14 D-89 #6, design 10; the warning's sentences as amended (SG-D89-11)] with retention 1 month: the "
               "line under 'Retention period' and the retention-held warning on Manage Jenkins say the same sentence, "
               "'Retention is keeping M-2 for record export target m-held, which has not received it yet.', the warning "
               "has exactly that item and 'To accept the gap, remove the target.', and names no other target",
          ltext == sentence and items == [sentence] and "To accept the gap, remove the target." in mtext
          and not any(f"target {n}" in mtext for n in others), line=ltext, items=items, monitor=mtext[:600])
    since = lib.now_ms()
    run_retention()
    files = lib.stream_sizes()
    ret = [r for r in lib.records(["RETENTION"], since=since)]
    check("M", "[SPEC 14 D-89 #6] the retention work keeps M-2's run and change files (held) and records no deletion "
               "of M-2", f"runs/{mo['m2']}" in files and f"changes/{mo['m2']}" in files
          and not [r for r in ret if r["target"] == mo["m2"]], files=sorted(files), retention_records=ret)
    db_m2 = q1(f"SELECT count(*) FROM bc_main.bc_event WHERE stream_month = '{mo['m2']}'")
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    blk = lib.chunk_of(p, "m-held")
    blk.locator(".repeatable-delete").first.click()
    dlg = p.locator("dialog[open]")
    dlg.wait_for(state="visible")
    dtext = dlg.inner_text()
    lib.shoot(s, dlg, "R32-M-remove-dialog")
    dlg.get_by_role("button", name="Remove").click()
    # the block fades out before it leaves the form; a save during the fade would still send it
    lib.poll(lambda: lib.chunk_of(p, "m-held").count() == 0, timeout=10, interval=0.3, what="block removed")
    since2 = lib.now_ms()
    lib.save_config(p)
    s.done()
    check("M", "[design 10] the remove confirmation: 'Remove target m-held?', the hold on M-2 is released at the next "
               "retention run, its tables and rows in the database stay",
          "Remove target m-held?" in dtext and f"the retention hold on {mo['m2']} is released at the next retention run" in dtext
          and "Its tables and rows in the database stay." in dtext and "Records it has not received yet will not be sent." in dtext,
          dialog=dtext[:700])
    recs = cfg_changes_since(since2, "m-held")
    check("M", "[design 9, 10] after Save m-held is gone, its cursor file deleted, one CONFIG_CHANGE; its tables and rows "
               "in bc_m are untouched", "m-held" not in [t["name"] for t in lib.targets()] and lib.cursor_xml("m-held") is None
          and len(recs) == 1 and lib.counts("bc_m") == counts_m, records=[r["detail"][-300:] for r in recs],
          targets=[t["name"] for t in lib.targets()],
          counts=lib.counts("bc_m"))
    since3 = lib.now_ms()
    run_retention()
    files = lib.stream_sizes()
    ret = lib.records(["RETENTION"], since=since3)
    check("M", "[SPEC 14 D-89 #6, design 10] the next retention run deletes M-2 (files gone, a RETENTION record names "
               "it); the database keeps its M-2 rows (retention deletes are not exported)",
          f"runs/{mo['m2']}" not in files and f"changes/{mo['m2']}" not in files
          and [r for r in ret if r["target"] == mo["m2"]]
          and q1(f"SELECT count(*) FROM bc_main.bc_event WHERE stream_month = '{mo['m2']}'") == db_m2 and db_m2,
          files=sorted(files), retention=[(r["target"], r["detail"][:120]) for r in ret], db_m2_rows=db_m2)
    set_config_retention(24)
    check("M", "the monitor is gone once nothing is held", "retention is keeping records" not in lib.monitor_text())


def set_config_retention(months_):
    lib.set_config(retentionMonths=str(months_))
    return lib.config("retentionMonths")


# ---------------------------------------------------------------- K and O: restart with a lost cursor and a JCasC file
def casc_doc(extra):
    def entry(t):
        if t["kind"] == "DatabaseExportTarget":
            e = {k: t[k] for k in ("name", "host", "port", "database", "schema", "tlsMode", "credentialsId", "categories",
                                   "includeDiffs", "startPoint", "enabled")}
            if t.get("startMonth"):
                e["startMonth"] = t["startMonth"]
            return {"database": e}
        return {"webhook": {k: t[k] for k in ("name", "credentialsId", "signingCredentialsId", "categories",
                                              "includeDiffs", "startPoint", "enabled")}}
    return json.dumps({"unclassified": {"batchControl": {"exportTargets": [entry(t) for t in lib.targets()] + extra}}},
                      indent=1)


def stop_start(kill=False):
    """Stops Jenkins: `docker stop` (graceful, up to 180 s) or, with `kill`, `docker kill -s KILL` after the coverage
    dump. The caller does what it needs while Jenkins is down and starts it again itself. Returns (rc, docker's output)."""
    if kill:
        lib.jacoco_dump()
        rc, out = lib.docker("kill", "-s", "KILL", lib.CONTAINER)
    else:
        rc, out = lib.docker("stop", "-t", "180", lib.CONTAINER, timeout=240)
    return rc, out


def sec_K():
    mo = S["mo"]
    mark = outbox_mark()
    lib.put_target({"name": "k-lost", "schema": "bc_k", "credentialsId": CRED["bc_k"]})
    lib.caught_up("k-lost", 180)
    lib.compare("K", "k-lost (before the restart)", "bc_k", scope_all(mark))
    k0 = lib.counts("bc_k")
    oldest = stored_months()[0]
    casc = {"database": {"name": "casc-db", "host": "export-db", "port": 5432, "database": "audit", "schema": "bc_casc",
                         "tlsMode": "VERIFY_FULL", "credentialsId": CRED["bc_owner"], "startPoint": "FROM_MONTH",
                         "startMonth": mo["m"]}}
    doc = casc_doc([casc])
    p = subprocess.run(["docker", "exec", "-i", lib.CONTAINER, "sh", "-c", f"cat > {CASC_FILE}"], input=doc, text=True,
                       capture_output=True)
    starts0 = {t["name"]: (t["startPoint"], t.get("startMonth")) for t in lib.targets()}
    cursors0 = {t["name"]: re.search(r"<createdAt>([^<]+)</createdAt>", lib.cursor_xml(t["name"]) or "")
                for t in lib.targets()}
    cursors0 = {k: v.group(1) if v else None for k, v in cursors0.items()}
    S["cursors0"] = cursors0
    since_k = lib.now_ms()  # nothing changes the configuration between here and the stop
    rc, out = stop_start()
    vol = volume_of(lib.CONTAINER, "/var/jenkins_home")
    img = lib.docker("inspect", "-f", "{{.Config.Image}}", lib.CONTAINER)[1].strip()
    rm = subprocess.run(["docker", "run", "--rm", "--user", "1000", "--entrypoint", "sh", "-v", f"{vol}:/h", img, "-c",
                         "rm /h/batch-control/export/targets/k-lost.xml && ls /h/batch-control/export/targets"],
                        capture_output=True, text=True, timeout=120)
    psql("ALTER ROLE bc_k NOLOGIN;")
    t0 = time.time()
    since_iso = lib.L30.docker_now_iso()
    lib.docker("start", lib.CONTAINER)
    waited = lib.ready()
    S["t_restart_K"] = round(time.time() - t0, 1)
    check("K", "precondition: the casc file written, Jenkins stopped, k-lost's cursor file deleted while it was down, "
               "Jenkins up again", p.returncode == 0 and rc == 0 and rm.returncode == 0 and "k-lost.xml" not in rm.stdout
          and waited is not None, stop=out, rm=(rm.stdout + rm.stderr)[-300:], ready_s=waited)
    st = {}

    def lost():
        nonlocal st
        st = lib.status("k-lost")
        return st.get("lost")
    lib.poll(lost, timeout=90, interval=1.5, what="k-lost position lost")
    s = Session("admin", fresh=True)
    s.go("/manage/")
    mon = s.page.locator(".jenkins-alert, .alert").filter(has_text="lost its position")
    mtext = mon.first.inner_text() if mon.count() else ""
    lib.shoot(s, mon.first if mon.count() else "#main-panel", "R32-K-monitor-lost")
    if lib.DOC_IMAGES and mon.count():
        lib.frame_and_write(s.page, "record-export-monitor-lost", [mon.first], mon.first, pad=(16, 16))
    s.go(lib.CONFIG)
    kind, text = lib.status_box(s.page, "k-lost")
    s.done()
    check("K", "[SPEC 14 D-89 #7, design 9] after the start the position-lost monitor names k-lost and the oldest "
               "retained month, and its block says 'It lost its position, so it sends again from <M>, the oldest "
               "retained month.'", st.get("lost") == oldest
          and f"record export target k-lost lost its position, so it is sending again from {oldest}, the oldest retained "
              "month." in " ".join(mtext.split())
          and f"It lost its position, so it sends again from {oldest}, the oldest retained month." in text,
          lost=st.get("lost"), oldest=oldest, monitor=mtext[:500], block=text)
    boot = [r for r in lib.records(["CONFIG_CHANGE"], since=since_k)]
    check("K", "[design 9] no CONFIG_CHANGE about k-lost was written for the lost position",
          not [r for r in boot if "k-lost" in r["detail"] and "casc-db" not in r["detail"]],
          boot_records=[r["detail"][-300:] for r in boot])
    # O: the JCasC file applied at boot
    st_c = lib.caught_up("casc-db", 180)
    starts1 = {t["name"]: (t["startPoint"], t.get("startMonth")) for t in lib.targets()}
    check("O", "[design 8, export contract JCasC] the boot-time JCasC file added casc-db (From M), which delivers with no "
               "UI save: its tables exist and it is caught up; every other target kept its start point",
          starts1.get("casc-db") == ("FROM_MONTH", mo["m"]) and st_c.get("caughtUp")
          and len(lib.tables_of("bc_casc")) == 13 and all(starts1.get(n) == v for n, v in starts0.items()),
          before=starts0, after=starts1, status=st_c)
    added = [r for r in boot if "casc-db" in r["detail"]]
    tc_o = target_changes(added[0]["detail"]) if added else {}
    check("O", "[design 9] the boot's CONFIG_CHANGE adds casc-db with its start point and changes no other target",
          len(added) == 1 and tc_o == {"casc-db": {"op": "added", "kind": "database", "start": f"FROM_MONTH {mo['m']}",
                                                   "fields": []}},
          targets=tc_o, records=[r["detail"][-600:] for r in added])
    lib.compare("O", "casc-db", "bc_casc", {"runs": mo["m"], "changes": mo["m"], "entities_after": None, "entities": "open"})
    S["casc_created"] = re.search(r"<createdAt>([^<]+)</createdAt>", lib.cursor_xml("casc-db") or "")
    S["casc_created"] = S["casc_created"].group(1) if S["casc_created"] else None
    S["casc_snapshots"] = q1("SELECT count(*) FROM bc_casc.bc_event WHERE op = 'SNAPSHOT'")
    # [design 10] k-lost holds retention from the oldest retained month while it has not caught up. Only a month older
    # than the retention period is ever named held (SG-D89-11), and after M only M-1 and M are stored, which no
    # retention period (at least 1 month) reaches now. So the holds are read as retention would see them one month
    # later: the plugin clock fixed in M+1 for the read only (no retention work runs), retention at 1 month for a moment
    others = [t["name"] for t in lib.targets() if t["name"] != "k-lost"]
    ups = all_caught_up(others)
    stored = stored_months()
    set_config_retention(1)
    try:
        held_next, st_next = lib.at_clock(mo["tn"], lambda: (lib.held_months(), lib.status("k-lost")))
    finally:
        set_config_retention(24)
    older = [m for m in stored if m < mo["m"]]  # in M+1 at 1 month, retention would delete every month before M
    check("K", "[SPEC 14 D-89 #7, design 10] while k-lost has not caught up (its role may not log in) it holds retention "
               "from the oldest retained month: read a month later at 1 month's retention, every stored month older "
               "than the period is held for k-lost and for no other target (the others are caught up), and k-lost's "
               "status names them",
          all(v[1] for v in ups.values()) and older and all(held_next.get(m) == ["k-lost"] for m in older)
          and set(held_next) == set(older) and st_next.get("held") == older,
          held=held_next, status_held=st_next.get("held"), stored=stored, older=older, others=ups)
    # k-lost may log in again
    psql("ALTER ROLE bc_k LOGIN;")
    lib.retry_now("k-lost")
    st2 = lib.caught_up("k-lost", 180)
    lib.compare("K", "k-lost (after catching up)", "bc_k", scope_all(mark))
    k1 = lib.counts("bc_k")
    dup = qj("SELECT stream, stream_month, stream_offset, count(*) AS n FROM bc_k.bc_event WHERE stream IS NOT NULL"
             " GROUP BY 1, 2, 3 HAVING count(*) > 1")
    check("K", "[SPEC 14 D-89 #7] after catching up k-lost has no duplicate (bc_run and bc_change did not grow for lines "
               "sent before, no position twice) and the monitor is gone",
          st2.get("caughtUp") and not st2.get("lost") and not dup and "lost its position" not in lib.monitor_text(),
          before=k0, after=k1, dup=dup[:3], status=st2)
    lib.compare("K", "audit-main after the restart", "bc_main", scope_all(S["mark_A"]), timeout=180)


# ---------------------------------------------------------------- E: SIGKILL while writing and exporting
def sec_E():
    names = [t["name"] for t in lib.targets()]
    pre = all_caught_up(names)
    check("E", "precondition: every target is caught up before the burst", all(v[1] for v in pre.values()), targets=pre)
    made = []
    stop = threading.Event()

    def burst():
        i = 0
        while not stop.is_set() and i < 60:
            try:
                st, rid, secs = timed_request(f"r32 E burst {i}")
                made.append((st, rid))
            except Exception as e:  # noqa: the controller is being killed under the burst
                made.append(("error", repr(e)[:80]))
                time.sleep(0.2)
            i += 1
    th = threading.Thread(target=burst)
    th.start()
    lib.poll(lambda: len([m for m in made if m[1]]) >= 12, timeout=60, interval=0.2, what="burst under way")
    in_db = q1("SELECT count(*) FROM bc_main.bc_run_request WHERE reason LIKE 'r32 E burst%'")
    since_e = lib.now_ms()
    rc, out = stop_start(kill=True)
    stop.set()
    th.join(timeout=60)
    accepted = [rid for st, rid in made if st in (200, 302) and rid]
    note("E", "killed during the burst", accepted=len(accepted), in_db_at_kill=in_db, results=[m[0] for m in made][-8:])
    t0 = time.time()
    lib.docker("start", lib.CONTAINER)
    waited = lib.ready()
    S["t_restart_E"] = round(time.time() - t0, 1)
    check("E", "precondition: Jenkins was killed (SIGKILL) while run requests were being filed and exported, and started "
               "again", rc == 0 and waited is not None and len(accepted) >= 12, kill=out, ready_s=waited,
          accepted=len(accepted), exported_at_kill=in_db)
    ups = all_caught_up(names, timeout=240)
    check("E", "[SPEC 14 D-89 #1] every target is caught up after the restart", all(v[1] for v in ups.values()), targets=ups)
    res = lib.compare("E", "audit-main after SIGKILL", "bc_main", scope_all(S["mark_A"]), timeout=180)
    lib.compare("E", "f-all after SIGKILL", "bc_f_all", {"runs": "0000-00", "changes": "0000-00", "entities_after": None,
                                                        "entities": "all"}, timeout=180)
    ents = {e["key"] for e in lib.entities_now() if e["entity"] == "runRequest"}
    rows = {r["id"] for r in qj("SELECT id FROM bc_main.bc_run_request")}
    lost_j = [r for r in accepted if r not in ents]
    lost_db = [r for r in accepted if r not in rows]
    rec = q1("SELECT count(*) FROM bc_main.bc_event WHERE recovered")
    check("E", "[SPEC 14 D-89 #1] every run request Jenkins accepted before the kill exists in Jenkins and in bc_main",
          not lost_j and not lost_db, accepted=len(accepted), lost_in_jenkins=lost_j, lost_in_db=lost_db,
          recovered_events=rec)
    created = re.search(r"<createdAt>([^<]+)</createdAt>", lib.cursor_xml("casc-db") or "")
    snaps = q1("SELECT count(*) FROM bc_casc.bc_event WHERE op = 'SNAPSHOT'")
    boot = [r for r in lib.records(["CONFIG_CHANGE"], since=since_e)]
    check("O", "[SPEC 14 D-89 #7, design 9] the restart (JCasC applied again) does not apply casc-db's start point "
               "again: the same cursor (createdAt), no new snapshot pass, no CONFIG_CHANGE",
          created and created.group(1) == S.get("casc_created") and snaps == S.get("casc_snapshots") and not boot,
          created=created.group(1) if created else None, before=S.get("casc_created"), snapshots=snaps,
          snapshots_before=S.get("casc_snapshots"), boot_records=[r["detail"][-300:] for r in boot])
    note("E", "timings", restart_K_s=S.get("t_restart_K"), restart_E_s=S.get("t_restart_E"), waited=res.get("waited"))


# ---------------------------------------------------------------- U: U+0000 in a build parameter
def sec_U():
    """security-42 S-42-01 and spec-review-d89 SG-D89-04: PostgreSQL's text and jsonb cannot hold U+0000. Run records
    are stored exactly as before D-89, so a build parameter holding U+0000 keeps it in the stored run record; only the
    database writer writes U+FFFD in its place (design 11 rule 6), and the event id stays that of the line as stored.
    Last, because before security-42 one such line stops every database target (e2e-24 F-9)."""
    job = "r32-nul"
    lib.delete(job)
    params = ("<hudson.model.StringParameterDefinition><name>P</name><defaultValue>x</defaultValue>"
              "</hudson.model.StringParameterDefinition>")
    # no build step: a shell step would fail on the NUL in its environment, and the result is not what U checks
    xml = re.sub(r"<builders>.*</builders>", "<builders/>", lib.fs_xml(description="e2e-32 U", params=params))
    created = lib.create(job, xml)
    lib.set_property(job, approval=False, timer=False, upstream=False)
    dbs = {t["name"]: t["schema"] for t in lib.targets() if t["kind"] == "DatabaseExportTarget" and t["enabled"]}
    pre = all_caught_up(list(dbs))
    hooks0 = len(lib.deliveries())
    b = api("admin", J(job) + "/buildWithParameters", "POST", data={"P": "r32\x00nul"}).status_code
    res, _ = lib.wait_build(job, 1, timeout=120)
    held = api("admin", J(job) + "/1/api/json?tree=actions[parameters[name,value]]").json()
    vals = [p.get("value") for a in held.get("actions", []) for p in (a or {}).get("parameters", []) or []
            if p.get("name") == "P"]
    check("U", "precondition: every database target caught up; a build of r32-nul ran with a parameter P holding U+0000 "
               "(as Jenkins keeps it)", created == 200 and all(v[1] for v in pre.values()) and res == "SUCCESS"
          and vals == ["r32\x00nul"], targets=pre, build=b, result=res, values=vals)
    line = raw_run_line(f"{job}#1")
    check("U", "[SPEC 4; spec-review-d89 SG-D89-04: run records are stored exactly as before D-89] the run record "
               "Jenkins stored for it keeps the U+0000 (the line holds \"P\":\"r32\\u0000nul\")",
          '"P":"r32\\u0000nul"' in (line or ""), line=(line or "")[:300])
    ids = [l["id"] for l in lib.stream_lines() if l["stream"] == "runs" and l["key"] == f"{job}#1"]
    eid = ids[0] if len(ids) == 1 else None
    ups = all_caught_up(list(dbs), timeout=120)
    rows = {n: qj(f"SELECT r.event_id, r.parameters->>'P' AS p, e.payload->'data'->'parameters'->>'P' AS ep"
                  f" FROM {sch}.bc_run r LEFT JOIN {sch}.bc_event e ON e.instance_id = r.instance_id"
                  f" AND e.event_id = r.event_id WHERE r.run_id = '{job}#1'") for n, sch in dbs.items()}
    want = [{"event_id": eid, "p": "r32�nul", "ep": "r32�nul"}]
    bad = {n: r for n, r in rows.items() if r != want}
    check("U", "[SPEC 14 D-89 #1, #4; design 11 rule 6 (security-42 S-42-01)] the line does not stop any database "
               "target: every one caught up past it, and each has the run in bc_run and bc_event under the event id of "
               "the line as stored, with U+FFFD in place of the U+0000 in both",
          eid is not None and all(v[1] for v in ups.values()) and not bad, event_id=eid, targets=ups,
          wrong=bad, rows_main=rows.get("audit-main"))
    # what the webhook target received for the same run (design 11 rule 6 says a receiver that writes these tables does
    # the same replacement, so the batch itself may carry U+0000): evidence for the report, no verdict
    try:
        lib.poll(lambda: [e for x in lib.deliveries()[hooks0:] if x["body"] for e in x["body"].get("events", [])
                          if e.get("key") == f"{job}#1"], timeout=60, interval=2, what="the webhook got the run")
        got = [e for x in lib.deliveries()[hooks0:] if x["body"] for e in x["body"].get("events", [])
               if e.get("key") == f"{job}#1"]
        note("U", "the webhook target 'hook' received the run (not judged)", event_id=got[0].get("eventId"),
             p=repr(((got[0].get("data") or {}).get("parameters") or {}).get("P")))
    except Exception as e:  # noqa: evidence only
        note("U", "the webhook target 'hook' did not show the run within 60 s (not judged)", error=repr(e)[:200])
    lib.compare("U", "audit-main", "bc_main", scope_all(S["mark_A"]), timeout=90)


# ---------------------------------------------------------------- Z: cleanup
def cleanup():
    lib.reset_clock()
    if S.get("no_export"):
        return
    try:
        lib.set_config(retentionMonths="24")
    except Exception:  # noqa: the stack may be down after a failed restart
        pass
    subprocess.run(["docker", "exec", lib.CONTAINER, "rm", "-f", CASC_FILE], capture_output=True)
    for user in (R,):
        lib.cancel_pending(user, "r32-")
        lib.revoke_open(user, "r32-")
    gv(lib.CFG + "cfg.setExportTargets([]); cfg.save(); return 'ok'")
    lib.remove_credentials("r32-")
    psql("ALTER ROLE bc_k LOGIN;")
    note("Z", "timings", **{k: v for k, v in S.items() if k.startswith("t_")})


def needs_export(fn):
    """A section after A: skipped at once (one FAIL line) when A found no record export in the installed plugin (a
    build before D-89), instead of every wait running out."""
    def run_section():
        if S.get("no_export"):
            raise RuntimeError("skipped: the installed plugin has no record export (see A)")
        return fn()
    return run_section


TABLE = {"A": sec_A, **{k: needs_export(f) for k, f in {
    "B": sec_B, "C": sec_C, "D": sec_D, "F": sec_F, "G": sec_G, "H": sec_H, "I": sec_I, "J": sec_J, "L": sec_L,
    "N": sec_N, "M": sec_M, "K": sec_K, "E": sec_E, "U": sec_U}.items()}}

if __name__ == "__main__":
    lib.run(sys.argv, TABLE, cleanup)
