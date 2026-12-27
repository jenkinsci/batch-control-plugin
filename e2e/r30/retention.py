"""e2e-30: retention (SPEC 12 "보존 기간(개월)": older month buckets are deleted daily and the deletion is recorded; SPEC 4
"closed requests and ended windows are deleted with them"; D-58a (5) "the changed-under-a-window state never lapses
through retention").

usage: python retention.py [AOKRSVW]   rows: out/retention.jsonl, shots: screenshots/run-30/R30-RT-*.png
No CI scenario had ever run the daily retention work (RetentionPeriodicWork, FileStore.deleteMonth and
deleteClosedEntitiesBefore at 0 % in the e2e JaCoCo record). An e2e run cannot wait a day or months, so two things are
arranged through the script console and named here: the history of two earlier months is made by the ordinary flows
(requests, decisions, a permission window and a save under it, an activation request, a failing build) while the
plugin clock (BatchClock) is fixed in that month, as MonthBucketZoneTest and r26/month_zone.py do, plus one run record
per month through the plugin's store (a build's run record is filed by its real start time); and the daily work is
started through the script console (its timer task, run()) instead of waiting for the timer. Everything the work deletes
or keeps is then read from the store and from the screens. Months: M (now, plugin clock zone), M-1 (the oldest month
kept with retentionMonths 1) and M-2 (the newest month deleted): both sides of the boundary.

A  arrangement: jobs r30-ret-run (approval required), r30-ret-kept, r30-ret-act, r30-ret-fail-old and r30-ret-fail-kept
   (no approval, exit 1: a FAILURE, so an incident) fresh at the real time; no stored month before M-1 except M-2 made
   here (premise).
O  M-2 (clock fixed on the 15th, 12:00): requester's run request rejected by approver-1 (a) and one cancelled by
   herself (b); her CONFIGURE window on r30-ret-run approved and left to end (c); her CONFIGURE window on r30-ret-kept
   approved and the job's config.xml saved by her under it (d: the item is changed under the window, a diff patch is
   written); her activation request on r30-ret-act rejected (e); r30-ret-fail-old fails (incident); one run record.
K  M-1 (clock fixed on the 15th): a rejected run request (a'), the administrator's save of r30-ret-fail-kept (a CONFIGURE
   record and a diff patch: the decisions and windows write no change record), an approved window that ends (c'), a
   rejected activation request (e'), r30-ret-fail-kept fails (incident), one run record. Premises: every file is where the store files it;
   the monthly summaries of M-2 and M-1 count the run, the incident and the rejection; the item r30-ret-kept is listed
   on the administrator's monitor as changed under window d.
R  the administrator sets retentionMonths 1 on the Batch Control configuration page (one CONFIG_CHANGE record names
   24 -> 1); the daily work runs once. [SPEC 12] exactly the M-2 files go (runs, changes, incident index, the incident's
   XML, the M-2 diff patches); every M-1 file of runs/, changes/ and incidents/index/ stays byte for byte the same, and
   every M file only grows: its earlier bytes stay a prefix and no appended line names an r30-ret job or a fixture's id
   (the shared stack's timer jobs, batch-cron every minute, append their run records to runs/M meanwhile); [SPEC 4]
   exactly a, b, c (window and request) and e go; a', c', e', d (window and request) and every request of month M stay;
   one RETENTION record for the month (target M-2, the exact detail) and one for the entities ("Deleted 2 closed run
   requests, 1 closed grant requests and 1 ended grants (and 1 closed activation requests) last active before M-1:
   older than retentionMonths=1").
S  the screens: M-2's changes and incidents pages say there is nothing, its history range has no runs, its summary is
   zero, the deleted requests' pages are 404 and window c is no longer in the requester's grants lists; M-1's pages
   and summary are unchanged, the kept requests' pages open; the current month's Changes page lists both RETENTION
   records; [D-58a (5)] the monitor still lists r30-ret-kept as changed under window d.
V  a second pass deletes nothing and writes no record (the month files judged as in R, every other file unchanged in
   size). The administrator marks r30-ret-kept reviewed on the monitor;
   the next pass deletes window d and its request (one RETENTION record: 0 run requests, 1 grant request, 1 ended grant).
W  the next step works: the requester's new run request on r30-ret-run is approved and runs once (EXECUTED).
C  cleanup: retentionMonths 24 again, the plugin clock reset, pending r30-ret requests cancelled."""
import datetime
import json
import sys
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, J, Session  # noqa: E402

lib.LOGNAME[0] = "retention"
R, A1 = "requester", "approver-1"
RUN, KEPT, ACT, FAIL_OLD, FAIL_KEPT = "r30-ret-run", "r30-ret-kept", "r30-ret-act", "r30-ret-fail-old", "r30-ret-fail-kept"
CONFIG = "/manage/batch-control-configuration/"
S = {}


def months():
    """The current month M in the plugin clock's zone, M-1 and M-2, and the 15th 12:00 of M-1 and M-2 (epoch ms)."""
    return lib.facts(lib.CLOCK + """def z = bc.clock().zone; def m = java.time.YearMonth.now(bc.clock())
def at = { ym -> ym.atDay(15).atTime(12, 0).atZone(z).toInstant().toEpochMilli() }
return groovy.json.JsonOutput.toJson([zone: z.id, m: m.toString(), m1: m.minusMonths(1).toString(),
  m2: m.minusMonths(2).toString(), t1: at(m.minusMonths(1)), t2: at(m.minusMonths(2)),
  stored: jenkins.model.Jenkins.get().pluginManager.uberClassLoader.loadClass('""" + lib.BC + """.store.Store')
    .getMethod('get').invoke(null).listStoredMonths()*.toString()])""")


def tree(since=None):
    """lib.store_tree() of every store directory retention touches (requests, windows, activation requests, runs,
    changes and their diff patches, incidents and their index): size, lines and SHA-256 of each file; with `since`, what
    each month file has gained since then."""
    return lib.store_tree(["requests/run", "requests/grant", "grants", "activation-requests", "runs", "changes",
                           "changes/diff", "incidents", "incidents/index"], since)


def fixture_line(line):
    """Whether a month-file line is about one of this driver's fixtures: an r30-ret job, or a request, window, activation
    request or incident made here. Such a line appended during the retention work was written by it, never by a timer
    job of the shared stack (batch-cron's run records name batch-cron)."""
    o, k = S["old"], S["kept"]
    ids = [o["a"][0], o["b"][0], o["c"][0], o["d"][0], o["e"][0], k["a"][0], k["c"][0], k["e"][0]]
    return any(t in line for t in ["r30-ret-"] + [x for x in ids if x] + S["inc_old"] + S["inc_kept"])


def kept_month_files(before, after):
    """lib.appended_only() for retention: M-1 files byte-identical, month M files only appended to, and by none of
    this driver's fixtures."""
    return lib.appended_only(before, after, S["m"], fixture_line)


def other_files_changed(before, after):
    """The files other than month files whose (size, lines) differ between two trees, a file new or gone included."""
    return sorted(p for p in set(before) | set(after) if not p.endswith(".jsonl")
                  and [before.get(p, {}).get(x) for x in ("size", "lines")] != [after.get(p, {}).get(x) for x in ("size", "lines")])


def summary(month):
    r = api(A1, f"/batch-control/history/summary?month={month}")
    return r.json() if r.status_code == 200 else {"status": r.status_code}


def incidents_of(month):
    return lib.facts(f"""def f = new File(jenkins.model.Jenkins.get().rootDir, 'batch-control/incidents/index/{month}.jsonl')
return groovy.json.JsonOutput.toJson(f.exists() ? f.readLines('UTF-8').collect {{ new groovy.json.JsonSlurper().parseText(it).id }} : [])""")


def append_run(job, number, at_ms):
    """One run record of `job` #number started at `at_ms`, through the plugin's store (filed in that month)."""
    return lib.gv(f"""def cl = jenkins.model.Jenkins.get().pluginManager.uberClassLoader
def RR = cl.loadClass('{lib.BC}.model.RunRecord'); def CT = cl.loadClass('{lib.BC}.model.CauseType')
def r = RR.getConstructor(String, String, int.class, CT, String, java.time.Instant, long.class)
  .newInstance('{job}#{number}', '{job}', {number}, Enum.valueOf(CT, 'USER'), 'SUCCESS', java.time.Instant.ofEpochMilli({at_ms}L), 1000L)
cl.loadClass('{lib.BC}.store.Store').getMethod('get').invoke(null).appendRunRecord(r)
return 'appended'""")


def run_retention():
    """The daily work once, as its timer runs it (PeriodicWork#run through SafeTimerTask)."""
    return lib.gv(f"""def w = hudson.ExtensionList.lookupSingleton(jenkins.model.Jenkins.get().pluginManager.uberClassLoader
  .loadClass('{lib.BC}.ops.RetentionPeriodicWork'))
w.run(); return 'ran'""")


def window(scope, tag, save_xml=None):
    """requester's 15-minute CONFIGURE window on `scope`, approved by approver-1; with `save_xml` she then saves the job's
    config.xml under it (REST, as a script of hers would). Returns (grant request id, save status)."""
    gid, g = lib.open_window(R, scope, ["CONFIGURE"], 15, f"e2e-30 retention {tag}")
    saved = None
    if save_xml is not None:
        saved = api(R, J(scope) + "/config.xml", "POST", data=save_xml.encode("utf-8"), headers=lib.H_XML).status_code
    return gid, saved, g


def activation_request(tag):
    state = lib.activation(ACT)
    st, aid = lib.act_req(R, ACT, "HOLD" if state == "activated" else "ACTIVATE", f"e2e-30 retention {tag}")
    dec = lib.decide(A1, "activations", aid, "reject", f"e2e-30 retention {tag}") if aid else None
    return aid, dec


def failing_build(job):
    n = lib.next_build(job)
    st = api("admin", J(job) + "/build?delay=0sec", "POST").status_code
    res = lib.wait_build(job, n, timeout=120)[0]
    return n, st, res


def rejected_run(tag):
    st, rid, _ = lib.run_req(R, RUN, f"e2e-30 retention {tag}")
    dec = lib.decide(A1, "requests", rid, "reject", f"e2e-30 retention {tag}") if rid else None
    return rid, dec


def window_named(gid):
    """D-86: the monitor names a window by its first 8 characters, with the full id in the title of that text."""
    return gid[:8] in lib.monitor_text() and f'title="{gid}"' in lib.api("admin", "/manage/").text


def sec_A():
    S.update(months())
    S["clock"] = lib.reset_clock()
    S["left"] = lib.cancel_pending(R, "r30-ret")
    made = {RUN: lib.L29.fresh_job(RUN, lib.fs_xml(description="e2e-30 retention run", shell="echo r30 ret"), approval=True),
            KEPT: lib.L29.fresh_job(KEPT, lib.fs_xml(description="e2e-30 retention kept", shell="echo r30 kept"), approval=False),
            ACT: lib.L29.fresh_job(ACT, lib.fs_xml(description="e2e-30 retention activation", shell="echo r30 act"),
                                   approval=True),
            FAIL_OLD: lib.L29.fresh_job(FAIL_OLD, lib.fs_xml(description="e2e-30", shell="exit 1"), approval=False),
            FAIL_KEPT: lib.L29.fresh_job(FAIL_KEPT, lib.fs_xml(description="e2e-30", shell="exit 1"), approval=False)}
    cfg = lib.config("retentionMonths", "incidentResults")
    older = [m for m in S["stored"] if m <= S["m2"]]
    # A rerun on the same stack finds the M-1 history of the run before (kept, by design): M-1 is judged by deltas.
    S["base_m1"], S["base_inc_m1"] = summary(S["m1"]), incidents_of(S["m1"])
    check("A", "arrangement: the r30-ret jobs fresh; retentionMonths 24 (JCasC); no stored month at or before M-2 yet, so "
          "what the work deletes is only what this driver makes", all(v for v in made.values())
          and cfg.get("retentionMonths") == 24 and not older, months={k: S[k] for k in ("zone", "m", "m1", "m2", "stored")},
          made=made, config=cfg, leftovers=S["left"])


def make_month(key, tag):
    """The history of one month, made with the plugin clock fixed at S[key] (see O and K)."""
    out = {}
    t = S[key]

    def flows():
        out["a"] = rejected_run(f"{tag} rejected")
        if key == "t2":
            st, rid, _ = lib.run_req(R, RUN, f"e2e-30 retention {tag} cancelled")
            out["b"] = (rid, api(R, f"/batch-control/requests/{rid}/cancel", "POST").status_code if rid else None)
            out["d"] = window(KEPT, f"{tag} changed", lib.fs_xml(description="e2e-30 retention kept: saved under the window",
                                                                   shell="echo r30 kept saved"))[:2]
        else:
            out["saved"] = api("admin", J(FAIL_KEPT) + "/config.xml", "POST", headers=lib.H_XML,
                               data=lib.fs_xml(description="e2e-30 retention: saved by the administrator in M-1",
                                               shell="exit 1").encode("utf-8")).status_code
        out["c"] = window(RUN, f"{tag} ended")[:2]
        out["e"] = activation_request(f"{tag} activation")
        out["incident"] = failing_build(FAIL_OLD if key == "t2" else FAIL_KEPT)
        out["run"] = append_run(FAIL_OLD if key == "t2" else FAIL_KEPT, 9000 + (2 if key == "t2" else 1), t + 60_000)
        return out
    lib.at_clock(t, flows)
    return out


def sec_O():
    S["old"] = make_month("t2", "M-2")
    o = S["old"]
    check("O", "M-2 made with the plugin clock fixed on its 15th: rejected (a) and cancelled (b) run requests, window c "
          "approved, window d approved and r30-ret-kept saved by the requester under it, activation request e rejected, "
          "r30-ret-fail-old FAILURE, one run record", o["a"][0] and o["a"][1] in (200, 302) and o["b"][0]
          and o["b"][1] in (200, 302) and o["c"][0] and o["d"][0] and o["d"][1] == 200 and o["e"][0]
          and o["e"][1] in (200, 302) and o["incident"][2] == "FAILURE" and o["run"] == "appended", made=o)


def sec_K():
    S["kept"] = make_month("t1", "M-1")
    k, o = S["kept"], S["old"]
    # The failing builds' run records (filed in month M by their real start) are written when core finalizes the
    # build, a moment after its result shows: they must be in the snapshot, or they would count as appended later.
    finalized = {j: lib.wait_until(lambda j=j, n=n: lib.run_record_stored(j, n), 30, 1)
                 for j, n in ((FAIL_OLD, o["incident"][0]), (FAIL_KEPT, k["incident"][0]))}
    t = tree()
    S["before"] = t
    m1, m2 = S["m1"], S["m2"]
    S["inc_old"] = incidents_of(m2)
    S["inc_kept"] = [i for i in incidents_of(m1) if i not in S["base_inc_m1"]]
    patches = sorted(p for p in t if p.startswith("changes/diff/" + m2.replace("-", "")))
    S["patches_old"] = patches
    S["patches_kept"] = sorted(p for p in t if p.startswith("changes/diff/" + m1.replace("-", "")))
    files = {"a": f"requests/run/{o['a'][0]}.xml", "b": f"requests/run/{o['b'][0]}.xml", "c": f"grants/{o['c'][0]}.xml",
             "c-request": f"requests/grant/{o['c'][0]}.xml", "d": f"grants/{o['d'][0]}.xml",
             "d-request": f"requests/grant/{o['d'][0]}.xml", "e": f"activation-requests/{o['e'][0]}.xml",
             "a'": f"requests/run/{k['a'][0]}.xml", "c'": f"grants/{k['c'][0]}.xml",
             "c'-request": f"requests/grant/{k['c'][0]}.xml", "e'": f"activation-requests/{k['e'][0]}.xml"}
    S["files"] = files
    g = lib.grant(o["d"][0])
    sums = {m2: summary(m2), m1: summary(m1)}
    S["sums"] = sums
    mon = lib.monitor_text()
    check("K", "M-1 made the same way; premises: every fixture is filed where the store keeps it (month files of M-2 and "
          "M-1 for runs, changes and incidents, one incident each, at least one M-2 diff patch, the request, window and "
          "activation request files, the failing builds' own run records), window d lists r30-ret-kept as changed under it",
          all(p in t for p in files.values()) and all(f"{d}/{m}.jsonl" in t for d in ("runs", "changes", "incidents/index")
                                                      for m in (m1, m2))
          and len(S["inc_old"]) == 1 and len(S["inc_kept"]) == 1 and patches and S["patches_kept"] and k["saved"] == 200
          and f"incidents/{S['inc_old'][0]}.xml" in t and f"incidents/{S['inc_kept'][0]}.xml" in t
          and all(finalized.values()) and KEPT in (g.get("changedItems") or ""), made=k, files=files, patches=patches,
          finalized=finalized,
          incidents=(S["inc_old"], S["inc_kept"]), kept_patches=S["patches_kept"], changed=g.get("changedItems"),
          missing=sorted(p for p in files.values() if p not in t) + [f"{d}/{m}.jsonl" for d in ("runs", "changes", "incidents/index")
                                                                      for m in (m1, m2) if f"{d}/{m}.jsonl" not in t])
    base = S["base_m1"]
    check("K", "premise: the monthly summaries count what was made: M-2 and M-1 each one run (the store record), one open "
          "incident and one rejected run request more than before", all(
              sums[m].get("runs") == b.get("runs", 0) + 1 and sums[m].get("incidentsOpen") == b.get("incidentsOpen", 0) + 1
              and sums[m].get("requestsRejected") == b.get("requestsRejected", 0) + 1 for m, b in ((m2, {}), (m1, base))),
          summaries=sums, m1_before=base)
    check("K", "premise (D-58a): the administrator's monitor lists r30-ret-kept as changed under window d",
          KEPT in mon and window_named(o["d"][0]), monitor=mon[max(0, mon.find(KEPT) - 200):mon.find(KEPT) + 300])
    s = Session(A1, fresh=True)
    s.go(f"/batch-control/changes/?month={m2}")
    S["changes_old_before"] = s.text()
    s.shot("#main-panel", "R30-RT-K-01-changes-M-2-before")
    s.done()


def set_retention_in_browser(value, shot):
    s = Session("admin", fresh=True)
    s.go(CONFIG)
    box = s.page.locator("input[name='_.retentionMonths']")
    box.fill(str(value))
    s.shot(box, shot)
    with s.page.expect_navigation(timeout=30000) as nav:
        s.page.click("button[name=Submit]")
    s.page.wait_for_load_state("load")
    status = nav.value.status if nav.value else None
    s.done()
    return status


def sec_R():
    mark = lib.now_ms()
    st = set_retention_in_browser(1, "R30-RT-R-01-retention-1")
    cfg = lib.config("retentionMonths")
    rec = [r for r in lib.records(["CONFIG_CHANGE"], mark) if "retentionMonths: 24 -> 1" in r["detail"]]
    check("R", "[SPEC 12] the administrator saves retentionMonths 1 on the configuration page: stored, and one "
          "CONFIG_CHANGE record names 24 -> 1", st == 200 and cfg.get("retentionMonths") == 1 and len(rec) == 1,
          save=st, config=cfg, records=rec)
    mark = lib.now_ms()
    ran = run_retention()
    after = tree(S["before"])
    S["after"] = after
    before, m1, m2 = S["before"], S["m1"], S["m2"]
    gone = sorted(set(before) - set(after))
    month_files = {f"runs/{m2}.jsonl", f"changes/{m2}.jsonl", f"incidents/index/{m2}.jsonl",
                   f"incidents/{S['inc_old'][0]}.xml"} | set(S["patches_old"])
    f = S["files"]
    entity_files = {f[k] for k in ("a", "b", "c", "c-request", "e")}
    check("R", "[SPEC 12, SPEC 4] the daily work deleted exactly the M-2 month files (runs, changes, incident index, the "
          "incident's XML, the M-2 diff patches) and the closed requests and ended window of M-2 (a, b, c and its request, "
          "e), nothing else", ran == "ran" and set(gone) == month_files | entity_files, gone=gone,
          missing=sorted((month_files | entity_files) - set(gone)), extra=sorted(set(gone) - month_files - entity_files))
    changed, appended = kept_month_files(before, after)
    check("R", "[SPEC 12] the kept month files are untouched: every runs/changes/incident file of M-1 is byte for byte "
          "the same; every one of M only grew (its earlier bytes unchanged, so no line removed, changed or truncated) and "
          "no appended line is about this driver's fixtures (the current month's change log gets the CONFIG_CHANGE and "
          "RETENTION records, and a timer job of the shared stack such as batch-cron may append its run record "
          "meanwhile: all named here); the kept "
          "fixtures (a', c' and its request, e', d and its request: D-58a (5)) are still stored",
          not changed and all(f[k] in after for k in ("a'", "c'", "c'-request", "e'", "d", "d-request"))
          and all(p in after for p in S["patches_kept"]), changed=changed, appended=appended)
    recs = lib.records(["RETENTION"], mark)
    want_month = f"Deleted the {m2} run records, change records and incidents: older than retentionMonths=1"
    want_entities = (f"Deleted 2 closed run requests, 1 closed grant requests and 1 ended grants (and 1 closed activation "
                     f"requests) last active before {m1}: older than retentionMonths=1")
    S["ret_records"] = recs
    check("R", "[SPEC 12] exactly two RETENTION records: target M-2 with the month detail, target 'requests' with the "
          "exact counts of what went", len(recs) == 2 and {(r["target"], r["detail"]) for r in recs}
          == {(m2, want_month), ("requests", want_entities)}, records=recs)
    note("R", "who the RETENTION records name when the work runs as its timer runs it", users=[r["user"] for r in recs])


def sec_S():
    m1, m2, m = S["m1"], S["m2"], S["m"]
    o, k = S["old"], S["kept"]
    pages = {}
    for path, shot in ((f"/batch-control/changes/?month={m2}", "R30-RT-S-01-changes-M-2-after"),
                       (f"/batch-control/incidents/?month={m2}", "R30-RT-S-02-incidents-M-2-after"),
                       (f"/batch-control/changes/?month={m1}", "R30-RT-S-03-changes-M-1-kept"),
                       (f"/batch-control/incidents/?month={m1}", "R30-RT-S-04-incidents-M-1-kept"),
                       (f"/batch-control/changes/?month={m}", "R30-RT-S-05-changes-retention-records")):
        pages[path] = lib.shot_page(A1, path, shot)
    old_ch, old_in = pages[f"/batch-control/changes/?month={m2}"], pages[f"/batch-control/incidents/?month={m2}"]
    kept_ch, kept_in = pages[f"/batch-control/changes/?month={m1}"], pages[f"/batch-control/incidents/?month={m1}"]
    check("S", "[SPEC 12] M-2's Changes and Incidents pages say there is nothing (they listed r30-ret-kept and the "
          "incident before); M-1's still list its records and incident",
          f"No change records in {m2}." in old_ch and f"No incidents in {m2}." in old_in
          and KEPT in S["changes_old_before"] and FAIL_KEPT in kept_in and FAIL_KEPT in kept_ch
          and f"No change records in {m1}." not in kept_ch, old=old_ch[:300], kept=kept_ch[:300])
    cur = pages[f"/batch-control/changes/?month={m}"]
    check("S", "the current month's Changes page lists both RETENTION records (the month and the requests)",
          f"Deleted the {m2} run records" in cur and "Deleted 2 closed run requests" in cur, page=cur[:600])
    sums = {m2: summary(m2), m1: summary(m1)}
    check("S", "[SPEC 12] the monthly summary of M-2 is all zero now; M-1's is unchanged",
          all(v == 0 for v in sums[m2].values()) and sums[m1] == S["sums"][m1], before=S["sums"], after=sums)
    y, mo = (int(x) for x in m2.split("-"))
    last = (datetime.date(y + (mo == 12), mo % 12 + 1, 1) - datetime.timedelta(days=1)).isoformat()
    hist = lib.shot_page(A1, f"/batch-control/history/?from={m2}-01&to={last}", "R30-RT-S-06-history-M-2-after")
    check("S", "M-2's history range lists no run any more", f"No matching records between {m2}-01 and {last}." in hist,
          page=hist[:300])
    st = {"a": api(R, f"/batch-control/requests/{o['a'][0]}/").status_code,
          "b": api(R, f"/batch-control/requests/{o['b'][0]}/").status_code,
          "c": api(R, f"/batch-control/grants/{o['c'][0]}/").status_code,
          "e": api(R, f"/batch-control/activations/{o['e'][0]}/").status_code,
          "incident": api(A1, f"/batch-control/incidents/{S['inc_old'][0]}/").status_code,
          "a'": api(R, f"/batch-control/requests/{k['a'][0]}/").status_code,
          "c'": api(R, f"/batch-control/grants/{k['c'][0]}/").status_code,
          "d": api(R, f"/batch-control/grants/{o['d'][0]}/").status_code,
          "e'": api(R, f"/batch-control/activations/{k['e'][0]}/").status_code,
          "incident'": api(A1, f"/batch-control/incidents/{S['inc_kept'][0]}/").status_code}
    check("S", "[SPEC 4] the deleted requests', window's and incident's pages answer 404; the kept ones open (200)",
          all(st[x] == 404 for x in ("a", "b", "c", "e", "incident"))
          and all(st[x] == 200 for x in ("a'", "c'", "d", "e'", "incident'")), status=st)
    lib.shot_page(R, f"/batch-control/requests/{o['a'][0]}/", "R30-RT-S-07-deleted-request")
    grants_page = lib.text_of(api(R, "/batch-control/grants/?endedPage=1").text)
    rows = {x: lib.L29.ended_row(R, o[x][0] if x != "c'" else k["c"][0]) for x in ("c", "d", "c'")}
    check("S", "the requester's grants lists no longer show window c (its cache entry dropped); windows d and c' are "
          "still listed as ended", not rows["c"] and rows["d"] and rows["c'"], rows=rows, page=grants_page[:200])
    mon = lib.monitor_text()
    shot = lib.shot_page("admin", "/manage/", "R30-RT-S-08-monitor-still-lists", target="body")
    check("S", "[D-58a (5)] the monitor still lists r30-ret-kept as changed under window d although the change's month "
          "was deleted", KEPT in mon and window_named(o["d"][0]) and KEPT in shot,
          monitor=mon[max(0, mon.find(KEPT) - 200):mon.find(KEPT) + 300])


def review_kept():
    """The administrator presses Mark as reviewed for r30-ret-kept on the monitor (core's confirmation, OK)."""
    s = Session("admin", fresh=True)
    s.go("/manage/")
    link = s.page.locator(f".jenkins-alert [data-url*='markReviewed?item={KEPT}']").first
    pressed = False
    if link.count():
        link.click()
        lib.L19._r6.opened(s.page)
        s.page.locator("dialog[open] button[data-id=ok]").click()
        s.page.wait_for_load_state("load")
        pressed = True
    s.shot("#main-panel", "R30-RT-V-01-reviewed")
    s.done()
    return pressed


def sec_V():
    mark = lib.now_ms()
    before = tree()
    ran = run_retention()
    after = tree(before)
    recs = lib.records(["RETENTION"], mark)
    gone = sorted(set(before) - set(after))
    changed, appended = kept_month_files(before, after)
    others = other_files_changed(before, after)
    check("V", "a second pass deletes nothing and writes no record: no file gone, no RETENTION record, every other file "
          "of the store directories as before; the month files as in R (M-1 identical, M only appended to and by none of "
          "this driver's fixtures: a timer job's line is named)", ran == "ran" and not gone and not changed and not others
          and not recs, gone=gone, changed=changed, other_files=others, appended=appended, records=recs)
    pressed = review_kept()
    lib.wait_until(lambda: lib.records(["GUARD_REVIEWED"], mark), 20, 1)
    g = lib.grant(S["old"]["d"][0])
    check("V", "the administrator marks r30-ret-kept reviewed on the monitor: one GUARD_REVIEWED record, window d no longer "
          "lists it", pressed and len([r for r in lib.records(["GUARD_REVIEWED"], mark) if r["target"] == KEPT]) == 1
          and KEPT not in (g.get("changedItems") or ""), pressed=pressed, changed=g.get("changedItems"))
    mark = lib.now_ms()
    before = tree()
    run_retention()
    after = tree()
    gone = sorted(set(before) - set(after))
    recs = lib.records(["RETENTION"], mark)
    want = (f"Deleted 0 closed run requests, 1 closed grant requests and 1 ended grants last active before {S['m1']}: "
            "older than retentionMonths=1")
    f = S["files"]
    check("V", "[D-58a (5)] once reviewed, the next pass deletes window d and its request, and only them, with one "
          "RETENTION record of exact counts", set(gone) == {f["d"], f["d-request"]} and len(recs) == 1
          and recs[0]["detail"] == want and recs[0]["target"] == "requests", gone=gone, records=recs)


def sec_W():
    n = lib.next_build(RUN)
    st, rid, _ = lib.run_req(R, RUN, "e2e-30 retention: the next request after the cleanup")
    form, status, text = lib.browser_decide(A1, rid, "approve", "e2e-30 after retention", shot="R30-RT-W-01-approve") \
        if rid else (False, None, "")
    res = lib.wait_build(RUN, n, timeout=120)[0]
    x = lib.wait_until(lambda: lib.run_request(rid).get("status") == "EXECUTED" and lib.run_request(rid), 60, 2) \
        or lib.run_request(rid)
    check("W", "the next step works after the cleanup: the requester's new run request on r30-ret-run is approved in the "
          "browser and runs once (EXECUTED, linked to the build)", rid and form and res == "SUCCESS"
          and x.get("status") == "EXECUTED" and x.get("executedRunId") == f"{RUN}#{n}" and len(lib.builds(RUN)) == 1,
          request=rid, status=status, result=res, stored={k: x.get(k) for k in ("status", "executedRunId")})


def cleanup():
    out = {"clock": lib.reset_clock(), "retention": lib.set_config(retentionMonths=24),
           "cancelled": lib.cancel_pending(R, "r30-ret")}
    note("cleanup", "retentionMonths 24 again, plugin clock reset, pending r30-ret requests cancelled", **out)


if __name__ == "__main__":
    lib.run(sys.argv, {"A": sec_A, "O": sec_O, "K": sec_K, "R": sec_R, "S": sec_S, "V": sec_V, "W": sec_W}, cleanup)
