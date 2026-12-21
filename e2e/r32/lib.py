"""e2e-32 (D-89 record export, report docs/reports/e2e-24.md): the helpers of r32/export.py on top of ../r30/lib.py.
Screenshots in screenshots/run-32/ (never committed), rows in r32/out/export.jsonl; with BC_R32_DOC_IMAGES=1 the
documentation images docs/images/record-export-*.png are written too (local only).

What it reaches besides Jenkins (compose.export.yml):
  * the PostgreSQL container <BC_CONTAINER>-export-db: SQL as the superuser through `docker exec ... psql` over the
    local socket (arrangement: roles, schemas, grants; evidence: the rows), `docker stop/start` for the outage;
  * the receiver container <BC_CONTAINER>-export-receiver: its control port (`docker port`), the log of every POST;
  * (#220) the MySQL and MariaDB containers <BC_CONTAINER>-export-mysql / -export-mariadb and the smoke servers of
    section W: SQL as root through `docker exec ... mysql` / `mariadb` over the local socket (arrangement: databases,
    accounts, grants, the shipped script run by the owner over TLS; evidence: the rows, the columns' collations, the
    general log's logins), `docker stop/start` for the outage.
Jenkins' side is read through the script console (reading only, except the arrangement helpers that say so): the
stream files (runs, changes, the outbox) line by line with the event id the design gives each line
(`<stream>/<YYYY-MM>/<offset, 12 digits>-<first 8 hex of the line's SHA-256>`), the entities of the store, the targets
and their status, the cursor files."""
import base64
import hashlib
import hmac
import importlib.util
import json
import os
import pathlib
import re
import secrets
import subprocess
import time

import requests

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent.parent
_spec = importlib.util.spec_from_file_location("r30lib", HERE.parent / "r30" / "lib.py")
L30 = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(L30)
L19 = L30.L19
for _m in (L19._r6, L19._l):  # r30/lib.py points r6/lib.py and r16/lib.py at run-30 and r30/out; this pass writes its own
    _m.SHOTS = HERE.parent / "screenshots" / "run-32"
    _m.OUT = HERE / "out"
L19._r6.SHOTS.mkdir(parents=True, exist_ok=True)
L19._r6.OUT.mkdir(parents=True, exist_ok=True)
SHOTS, OUT = L19._r6.SHOTS, L19._r6.OUT

Session, api, gv, facts, check, note, text_of, ENV, BASE = (L30.Session, L30.api, L30.gv, L30.facts, L30.check, L30.note,
                                                            L30.text_of, L30.ENV, L30.BASE)
run, CONTAINER, LOGNAME, J, decide, loc_id = L30.run, L30.CONTAINER, L30.LOGNAME, L30.J, L30.decide, L30.loc_id
run_req, wait_until, wait_build, set_config, config, ready = (L30.run_req, L30.wait_until, L30.wait_build,
                                                              L30.set_config, L30.config, L30.ready)
grant_req, at_clock, reset_clock, jacoco_dump, docker, container_file = (L30.grant_req, L30.at_clock, L30.reset_clock,
                                                                         L30.jacoco_dump, L30.docker, L30.container_file)
records, now_ms, monitor_text, BC, CFG, CLOCK, poll = (L30.records, L30.now_ms, L30.monitor_text, L30.BC, L30.CFG,
                                                       L30.CLOCK, L19._r6.poll)
create, delete, exists, set_property, stored_request = L30.create, L30.delete, L30.exists, L30.set_property, L30.stored_request
fs_xml, string_p, cancel_pending, revoke_open, dexec = L30.fs_xml, L30.string_p, L30.cancel_pending, L30.revoke_open, L30.dexec

PREFIX = os.environ.get("BC_CONTAINER") or "batch-control-e2e"
DB = f"{PREFIX}-export-db"
RCV = f"{PREFIX}-export-receiver"
EX = f"{BC}.ops.export"
CONFIG = "/manage/batch-control-configuration/"
DOC_IMAGES = os.environ.get("BC_R32_DOC_IMAGES") == "1"
ACCENT = "#c026d3"  # the documentation images' frame colour (e2e/readme-screenshots/capture.py, r31)
CHUNK_CSS = "div.repeated-chunk:has(input[name='stapler-class'][value^='" + EX + ".'])"
TABLES = ["bc_schema_version", "bc_event", "bc_source", "bc_run", "bc_change", "bc_request_transition",
          "bc_incident_transition", "bc_run_request", "bc_grant_request", "bc_activation_request", "bc_grant",
          "bc_activation_state", "bc_incident"]
CURRENT = {"runRequest": ("bc_run_request", "id"), "grantRequest": ("bc_grant_request", "id"),
           "activationRequest": ("bc_activation_request", "id"), "grant": ("bc_grant", "id"),
           "activationState": ("bc_activation_state", "job_full_name"), "incident": ("bc_incident", "id")}
CATEGORY_OF = {"runRecord": "RUN", "changeRecord": "CHANGE", "runRequest": "REQUEST", "grantRequest": "REQUEST",
               "activationRequest": "REQUEST", "grant": "ENTITY", "activationState": "ENTITY", "incident": "ENTITY"}


# ---------------------------------------------------------------- PostgreSQL (docker exec psql)
def psql(sql, user="postgres", db="audit", timeout=120):
    """Runs `sql` with psql in the database container (local socket, trust), ON_ERROR_STOP. Returns (rc, output)."""
    p = subprocess.run(["docker", "exec", "-i", DB, "psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "-At", "-U", user,
                        "-d", db], input=sql, capture_output=True, text=True, timeout=timeout)
    return p.returncode, (p.stdout + p.stderr).strip()


def qj(sql):
    """The rows of a query as a list of dicts (json_agg); raises with psql's message when it fails."""
    rc, out = psql(f"SELECT coalesce(json_agg(_q), '[]'::json) FROM ({sql}) _q;")
    if rc != 0:
        raise RuntimeError(f"psql: {out[:500]}")
    return json.loads(out or "[]")


def q1(sql):
    rows = qj(sql)
    if not rows:
        return None
    return list(rows[0].values())[0]


def tables_of(schema):
    return [r["t"] for r in qj(f"SELECT table_name AS t FROM information_schema.tables WHERE table_schema = '{schema}'"
                               " ORDER BY 1")]


def counts(schema):
    """{table: rows} of the schema's record export tables that exist."""
    have = set(tables_of(schema))
    return {t: q1(f"SELECT count(*) AS n FROM {schema}.{t}") for t in TABLES if t in have}


def db_running():
    rc, out = docker("inspect", "-f", "{{.State.Running}}", DB)
    return out.strip() == "true"


def wait_db(timeout=90):
    return poll(lambda: psql("SELECT 1;")[0] == 0, timeout=timeout, interval=1, what="export-db accepts connections")


def pg_log(since_iso):
    return docker("logs", "--since", since_iso, DB, timeout=60)[1]


def pg_clock():
    """PostgreSQL's own clock now, written as its log lines write it (log_line_prefix %m in log_timezone), so a log
    line can be compared with it without the host's and the container's clocks having to agree."""
    return q1("SELECT to_char(clock_timestamp() AT TIME ZONE current_setting('log_timezone'),"
              " 'YYYY-MM-DD HH24:MI:SS.MS') AS t")


_AUTH = re.compile(r"^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) \S+ \[\d+\] LOG:\s+connection authorized: user=(\S+)")


def pg_logins(role, since_clock, until_clock=None):
    """The server log's 'connection authorized' lines of `role` stamped at or after `since_clock` (and before
    `until_clock`), both pg_clock() values: one line per connection the role opened (log_connections is on)."""
    out = []
    for line in pg_log("2000-01-01T00:00:00Z").splitlines():
        m = _AUTH.match(line)
        if m and m.group(2) == role and m.group(1) >= since_clock and (until_clock is None or m.group(1) < until_clock):
            out.append(line)
    return out


def shipped_ddl(schema):
    """The shipped DDL (V1__tables.sql) as the plugin in the controller carries it (its own class loader), with the
    schema put in for ${schema} as the file's header tells a database administrator to do."""
    text = gv(f"""def u = jenkins.model.Jenkins.get().pluginManager.uberClassLoader
  .getResource('io/jenkins/plugins/batchcontrol/ops/sql/postgresql/V1__tables.sql')
return u == null ? 'MISSING' : u.getText('UTF-8')""")
    if text.startswith("MISSING") or "CREATE TABLE" not in text:
        raise RuntimeError("the plugin carries no V1__tables.sql")
    return text, text.replace("${schema}", schema)


# ---------------------------------------------------------------- the receiver
def rcv_port():
    rc, out = docker("port", RCV, "8001")
    m = re.search(r":(\d+)\s*$", out.strip().splitlines()[0] if out.strip() else "")
    return int(m.group(1)) if m else None


_PORT = {}


def rctl(path, method="GET", **params):
    if "p" not in _PORT or not _PORT["p"]:
        _PORT["p"] = rcv_port()
    r = requests.request(method, f"http://127.0.0.1:{_PORT['p']}/_ctl/{path}", params=params, timeout=20)
    r.raise_for_status()
    return r.json() if path == "log" else r.text


def deliveries(path_prefix="/export/"):
    """Every POST the receiver recorded under `path_prefix`, with the body decoded (bytes and, when JSON, parsed) and
    the headers as a dict of lower-case names."""
    out = []
    for r in rctl("log")["requests"]:
        if not r["path"].startswith(path_prefix):
            continue
        raw = base64.b64decode(r["body_b64"])
        r["raw"] = raw
        try:
            r["body"] = json.loads(raw.decode("utf-8"))
        except ValueError:
            r["body"] = None
        r["h"] = {k.lower(): v for k, v in r["headers"]}
        out.append(r)
    return out


def hmac_ok(secret, d):
    """The signature check of design section 7 done here, independently of the receiver: "sha256=" + hex of
    HMAC-SHA256(secret, timestamp + "." + body)."""
    ts = d["h"].get("x-batch-control-timestamp", "")
    want = "sha256=" + hmac.new(secret.encode(), ts.encode() + b"." + d["raw"], hashlib.sha256).hexdigest()
    return hmac.compare_digest(want, d["h"].get("x-batch-control-signature", ""))


# ---------------------------------------------------------------- credentials (arrangement, script console)
def ensure_userpass(cid, username, password, description, scope="SYSTEM"):
    """A Username with password credential of the system store. Scope System by default, as USER-GUIDE step 2 tells
    the administrator (with Global, any job could read the password: security-42 S-42-05)."""
    return gv(f"""import com.cloudbees.plugins.credentials.*
import com.cloudbees.plugins.credentials.impl.*
def p = SystemCredentialsProvider.getInstance()
p.getCredentials().removeAll {{ it.id == {json.dumps(cid)} }}
p.getCredentials().add(new UsernamePasswordCredentialsImpl(CredentialsScope.{scope}, {json.dumps(cid)},
  {json.dumps(description)}, {json.dumps(username)}, {json.dumps(password)}))
p.save(); return p.getCredentials()*.id.findAll {{ it.startsWith('r32-') }}.sort().join(',')""")


def ensure_secret_text(cid, secret, description, scope="SYSTEM"):
    """A Secret text credential of the system store, scope System by default (USER-GUIDE, webhook targets)."""
    return gv(f"""import com.cloudbees.plugins.credentials.*
import org.jenkinsci.plugins.plaincredentials.impl.*
def p = SystemCredentialsProvider.getInstance()
p.getCredentials().removeAll {{ it.id == {json.dumps(cid)} }}
p.getCredentials().add(new StringCredentialsImpl(CredentialsScope.{scope}, {json.dumps(cid)}, {json.dumps(description)},
  hudson.util.Secret.fromString({json.dumps(secret)})))
p.save(); return p.getCredentials()*.id.findAll {{ it.startsWith('r32-') }}.sort().join(',')""")


def remove_credentials(prefix="r32-"):
    return gv(f"""def p = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
def gone = p.getCredentials().findAll {{ it.id.startsWith({json.dumps(prefix)}) }}
gone.each {{ p.getCredentials().remove(it) }}; p.save(); return gone*.id.join(',')""")


# ---------------------------------------------------------------- targets (script console)
TARGET_JSON = """def tj = { t -> def m = [name: t.name, kind: t.getClass().simpleName, categories: t.categories*.name(),
  includeDiffs: t.includeDiffs, startPoint: t.startPoint?.name(), startMonth: t.startMonth, enabled: t.enabled]
  if (t.getClass().simpleName == 'DatabaseExportTarget') { m.host = t.host; m.port = t.port; m.database = t.database
    m.schema = t.schema; m.tlsMode = t.tlsMode?.name(); m.credentialsId = t.credentialsId }
  else if (t.getClass().simpleName == 'MysqlExportTarget') { m.host = t.host; m.port = t.port; m.database = t.database
    m.tlsMode = t.tlsMode?.name(); m.credentialsId = t.credentialsId }
  else { m.credentialsId = t.credentialsId; m.signingCredentialsId = t.signingCredentialsId }
  return m }
"""


def has_export():
    """Whether the installed plugin has record export at all (main before D-89 does not)."""
    return gv(f"""try {{ jenkins.model.Jenkins.get().pluginManager.uberClassLoader.loadClass('{EX}.RecordExporter'); return 'yes' }}
catch (Throwable t) {{ return 'no' }}""") == "yes"


def targets():
    return facts(CFG + TARGET_JSON + "return groovy.json.JsonOutput.toJson(cfg.exportTargets.collect { tj(it) })")


def _new_db(spec):
    s = dict(spec)
    lines = [f"def t = cl.loadClass('{EX}.DatabaseExportTarget').getConstructor(String, String, String, String)"
             f".newInstance({json.dumps(s['name'])}, {json.dumps(s.get('host', 'export-db'))}, "
             f"{json.dumps(s.get('database', 'audit'))}, {json.dumps(s.get('credentialsId'))})",
             f"t.port = {int(s.get('port', 5432))}", f"t.schema = {json.dumps(s['schema'])}",
             f"t.tlsMode = Enum.valueOf(cl.loadClass('{EX}.TlsMode'), {json.dumps(s.get('tlsMode', 'VERIFY_FULL'))})"]
    return lines


def _new_hook(spec):
    return [f"def t = cl.loadClass('{EX}.WebhookExportTarget').getConstructor(String, String, String)"
            f".newInstance({json.dumps(spec['name'])}, {json.dumps(spec['credentialsId'])}, "
            f"{json.dumps(spec['signingCredentialsId'])})"]


def _common(spec):
    cats = spec.get("categories") or ["RUN", "CHANGE", "REQUEST", "ENTITY"]
    lines = [f"t.categories = {json.dumps(cats)}.collect {{ Enum.valueOf(cl.loadClass('{EX}.ExportCategory'), it) }}",
             f"t.includeDiffs = {str(bool(spec.get('includeDiffs', False))).lower()}",
             f"t.startPoint = Enum.valueOf(cl.loadClass('{EX}.StartPoint'), {json.dumps(spec.get('startPoint', 'ALL_RETAINED'))})",
             f"t.enabled = {str(bool(spec.get('enabled', True))).lower()}"]
    if spec.get("startMonth"):
        lines.append(f"t.startMonth = {json.dumps(spec['startMonth'])}")
    return lines


def put_target(spec):
    """Arrangement (script console, as a script or JCasC would): the target `spec` (a dict: kind "database", "mysql"
    or "webhook" and the fields) replaces the target of the same name or is added at the end, then the configuration is
    saved (the save applies a new target's start point and records the CONFIG_CHANGE). Returns the error text of a
    refused list, else the target names now configured."""
    kind = spec.get("kind", "database")
    body = (_new_db(spec) if kind == "database" else _new_my(spec) if kind == "mysql" else _new_hook(spec)) + _common(spec)
    script = (CFG + "def cl = jenkins.model.Jenkins.get().pluginManager.uberClassLoader\n" + "\n".join(body) + "\n"
              f"def list = cfg.exportTargets.findAll {{ it.name != {json.dumps(spec['name'])} }}\n"
              f"def i = cfg.exportTargets.findIndexOf {{ it.name == {json.dumps(spec['name'])} }}\n"
              "if (i < 0) list << t else list.add(i, t)\n"
              "try { cfg.setExportTargets(list) } catch (IllegalArgumentException e) { return 'REFUSED ' + e.message }\n"
              "cfg.save(); return cfg.exportTargets*.name.join(',')")
    return gv(script)


def remove_target(name):
    """Arrangement (script console): the target leaves the list and the configuration is saved (its position is deleted)."""
    return gv(CFG + f"cfg.setExportTargets(cfg.exportTargets.findAll {{ it.name != {json.dumps(name)} }}); cfg.save()\n"
                    "return cfg.exportTargets*.name.join(',')")


def status(name):
    """The exporter's status of target `name` (ExportStatus) as a dict, read through the script console. `failingFor`:
    how long the batch now being retried has been failing (spec-review-d89 SG-D89-10; before it, the getter was named
    oldestUnsentAge); `stopped`/`stopReason`: a target that makes no attempt until Retry now, a save or a restart
    (SG-D89-06; None on a build without it)."""
    return facts(f"""def x = jenkins.model.Jenkins.get().pluginManager.uberClassLoader.loadClass('{EX}.RecordExporter').get()
def s = x.status({json.dumps(name)})
if (s == null) return groovy.json.JsonOutput.toJson([exists: false])
def failing = s.metaClass.respondsTo(s, 'getFailingFor') ? s.failingFor : s.oldestUnsentAge
def stopped = s.metaClass.respondsTo(s, 'isStopped') ? s.stopped : null
def reason = s.metaClass.respondsTo(s, 'getStopReason') ? s.stopReason?.name() : null
return groovy.json.JsonOutput.toJson([exists: true, kind: s.kind?.name(), lastDeliveredAt: s.lastDeliveredAt?.toString(),
  failingSince: s.failingSince?.toString(), failures: s.failuresInARow, lastFailure: s.lastFailure,
  failingFor: failing?.toMillis(), stopped: stopped, stopReason: reason, held: s.heldMonths*.toString(),
  backfill: s.backfillMonth?.toString(), snapshotDone: s.snapshotDone, snapshotTotal: s.snapshotTotal,
  lost: s.positionLostFrom?.toString(), caughtUp: s.caughtUp])""")


def caught_up(name, timeout=120):
    """Waits until target `name` is DELIVERING with nothing unsent; returns its last status."""
    last = {}

    def done():
        nonlocal last
        last = status(name)
        return last.get("kind") == "DELIVERING" and last.get("caughtUp")
    poll(done, timeout=timeout, interval=1.5, what=f"target {name} caught up")
    return last


def retry_now(name):
    """Retry now as the button posts it (admin, REST with crumb): POST exportRetry target=<name>."""
    return api("admin", CONFIG + "exportRetry", "POST", data={"target": name}).status_code


def cursor_xml(name):
    """The cursor file export/targets/<name>.xml (the names used here need no encoding), or None."""
    return container_file(f"/var/jenkins_home/batch-control/export/targets/{name}.xml")


def held_months():
    return facts(f"""def x = jenkins.model.Jenkins.get().pluginManager.uberClassLoader.loadClass('{EX}.RecordExporter').get()
return groovy.json.JsonOutput.toJson(x.heldMonths().collectEntries {{ k, v -> [(k.toString()): v] }})""")


# ---------------------------------------------------------------- Jenkins' records, line by line
def stream_lines():
    """Every complete line of the three streams (batch-control/runs, batch-control/changes, batch-control/export/outbox)
    with the event id design section 6 gives it, its key (runId, change id, or the outbox line's entity key) and its
    category; outbox marker lines (no entity) have no event and are left out. Read through the script console."""
    return facts("""def root = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control')
def dirs = [runs: new File(root, 'runs'), changes: new File(root, 'changes'), entities: new File(root, 'export/outbox')]
def md = { String s -> java.security.MessageDigest.getInstance('SHA-256').digest(s.getBytes('UTF-8')).encodeHex().toString() }
def slurp = new groovy.json.JsonSlurper(); def out = []
dirs.each { stream, d -> (d.listFiles() ?: []).findAll { it.name ==~ /\\d{4}-\\d{2}\\.jsonl/ }.sort { it.name }.each { f ->
  byte[] b = f.bytes; int start = 0; def month = f.name - '.jsonl'
  for (int i = 0; i < b.length; i++) { if (b[i] == 10) {
    int len = i - start; if (len > 0 && b[i - 1] == 13) len--
    def text = new String(b, start, len, 'UTF-8'); def o = null
    try { o = slurp.parseText(text) } catch (e) { }
    def key = null; def cat = null; def ent = null
    if (stream == 'runs' && o instanceof Map) { key = o.runId; cat = 'RUN'; ent = 'runRecord' }
    else if (stream == 'changes' && o instanceof Map) { key = o.id; cat = 'CHANGE'; ent = 'changeRecord' }
    else if (o instanceof Map && o.entity instanceof String && o.key instanceof String && o.at instanceof String) {
      key = o.key; cat = o.category; ent = o.entity }
    if (key != null) out << [id: stream + '/' + month + '/' + String.format('%012d', start as long) + '-' + md(text).substring(0, 8),
      stream: stream, month: month, offset: start, key: key, category: cat, entity: ent, op: o.op ?: 'APPEND',
      to: (o.transition instanceof Map ? o.transition.to : null)]
    start = i + 1 } } } }
return groovy.json.JsonOutput.toJson(out)""")


def stream_sizes():
    """{stream/month: bytes} of every month file of the three streams (a mark taken before a target is added)."""
    return facts("""def root = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control'); def out = [:]
[runs: new File(root, 'runs'), changes: new File(root, 'changes'), entities: new File(root, 'export/outbox')].each { s, d ->
  (d.listFiles() ?: []).findAll { it.name ==~ /\\d{4}-\\d{2}\\.jsonl/ }.each { out[s + '/' + (it.name - '.jsonl')] = it.length() } }
return groovy.json.JsonOutput.toJson(out)""")


def entities_now():
    """Every entity of the store as record export sees it: [entity, key, category, open, status, revoked, activated]
    (ExportingStore.listAllEntities or, since security-42, forEachEntity; keyOf, categoryOf, isOpen)."""
    return facts(f"""def cl = jenkins.model.Jenkins.get().pluginManager.uberClassLoader
def ES = cl.loadClass('{BC}.store.ExportingStore'); def EF = cl.loadClass('{EX}.ExportFields')
def now = java.time.Instant.now(); def out = []; def es = ES.get(); def all = []
// listAllEntities until security-42 (S-42-08), forEachEntity since
if (es.metaClass.respondsTo(es, 'forEachEntity')) es.forEachEntity({{ all << it }} as java.util.function.Consumer)
else all = es.listAllEntities()
all.each {{ e ->
  def m = [entity: EF.entityName(e.getClass()), key: ES.keyOf(e), category: ES.categoryOf(e.getClass()), open: ES.isOpen(e, now)]
  if (e.hasProperty('status') && e.status != null) m.status = e.status.toString()
  if (e.hasProperty('revokedAt')) m.revoked = e.revokedAt != null
  if (e.hasProperty('activated')) m.activated = e.activated
  out << m }}
return groovy.json.JsonOutput.toJson(out)""")


def db_events(schema):
    return qj(f"SELECT event_id AS id, stream, stream_month AS month, stream_offset AS \"offset\", entity, entity_key AS key,"
              f" category, op FROM {schema}.bc_event")


def compare(sec, label, schema, scope, timeout=150, cats=None):
    """The exactly-once check of a database target against Jenkins' files (sections D, E, K and every target):
    1. waits until every stream line in `scope` is in `schema`.bc_event under the event id design section 6 gives it
       (the stream lines are read once; lines the shared stack's timers append meanwhile are read again at the end);
    2. then reads the files again: every stream event row of bc_event is a line of the files (no row without a line,
       none at a position the files do not have), and no (stream, month, offset) has two rows;
    3. bc_run holds a row for every run line in scope under the line's event id (design 11 as amended: keyed by
       event, so a run id used twice has two rows), bc_change one per change id;
    4. every entity of the store in `cats` whose state the target must have (scope["entities"]: "all" or "open") has
       its current row, not deleted, with the same status (requests, incidents), revoked state (grants) or
       activated state (activation states).
    `scope`: {"runs": first month or None (no line), "changes": ..., "entities_after": {month: offset} of the outbox
    (lines at or after it), "entities": "all" | "open" | None}. Returns the facts it judged."""
    cats = cats or ["RUN", "CHANGE", "REQUEST", "ENTITY"]

    def in_scope(l):
        if l["category"] not in cats:
            return False
        if l["stream"] in ("runs", "changes"):
            first = scope.get(l["stream"])
            if first is None:
                return False
            if isinstance(first, dict):  # {month: offset}: lines at or after the offset of each month, later months whole
                lo = min(first) if first else "9999-99"
                if l["month"] < lo:
                    return False
                return l["offset"] >= first.get(l["month"], 0)
            return l["month"] >= first
        after = scope.get("entities_after")
        if after is None:
            return False
        return l["offset"] >= after.get(l["month"], 0) and l["month"] >= (min(after) if after else "0000-00")
    lines = stream_lines()
    want = {l["id"]: l for l in lines if in_scope(l)}
    missing = []

    def all_in():
        nonlocal missing
        have = {r["id"] for r in db_events(schema)}
        missing = [i for i in want if i not in have]
        return not missing
    t0 = time.time()
    poll(all_in, timeout=timeout, interval=2, what=f"{label}: every line in {schema}")
    waited = round(time.time() - t0, 1)
    # the rows first, the files second: a line appended in between (the stack's timer jobs) is then a line without its
    # row yet, never a row without its line
    rows = db_events(schema)
    lines2 = {l["id"]: l for l in stream_lines()}
    stream_rows = [r for r in rows if r["stream"]]
    # a month that retention has deleted from Jenkins keeps its rows in the database (design 10: deletes by retention
    # are not exported, section M), so only rows of months Jenkins still stores must be lines of its files
    stored = set(stream_sizes())
    gone = [r["id"] for r in stream_rows if f"{r['stream']}/{r['month']}" not in stored]
    foreign = [r["id"] for r in stream_rows if r["id"] not in lines2 and f"{r['stream']}/{r['month']}" in stored]
    pos = {}
    for r in stream_rows:
        pos.setdefault((r["stream"], r["month"], r["offset"]), []).append(r["id"])
    dup = [v for v in pos.values() if len(v) > 1]
    run_keys = {l["key"] for l in want.values() if l["stream"] == "runs"}
    change_keys = {l["key"] for l in want.values() if l["stream"] == "changes"}
    run_rows = qj(f"SELECT run_id AS k, event_id AS e FROM {schema}.bc_run") if "RUN" in cats else []
    db_runs = {r["k"] for r in run_rows}
    db_changes = {r["k"] for r in qj(f"SELECT change_id AS k FROM {schema}.bc_change")} if "CHANGE" in cats else set()
    run_missing = sorted(run_keys - db_runs)[:10]
    change_missing = sorted(change_keys - db_changes)[:10]
    # design 11 as amended (e2e-24 F-2): bc_run is keyed by (instance_id, event_id), one row per run record, so every
    # run line in scope has its own row, also when a job created again reused its run id
    run_events = {r["e"] for r in run_rows}
    run_event_missing = sorted(i for i, l in want.items() if l["stream"] == "runs" and i not in run_events)[:10]
    ok_streams = not missing and not foreign and not dup and not run_missing and not change_missing \
        and not run_event_missing
    check(sec, f"{label}: every record of Jenkins' stream files in scope is in {schema}.bc_event exactly once (by the "
               "event id of design section 6), no row without a line, no position twice; bc_run has a row for every run "
               "line (by its event id) and bc_change every change id", ok_streams, schema=schema,
          lines_in_scope=len(want), rows=len(stream_rows), waited_s=waited, missing=missing[:8], foreign=foreign[:8],
          rows_of_deleted_months=len(gone), dup=dup[:5], run_missing=run_missing,
          run_event_missing=run_event_missing, change_missing=change_missing,
          by_stream={s: sum(1 for l in want.values() if l["stream"] == s) for s in ("runs", "changes", "entities")})
    ent_mode = scope.get("entities")
    ent_bad = []
    ent_n = 0
    if ent_mode:
        ents = [e for e in entities_now() if e["category"] in cats and (ent_mode == "all" or e["open"])]
        ent_n = len(ents)
        cache = {}
        for e in ents:
            table, key = CURRENT[e["entity"]]
            if table not in cache:
                cols = "status" if table not in ("bc_grant", "bc_activation_state") else (
                    "revoked_at IS NOT NULL AS revoked" if table == "bc_grant" else "activated")
                cache[table] = {r["k"]: r for r in qj(f"SELECT {key} AS k, deleted_at, {cols} FROM {schema}.{table}")}
            row = cache[table].get(e["key"])
            if row is None or row["deleted_at"] is not None:
                ent_bad.append({"entity": e["entity"], "key": e["key"], "row": row})
            elif "status" in e and table not in ("bc_grant", "bc_activation_state") and row.get("status") != e["status"]:
                ent_bad.append({"entity": e["entity"], "key": e["key"], "jenkins": e["status"], "db": row.get("status")})
            elif table == "bc_grant" and row.get("revoked") != e.get("revoked"):
                ent_bad.append({"entity": e["entity"], "key": e["key"], "jenkins_revoked": e.get("revoked"), "db": row})
            elif table == "bc_activation_state" and row.get("activated") != e.get("activated"):
                ent_bad.append({"entity": e["entity"], "key": e["key"], "jenkins": e.get("activated"), "db": row})
        check(sec, f"{label}: every entity of the store the target must have ({ent_mode}) has its current row in {schema}"
                   " with the same state (status, revoked, activated), not marked deleted", not ent_bad,
              schema=schema, entities=ent_n, wrong=ent_bad[:8])
    return {"want": len(want), "rows": len(stream_rows), "entities": ent_n, "missing": missing, "foreign": foreign,
            "dup": dup, "ent_bad": ent_bad, "waited": waited}


# ---------------------------------------------------------------- the configuration page
def chunks(page):
    return page.locator(CHUNK_CSS)


def chunk_of(page, name):
    """The block of the saved target `name` (its name field)."""
    return page.locator(CHUNK_CSS).filter(has=page.locator(f"input[name='_.name'][value='{name}']"))


def menu_open(page):
    page.get_by_role("button", name="Add target").scroll_into_view_if_needed()
    page.wait_for_timeout(300)
    if page.locator(".jenkins-dropdown:visible").count() == 0:
        page.get_by_role("button", name="Add target").click()
    page.locator(".jenkins-dropdown button.jenkins-dropdown__item").first.wait_for(state="visible")
    return page.locator(".jenkins-dropdown button.jenkins-dropdown__item:visible").all_inner_texts()


def add_block(page, label):
    """Add target, then `label` in the menu; returns the new block."""
    before = chunks(page).count()
    for attempt in range(4):
        try:
            menu_open(page)
            page.locator(".jenkins-dropdown button.jenkins-dropdown__item", has_text=label).first.click(timeout=4000)
            break
        except Exception:  # noqa: core's menu closes when the page moves under it; open it again
            if page.locator(".jenkins-dropdown:visible").count():
                page.mouse.click(8, 400)
    poll(lambda: chunks(page).count() == before + 1, timeout=10, interval=0.2, what="new target block")
    return chunks(page).nth(before)


def pick(blk, field, value, timeout=15000):
    sel = blk.locator(f"select[name='_.{field}']")
    sel.locator(f"option[value='{value}']").wait_for(state="attached", timeout=timeout)
    sel.select_option(value)
    return sel


def fill_db_block(blk, name, schema, cred, host="export-db", tls="VERIFY_FULL", database="audit", port=5432):
    blk.locator("input[name='_.name']").fill(name)
    blk.locator("input[name='_.host']").fill(host)
    blk.locator("input[name='_.port']").fill(str(port))
    blk.locator("input[name='_.database']").fill(database)
    blk.locator("input[name='_.schema']").fill(schema)
    blk.locator("select[name='_.tlsMode']").select_option(tls)
    pick(blk, "credentialsId", cred)


def start_radio(blk, value):
    """Clicks the start point radio `value` (ALL_RETAINED, FROM_MONTH, NOW) by its label, as a person does."""
    r = blk.locator(f"input[type=radio][value='{value}']")
    r.locator("xpath=following-sibling::label").first.click()
    return r.is_checked()


def button_answer(blk, page, button, needle_re, timeout=40):
    """Presses the block's `button` (Test connection, Send test batch) and returns the answer shown under it. An answer
    left from an earlier press is emptied first, so the text returned is the new one."""
    btn = blk.get_by_role("button", name=button)
    btn.scroll_into_view_if_needed()
    blk.evaluate("""(b, re) => { const r = new RegExp(re);
      b.querySelectorAll('.validation-error-area, .ok, .error, .warning').forEach(e => {
        if (r.test(e.textContent)) e.innerHTML = ''; }); }""", needle_re)
    btn.click()
    t0 = time.time()
    while time.time() - t0 < timeout:
        texts = [c.inner_text().strip() for c in blk.locator(".validation-error-area, .ok, .error, .warning").all()
                 if c.is_visible()]
        hit = [x for x in texts if re.search(needle_re, x)]
        if hit:
            return hit[-1]
        page.wait_for_timeout(300)
    return ""


def field_message(blk, field, page, want_re=None, timeout=10):
    """The validation message under the block's field `field` (a select or input named _.<field>), as the page shows it
    after the field's check ran. With `want_re`, waits until the message matches it (or `timeout` passes); without,
    waits `timeout` / 5 seconds for the check to settle."""
    item = blk.locator(f"[name='_.{field}']").first.locator("xpath=ancestor::div[contains(@class,'jenkins-form-item')][1]")
    end = time.time() + (timeout if want_re else timeout / 5)
    text = ""
    while time.time() < end:
        texts = [t.strip() for t in item.locator(".validation-error-area").all_inner_texts()]
        text = " ".join(t for t in texts if t)
        if want_re and re.search(want_re, text):
            return text
        page.wait_for_timeout(250)
    return text


def save_config(page):
    with page.expect_navigation(timeout=60000):
        page.locator("form[name=config] button[name=Submit]").first.click()
    page.wait_for_load_state("load")


def status_box(page, name):
    """The status element of the saved target `name` on the configuration page: (data kind, text)."""
    box = chunk_of(page, name).locator("[data-batch-control-export-status]").first
    if box.count() == 0:
        return None, ""
    return box.get_attribute("data-batch-control-export-status"), box.inner_text().strip()


def page_status(name, user="admin"):
    """The configuration page as `user` over REST: ((data kind, text) of the status of target `name`'s block in the
    editable list, or (None, "")), the page's HTML. A block is the repeated chunk that holds the name field."""
    html = api(user, CONFIG).text
    for part in re.split(r'<div[^>]*name="exportTargets" class="repeated-chunk"', html)[1:]:
        if re.search(r'<input[^>]*name="_\.name"[^>]*value="' + re.escape(name) + r'"', part):
            s = re.search(r'data-batch-control-export-status="([A-Z_]+)"[^>]*>(.*?)</div>\s*</div>', part, re.S)
            return ((s.group(1), text_of(s.group(2))) if s else (None, "")), html
    return (None, ""), html


def frame_and_write(page, name, regions, area, pad=(24, 24)):
    """A documentation image (local only, BC_R32_DOC_IMAGES=1), as r31/channels.py makes them: the sticky header and
    button bar made static, one accent frame per region, the full-width clip around `area` (a locator, or a list of
    locators: the clip spans them all), 256 colours (Pillow)."""
    if not DOC_IMAGES:
        return None
    style = page.add_style_tag(content="#page-header, header.page-header, #bottom-sticker, .bottom-sticker-inner,"
                               " .jenkins-bottom-app-bar { position: static !important; }")
    page.evaluate("window.scrollTo(0, 0)")
    page.wait_for_timeout(300)
    js = """([boxes, colour]) => { for (const f of boxes) { const d = document.createElement('div');
      d.className = 'r32-doc-frame';
      d.style.cssText = `position:absolute;left:${f.x + scrollX}px;top:${f.y + scrollY}px;width:${f.w}px;height:${f.h}px;`
        + `box-sizing:border-box;border:3px solid ${colour};border-radius:8px;pointer-events:none;z-index:2147483647;`;
      document.body.appendChild(d); } }"""
    boxes = []
    for loc in regions:
        b = loc.bounding_box()
        if b:
            boxes.append({"x": round(b["x"] - 9), "y": round(b["y"] - 9), "w": round(b["width"] + 18),
                          "h": round(b["height"] + 18)})
    page.evaluate(js, [boxes, ACCENT])
    got = [b for b in (x.bounding_box() for x in (area if isinstance(area, (list, tuple)) else [area])) if b]
    top, bottom = min(b["y"] for b in got), max(b["y"] + b["height"] for b in got)
    clip = {"x": 0, "y": max(0, round(top - pad[0])), "width": 1280, "height": round(bottom - top + pad[0] + pad[1])}
    path = ROOT / "docs" / "images" / f"{name}.png"
    page.screenshot(path=str(path), clip=clip, full_page=True)
    page.evaluate("() => document.querySelectorAll('.r32-doc-frame').forEach(e => e.remove())")
    style.evaluate("e => e.remove()")
    page.wait_for_timeout(200)
    try:
        from PIL import Image
        Image.open(path).convert("RGB").quantize(colors=256, method=Image.Quantize.MEDIANCUT,
                                                 dither=Image.Dither.NONE).save(path, optimize=True)
    except ImportError:
        note("doc", "Pillow missing: the image is not quantised", path=str(path))
    note("doc", f"docs/images/{name}.png written", bytes=path.stat().st_size, clip=clip)
    return path


def shoot(s, target, name):
    try:
        s.page.evaluate("window.scrollTo(0, 0)")
    except Exception:  # noqa: evidence only
        pass
    return s.shot(target, name)


def secret_token(n=18):
    return secrets.token_urlsafe(n)


# ---------------------------------------------------------------- MySQL / MariaDB (#220, docker exec mysql / mariadb)
# The servers of compose.export.yml (export-mysql: MySQL 8.4, export-mariadb: MariaDB 11.4) and the smoke servers that
# section W starts itself on the stack's network (MySQL 9.7, MariaDB 10.11 and 11.8). The driver works as their
# database administrator: root over the local socket (root may log in from localhost only), never over the network.
MY_ROOT_PW = "e2e-export-root-not-used-by-jenkins"  # compose.export.yml; root is the image's requirement, Jenkins never uses it
MY = f"{PREFIX}-export-mysql"
MDB = f"{PREFIX}-export-mariadb"
# alias -> (image, client, extra server options); the certificate of each alias comes from r32/certs.sh
SMOKE = {"export-mysql97": ("mysql:9.7.2", "mysql", ["--performance-schema=OFF"]),
         "export-mariadb1011": ("mariadb:10.11.20", "mariadb", []),
         "export-mariadb118": ("mariadb:11.8.10", "mariadb", ["--plugin-load-add=auth_parsec"])}
MY_JSON_COLS = {"payload", "parameters", "approver_changes", "approvers", "actions", "created_items", "changed_items",
                "rerun_request_ids"}  # design 11a: section 11's jsonb and text[] columns are JSON


def my_client(ct):
    """The command line client of container `ct`: mysql for the MySQL images, mariadb for the MariaDB ones."""
    return "mariadb" if "mariadb" in ct.rsplit("-export-", 1)[-1] else "mysql"


def my_sql(ct, sql, db=None, user="root", password=MY_ROOT_PW, raw=False, timeout=120, tcp_host=None):
    """Runs `sql` with the server's client in container `ct` (root over the local socket by default; with `tcp_host`,
    over TCP with TLS checked against the stack's CA, as another account). Returns (rc, stdout, stderr)."""
    args = ["docker", "exec", "-i", "-e", f"MYSQL_PWD={password}", ct, my_client(ct), "-u", user, "--batch",
            "--default-character-set=utf8mb4"]
    if raw:
        args += ["--raw", "--skip-column-names"]
    if tcp_host:
        args += ["-h", tcp_host, "--protocol=TCP", "--ssl-ca=/var/export-certs/ca.crt"]
        args += ["--ssl-mode=VERIFY_IDENTITY"] if my_client(ct) == "mysql" else ["--ssl-verify-server-cert"]
    if db:
        args.append(db)
    p = subprocess.run(args, input=sql, capture_output=True, text=True, timeout=timeout)
    return p.returncode, p.stdout, p.stderr.strip()


def _unbatch(v):
    """A value of the client's --batch output: NULL is None, the escapes \\n \\t \\0 \\\\ undone."""
    if v == "NULL":
        return None
    return re.sub(r"\\(.)", lambda m: {"n": "\n", "t": "\t", "0": "\0", "\\": "\\"}.get(m.group(1), m.group(1)), v)


def my_rows(ct, sql, db=None):
    """The rows of one SELECT as a list of dicts of strings (None for NULL); raises with the client's message."""
    rc, out, err = my_sql(ct, sql, db)
    if rc != 0:
        raise RuntimeError(f"{my_client(ct)} in {ct}: {err[:500]}")
    lines = out.split("\n")
    if not lines or not lines[0]:
        return []
    head = lines[0].split("\t")
    return [dict(zip(head, (_unbatch(v) for v in l.split("\t")))) for l in lines[1:] if l != ""]


def my_one(ct, sql, db=None):
    rows = my_rows(ct, sql, db)
    return list(rows[0].values())[0] if rows else None


def my_ready(ct, timeout=120):
    """Waits until the server in `ct` answers on TCP (the image's init server listens on the socket only), so the
    server Jenkins reaches is the real one. mysqladmin ping succeeds once the server answers, even when it refuses the
    login."""
    admin = "mariadb-admin" if my_client(ct) == "mariadb" else "mysqladmin"
    return poll(lambda: subprocess.run(["docker", "exec", ct, admin, "-h127.0.0.1", "--protocol=TCP", "ping"],
                                       capture_output=True, timeout=30).returncode == 0,
                timeout=timeout, interval=1, what=f"{ct} answers on TCP")


def my_tables(ct, db):
    return sorted(r["t"] for r in my_rows(ct, f"SELECT table_name AS t FROM information_schema.tables"
                                              f" WHERE table_schema = '{db}'"))


def my_columns(ct, db):
    """{table: [(column, data_type, column_type, collation)]} of the database's bc_* tables."""
    out = {}
    for r in my_rows(ct, "SELECT table_name AS t, column_name AS c, data_type AS d, column_type AS ct,"
                         f" collation_name AS co FROM information_schema.columns WHERE table_schema = '{db}'"
                         " ORDER BY table_name, ordinal_position"):
        out.setdefault(r["t"], []).append((r["c"], r["d"], r["ct"], r["co"]))
    return out


def my_text_collations(ct, db):
    """{table.column: collation} of every column with a collation (text, enum, set) of the database's bc_* tables,
    apart from the JSON columns of design 11a (MariaDB makes a JSON column a LONGTEXT in utf8mb4_bin)."""
    return {f"{t}.{c}": co for t, cols in my_columns(ct, db).items() for c, d, _, co in cols
            if co is not None and c not in MY_JSON_COLS}


def my_table(ct, db, table):
    """Every row of `table` as dicts: DATETIME(6) as 'YYYY-MM-DD HH:MM:SS.ffffff' (UTC, as stored), BOOLEAN as bool,
    the JSON columns parsed, the rest as the server writes it into JSON (one JSON_OBJECT per row, --raw)."""
    cols = my_columns(ct, db).get(table, [])
    exprs = []
    for c, d, ctype, co in cols:
        # MariaDB refuses JSON_OBJECT over columns of two collations (its JSON columns are utf8mb4_bin, the others
        # utf8mb4_nopad_bin): every text column is read in utf8mb4_bin, which changes no value
        e = (f"DATE_FORMAT(`{c}`, '%Y-%m-%d %H:%i:%s.%f')" if d == "datetime"
             else f"`{c}` COLLATE utf8mb4_bin" if co is not None and c not in MY_JSON_COLS else f"`{c}`")
        exprs.append(f"'{c}', {e}")
    rc, out, err = my_sql(ct, f"SELECT JSON_OBJECT({', '.join(exprs)}) FROM `{db}`.`{table}`;", raw=True)
    if rc != 0:
        raise RuntimeError(f"{ct} {db}.{table}: {err[:400]}")
    booleans = {c for c, d, ctype, _ in cols if ctype.startswith("tinyint(1)")}
    rows = []
    for line in out.split("\n"):
        if not line.strip():
            continue
        r = json.loads(line)
        for k in list(r):
            if k in MY_JSON_COLS and isinstance(r[k], str):
                r[k] = json.loads(r[k])
            elif k in booleans and r[k] is not None:
                r[k] = bool(r[k])
        rows.append(r)
    return rows


def pg_table(schema, table):
    """Every row of a PostgreSQL target's `table` in the form of my_table: timestamptz as UTC text to the microsecond,
    jsonb and text[] as JSON, booleans as booleans."""
    cols = qj(f"SELECT column_name AS c, data_type AS d FROM information_schema.columns WHERE table_schema = '{schema}'"
              f" AND table_name = '{table}' ORDER BY ordinal_position")
    exprs = [(f"to_char({c['c']} AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS.US')" if c["d"].startswith("timestamp")
              else c["c"]) + f" AS {c['c']}" for c in cols]
    return qj(f"SELECT {', '.join(exprs)} FROM {schema}.{table}")


def _row_key(r, drop):
    return json.dumps({k: v for k, v in r.items() if k not in drop}, sort_keys=True, ensure_ascii=False)


def same_rows(schema, ct, db):
    """Design 11a 'the same 13 tables ... with the same names, columns and mapping rules': the PostgreSQL target's
    tables in `schema` against the MySQL / MariaDB target's in `db`, table by table, every row and every column, as
    multisets. Left out: the MySQL-only key_sha256 column; when each was written (bc_event.written_at,
    bc_source.first_seen_at/last_seen_at); and for a snapshot event, which each target reads at its own time (design 9:
    "a snapshot's at is the time the entity was read"), its `at` (also in the payload) and a current row's
    last_event_at when its last event is a snapshot. Returns {table: {"pg": n, "my": n, "only_pg": [...],
    "only_my": [...], "columns": (pg columns, my columns)}} with up to 3 rows of each difference."""
    out = {}
    for t in TABLES:
        pg = pg_table(schema, t)
        my = my_table(ct, db, t)
        drop = {"key_sha256", "written_at", "first_seen_at", "last_seen_at"}

        def snap(r):
            r = dict(r)
            if str(r.get("event_id") or "").startswith("snapshot/") and t == "bc_event":
                r.pop("at", None)
                if isinstance(r.get("payload"), dict):
                    r["payload"] = {k: v for k, v in r["payload"].items() if k != "at"}
            if str(r.get("last_event_id") or "").startswith("snapshot/"):
                r.pop("last_event_at", None)
            r.pop("key_sha256", None)
            return r
        a = sorted(_row_key(snap(r), drop) for r in pg)
        b = sorted(_row_key(snap(r), drop) for r in my)
        sa, sb = {}, {}
        for x in a:
            sa[x] = sa.get(x, 0) + 1
        for x in b:
            sb[x] = sb.get(x, 0) + 1
        only_pg = [x for x in sa if sa[x] > sb.get(x, 0)]
        only_my = [x for x in sb if sb[x] > sa.get(x, 0)]
        pg_cols = sorted(c["c"] for c in qj(f"SELECT column_name AS c FROM information_schema.columns"
                                            f" WHERE table_schema = '{schema}' AND table_name = '{t}'"))
        my_cols = sorted(c for c, _, _, _ in my_columns(ct, db).get(t, []) if c != "key_sha256")
        out[t] = {"pg": len(a), "my": len(b), "only_pg": only_pg[:3], "only_my": only_my[:3],
                  "columns": None if pg_cols == my_cols else (pg_cols, my_cols)}
    return out


def my_events(ct, db):
    return my_rows(ct, f"SELECT event_id AS id, stream, stream_month AS month, stream_offset AS `offset`, entity,"
                       f" entity_key AS `key`, category, op FROM `{db}`.bc_event")


def my_compare(sec, label, ct, db, scope, timeout=150):
    """The exactly-once check of a MySQL / MariaDB target against Jenkins' files, as compare() does it for
    PostgreSQL: every stream line in `scope` is in bc_event under its event id, no stream row without a line of the
    files, no stream position twice, a bc_run row under every run line's event id and a bc_change row per change id."""
    lines = stream_lines()

    def in_scope(l):
        if l["stream"] in ("runs", "changes"):
            first = scope.get(l["stream"])
            return first is not None and l["month"] >= first
        after = scope.get("entities_after")
        return after is not None and l["month"] >= (min(after) if after else "0000-00") \
            and l["offset"] >= after.get(l["month"], 0)
    want = {l["id"]: l for l in lines if in_scope(l)}
    missing = []

    def all_in():
        nonlocal missing
        have = {r["id"] for r in my_events(ct, db)}
        missing = [i for i in want if i not in have]
        return not missing
    t0 = time.time()
    poll(all_in, timeout=timeout, interval=2, what=f"{label}: every line in {db}")
    waited = round(time.time() - t0, 1)
    rows = [r for r in my_events(ct, db) if r["stream"]]
    files = {l["id"] for l in stream_lines()}  # after the rows, as compare() reads them
    stored = set(stream_sizes())
    foreign = [r["id"] for r in rows if r["id"] not in files and f"{r['stream']}/{r['month']}" in stored]
    pos = {}
    for r in rows:
        pos.setdefault((r["stream"], r["month"], r["offset"]), []).append(r["id"])
    dup = [v for v in pos.values() if len(v) > 1]
    ids = [r["id"] for r in rows]
    dup_ids = sorted({i for i in ids if ids.count(i) > 1})[:5]
    run_events = {r["e"] for r in my_rows(ct, f"SELECT event_id AS e FROM `{db}`.bc_run")}
    changes = {r["k"] for r in my_rows(ct, f"SELECT change_id AS k FROM `{db}`.bc_change")}
    run_missing = sorted(i for i, l in want.items() if l["stream"] == "runs" and i not in run_events)[:10]
    change_missing = sorted({l["key"] for l in want.values() if l["stream"] == "changes"} - changes)[:10]
    ok = not missing and not foreign and not dup and not dup_ids and not run_missing and not change_missing
    check(sec, f"{label}: every record of Jenkins' stream files in scope is in {db}.bc_event exactly once (by the "
               "event id of design section 6), no row without a line, no position or event id twice; bc_run has a row "
               "for every run line (by its event id) and bc_change every change id", ok, database=db,
          lines_in_scope=len(want), stream_rows=len(rows), waited_s=waited, missing=missing[:8], foreign=foreign[:8],
          dup_positions=dup[:5], dup_event_ids=dup_ids, run_missing=run_missing, change_missing=change_missing,
          by_stream={s: sum(1 for l in want.values() if l["stream"] == s) for s in ("runs", "changes", "entities")})
    return {"want": len(want), "rows": len(rows), "missing": missing, "foreign": foreign, "dup": dup}


def my_general_log(ct):
    """The server's general log (compose.export.yml: /var/lib/mysql/general.log): a 'Connect' line per connection with
    the account and the transport, then the connection's statements under its thread id."""
    p = subprocess.run(["docker", "exec", ct, "cat", "/var/lib/mysql/general.log"], capture_output=True, timeout=60)
    return p.stdout.decode("utf-8", "replace")


# a general log line: MySQL starts each with an ISO time, MariaDB the first of each second with "YYMMDD H:MM:SS",
# then the thread id and the command
_GL = re.compile(r"^(?:\d{6}\s+\d{1,2}:\d{2}:\d{2}|\S+)?\s+(\d+)\s+([A-Z][A-Za-z ]*?)\t")


def my_logins(ct, user, after_line=0):
    """The general log's authorised connections of `user` after line number `after_line`: [(line no, text)]. MariaDB
    writes the Connect line of every login it tries, before the method has run, and MySQL that of a login refused for
    its transport, so a connection counts only when it then ran a statement (a Query line of its thread id before
    that id connects again); a client that gave up during the handshake runs none."""
    lines = my_general_log(ct).splitlines()
    out = []
    for i, l in enumerate(lines):
        m = _GL.match(l)
        if i < after_line or not m or m.group(2) != "Connect" or not re.search(r"\bConnect\s+" + re.escape(user) + "@", l):
            continue
        tid = m.group(1)
        for later in lines[i + 1:]:
            n = _GL.match(later)
            if n and n.group(1) == tid:
                if n.group(2) == "Query":
                    out.append((i, l.strip()))
                    break
                if n.group(2) in ("Connect", "Quit"):
                    break
    return out


def my_log_mark(ct):
    return len(my_general_log(ct).splitlines())


def _new_my(spec):
    s = dict(spec)
    return [f"def t = cl.loadClass('{EX}.MysqlExportTarget').getConstructor(String, String, String, String)"
            f".newInstance({json.dumps(s['name'])}, {json.dumps(s['host'])}, {json.dumps(s['database'])}, "
            f"{json.dumps(s.get('credentialsId'))})",
            f"t.port = {int(s.get('port', 3306))}",
            f"t.tlsMode = Enum.valueOf(cl.loadClass('{EX}.TlsMode'), {json.dumps(s.get('tlsMode', 'VERIFY_FULL'))})"]


def my_test(host, database, tls, cred, port=3306, user="admin"):
    """Test connection of a MySQL / MariaDB block over REST, as the button posts it (POST with the crumb): the text of
    the answer and its kind (ok, warning, error)."""
    import html as _html
    r = api(user, f"/descriptorByName/{EX}.MysqlExportTarget/testConnection", "POST",
            data={"host": host, "port": str(port), "database": database, "tlsMode": tls, "credentialsId": cred})
    m = re.search(r'class="?(ok|warning|error)', r.text)
    return _html.unescape(text_of(r.text)).strip(), (m.group(1) if m else f"HTTP {r.status_code}")
