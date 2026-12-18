"""e2e-30 (coverage-gap audit of main a05f81ef, report docs/reports/e2e-21.md): units for the plugin code that the JaCoCo
record of the CI e2e suite showed no scenario executing, on top of ../r29/lib.py: screenshots in screenshots/run-30/
(never committed), rows in r30/out/<driver>.jsonl.

The rules of every e2e pass hold: one new browser context per page and account (real login form), the server state read
separately (REST with basic auth; the script console and `docker exec` arrange or read state, never decide a verdict by
changing the plugin's files). Where the behaviour under test is driven by time that an e2e run cannot wait for (the
daily retention work) or by a fault (a SIGKILL), the driver's docstring says exactly what is arranged and how. Each
driver arranges its own items (named r30-*) and accounts (r30-*) idempotently in its first section and restores what it
changes globally (configuration values, node labels, the strategy) in its cleanup, also after a failure. Verdict lines
as in r16..r29: "PASS {...}" / "FAIL {...}" per assertion (ci/shard.py fails a step on a FAIL line or a non-zero exit),
"NOTE {...}" for an observation without a verdict. Every check names the SPEC item or decision it covers and pairs a
positive assertion with a guard that fails if the feature were removed."""
import hashlib
import importlib.util
import json
import pathlib
import re
import subprocess
import time

HERE = pathlib.Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("r29lib", HERE.parent / "r29" / "lib.py")
L29 = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(L29)
L19 = L29.L19
for _m in (L19._r6, L19._l):  # r29/lib.py points r6/lib.py and r16/lib.py at run-29 and r29/out; this pass writes its own
    _m.SHOTS = HERE.parent / "screenshots" / "run-30"
    _m.OUT = HERE / "out"
L19._r6.SHOTS.mkdir(parents=True, exist_ok=True)
L19._r6.OUT.mkdir(parents=True, exist_ok=True)
SHOTS, OUT = L19._r6.SHOTS, L19._r6.OUT

Session, close, api, groovy, gv, ENV, BASE, pw = L29.Session, L29.close, L29.api, L29.groovy, L29.gv, L29.ENV, L29.BASE, L29.pw
check, note, text_of, J, decide, loc_id, tick = L29.check, L29.note, L29.text_of, L29.J, L29.decide, L29.loc_id, L29.tick
builds, next_build, run_req, act_req, queue_items, wait_until = (L29.builds, L29.next_build, L29.run_req, L29.act_req,
                                                                 L29.queue_items, L29.wait_until)
wait_build, activation, changes, facts, has_permission, exists = (L29.wait_build, L29.activation, L29.changes, L29.facts,
                                                                  L29.has_permission, L29.exists)
delete, create, stored_request, runs_of_request, build_params = (L29.delete, L29.create, L29.stored_request,
                                                                 L29.runs_of_request, L29.build_params)
browser_decide, run, CONTAINER, UUID, LOGNAME = L29.browser_decide, L29.run, L29.CONTAINER, L29.UUID, L29.LOGNAME
string_p, job_xml, fs_xml, set_property = L29.string_p, L29.job_xml, L29.fs_xml, L19.set_property
grant_req, open_window, grant, grant_request, run_request = (L29.grant_req, L29.open_window, L29.grant, L29.grant_request,
                                                             L29.run_request)
revoke_open, cancel_pending, node_labels, ready, dexec = L29.revoke_open, L29.cancel_pending, L29.node_labels, L29.ready, L29.dexec
config, set_config, ensure_folder, xml_of, shot_page = L29.config, L29.set_config, L29.ensure_folder, L29.xml_of, L29.shot_page
cli, mails = L19.cli, L19.mails
BC, CFG, FOLDER_XML, H_XML, JH = L29.BC, L29.CFG, L29.FOLDER_XML, L29.H_XML, L29.JH
CLOCK = f"def bc = jenkins.model.Jenkins.get().pluginManager.uberClassLoader.loadClass('{BC}.store.BatchClock')\n"


def ensure_user(uid, perms):
    """Arrangement (script console): a local account `uid` (password BC_OTHER_PASSWORD, mail <uid>@e2e.local) holding
    the permission ids `perms` in the installed matrix strategy (added; nothing is taken away). JCasC re-applies the
    strategy at every boot, so a driver that restarts Jenkins runs this again afterwards. Returns the ids held now."""
    return gv("""import hudson.model.*
import hudson.security.*
import org.jenkinsci.plugins.matrixauth.*
def j = jenkins.model.Jenkins.get(); def u = """ + json.dumps(uid) + """
if (User.getById(u, false) == null) j.getSecurityRealm().createAccount(u, """ + json.dumps(ENV["BC_OTHER_PASSWORD"]) + """)
User.getById(u, true).addProperty(new hudson.tasks.Mailer.UserProperty(u + '@e2e.local'))
def s = j.getAuthorizationStrategy()
""" + json.dumps(list(perms)) + """.each { pid -> s.add(Permission.fromId(pid), new PermissionEntry(AuthorizationType.USER, u)) }
j.save()
def a = User.getById(u, false).impersonate2()
return Permission.getAll().findAll { j.getACL().hasPermission2(a, it) }*.id.sort().join(',')""")


def records(types=None, since=0, target=None):
    """Change records of every stored month (all of batch-control/changes/*.jsonl) of the given types written at or after
    `since` (epoch millis), oldest file first, as dicts (type, user, target, grantId, detail, at)."""
    rows = facts("""def res = []
def d = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control/changes')
(d.listFiles() ?: []).findAll { it.name.endsWith('.jsonl') }.sort { it.name }.each { f ->
  f.eachLine('UTF-8') { l -> try { def m = new groovy.json.JsonSlurper().parseText(l)
    res << [type: m.type, user: m.user, target: m.target, grantId: m.grantId, detail: String.valueOf(m.detail),
            at: m.at, id: m.id, file: f.name] } catch (e) { } } }
return groovy.json.JsonOutput.toJson(res)""")
    return [r for r in rows if (types is None or r["type"] in types) and (r.get("at") or 0) >= since
            and (target is None or r.get("target") == target)]


def now_ms():
    return int(gv("return System.currentTimeMillis()"))


def jacoco_dump():
    """The coverage of this JVM session so far, written to its exec file through the script console (as ci/run.sh does
    before its graceful stop), so a SIGKILL that follows loses nothing that ran before it (output=file writes only on
    a normal exit). 'no agent' on a stack without compose.coverage.yml."""
    return gv("""try { def rt = Class.forName('org.jacoco.agent.rt.RT', true, ClassLoader.getSystemClassLoader())
def a = rt.getMethod('getAgent').invoke(null); a.dump(false); return 'dumped session ' + a.getSessionId() }
catch (Throwable t) { return 'no agent: ' + t.getClass().simpleName }""")


def docker(*args, timeout=240):
    p = subprocess.run(["docker"] + list(args), capture_output=True, text=True, timeout=timeout)
    return p.returncode, (p.stdout + p.stderr).strip()


def container_file(path):
    """The text of `path` in the Jenkins container's file system (also while the container is stopped: docker cp), or
    None when it does not exist."""
    p = subprocess.run(["docker", "cp", f"{CONTAINER}:{path}", "-"], capture_output=True, timeout=60)
    if p.returncode != 0:
        return None
    import io
    import tarfile
    try:
        with tarfile.open(fileobj=io.BytesIO(p.stdout)) as tar:
            member = tar.next()
            return tar.extractfile(member).read().decode("utf-8", "replace") if member and member.isfile() else ""
    except tarfile.TarError:
        return None


def container_ls(path):
    """The entry names of directory `path` in the container (also while it is stopped), or None when it is missing."""
    p = subprocess.run(["docker", "cp", f"{CONTAINER}:{path}", "-"], capture_output=True, timeout=60)
    if p.returncode != 0:
        return None
    import io
    import tarfile
    names = set()
    with tarfile.open(fileobj=io.BytesIO(p.stdout)) as tar:
        for m in tar.getmembers():
            parts = m.name.split("/")
            if len(parts) >= 2 and parts[1]:
                names.add(parts[1])
    return sorted(names)


def log_since(started_iso):
    """The container log written since `started_iso` (docker logs --since)."""
    return docker("logs", "--since", started_iso, CONTAINER, timeout=60)[1]


def docker_now_iso():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - 2))


def reset_clock():
    """The plugin clock back to the system clock (a cleanup, also after a failure)."""
    return gv(CLOCK + "bc.reset(); return bc.clock().zone.id")


def at_clock(epoch_ms, fn):
    """Runs fn() with the plugin clock (BatchClock) fixed at `epoch_ms` in the JVM's default zone, as
    MonthBucketZoneTest and r26/month_zone.py do; the clock is put back afterwards, also when fn() raises."""
    gv(CLOCK + f"bc.setForTest(java.time.Clock.fixed(java.time.Instant.ofEpochMilli({int(epoch_ms)}L), "
               "java.time.ZoneId.systemDefault())); return bc.now().toEpochMilli()")
    try:
        return fn()
    finally:
        reset_clock()


def monitor_text(user="admin"):
    """The text of /manage/ (the administrative monitors) as `user` sees it over REST."""
    return text_of(api(user, "/manage/").text)


def current_month():
    """The current month (YYYY-MM) in the plugin clock's zone, the month whose files the store appends to now."""
    return gv(CLOCK + "return java.time.YearMonth.now(bc.clock()).toString()")


def store_tree(dirs, since=None):
    """{relative path: {size, lines, sha}} of every file directly in the store directories `dirs` (relative to
    batch-control/), each file read once; `lines` counts the lines of a month file (*.jsonl), 0 for any other file.
    With `since` (an earlier store_tree), every month file also carries `prefix`, the SHA-256 of its first bytes up to
    its size in `since` (0 for a new file), and `tail`, its text from the start of the line that holds that byte to
    the end, so appended_only() can tell an append from a rewrite and name the appended lines."""
    sizes = {p: v["size"] for p, v in (since or {}).items() if p.endswith(".jsonl")}
    return facts("""def root = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control'); def out = [:]
def since = new groovy.json.JsonSlurper().parseText('''""" + json.dumps(sizes) + """''')
def track = """ + ("true" if since is not None else "false") + """
def sha = { byte[] b, int n -> def md = java.security.MessageDigest.getInstance('SHA-256'); md.update(b, 0, n)
  md.digest().encodeHex().toString() }
""" + json.dumps(list(dirs)) + """.each { d -> def f = new File(root, d)
  if (f.isDirectory()) f.listFiles().findAll { it.isFile() }.each { x ->
    byte[] b = x.bytes; def p = d + '/' + x.name; def month = x.name.endsWith('.jsonl')
    def v = [size: b.length, lines: month ? new String(b, 'UTF-8').readLines().size() : 0, sha: sha(b, b.length)]
    if (track && month) { int n = Math.min((since[p] ?: 0) as int, b.length); int s = n
      while (s > 0 && b[s - 1] != 10) s--
      v.prefix = sha(b, n); v.tail = new String(b, s, b.length - s, 'UTF-8') }
    out[p] = v } }
return groovy.json.JsonOutput.toJson(out)""")


MONTH_FILE = re.compile(r"(?:^|/)(\d{4}-\d{2})\.jsonl$")
EMPTY_SHA = hashlib.sha256(b"").hexdigest()


def appended_only(before, after, current, owned):
    """Judges the month files (YYYY-MM.jsonl) of two store_tree() snapshots, `after` taken with since=`before`, across a
    window in which the shared stack's own timers may append to the current month: batch-cron and fast build every
    minute and each build appends its run record to runs/<current>.jsonl; a locked cron job's TRIGGER_BLOCKED record and
    the expiry work's closing records go to changes/<current>.jsonl. A month file before `current` (YYYY-MM, the plugin
    clock's month) must be byte for byte the same; one of `current` or later may only have grown: its earlier bytes
    are an unchanged prefix of the new ones (no line removed, changed, truncated or rewritten) and no appended line is
    `owned(line)`, i.e. written by the work under test rather than by a timer. A month file missing in `after` is not
    judged here: every caller judges its deletions itself. Returns ({path: what is wrong}, {path: [appended lines]})."""
    problems, appended = {}, {}
    for p in sorted(set(before) | set(after)):
        m = MONTH_FILE.search(p)
        if not m or p not in after:
            continue
        b, a = before.get(p), after[p]
        was = [b["size"], b["lines"]] if b else None
        if m.group(1) < current:
            if b is None or (a["size"], a["sha"]) != (b["size"], b["sha"]):
                problems[p] = {"earlier month file not identical": [was, [a["size"], a["lines"]]]}
            continue
        if a["size"] < (b["size"] if b else 0) or a.get("prefix") != (b["sha"] if b else EMPTY_SHA):
            problems[p] = {"rewritten, not appended to (its earlier bytes are not a prefix)": [was, [a["size"], a["lines"]]]}
            continue
        lines = [x for x in (a.get("tail") or "").splitlines() if x.strip()]
        if lines:
            appended[p] = lines
        mine = [x for x in lines if owned(x)]
        if mine:
            problems[p] = {"appended lines written by the work under test": mine}
    return problems, appended


def run_record_stored(job, number):
    """Whether the store holds the run record of `job` #number (in any month file of runs/)."""
    return facts(f"""def d = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control/runs'); def hit = false
(d.listFiles() ?: []).findAll {{ it.name.endsWith('.jsonl') }}.each {{ f -> f.eachLine('UTF-8') {{ l ->
  try {{ def m = new groovy.json.JsonSlurper().parseText(l)
    if (m.jobFullName == {json.dumps(job)} && m.number == {int(number)}) hit = true }} catch (e) {{ }} }} }}
return groovy.json.JsonOutput.toJson([stored: hit])""")["stored"]
