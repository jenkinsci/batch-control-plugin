"""e2e-30: an approved run whose Jenkins is killed before it ran (SPEC 4: "승인됐지만 큐 투입 전 재시작된 요청은 재시작 후
자동으로 큐에 투입된다(중복 투입 없음)"; SPEC 7: the approved-run timeout is judged from the recovery moment; issue #200, #202).

usage: python crash.py [AKFC]   rows: out/crash.jsonl, shots: screenshots/run-30/R30-CR-*.png
Kills the Jenkins container with SIGKILL (`docker kill -s KILL`), so ci/shard.py runs it in the `last` unit. Every
restart of the CI suite before this one was graceful: core then writes queue.xml and the restart restores the approved
run's queue item from it, so the startup recovery always found the item (RunRequestService line 1470) and never
resubmitted. Core writes queue.xml through Queue.Saver 60 s after a queue change, so a crash within seconds of an
approval is the only way a real Jenkins reaches the resubmission (lines 1472-1491). Before each kill the coverage of the
session is dumped through the script console (output=file loses a killed session). Accounts are JCasC's (requester,
approver-1, admin), so nothing has to be arranged again after a start. approvedRunTimeoutMinutes is 1 (JCasC).

A  arrangement: run control on, approvedRunTimeoutMinutes 1, the label r30-nowhere on no node (the built-in node's labels
   are kept to be put back); r30-crash-held-<n> (approval-required, restricted to r30-nowhere, so its approved run waits
   in the queue), r30-crash-cancel (the same) and r30-crash-free (approval-required, no restriction, sleep 15) fresh.
K  held: requester's run request on r30-crash-held-<n>, approved by approver-1 in the browser; its queue item carries the
   approval marker (premise). The request of r30-crash-cancel is approved too and its queue item is cancelled by the
   administrator: the request stays APPROVED and its page says the queued run will not start (D-72b (7), premise).
   Then the coverage is dumped and Jenkins is killed within a second of the item appearing; premise: queue.xml on the
   volume does not name the request (otherwise the case is repeated with the next <n>, at most three times). Jenkins
   stays down until 75 s after the approval, past the request's original approved-run deadline (60 s), then starts.
   [SPEC 4] exactly one queue item carries the request's marker after the start (the recovery resubmitted it), and it
   stays one; the container log says "Recovering approved run request <id>"; how long the item took after the start is
   noted. [SPEC 7] the request is still APPROVED although its original deadline passed while Jenkins was down, and its
   stored expiry base is the recovery moment (after the start), not the approval; its page as the requester says it
   waits to run. Then the built-in node gets r30-nowhere: exactly one build of the job, with the request's approved
   cause; the request is EXECUTED and links that build; nothing is queued again (10 s observed). Guard (D-72b (7)): the
   cancelled request was not resubmitted (no queue item, no build although its label now exists) and the approved-run
   timeout ends it (EXPIRED).
F  free: requester's run request on r30-crash-free, approved by approver-1 over REST; the coverage is dumped and Jenkins
   killed at once (the run can start immediately, so the kill may land before or after the build started: which one is
   noted from the volume). After the start the run is never started twice: at most one build of the job, carrying the
   request's approved cause, no queue item with its marker (20 s observed), the request EXECUTED naming build #1. When
   the kill came first, the recovery's build ran once (SUCCESS); when the build had started, what core kept of it is
   noted (a Freestyle build killed before its build.xml was written is not loaded again: core, not the plugin).
C  cleanup: the built-in node's labels put back, leftovers of r30-crash-* cancelled."""
import sys
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, J, CONTAINER  # noqa: E402

lib.LOGNAME[0] = "crash"
LABEL = "r30-nowhere"
CANCEL, FREE = "r30-crash-cancel", "r30-crash-free"
R = "requester"
S = {}


def held_job(n):
    return f"r30-crash-held-{n}"


def ms_now():
    """The controller clock now, from the local clock and the measured offset (works while Jenkins is down)."""
    return time.time() * 1000 + S["offset"]


def marker_items(rid):
    return lib.runs_of_request(rid).get("queue", [])


def marker_builds(rid):
    return lib.runs_of_request(rid).get("builds", [])


def stored(rid):
    x = lib.run_request(rid)
    for k in ("decidedAtMillis", "queuedAtMillis", "expiryBaseMillis", "executedAtMillis", "queueCancelledAtMillis"):
        if x.get(k):
            x[k] = int(x[k])
    return x


def submit(job, reason):
    st, rid, r = lib.run_req(R, job, reason)
    assert rid, (job, st, lib.text_of(r.text)[:300])
    return rid


def kill():
    """Dumps the session's coverage, then SIGKILL. Returns (dump answer, docker rc, controller ms at the kill)."""
    dumped = lib.jacoco_dump()
    rc, out = lib.docker("kill", "-s", "KILL", CONTAINER)
    return dumped, rc, ms_now(), out


def start():
    t0 = ms_now()
    since = lib.docker_now_iso()
    rc, out = lib.docker("start", CONTAINER)
    ready = lib.ready(timeout=480)
    return {"rc": rc, "out": out[:200], "start_ms": t0, "ready_s": ready, "log_since": since}


def wait_executed(rid, timeout=180):
    return lib.wait_until(lambda: stored(rid).get("status") == "EXECUTED" and stored(rid), timeout, 2) or stored(rid)


def sec_A():
    S["offset"], _ = lib.L29.clock_offset()
    S["labels"] = lib.node_labels()
    cfg = lib.config("runControlEnabled", "approvedRunTimeoutMinutes")
    left = lib.cancel_pending(R, "r30-crash")
    made = {}
    for job, label, shell in ((held_job(1), LABEL, "echo r30 held"), (CANCEL, LABEL, "echo r30 cancel"),
                              (FREE, "", "sleep 15; echo r30 free")):
        made[job] = lib.L29.fresh_job(job, lib.fs_xml(description=f"e2e-30 {job}", shell=shell, label=label))
    nodes = lib.facts(f"""def j = jenkins.model.Jenkins.get()
return groovy.json.JsonOutput.toJson([builtin: j.labelString, executors: j.numExecutors,
  matching: j.getLabel('{LABEL}')?.nodes?.size() ?: 0])""")
    check("A", "arrangement: run control on, approvedRunTimeoutMinutes 1 (JCasC), no node has the label r30-nowhere, "
          "the built-in node has executors; r30-crash-held-1, r30-crash-cancel and r30-crash-free fresh and approval-required",
          cfg == {"runControlEnabled": True, "approvedRunTimeoutMinutes": 1} and nodes["matching"] == 0
          and nodes["executors"] > 0 and all("approvalRequired=true" in v for v in made.values()),
          config=cfg, nodes=nodes, made=made, leftovers=left, offset_ms=round(S["offset"]))


def cancelled_request():
    """The approved request of r30-crash-cancel whose queue item the administrator cancels (premise of the guard)."""
    rid = submit(CANCEL, "e2e-30 approved run whose queue item is cancelled before the crash")
    st = lib.decide("approver-1", "requests", rid, "approve", "e2e-30 approve, then cancel the queue item")
    items = lib.wait_until(lambda: lib.queue_items(CANCEL), 20, 1)
    qid = items[0]["id"] if items else None
    cancelled = api("admin", f"/queue/cancelItem?id={qid}", "POST").status_code if qid else None
    gone = lib.wait_until(lambda: not lib.queue_items(CANCEL), 20, 1)
    x = lib.wait_until(lambda: stored(rid).get("queueCancelledAtMillis") and stored(rid), 20, 1) or stored(rid)
    page = lib.text_of(api(R, f"/batch-control/requests/{rid}/").text)
    S["cancel"] = rid
    check("K", "premise (D-72b (7)): the approved request of r30-crash-cancel had its queue item cancelled by the "
          "administrator; it stays APPROVED with queueCancelledAt stored and its page says the queued run will not start",
          st in (200, 302) and qid and cancelled in (200, 204, 302) and gone and x.get("status") == "APPROVED"
          and x.get("queueCancelledAtMillis") and "will not start" in page, approve=st, queue_id=qid, cancel=cancelled,
          stored={k: x.get(k) for k in ("status", "queueCancelledAtMillis")}, page=page[page.find("Status"):][:200])


def held_attempt(n):
    """One try of the held case on r30-crash-held-<n>: approve in the browser, kill as soon as the marker item is in
    the queue. Returns the request id and whether queue.xml on the volume names it (then the try does not test the
    resubmission)."""
    job = held_job(n)
    if n > 1:
        lib.L29.fresh_job(job, lib.fs_xml(description=f"e2e-30 {job}", shell="echo r30 held", label=LABEL))
    rid = submit(job, f"e2e-30 approved run killed before it ran (try {n})")
    form, status, text = lib.browser_decide("approver-1", rid, "approve", "e2e-30 approve, then the crash",
                                            shot=f"R30-CR-K-01-approved-{n}")
    items = lib.wait_until(lambda: marker_items(rid), 20, 0.3)
    before = stored(rid)
    S["cancel_before"] = stored(S["cancel"]).get("status") if S.get("cancel") else None
    dumped, rc, killed_ms, out = kill()
    qxml = lib.container_file(f"{lib.JH}/queue.xml") or ""
    S.update(rid=rid, job=job, before=before, killed_ms=killed_ms)
    note("K", f"try {n}: approved in the browser, marker item queued, Jenkins killed", request=rid, approve_status=status,
         form=form, items=items, kill_rc=rc, coverage=dumped, killed_ms_after_approval=round(killed_ms - before.get("decidedAtMillis", 0)),
         queue_xml_names_request=rid in qxml, docker=out[:200])
    return rid, items, rid in qxml, before


def sec_K():
    cancelled_request()
    rid, items, saved, before, n = None, None, True, {}, 0
    while saved and n < 3:
        n += 1
        if n > 1:
            note("K", "queue.xml had been saved with the item (Queue.Saver fired inside the second): Jenkins is started and "
                 "the case repeated with a new job", previous=rid)
            st = start()
            S["restored_leftover"] = rid
            if st["ready_s"] is None:
                check("K", "Jenkins came back after the kill", False, start=st)
                return
        rid, items, saved, before = held_attempt(n)
    check("K", "premise: the approval queued an item carrying the request's marker, and Jenkins was killed before core "
          "saved queue.xml with it (the restart cannot restore the item; only the recovery can queue the run again)",
          items and not saved and before.get("status") == "APPROVED" and before.get("queuedAtMillis"),
          tries=n, items=items, stored={k: before.get(k) for k in ("status", "decidedAtMillis", "queuedAtMillis", "expiryBaseMillis")})
    if saved:
        return
    deadline = before["decidedAtMillis"] + 75_000
    while ms_now() < deadline:
        time.sleep(0.5)
    st = start()
    S["start"] = st
    if st["ready_s"] is None:
        check("K", "Jenkins came back after the kill", False, start=st)
        return
    t_item = lib.wait_until(lambda: marker_items(rid) and ms_now(), 180, 0.5)
    first = marker_items(rid)
    seen = []
    for _ in range(10):
        seen.append((len(marker_items(rid)), len(marker_builds(rid))))
        time.sleep(1)
    after = stored(rid)
    log = lib.log_since(st["log_since"])
    recovered_line = f"Recovering approved run request {rid}" in log
    note("K", "[SPEC 4] timing of the recovery after the start", start_to_ready_s=st["ready_s"],
         start_to_item_s=round((t_item - st["start_ms"]) / 1000, 1) if t_item else None,
         downtime_s=round((st["start_ms"] - S["killed_ms"]) / 1000, 1))
    check("K", "[SPEC 4] after the start exactly one queue item carries the request's approval marker (the recovery "
          "resubmitted the run), it stays one for 10 s and no build exists yet; the container log names the recovery",
          t_item and len(first) == 1 and all(x == (1, 0) for x in seen) and recovered_line,
          items=first, observed=seen, log_line=recovered_line)
    exp = after.get("expiryBaseMillis") or 0
    check("K", "[SPEC 7] the approved-run timeout is judged from the recovery moment: the request is still APPROVED "
          "although its original deadline (approval + 60 s) passed while Jenkins was down; its stored expiry base is after "
          "the start, not the approval", after.get("status") == "APPROVED" and exp >= st["start_ms"] - 2000
          and exp > before["decidedAtMillis"] + 60_000 and not after.get("executedRunId"),
          stored={k: after.get(k) for k in ("status", "decidedAtMillis", "expiryBaseMillis", "queuedAtMillis")},
          start_ms=round(st["start_ms"]))
    s = lib.Session(R, fresh=True)
    s.go(f"/batch-control/requests/{rid}/")
    page = s.text()
    s.shot("#main-panel", "R30-CR-K-02-request-after-restart")
    s.done()
    check("K", "the requester's request page after the restart says the approved run is waiting to run (no expiry "
          "reason, no cancelled-run notice)", "Approved, waiting to run" in page and "Why it expired" not in page
          and "will not start" not in page, page=page[:400])
    # The label arrives: the run starts once.
    lib.node_labels(" ".join(x for x in (S["labels"], LABEL) if x))
    done = wait_executed(rid)
    blds = marker_builds(rid)
    time.sleep(10)
    later = (marker_items(rid), marker_builds(rid), lib.builds(S["job"]))
    bpage = api("admin", J(S["job"]) + "/1/").text
    check("K", "[SPEC 4] once a node has the label: exactly one build of the job carries the request's approved cause, "
          "the request is EXECUTED and links it, nothing is queued again (10 s observed); the build page names the "
          "request, the requester and the approver (SPEC 5)",
          done.get("status") == "EXECUTED" and done.get("executedRunId") == f"{S['job']}#1" and len(blds) == 1
          and not later[0] and len(later[1]) == 1 and len(later[2]) == 1 and rid in bpage and "requester" in bpage
          and "approver-1" in bpage, stored={k: done.get(k) for k in ("status", "executedRunId")}, builds=blds,
          later=str(later)[:300])
    s = lib.Session(R, fresh=True)
    s.go(f"/batch-control/requests/{rid}/")
    link = s.page.locator(f"#main-panel a[href*='/job/{S['job']}/1/']").count()
    s.shot("#main-panel", "R30-CR-K-03-executed")
    s.done()
    check("K", "the request page links the build that ran it", link > 0, links=link)
    crid = S.get("cancel")
    if crid:
        ended = lib.wait_until(lambda: stored(crid).get("status") in ("EXPIRED", "EXECUTED", "INVALIDATED") and stored(crid), 150, 3) \
            or stored(crid)
        skipped = f"Not recovering approved run request {crid}: its queue item was cancelled" in log
        check("K", "guard (D-72b (7)): the request whose queue item was cancelled before the crash (APPROVED at the kill) "
              "was not resubmitted: the container log names the skip, no queue item and no build although its label now "
              "exists, and the approved-run timeout ends it (EXPIRED)",
              S.get("cancel_before") == "APPROVED" and skipped and not marker_items(crid) and not marker_builds(crid)
              and not lib.builds(CANCEL) and ended.get("status") == "EXPIRED", at_kill=S.get("cancel_before"),
              log_line=skipped, stored={k: ended.get(k) for k in ("status", "executedRunId", "decisionComment")},
              builds=lib.builds(CANCEL))


def sec_F():
    if not S.get("offset"):
        S["offset"], _ = lib.L29.clock_offset()
    if lib.ready(timeout=30) is None:
        st = start()
        if st["ready_s"] is None:
            check("F", "Jenkins is up for the free case", False, start=st)
            return
    rid = submit(FREE, "e2e-30 approved run with a free executor, killed at once")
    st = lib.decide("approver-1", "requests", rid, "approve", "e2e-30 approve, then the crash at once")
    dumped, rc, killed_ms, out = kill()
    qxml = lib.container_file(f"{lib.JH}/queue.xml") or ""
    on_disk = lib.container_ls(f"{lib.JH}/jobs/{FREE}/builds") or []
    started_before = any(x.isdigit() for x in on_disk)
    note("F", "approved over REST and killed at once; what the volume held at the kill", approve=st, kill_rc=rc,
         coverage=dumped, queue_xml_names_request=rid in qxml, builds_on_disk=on_disk,
         path="the build had started before the kill" if started_before else "nothing had started: the recovery submits it")
    sst = start()
    if sst["ready_s"] is None:
        check("F", "Jenkins came back after the kill", False, start=sst)
        return
    if not started_before:
        lib.wait_until(lambda: (lambda b: bool(b) and not any(x.get("building") for x in b))(lib.builds(FREE)), 240, 2)
    done = lib.wait_until(lambda: stored(rid).get("status") == "EXECUTED" and stored(rid), 120, 2) or stored(rid)
    seen = []
    for _ in range(10):
        seen.append((len(marker_items(rid)), len(marker_builds(rid)), len(lib.builds(FREE))))
        time.sleep(2)
    blds, all_builds = marker_builds(rid), lib.builds(FREE)
    check("F", "[SPEC 4] after the kill and the start the run is never started twice: at most one build of r30-crash-free "
          "(and it carries the request's approved cause), no queue item carries the marker (20 s observed), and the request "
          "is EXECUTED naming build #1", done.get("status") == "EXECUTED" and done.get("executedRunId") == f"{FREE}#1"
          and all(q == 0 and b <= 1 and j <= 1 for q, b, j in seen) and blds in ([], [f"{FREE}#1"])
          and len(all_builds) == len(blds), stored={k: done.get(k) for k in ("status", "executedRunId")}, builds=blds,
          job_builds=all_builds, observed=seen, started_before_kill=started_before)
    if not started_before:
        check("F", "[SPEC 4] the kill landed before the build started: the recovery submitted it and it ran once",
              len(blds) == 1 and all_builds[0].get("result") == "SUCCESS", builds=all_builds)
    else:
        note("F", "the kill landed after the build started; what core kept of the killed build after the start (a Freestyle "
             "build killed before its build.xml was written is not loaded again, so the request can name a build that no "
             "longer exists)", builds=all_builds, request_names=done.get("executedRunId"))
    page = lib.shot_page(R, f"/batch-control/requests/{rid}/", "R30-CR-F-01-executed")
    note("F", "the requester's request page after the restart", page=page[page.find("Status"):][:300])


def cleanup():
    if lib.ready(timeout=60) is None:
        start()
    out = {"labels": lib.node_labels(S.get("labels", "")) if "labels" in S else None,
           "cancelled": lib.cancel_pending(R, "r30-crash"),
           "queue": lib.gv("def q = jenkins.model.Jenkins.get().queue; def n = 0\n"
                           "q.items.findAll { it.task.fullName.startsWith('r30-crash') }.each { q.cancel(it); n++ }\n"
                           "return n + ' queue items cancelled'")}
    note("cleanup", "the built-in node's labels put back; pending r30-crash requests and queue items cancelled", **out)


if __name__ == "__main__":
    lib.run(sys.argv, {"A": sec_A, "K": sec_K, "F": sec_F}, cleanup)
