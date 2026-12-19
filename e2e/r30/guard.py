"""e2e-30: the authorization guard of a permission window (SPEC 2, D-58: "a guarded item's authorization cannot be widened
by anyone but an administrator through the web"; D-58a (2) "whoever saved: a build, SYSTEM, a script, another user";
D-58a (3) the administrator's HTTP save; D-48 the saver is told; D-58a "guarding follows renames and moves", T-GAP-320).

usage: python guard.py [AHPRC]   rows: out/guard.jsonl, shots: screenshots/run-30/R30-G-*.png
No CI scenario had widened the authorization property of a guarded item as someone other than the window's holder
(GrantViolationGuard.revertWidening, narrowToBaseline, BuildLogNotice at 0 %), nor renamed or moved an item changed under
a window (GrantService lines 1107, 1112, 1118, carriedBelow at 0 %). The widening is a matrix-auth job authorization
property (USER:r30-other Job/Build) added to a job: by r30-cfg (native Overall/Read, Job/Read, Job/Configure) posting the
job's config.xml, by the administrator the same way, and by a Pipeline build's properties step (builds run as SYSTEM: no
build authenticator in this stack). Accounts: requester holds the windows (JCasC), approver-1 approves them.

A  arrangement: r30-cfg and r30-other; folder r30-guard with r30-guard/job (Freestyle) and r30-guard/wf (Pipeline whose
   script widens its own authorization with properties([authorizationMatrix(...)])), and the root job r30-plain; none
   approval-required; the requester's CONFIGURE window W1 on r30-guard approved (premise: both jobs are guarded, nothing
   is changed under it).
H  [D-58a (2), D-48] r30-cfg posts r30-guard/job's config.xml with a new description and the widening: the answer is 403
   with the plugin's explanation, the stored job keeps the description but not the entry, and one GRANT_VIOLATION record
   names r30-cfg, the job, W1 and exactly what was undone. [D-58a (3)] the administrator's same save stands (no record).
   [D-58a (2)] r30-cfg then adds Job/Cancel to that property: it is narrowed back to the administrator's entry (403, one
   record naming only the added entry).
   Guard: the same widening by r30-cfg on r30-plain (no window) stands.
P  [D-58a (2), D-58] the administrator builds r30-guard/wf: the build's log has the plugin's notice that it widened the
   job's authorization and that the change was undone, the stored job has no authorization property, one GRANT_VIOLATION
   record names SYSTEM and W1. Guard: after W1 is revoked (nothing was changed under it, so nothing is guarded any more)
   the same build's widening stands.
R  [D-58a, T-GAP-320] folder r30-gr with child, r30-m1, r30-m2; the requester's CONFIGURE windows W2 on r30-gr and W3
   on r30-gr/child (a window names exactly one item, D-71); she saves the child under W3; the administrator moves
   r30-gr/r30-m1 to the root while W2 is active (the window covered it and no longer does); she saves the folder under W2;
   both windows are revoked; the administrator renames r30-gr to r30-gr2 on the rename page; then moves r30-gr2/r30-m2 to
   the root (guarded through the changed folder above it). The changed items follow every step: W3 {r30-gr2/child}, W2
   {r30-gr2, r30-m1, r30-m2}; the monitor lists them; r30-cfg's widening of r30-gr2/child, r30-m1 and r30-m2 is undone
   (one record each), while the same widening of r30-plain stands.
C  cleanup: every r30-g* item reviewed (monitor) and deleted, W1/W2 revoked, the r30-plain property removed."""
import re
import sys

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, J, Session  # noqa: E402

lib.LOGNAME[0] = "guard"
R, CFGU, OTHER = "requester", "r30-cfg", "r30-other"
FOLDER, JOB, WF, PLAIN = "r30-guard", "r30-guard/job", "r30-guard/wf", "r30-plain"
GR, GR2 = "r30-gr", "r30-gr2"
ENTRY = f"USER:{OTHER} hudson.model.Item.Build"
AUTH = ("<hudson.security.AuthorizationMatrixProperty><inheritanceStrategy class="
        "'org.jenkinsci.plugins.matrixauth.inheritance.InheritParentStrategy'/>"
        f"<permission>USER:hudson.model.Item.Build:{OTHER}</permission></hudson.security.AuthorizationMatrixProperty>")
WIDEN = (f"properties([authorizationMatrix(inheritanceStrategy: inheriting(), entries: [user(name: '{OTHER}', "
         "permissions: ['Job/Build'])])])\necho 'r30 after the properties step'")
MONITOR = "/administrativeMonitor/batch-control-strategy"  # the strategy monitor's id (r27/lib.py STRATEGY_MONITOR)
S = {}


def config_xml(item):
    return api("admin", J(item) + "/config.xml").text


def widened_xml(item, description):
    """The item's stored config.xml with the widening added to its properties and the description replaced."""
    x = config_xml(item)
    x = re.sub(r"<description>.*?</description>|<description/>", f"<description>{description}</description>", x, count=1,
               flags=re.S)
    return re.sub(r"<properties>|<properties/>", lambda m: "<properties>" + AUTH + ("</properties>" if m.group(0).endswith("/>") else ""),
                  x, count=1)


def post_xml(user, item, xml):
    r = api(user, J(item) + "/config.xml", "POST", data=xml.encode("utf-8"), headers=lib.H_XML)
    return r.status_code, lib.text_of(r.text)


def has_entry(item):
    return f"USER:hudson.model.Item.Build:{OTHER}" in config_xml(item)


def violations(mark, target):
    return [r for r in lib.records(["GRANT_VIOLATION"], mark) if r["target"] == target]


def changed_of(gid):
    return sorted(x for x in (lib.grant(gid).get("changedItems") or "").split("|") if x)


def sec_A():
    S["cfg"] = lib.ensure_user(CFGU, ["hudson.model.Hudson.Read", "hudson.model.Item.Read", "hudson.model.Item.Configure"])
    S["other"] = lib.ensure_user(OTHER, ["hudson.model.Hudson.Read"])
    for item in (FOLDER, GR, GR2, "r30-m1", "r30-m2", PLAIN):
        lib.delete(item)
    folder = lib.create(FOLDER, lib.FOLDER_XML)
    made = {JOB: lib.L29.fresh_job(JOB, lib.fs_xml(description="e2e-30 guard", shell="echo r30 guard"), approval=False),
            WF: lib.L29.fresh_job(WF, lib.job_xml("wf", script=WIDEN), approval=False),
            PLAIN: lib.L29.fresh_job(PLAIN, lib.fs_xml(description="e2e-30 plain", shell="echo r30 plain"), approval=False)}
    gid, g = lib.open_window(R, FOLDER, ["CONFIGURE"], 60, "e2e-30 guard W1")
    S["w1"] = gid
    guarded = lib.facts(f"""def g = jenkins.model.Jenkins.get().pluginManager.uberClassLoader.loadClass('{lib.BC}.security.GrantService')
  .getMethod('get').invoke(null)
return groovy.json.JsonOutput.toJson([job: g.isGuardedItem('{JOB}'), wf: g.isGuardedItem('{WF}'), plain: g.isGuardedItem('{PLAIN}')])""")
    check("A", "arrangement: r30-cfg holds Overall/Read, Job/Read, Job/Configure natively; r30-guard/job, r30-guard/wf and "
          "r30-plain fresh without approval; requester's CONFIGURE window W1 on r30-guard open and nothing changed under it; "
          "both jobs below it guarded, r30-plain not", "hudson.model.Item.Configure" in S["cfg"] and folder == 200
          and all(made.values()) and g.get("open") and not changed_of(gid)
          and guarded == {"job": True, "wf": True, "plain": False}, cfg=S["cfg"], made=made, window=gid, guarded=guarded)


def sec_H():
    mark = lib.now_ms()
    st, body = post_xml(CFGU, JOB, widened_xml(JOB, "e2e-30 guard: saved by r30-cfg"))
    stored = config_xml(JOB)
    recs = violations(mark, JOB)
    want = (f"The authorization property of this item, which is guarded because of a permission window, was widened by "
            f"'{CFGU}' ({ENTRY}); the widening was undone.")
    check("H", "[D-58a (2)] r30-cfg's widening of the guarded job is undone: the stored job has the new description but no "
          "USER:r30-other entry, and exactly one GRANT_VIOLATION record names r30-cfg, the job, W1 and what was undone",
          "saved by r30-cfg" in stored and not has_entry(JOB) and len(recs) == 1 and recs[0]["user"] == CFGU
          and recs[0]["grantId"] == S["w1"] and recs[0]["detail"] == want, status=st, records=recs)
    check("H", "[D-48] r30-cfg is told: the save answers 403 with the plugin's explanation", st == 403
          and ("permission window" in body or "Batch Control" in body), status=st, body=body[:500])
    lib.shot_page(CFGU, J(JOB) + "/", "R30-G-H-01-job-after-undone-widening")
    mark = lib.now_ms()
    st_a, _ = post_xml("admin", JOB, widened_xml(JOB, "e2e-30 guard: saved by the administrator"))
    check("H", "[D-58a (3)] the administrator's same save through the web stands: the entry is stored, no record",
          st_a == 200 and has_entry(JOB) and not violations(mark, JOB), status=st_a)
    mark = lib.now_ms()
    more = config_xml(JOB).replace("</hudson.security.AuthorizationMatrixProperty>",
                                   f"<permission>USER:hudson.model.Item.Cancel:{OTHER}</permission>"
                                   "</hudson.security.AuthorizationMatrixProperty>", 1)
    st_n, _ = post_xml(CFGU, JOB, more)
    stored, recs = config_xml(JOB), violations(mark, JOB)
    want = (f"The authorization property of this item, which is guarded because of a permission window, was widened by "
            f"'{CFGU}' (USER:{OTHER} hudson.model.Item.Cancel); the widening was undone.")
    check("H", "[D-58a (2)] a widening of an authorization property the job already has is narrowed back to it: r30-cfg "
          "adds Job/Cancel for r30-other, the answer is 403, the stored job keeps the administrator's Job/Build entry but "
          "not Job/Cancel, and one GRANT_VIOLATION record names exactly the added entry", st_n == 403 and has_entry(JOB)
          and f"USER:hudson.model.Item.Cancel:{OTHER}" not in stored and len(recs) == 1 and recs[0]["detail"] == want,
          status=st_n, records=recs, added="hudson.model.Item.Cancel" in more)
    mark = lib.now_ms()
    st_p, _ = post_xml(CFGU, PLAIN, widened_xml(PLAIN, "e2e-30 plain: saved by r30-cfg"))
    check("H", "guard: the same widening by r30-cfg of r30-plain (in no window, never changed under one) stands",
          st_p == 200 and has_entry(PLAIN) and not violations(mark, PLAIN), status=st_p)


def build_wf():
    n = lib.next_build(WF)
    st = api("admin", J(WF) + "/build?delay=0sec", "POST").status_code
    res, console = lib.wait_build(WF, n, timeout=180)
    return n, st, res, console


def sec_P():
    mark = lib.now_ms()
    n, st, res, console = build_wf()
    recs = violations(mark, WF)
    notice = (f"[Batch Control] This build widened the authorization of '{WF}' ({ENTRY}), which is guarded because of a "
              "permission window; the change was undone. Ask an administrator.")
    check("P", "[D-58a (2), D-58] a Pipeline build (running as SYSTEM) widening its own job's authorization with the "
          "properties step: the widening is undone (no entry stored), one GRANT_VIOLATION record names SYSTEM and W1, and "
          "the build's own log carries the plugin's notice", res == "SUCCESS" and not has_entry(WF) and len(recs) == 1
          and recs[0]["user"] == "SYSTEM" and recs[0]["grantId"] == S["w1"] and notice in console,
          build=n, result=res, records=recs, console=console[-900:])
    s = Session(CFGU, fresh=True)
    s.go(J(WF) + f"/{n}/console")
    s.shot("#main-panel", "R30-G-P-01-build-log-notice")
    seen = s.text()
    s.done()
    check("P", "the notice is on the build's console page as a person reads it", notice in seen, page=seen[-600:])
    rv = lib.revoke_open(R, FOLDER)
    mark = lib.now_ms()
    n2, st2, res2, console2 = build_wf()
    check("P", "guard: after W1 is revoked (nothing was changed under it) the same build's widening stands: entry stored, "
          "no record, no notice", rv and res2 == "SUCCESS" and has_entry(WF) and not violations(mark, WF)
          and "[Batch Control]" not in console2, revoked=rv, build=n2, result=res2)


def rename_in_browser(old, new, shot):
    s = Session("admin", fresh=True)
    s.go(J(old) + "/confirm-rename")
    box = s.page.locator("input[name=newName]")
    box.fill(new)
    s.page.wait_for_timeout(800)  # core's name check (checkNewName) runs before Rename is enabled
    s.shot("#main-panel", shot)
    with s.page.expect_navigation(timeout=30000) as nav:
        s.page.locator("#main-panel button[name=Submit], #main-panel button[type=submit]").first.click()
    s.page.wait_for_load_state("load")
    status = nav.value.status if nav.value else None
    s.done()
    return status


def move(item, leaf_after):
    r = api("admin", J(item) + "/move/move", "POST", data={"destination": "/"})
    return r.status_code, lib.exists(leaf_after)


def sec_R():
    folder = lib.create(GR, lib.FOLDER_XML)
    made = {x: lib.L29.fresh_job(f"{GR}/{x}", lib.fs_xml(description=f"e2e-30 {x}", shell="echo r30"), approval=False)
            for x in ("child", "r30-m1", "r30-m2")}
    w2, _ = lib.open_window(R, GR, ["CONFIGURE"], 60, "e2e-30 guard W2 (the folder)")
    w3, _ = lib.open_window(R, f"{GR}/child", ["CONFIGURE"], 60, "e2e-30 guard W3 (the child)")
    S.update(w2=w2, w3=w3)
    saved_child = post_xml(R, f"{GR}/child", lib.fs_xml(description="e2e-30 child: saved under W3", shell="echo r30"))[0]
    steps = {"child": (changed_of(w2), changed_of(w3))}
    m1 = move(f"{GR}/r30-m1", "r30-m1")
    steps["move m1"] = (changed_of(w2), changed_of(w3))
    saved_folder = post_xml(R, GR, lib.FOLDER_XML.replace("e2e-24", "e2e-30 r30-gr: saved under W2"))[0]
    steps["folder"] = (changed_of(w2), changed_of(w3))
    rv = lib.revoke_open(R, GR)
    rn = rename_in_browser(GR, GR2, "R30-G-R-01-rename-folder")
    steps["rename"] = (changed_of(w2), changed_of(w3))
    m2 = move(f"{GR2}/r30-m2", "r30-m2")
    steps["move m2"] = (changed_of(w2), changed_of(w3))
    note("R", "W2's and W3's changed items after each step", **{k: {"W2": a, "W3": b} for k, (a, b) in steps.items()})
    check("R", "premises: W2 (folder) and W3 (child) approved; the requester's saves of the child under W3 and of the "
          "folder under W2 answered 200; both windows revoked (2); the folder renamed on the rename page; m1 and m2 moved "
          "to the root", folder == 200 and all(made.values()) and saved_child == 200 and saved_folder == 200
          and len(rv) == 2 and rn == 200 and lib.exists(GR2) and not lib.exists(GR) and m1[1] and m2[1]
          and not lib.exists(f"{GR2}/r30-m2"), saves=(saved_child, saved_folder), revoked=rv, rename=rn, moves=(m1, m2))
    check("R", "[D-58a] the changed-under-a-window state follows the items: the child saved under W3 is listed on W3; m1, "
          "moved out of W2's scope while W2 was active, joins W2 (GrantService line 1107); after the rename W3 lists "
          "r30-gr2/child and W2 r30-gr2 (T-GAP-320, line 1118); m2, moved out of the changed folder after W2 ended, joins "
          "W2 (S-30-04, line 1112)", steps["child"] == ([], [f"{GR}/child"])
          and steps["move m1"] == (["r30-m1"], [f"{GR}/child"])
          and steps["folder"] == (sorted([GR, "r30-m1"]), [f"{GR}/child"])
          and steps["rename"] == (sorted([GR2, "r30-m1"]), [f"{GR2}/child"])
          and steps["move m2"] == (sorted([GR2, "r30-m1", "r30-m2"]), [f"{GR2}/child"]), steps=steps)
    mon = lib.monitor_text()
    lib.shot_page("admin", "/manage/", "R30-G-R-02-monitor-after-rename-and-moves", target="body")
    check("R", "the administrator's monitor lists every followed name and not the old folder name",
          all(x in mon for x in (GR2, f"{GR2}/child", "r30-m1", "r30-m2")) and f"{GR}/child" not in mon.replace(GR2, ""),
          monitor=mon[max(0, mon.find("r30-gr2") - 100):mon.find("r30-gr2") + 700])
    mark = lib.now_ms()
    out = {}
    for item in (f"{GR2}/child", "r30-m1", "r30-m2"):
        out[item] = post_xml(CFGU, item, widened_xml(item, f"e2e-30 {item}: widened by r30-cfg"))[0], has_entry(item)
    recs = {r["target"]: r["grantId"] for r in lib.records(["GRANT_VIOLATION"], mark)}
    check("R", "after the rename and the moves, r30-cfg's widening of each followed item is undone (403, no entry, one "
          "GRANT_VIOLATION record each, naming the window it was changed under or the changed folder's)",
          all(v == (403, False) for v in out.values()) and sorted(recs) == sorted(out)
          and recs[f"{GR2}/child"] in (w2, w3) and recs["r30-m1"] == w2 and recs["r30-m2"] == w2, saves=out, records=recs)
    lib.delete(PLAIN)
    lib.L29.fresh_job(PLAIN, lib.fs_xml(description="e2e-30 plain", shell="echo r30 plain"), approval=False)
    mark = lib.now_ms()
    st = post_xml(CFGU, PLAIN, widened_xml(PLAIN, "e2e-30 plain: widened again"))[0]
    check("R", "guard: the same widening of r30-plain stands", st == 200 and has_entry(PLAIN)
          and not violations(mark, PLAIN), status=st)


def cleanup():
    out = {"revoked": {**lib.revoke_open(R, FOLDER), **lib.revoke_open(R, GR), **lib.revoke_open(R, GR2)}}
    items = [GR2, f"{GR2}/child", "r30-m1", "r30-m2", GR, FOLDER, JOB, WF]
    out["reviewed"] = {i: api("admin", f"{MONITOR}/markReviewed?item={i}", "POST").status_code for i in items}
    out["deleted"] = {i: lib.delete(i) for i in (FOLDER, GR, GR2, "r30-m1", "r30-m2", PLAIN)}
    note("cleanup", "windows revoked, followed names reviewed, r30-g* items deleted", **out)


if __name__ == "__main__":
    lib.run(sys.argv, {"A": sec_A, "H": sec_H, "P": sec_P, "R": sec_R}, cleanup)
