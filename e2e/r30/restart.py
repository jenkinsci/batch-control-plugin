"""e2e-30: what a graceful restart must keep (D-51a: a person's refused re-runs beyond the record budget end in a closing
count, also when Jenkins shuts down; D-58c: runs replayed under a permission window stay listed, under the job's current
name, after a rename and a restart; S-31-03).

usage: python restart.py [ABMRC]   rows: out/restart.jsonl, shots: screenshots/run-30/R30-RS-*.png
Stops Jenkins (docker stop, 180 s grace) and starts it again, so ci/shard.py runs it in the `last` unit, before crash.py.
The CI record showed no scenario exceeding a person's record budget (BlockedAttemptAudit addBuild, close, closeAllOpen at
0 %, the one-minute merge of a repeat not executed), renaming a job with a marked run (GrantService live relocation at
0 %) or restarting with a REPLAY_UNDER_GRANT record in the store (the index rebuild, mergeRuns, markedRunId, relocation
at 0 %). JCasC re-applies the strategy at the start, so r30-rb's permissions are added again afterwards.

A  arrangement: r30-rb (Overall/Read, Job/Read, Job/Build); r30-rr (Freestyle, exit 1) with 22 failed builds made before
   approval is required, then approval required; r30-rp (Pipeline) #1 built, the requester's CONFIGURE window on it
   approved, her Replay of #1 ran as #2 and is recorded as REPLAY_UNDER_GRANT.
B  [D-51, D-51a] r30-rb clicks Retry on r30-rr #1 in the browser, then posts Retry for #1 again (within the minute) and for
   #2..#22. Nothing is queued or built. Records: exactly one per build #1..#20 (the repeat of #1 merged), then one summary
   record whose detail says further refused re-runs by r30-rb in the next 10 minutes are counted, not listed, naming #21;
   #22 is counted (no record).
M  [D-58c] the administrator renames r30-rp to r30-rp2: the job's Batch Control page and the administrator's monitor list
   the marked run as r30-rp2#2, linking it.
R  graceful restart. [D-51a, S-22-03] after it one closing record says 2 refused re-runs by r30-rb were counted, not listed:
   r30-rr #21, r30-rr #22, and that the window ended early because Jenkins was shutting down. [D-58c, S-31-03] before
   any page reads the marked-run index, the requester replays #1 again under her window (which followed the rename);
   then the job page and the monitor list both marked runs under r30-rp2, the new one first (the live entry merged
   with the index rebuilt from the REPLAY_UNDER_GRANT and RENAME records). Guard: the requester's Pipeline Rebuild of
   the marked r30-rp2 #2 is refused, her Rebuild of the unmarked #1 builds.
C  cleanup: the window revoked, r30-rp2 reviewed, the r30-r* jobs deleted."""
import re
import subprocess
import sys
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, J, Session  # noqa: E402

lib.LOGNAME[0] = "restart"
RB, R = "r30-rb", "requester"
RR, RP, RP2 = "r30-rr", "r30-rp", "r30-rp2"
MONITOR = "/administrativeMonitor/batch-control-strategy"
RB_PERMS = ["hudson.model.Hudson.Read", "hudson.model.Item.Read", "hudson.model.Item.Build"]
S = {}


def idle(job, timeout=120):
    return lib.wait_until(lambda: not lib.queue_items(job) and not any(b.get("building") for b in lib.builds(job)),
                          timeout, 1)


def sec_A():
    S["rb"] = lib.ensure_user(RB, RB_PERMS)
    for j in (RR, RP, RP2):
        lib.delete(j)
    lib.L29.fresh_job(RR, lib.fs_xml(description="e2e-30 refused re-runs", shell="echo r30 rr; exit 1"), approval=False)
    results = []
    for _ in range(22):
        n = lib.next_build(RR)
        api("admin", J(RR) + "/build?delay=0sec", "POST")
        results.append(lib.wait_build(RR, n, timeout=60)[0])
    prop = lib.set_property(RR, approval=True, timer=False, upstream=False)
    lib.L29.fresh_job(RP, lib.job_xml("wf", script="echo 'r30 replayed job'"), approval=False)
    n1 = lib.next_build(RP)
    api("admin", J(RP) + "/build?delay=0sec", "POST")
    r1 = lib.wait_build(RP, n1)[0]
    gid, _ = lib.open_window(R, RP, ["CONFIGURE"], 60, "e2e-30 replay window")
    mark = lib.now_ms()
    script = "echo 'r30 replayed under the window'"
    st = api(R, J(RP) + f"/{n1}/replay/run", "POST", data={"mainScript": script, "json": lib.json.dumps({"mainScript": script})})
    idle(RP)
    n2 = lib.next_build(RP) - 1
    marks = [x for x in lib.records(["REPLAY_UNDER_GRANT"], mark) if x["target"] == RP]
    S.update(n1=n1, n2=n2, window=gid)
    check("A", "arrangement: r30-rb holds Read and Build; r30-rr has 22 failed builds and then requires approval; r30-rp #1 "
          "built, the requester's CONFIGURE window approved, her Replay of #1 ran as #2 and is recorded as "
          "REPLAY_UNDER_GRANT naming her", "hudson.model.Item.Build" in S["rb"] and results == ["FAILURE"] * 22
          and "approvalRequired=true" in prop and r1 == "SUCCESS" and n2 == n1 + 1 and len(marks) == 1
          and marks[0]["user"] == R, failed=len(results), property=prop, replay=st.status_code, marks=marks)


def retry(n):
    return api(RB, J(RR) + f"/{n}/retry/", "POST").status_code


def sec_B():
    mark = lib.now_ms()
    nb = lib.next_build(RR)
    s = Session(RB, fresh=True)
    s.go(J(RR) + "/1/")
    link = s.page.locator(f"a.task-link[href$='/{RR}/1/retry/']").first
    clicked = link.count() > 0
    if clicked:
        link.click()
        s.page.wait_for_timeout(2000)
    s.shot("body", "R30-RS-B-01-retry-clicked")
    s.done()
    sts = {"1 again": retry(1)}
    sts.update({n: retry(n) for n in range(2, 23)})
    time.sleep(3)
    recs = [x for x in lib.records(None, mark) if x["user"] == RB and x["target"] == RR]
    singles = [x for x in recs if "Blocked a Retry of job" in x["detail"] and "counted, not listed" not in x["detail"]]
    built = [int(m.group(1)) for x in singles for m in [re.search(r"build #(\d+) by", x["detail"])] if m]
    summary = [x for x in recs if "are counted, not listed" in x["detail"]]
    S["mark_b"] = mark
    check("B", "[D-51] nothing is queued or built by r30-rb's 23 Retry attempts", clicked and lib.next_build(RR) == nb
          and not lib.queue_items(RR), statuses=sts, next_build=lib.next_build(RR))
    check("B", "[D-51a] exactly one record per refused Retry of #1..#20 (the repeat of #1 within the minute merged), then "
          "one summary record that names #21 and says further refused re-runs by r30-rb in the next 10 minutes are "
          "counted, not listed; #22 writes no record", sorted(built) == list(range(1, 21)) and len(summary) == 1
          and summary[0]["detail"].startswith("Further refused re-runs by 'r30-rb' in the next 10 minutes are counted, not "
                                              "listed (more than 20 in 10 minutes); the first: ")
          and f"build #21 by '{RB}'" in summary[0]["detail"] and len(recs) == 21, records=len(recs), builds=sorted(built),
          summary=summary)


def marked_on_job_page(job, shot):
    """The marked runs listed on the job's Batch Control page as the administrator sees it: [(text, href)]."""
    s = Session("admin", fresh=True)
    s.go(J(job) + "/batch-control/")
    items = s.page.evaluate("""() => { const d = [...document.querySelectorAll('div')].find(x => x.textContent.trim().startsWith(
      'These runs were replayed under a temporary permission window')); if (!d) return [];
      const ul = d.nextElementSibling; return ul ? [...ul.querySelectorAll('li')].map(li => [li.textContent.trim(),
      li.querySelector('a') ? li.querySelector('a').getAttribute('href') : null]) : []; }""")
    s.shot("#main-panel", shot)
    s.done()
    return items


def monitor_marked():
    s = Session("admin", fresh=True)
    s.go("/manage/")
    items = s.page.evaluate("""() => [...document.querySelectorAll('.jenkins-alert li li a')].map(a => [a.textContent.trim(),
      a.getAttribute('href')])""")
    s.done()
    return items


def sec_M():
    st = api("admin", J(RP) + "/confirmRename", "POST", data={"newName": RP2}).status_code
    page = marked_on_job_page(RP2, "R30-RS-M-01-marked-run-after-rename")
    mon = monitor_marked()
    want = [f"{RP2}#{S['n2']}", f"{lib.L19.PREFIX}/job/{RP2}/{S['n2']}/"]
    check("M", "[D-58c] after the administrator renames r30-rp to r30-rp2, its Batch Control page and the monitor list the "
          "marked run as r30-rp2#2 linking /job/r30-rp2/2/", st in (200, 302) and lib.exists(RP2)
          and page == [want] and want in mon, rename=st, page=page, monitor=mon)


def restart():
    r = subprocess.run(["docker", "stop", "-t", "180", lib.CONTAINER], capture_output=True, text=True, timeout=240)
    r2 = subprocess.run(["docker", "start", lib.CONTAINER], capture_output=True, text=True, timeout=120)
    return r.returncode, r2.returncode, lib.ready(timeout=480)


def sec_R():
    stop_rc, start_rc, ready = restart()
    S["rb_after"] = lib.ensure_user(RB, RB_PERMS)
    recs = [x for x in lib.records(None, S.get("mark_b", 0)) if x["user"] == RB and x["target"] == RR
            and "were counted, not listed" in x["detail"]]
    pat = (r"^2 refused re-runs by 'r30-rb' between \S+ and \S+ \(the window ended early because Jenkins was shutting "
           r"down\) were counted, not listed: r30-rr #21, r30-rr #22$")
    check("R", "[D-51a, S-22-03] after the graceful restart one closing record says 2 refused re-runs by r30-rb were counted, "
          "not listed (r30-rr #21, #22), the window ended early because Jenkins was shutting down", stop_rc == 0
          and start_rc == 0 and ready is not None and len(recs) == 1 and re.match(pat, recs[0]["detail"]),
          ready_s=ready, records=recs)
    # before any page reads the index: the requester replays #1 again under her window (it followed the rename)
    mark = lib.now_ms()
    nr = lib.next_build(RP2)
    script = "echo 'r30 replayed after the restart'"
    st_r = api(R, J(RP2) + f"/{S['n1']}/replay/run", "POST",
               data={"mainScript": script, "json": lib.json.dumps({"mainScript": script})}).status_code
    idle(RP2)
    marks = [x for x in lib.records(["REPLAY_UNDER_GRANT"], mark) if x["target"] == RP2]
    page = marked_on_job_page(RP2, "R30-RS-R-01-marked-runs-after-restart")
    mon = monitor_marked()
    want = [[f"{RP2}#{n}", f"{lib.L19.PREFIX}/job/{RP2}/{n}/"] for n in (nr, S["n2"])]
    check("R", "[D-58c, S-31-03] after the restart the requester's new Replay of #1 under her window (before any page read "
          "the index) is marked, and r30-rp2's Batch Control page and the monitor list both marked runs, the new one "
          "first, each linking its run (the live entry merged with the index rebuilt from the REPLAY_UNDER_GRANT and "
          "RENAME records)", st_r in (200, 302) and lib.next_build(RP2) == nr + 1 and len(marks) == 1
          and page == want and all(w in mon for w in want), replay=st_r, marks=marks, page=page, monitor=mon)
    mark, nb = lib.now_ms(), lib.next_build(RP2)
    st = api(R, J(RP2) + f"/{S['n2']}/replay/rebuild", "POST").status_code
    idle(RP2, 30)
    refused = lib.next_build(RP2) == nb and not lib.queue_items(RP2)
    st1 = api(R, J(RP2) + f"/{S['n1']}/replay/rebuild", "POST").status_code
    idle(RP2)
    check("R", "guard: the requester's Pipeline Rebuild of the marked r30-rp2 #2 is refused (nothing queued or built), her "
          "Rebuild of the unmarked #1 builds", refused and lib.next_build(RP2) == nb + 1, marked=st, unmarked=st1,
          next_build=[nb, lib.next_build(RP2)])


def cleanup():
    out = {"revoked": lib.revoke_open(R, "r30-rp"),
           "reviewed": {i: api("admin", f"{MONITOR}/markReviewed?item={i}", "POST").status_code for i in (RP2, RP)},
           "deleted": {j: lib.delete(j) for j in (RR, RP, RP2)}}
    note("cleanup", "window revoked, r30-rp2 reviewed, jobs deleted", **out)


if __name__ == "__main__":
    lib.run(sys.argv, {"A": sec_A, "B": sec_B, "M": sec_M, "R": sec_R}, cleanup)
