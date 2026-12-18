"""e2e-30: user-reachable surfaces the CI record showed no scenario executing: unsupported HTTP verbs on the record pages
(SPEC 4 append-only; HttpVerbs at 0 %), the old grants prefill link (D-66; GrantsSection.getLegacyFormQuery at 0 %), a run
with more than 16 parameters (security-10 S-02; JsonLineScanner.grow at 0 %), two long job names that share the stored
file-name prefix (D-43; PathCodec.sha256Hex at 0 %), the job property's list form set by a Pipeline properties step
(SPEC 3/5 jobApprovers, SPEC 6 allowed upstream jobs; BatchControlJobProperty.copyNonEmpty at 0 %) and a person's
naginator Retry (D-47, D-51; ApprovalQueueDecisionHandler.hasUserIdCause at 0 %).

usage: python surfaces.py [AVLPNJRC]   rows: out/surfaces.jsonl, shots: screenshots/run-30/R30-SF-*.png

A  arrangement: r30-many (20 string parameters P01..P20), r30-props (Pipeline whose script sets the Batch Control
   property in list form), r30-up, r30-nag (exit 1) and the two jobs KA/KB (28 Hangul characters each, the first 27
   equal: their encoded names exceed 250 characters and share the first 180); none approval-required yet.
V  [SPEC 4] PUT, DELETE and PATCH on every record section (requests, activations, grants, changes, incidents, history,
   dashboard) answer 405 with Allow "GET, HEAD, POST" and change nothing (the request, activation and snapshot files
   are the same before and after, the change log only gains what a timer of the shared stack appends meanwhile and no
   record of the callers; the body is noted: it arrives empty); POST on the CSV and JSON exports answers 405 with Allow "GET, HEAD".
   Guard: GET of the same URLs answers 200, and the requester (no ViewHistory) gets no 405 for history (the permission
   check comes first, so the verb tells her nothing).
L  [D-66] the requester opens an old prefill link /batch-control/grants/?scopeFullName=r30-props&actions=CONFIGURE&
   reason=... in the browser: she lands on the request form with the job and CONFIGURE filled in and the reason not
   carried; submitting it stores a PENDING CONFIGURE request for r30-props. Guard: the list URL without a prefill
   parameter shows the list (no redirect).
P  [security-10 S-02] the administrator runs r30-many with P01..P20 = v01..v20: the History page (approver-1) and runs.csv
   list the run with all 20 values; the stored run record carries 20 parameters.
N  [D-43] KA and KB keep their own state: requester's activation change of KA, approved, changes KA's activation only;
   the administrator's description saves of KA then KB give each CONFIGURE record a diff against its own previous
   configuration (KB's diff names KB's old and new description, never KA's); the store holds two different shortened
   snapshot files (prefix~sha256).
J  [SPEC 5, SPEC 6] a build of r30-props runs properties([batchControl(approvalRequired: true, jobApprovers:
   ['approver-2', ''], allowedUpstreamJobs: ['r30-up', ''], ...)]): the stored property has approval required, the job
   approvers [approver-2] and the allowed upstream jobs [r30-up] (blank entries dropped); the configure page shows them.
   The next step works: the requester's run request designating approver-2 is approved by approver-2 and runs once.
   Guards: approver-1, not on the job's list, cannot approve a request on it; after the later builds the requester's
   plain Build does not run without an approval. r30-props2 (the same script) is built once by the administrator, then
   the requester's plain Build must not run without an approval. Both jobs already carry a Batch Control property when
   the step first runs (as every job created while run control is on does, D-31): J is red on main a05f81ef, see
   docs/reports/e2e-21.md.
R  [D-47, D-51] r30-nag #1 failed before approval was required; then approval is required. The requester clicks Retry on
   #1 in the browser: nothing is queued or built, one record names the requester, "a Retry" and build #1. Guard: an
   approved run request of hers still runs it (EXECUTED).
C  cleanup: the r30-* jobs of this driver deleted, the requester's pending requests cancelled."""
import csv
import io
import json
import re
import sys
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, J, Session  # noqa: E402

lib.LOGNAME[0] = "surfaces"
R, A1, A2 = "requester", "approver-1", "approver-2"
MANY, PROPS, UP, NAG = "r30-many", "r30-props", "r30-up", "r30-nag"
PROPS2 = "r30-props2"
KA, KB = "가" * 27 + "나", "가" * 27 + "다"
SECTIONS = ["requests", "activations", "grants", "changes", "incidents", "history", "dashboard"]
PROPS_SCRIPT = ("properties([batchControl(approvalRequired: true, blockTimer: false, blockUpstream: true, "
                "jobApprovers: ['approver-2', ''], allowedUpstreamJobs: ['r30-up', ''])])\necho 'r30 props set'")
S = {}


def prop_of(job):
    return lib.facts(f"""def j = jenkins.model.Jenkins.get().getItemByFullName({lib.json.dumps(job)})
def p = j?.getProperty(jenkins.model.Jenkins.get().pluginManager.uberClassLoader.loadClass('{lib.BC}.config.BatchControlJobProperty'))
return groovy.json.JsonOutput.toJson(p == null ? [:] : [approvalRequired: p.approvalRequired, blockTimer: p.blockTimer,
  blockUpstream: p.blockUpstream, jobApprovers: p.jobApprovers, allowedUpstreamJobs: p.allowedUpstreamJobs])""")


def store_files(since=None):
    return lib.store_tree(["requests/run", "requests/grant", "activation-requests", "changes", "snapshots", "activations"],
                          since)


def by_caller(line):
    """Whether a change-log line was written for one of the accounts that send the refused verbs (admin, approver-1):
    what a verb that changed something would have recorded. A line that is not a record counts as theirs too."""
    try:
        return json.loads(line).get("user") in ("admin", A1)
    except ValueError:
        return True


def sec_A():
    for j in (MANY, PROPS, PROPS2, UP, NAG, KA, KB):
        lib.delete(j)
    params = "".join(lib.string_p(f"P{i:02d}", "") for i in range(1, 21))
    made = {MANY: lib.L29.fresh_job(MANY, lib.fs_xml(description="e2e-30 20 parameters", shell="echo r30 many",
                                                      params=params), approval=False),
            PROPS: lib.L29.fresh_job(PROPS, lib.job_xml("wf", script=PROPS_SCRIPT), approval=False),
            PROPS2: lib.L29.fresh_job(PROPS2, lib.job_xml("wf", script=PROPS_SCRIPT), approval=False),
            UP: lib.L29.fresh_job(UP, lib.fs_xml(description="e2e-30 upstream", shell="echo r30 up"), approval=False),
            NAG: lib.L29.fresh_job(NAG, lib.fs_xml(description="e2e-30 nag", shell="echo r30 nag; exit 1"), approval=False),
            KA: lib.L29.fresh_job(KA, lib.fs_xml(description="e2e-30 KA1", shell="echo ka"), approval=False),
            KB: lib.L29.fresh_job(KB, lib.fs_xml(description="e2e-30 KB1", shell="echo kb"), approval=False)}
    enc = {k: len(k.encode("utf-8")) * 3 for k in (KA, KB)}
    check("A", "arrangement: the jobs fresh without approval; KA and KB encode to more than 250 characters (shortened) and "
          "share the first 180", all(made.values()) and all(v > 250 for v in enc.values()),
          made={k[:12]: v for k, v in made.items()}, encoded_length=list(enc.values()))


# ---------------------------------------------------------------- V: verbs
def sec_V():
    month = lib.current_month()
    before = store_files()
    out = {}
    for sec in SECTIONS:
        for verb in ("PUT", "DELETE", "PATCH"):
            r = api("admin", f"/batch-control/{sec}/", verb)
            out[f"{verb} {sec}"] = (r.status_code, r.headers.get("Allow"))
            S.setdefault("body", lib.text_of(r.text)[:200])
    r = api("approver-1", "/batch-control/requests/", "DELETE")
    out["DELETE requests (approver-1)"] = (r.status_code, r.headers.get("Allow"))
    after = store_files(before)
    bad = {k: v for k, v in out.items() if v != (405, "GET, HEAD, POST")}
    logs, appended = lib.appended_only(before, after, month, by_caller)
    gone_logs = sorted(p for p in before if p.endswith(".jsonl") and p not in after)
    changed = sorted(k for k in set(before) | set(after) if not k.endswith(".jsonl")
                     and before.get(k, {}).get("size") != after.get(k, {}).get("size"))
    check("V", "[SPEC 4] PUT, DELETE and PATCH on every record section answer 405 with Allow 'GET, HEAD, POST' and change "
          "nothing: every store file of requests, activations and snapshots unchanged; every change log of an earlier "
          "month byte for byte the same, the current month's only appended to (its earlier bytes unchanged) and by no "
          "record of admin or approver-1 (a timer of the shared stack may append, e.g. a locked cron job's "
          "TRIGGER_BLOCKED: named here)", not bad and not changed and not gone_logs and not logs, refused=len(out),
          unexpected=bad, changed=changed, change_logs=logs, gone=gone_logs, appended=appended)
    note("V", "the body of the 405 (HttpVerbs sends 'Batch Control records are append-only; use the named POST "
         "endpoints' as the error message)", body=S["body"])
    exports = {}
    for path in ("/batch-control/history/runs.csv", "/batch-control/history/requests.csv",
                 "/batch-control/history/summary"):
        r = api("approver-1", path, "POST")
        exports[path] = (r.status_code, r.headers.get("Allow"))
    check("V", "POST on the read-only CSV and JSON exports answers 405 with Allow 'GET, HEAD'",
          all(v == (405, "GET, HEAD") for v in exports.values()), exports=exports)
    gets = {sec: api("approver-1" if sec in ("history", "changes", "incidents", "dashboard") else "admin",
                     f"/batch-control/{sec}/").status_code for sec in SECTIONS}
    gets.update({p: api("approver-1", p).status_code for p in exports})
    req_put = api(R, "/batch-control/history/", "PUT").status_code
    check("V", "guard: GET of the same URLs answers 200, and the requester (no ViewHistory) gets no 405 for history: the "
          "permission check comes first", all(v == 200 for v in gets.values()) and req_put in (403, 404),
          gets=gets, requester_put=req_put)


# ---------------------------------------------------------------- L: legacy prefill link
def sec_L():
    s = Session(R, fresh=True)
    s.go(f"/batch-control/grants/?scopeFullName={PROPS}&actions=CONFIGURE&reason=not-carried")
    url = s.page.url.replace(lib.BASE, "")
    scope = s.page.locator("input[name=scopeFullName]").first.input_value() if s.page.locator(
        "input[name=scopeFullName]").count() else None
    configure = s.page.locator("input[name=actions][value=CONFIGURE]").first
    checked = configure.is_checked() if configure.count() else None
    reason = s.page.locator("textarea[name=reason]").first.input_value() if s.page.locator("textarea[name=reason]").count() else None
    s.shot("#main-panel", "R30-SF-L-01-legacy-link-form")
    check("L", "[D-66] the old prefill link lands on the request form with the job and CONFIGURE filled in; the reason is "
          "not carried", url == f"/batch-control/grants/new?scopeFullName={PROPS}&actions=CONFIGURE" and scope == PROPS
          and checked and reason == "", url=url, scope=scope, checked=checked, reason=reason)
    mark = lib.now_ms()
    s.page.locator("textarea[name=reason]").first.fill("e2e-30 from the old prefill link")
    box = s.page.locator("input[name=approvers][value='approver-1']").first
    if box.count() and not box.is_checked():
        box.locator("xpath=..").locator("label").first.click()
    with s.page.expect_navigation(timeout=30000) as nav:
        s.page.locator("#main-panel button[name=Submit], #main-panel button.jenkins-button--primary").first.click()
    s.page.wait_for_load_state("load")
    landing = s.page.url.replace(lib.BASE, "")
    s.shot("#main-panel", "R30-SF-L-02-submitted")
    s.done()
    mine = [g for g in lib.facts("""def d = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control/requests/grant'); def out = []
d.listFiles().findAll { it.name.endsWith('.xml') }.each { f -> def x = new XmlSlurper().parse(f)
  out << [id: x.id.text(), status: x.status.text(), scope: x.scope.fullName.text(), actions: x.actions.text(), created: x.createdAtMillis.text(),
          requester: x.requester.text()] }
return groovy.json.JsonOutput.toJson(out)""") if g["requester"] == R and g["scope"] == PROPS and int(g["created"] or 0) >= mark]
    S["legacy_request"] = [g["id"] for g in mine]
    check("L", "the next step works: submitting the prefilled form stores one PENDING CONFIGURE request for r30-props and "
          "lands on its page", nav.value is not None and len(mine) == 1 and mine[0]["status"] == "PENDING"
          and "CONFIGURE" in mine[0]["actions"] and mine[0]["id"] in landing, landing=landing, stored=mine)
    r = api(R, "/batch-control/grants/")
    check("L", "guard: the list URL without a prefill parameter shows the list (200, no redirect)", r.status_code == 200
          and "Location" not in r.headers, status=r.status_code)


# ---------------------------------------------------------------- P: 20 parameters
def sec_P():
    values = {f"P{i:02d}": f"v{i:02d}" for i in range(1, 21)}
    n = lib.next_build(MANY)
    st = api("admin", J(MANY) + "/buildWithParameters", "POST", data=values).status_code
    res = lib.wait_build(MANY, n)[0]
    stored = lib.facts(f"""def out = []; def f = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control/runs')
f.listFiles().findAll {{ it.name.endsWith('.jsonl') }}.each {{ x -> x.eachLine('UTF-8') {{ l -> def m = new groovy.json.JsonSlurper().parseText(l)
  if (m.jobFullName == '{MANY}' && m.number == {n}) out << (m.parameters ?: [:]) }} }}
return groovy.json.JsonOutput.toJson(out)""")
    s = Session(A1, fresh=True)
    s.go(f"/batch-control/history/?job={MANY}")
    folded = s.page.locator("details > summary", has_text="17 more").first
    had_fold = folded.count() > 0
    if had_fold:
        folded.click()
    page = s.text()
    s.shot("#main-panel", "R30-SF-P-01-history-20-parameters")
    s.done()
    r = api(A1, f"/batch-control/history/runs.csv?job={MANY}")
    rows = [x for x in csv.DictReader(io.StringIO(r.text.lstrip("﻿"))) if x.get("jobFullName") == MANY]
    in_csv = rows[0]["parameters"] if rows else ""
    check("P", "[security-10 S-02] a run with 20 parameters: the stored run record carries all 20, and the History page and "
          "runs.csv list every one of them (P01=v01 .. P20=v20; the page shows three and folds 17, opened here)", st == 201 and res == "SUCCESS" and stored
          and stored[-1] == values and had_fold and all(f"{k}={v}" in page for k, v in values.items())
          and all(f"{k}={v}" in in_csv for k, v in values.items()), build=n, stored=stored, csv=in_csv[:400],
          page=page[page.find(MANY):][:500])


# ---------------------------------------------------------------- N: long names
def diff_of(job, mark):
    recs = [x for x in lib.records(["CONFIGURE"], mark) if x["target"] == job]
    if not recs:
        return None, None
    rid = recs[-1]["id"]
    return rid, lib.gv(f"""def f = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control/changes/diff/{rid}.patch')
return f.exists() ? f.getText('UTF-8') : 'no patch'""")


def sec_N():
    before = {k: lib.activation(k) for k in (KA, KB)}
    action = "HOLD" if before[KA] == "activated" else "ACTIVATE"
    st, aid = lib.act_req(R, KA, action, "e2e-30 long name: change KA only")
    dec = lib.decide(A1, "activations", aid, "approve", "e2e-30") if aid else None
    after = {k: lib.activation(k) for k in (KA, KB)}
    check("N", "[D-43] the approved activation change of KA changes KA's state only; KB, whose stored file name shares "
          "KA's first 180 characters, keeps its own", aid and dec in (200, 302) and after[KA] != before[KA]
          and after[KB] == before[KB], before=before, after=after, action=action)
    mark = lib.now_ms()
    sa = api("admin", J(KA) + "/config.xml", "POST", headers=lib.H_XML,
                         data=lib.fs_xml(description="e2e-30 KA2", shell="echo ka").encode("utf-8")).status_code
    sb = api("admin", J(KB) + "/config.xml", "POST", headers=lib.H_XML,
                         data=lib.fs_xml(description="e2e-30 KB2", shell="echo kb").encode("utf-8")).status_code
    _, da = diff_of(KA, mark)
    _, db = diff_of(KB, mark)
    check("N", "each CONFIGURE diff is against the item's own previous configuration: KA's names KA1 -> KA2, KB's names "
          "KB1 -> KB2 and never KA's description", sa == 200 and sb == 200 and da and db
          and re.search(r"^-.*e2e-30 KA1", da, re.M) and re.search(r"^\+.*e2e-30 KA2", da, re.M)
          and re.search(r"^-.*e2e-30 KB1", db, re.M) and re.search(r"^\+.*e2e-30 KB2", db, re.M) and "KA" not in db,
          diff_a=(da or "")[:400], diff_b=(db or "")[:400])
    files = store_files()
    shortened = sorted(k for k in files if k.startswith("snapshots/") and "~" in k
                       and k.split("/", 1)[1].startswith("%EA%B0%80" * 20))
    check("N", "the store holds two different shortened snapshot files for KA and KB (the shared prefix, '~', then the "
          "sha-256 of the full name)", len(shortened) == 2 and all(re.fullmatch(r"snapshots/[%0-9A-F]{180}~[0-9A-F]{64}\.xml", x)
                                                                    for x in shortened), files=shortened)
    lib.shot_page("admin", J(KB) + "/", "R30-SF-N-01-kb-own-state")


# ---------------------------------------------------------------- J: list form from a Pipeline properties step
def copies_of(job):
    return lib.gv(f"""return jenkins.model.Jenkins.get().getItemByFullName('{job}').getAllProperties().findAll {{
  it.class.name == '{lib.BC}.config.BatchControlJobProperty' }}.collect {{ 'approvalRequired=' + it.approvalRequired +
  ' jobApprovers=' + it.jobApprovers + ' allowedUpstreamJobs=' + it.allowedUpstreamJobs }}.join(' | ')""")


def sec_J():
    n = lib.next_build(PROPS)
    st = api("admin", J(PROPS) + "/build?delay=0sec", "POST").status_code
    res, console = lib.wait_build(PROPS, n)
    p = prop_of(PROPS)
    note("J", "the Batch Control properties the job carries after the build (Job#addProperty appends; the plugin reads the "
         "first)", copies=copies_of(PROPS))
    check("J", "[SPEC 5, SPEC 6] the properties step's list form is stored: approval required, job approvers [approver-2], "
          "allowed upstream jobs [r30-up], blank entries dropped", st == 201 and res == "SUCCESS"
          and p == {"approvalRequired": True, "blockTimer": False, "blockUpstream": True, "jobApprovers": [A2],
                    "allowedUpstreamJobs": [UP]}, result=res, property=p, console=console[-300:])
    s = Session("admin", fresh=True)
    s.go(J(PROPS) + "/configure")
    shown = {n_: s.page.locator(f"textarea[name='_.{n_}'], input[name='_.{n_}']").first.input_value()
             if s.page.locator(f"textarea[name='_.{n_}'], input[name='_.{n_}']").count() else None
             for n_ in ("jobApproversText", "allowedUpstreamJobsText")}
    s.shot("#main-panel", "R30-SF-J-01-configure-shows-lists")
    s.done()
    check("J", "the configure page shows the stored lists", (shown["jobApproversText"] or "").strip() == A2
          and (shown["allowedUpstreamJobsText"] or "").strip() == UP, shown=shown)
    st1, rid1, r1 = lib.run_req(R, PROPS, "e2e-30 approver-1 is not on the job's list", approvers=(A1,))
    d1 = lib.decide(A1, "requests", rid1, "approve", "e2e-30") if rid1 else None
    x1 = lib.run_request(rid1) if rid1 else {}
    check("J", "guard: approver-1, not on the job's approver list, cannot approve a request on r30-props (refused at "
          "submission or at the decision; nothing runs)", (rid1 is None or x1.get("status") == "PENDING")
          and lib.next_build(PROPS) == n + 1, submit=st1, decide=d1, stored=x1.get("status"),
          page=lib.text_of(r1.text)[:300] if rid1 is None else None)
    if rid1:
        api(R, f"/batch-control/requests/{rid1}/cancel", "POST")
    n2 = lib.next_build(PROPS)
    st2, rid2, _ = lib.run_req(R, PROPS, "e2e-30 designating the job's approver", approvers=(A2,))
    d2 = lib.decide(A2, "requests", rid2, "approve", "e2e-30") if rid2 else None
    res2 = lib.wait_build(PROPS, n2)[0]
    x2 = lib.wait_until(lambda: lib.run_request(rid2).get("status") == "EXECUTED" and lib.run_request(rid2), 60, 2) \
        or lib.run_request(rid2)
    check("J", "the next step works: the requester's run request designating approver-2 is approved by approver-2 and "
          "runs once", rid2 and d2 in (200, 302) and res2 == "SUCCESS" and x2.get("executedRunId") == f"{PROPS}#{n2}",
          decide=d2, result=res2, stored={k: x2.get(k) for k in ("status", "executedRunId")})
    note("J", "the Batch Control properties r30-props carries after its later builds ran the step again", copies=copies_of(PROPS))
    n3 = lib.next_build(PROPS)
    st3 = api(R, J(PROPS) + "/build?delay=0sec", "POST").status_code
    lib.wait_until(lambda: lib.next_build(PROPS) > n3, 20, 1)
    time.sleep(2)
    check("J", "after its later builds, the requester's plain Build of r30-props does not run without an approval (no new "
          "build)", lib.next_build(PROPS) == n3, build=st3, next_build=[n3, lib.next_build(PROPS)])
    # r30-props2: the same script, built once by the administrator; the requester's plain Build comes right after
    m = lib.next_build(PROPS2)
    api("admin", J(PROPS2) + "/build?delay=0sec", "POST")
    lib.wait_build(PROPS2, m)
    before = copies_of(PROPS2)
    st4 = api(R, J(PROPS2) + "/build?delay=0sec", "POST").status_code
    lib.wait_until(lambda: lib.next_build(PROPS2) > m + 1, 20, 1)
    time.sleep(2)
    check("J", "[SPEC 6] after the first build of r30-props2 ran properties([batchControl(approvalRequired: true, ...)]), "
          "the requester's plain Build does not run without an approval (no new build)", lib.next_build(PROPS2) == m + 1,
          build=st4, next_build=[m + 1, lib.next_build(PROPS2)], copies_before=before, copies_after=copies_of(PROPS2))


# ---------------------------------------------------------------- R: a person's naginator Retry
def sec_R():
    n = lib.next_build(NAG)
    api("admin", J(NAG) + "/build?delay=0sec", "POST")
    res = lib.wait_build(NAG, n)[0]
    prop = lib.set_property(NAG, approval=True, timer=False, upstream=False)
    mark = lib.now_ms()
    s = Session(R, fresh=True)
    s.go(J(NAG) + f"/{n}/")
    link = s.page.locator(f"a.task-link[href$='/{NAG}/{n}/retry/']").first
    offered = link.count() > 0
    toast = None
    if offered:
        link.click()
        s.page.wait_for_timeout(2500)
        toast = " ".join(s.page.locator("#notification-bar, .jenkins-notification").all_inner_texts()).strip()
    s.shot("body", "R30-SF-R-01-retry-clicked")
    s.done()
    time.sleep(3)
    recs = [x for x in lib.records(None, mark) if x["target"] == NAG]
    want = (f"Blocked a Retry of job '{NAG}' build #{n} by '{R}' - a re-run does not reuse an earlier approval; submit a "
            "new run request")
    check("R", "[D-47, D-51] the requester's click on Retry of a failed build, once approval is required, is refused: "
          "nothing queued or built, one record names her, 'a Retry' and the build", res == "FAILURE" and offered
          and "approvalRequired=true" in prop and lib.next_build(NAG) == n + 1 and not lib.queue_items(NAG)
          and len(recs) == 1 and recs[0]["detail"].endswith(want) and recs[0]["user"] == R, toast=toast, records=recs)
    note("R", "what the person sees after clicking Retry (core's task link shows a toast)", toast=toast)
    n2 = lib.next_build(NAG)
    st, rid, _ = lib.run_req(R, NAG, "e2e-30 the approved way after the refused Retry")
    lib.decide(A1, "requests", rid, "approve", "e2e-30")
    res2 = lib.wait_build(NAG, n2)[0]
    x = lib.wait_until(lambda: lib.run_request(rid).get("status") == "EXECUTED" and lib.run_request(rid), 60, 2) \
        or lib.run_request(rid)
    check("R", "guard: her approved run request still runs the job (EXECUTED)", x.get("executedRunId") == f"{NAG}#{n2}"
          and res2 == "FAILURE", stored={k: x.get(k) for k in ("status", "executedRunId")}, result=res2)


def cleanup():
    out = {"cancelled": lib.cancel_pending(R, "r30-"), "deleted": {j[:12]: lib.delete(j) for j in (MANY, PROPS, PROPS2, UP, NAG,
                                                                                         KA, KB)}}
    note("cleanup", "pending requests cancelled, the jobs deleted", **out)


if __name__ == "__main__":
    lib.run(sys.argv, {"A": sec_A, "V": sec_V, "L": sec_L, "P": sec_P, "N": sec_N, "J": sec_J, "R": sec_R}, cleanup)
