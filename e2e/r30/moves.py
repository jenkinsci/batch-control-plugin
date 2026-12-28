"""e2e-30: the name restriction of a CREATE window on a move, through the CLI and against a slow pattern (SPEC 8: "생성
권한 창은 새 항목 이름을 제한할 수 있다"; D-40 the restriction holds for every way an item gets a name in the folder; D-59 a
move needs Delete here and Create there; D-59a a non-administrator's move starts over; D-40a the match is time bound;
SPEC 9 CLI).

usage: python moves.py [AMLTC]   rows: out/moves.jsonl, shots: screenshots/run-30/R30-MV-*.png
The CI record showed no scenario moving an item into a folder on a name-restricted CREATE window (MoveGuard
restrictingGrant, NewItemName's move branch at 0 %), creating or copying a job through the CLI on such a window
(NewItemName.fromCli, CliCreateContext at 0 %), or a restriction whose match overran its deadline (CreateNamePattern
lambda at 0 %). Account r30-mover: native Overall/Read, Job/Read, Job/Move (no window confers Move) and
BatchControl/RequestGrant; its windows are approved by approver-1. The CLI is jenkins-cli.jar inside the container (-http,
the account's password), as r19 does.

A  arrangement: r30-mover; folders r30-msrc (jobs r30-mv-ok, r30-mv-bad), r30-mdst and r30-cli (job r30-cli-src); none
   approval-required; premise: r30-mover may Read and Move the jobs but not Delete them nor Create in r30-mdst/r30-cli.
M  r30-mover's windows: DELETE on r30-msrc/r30-mv-ok, DELETE on r30-msrc/r30-mv-bad, CREATE in r30-mdst restricted to
   the name r30-mv-ok. [D-59, D-40] the move of r30-mv-bad on the Move page is refused (403) with a message naming the
   window and its restriction, nothing moves, one GRANT_VIOLATION record names the restriction. The move of r30-mv-ok on
   the Move page succeeds: the job is r30-mdst/r30-mv-ok, one MOVE record names r30-mover; [D-59a] it starts over (not
   activated, approval required, a HELD record naming the move). Guard: without the DELETE window (revoked) the same
   kind of move is refused for the missing Delete.
L  [D-40, SPEC 9] CREATE window in r30-cli restricted to /r30-cli-ok.*/ (and a CONFIGURE window on r30-cli/r30-cli-src,
   since core's copy needs Job/Configure on the source): CLI create-job r30-cli/r30-cli-ok-1 succeeds
   (exit 0, the job exists, a CREATE record by r30-mover); create-job r30-cli/r30-cli-bad and copy-job r30-cli/r30-cli-src
   r30-cli/r30-cli-bad-2 are refused (non-zero exit, nothing created); copy-job to r30-cli/r30-cli-ok-2 succeeds. Guard:
   after the window is revoked, create-job r30-cli/r30-cli-ok-3 is refused.
T  [D-40a] CREATE window in r30-cli restricted to /((r+)+)\\2x/ (a backreference: JDK 21 cuts the backtracking of
   /(r+)+x/ short by itself, so that pattern is fast): for 31 x 'r' + 'y' the New Item page's name check refuses the
   name and keeps OK disabled, a direct createItem POST is refused (403) within seconds, nothing is created, and the
   controller log says the restriction took longer than 50 ms and was treated as no match. Guard: 'rrrx' (matching) is
   accepted and created through the same form.
C  cleanup: r30-mover's windows revoked, the r30-m* and r30-cli folders deleted."""
import sys
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, J, Session  # noqa: E402

lib.LOGNAME[0] = "moves"
MV = "r30-mover"
SRC, DST, CLI = "r30-msrc", "r30-mdst", "r30-cli"
OK, BAD = f"{SRC}/r30-mv-ok", f"{SRC}/r30-mv-bad"
SLOW = "r" * 31 + "y"
S = {}


def window(scope, actions, reason, pattern=None):
    extra = [("createNamePattern", pattern)] if pattern else []
    st, gid, r = lib.grant_req(MV, scope, actions, 30, reason, extra=extra)
    assert gid, (scope, actions, st, lib.text_of(r.text)[:300])
    dec = lib.decide("approver-1", "grants", gid, "approve", "e2e-30 moves")
    assert dec in (200, 302), ("approve", gid, dec)
    return gid


def perms(item, group):
    return lib.facts(f"""def j = jenkins.model.Jenkins.get(); def u = hudson.model.User.getById('{MV}', false).impersonate2()
def i = j.getItemByFullName('{item}'); def g = j.getItemByFullName('{group}')
return groovy.json.JsonOutput.toJson([read: i.getACL().hasPermission2(u, hudson.model.Item.READ),
  move: i.getACL().hasPermission2(u, hudson.security.Permission.fromId('hudson.model.Item.Move')),
  delete: i.getACL().hasPermission2(u, hudson.model.Item.DELETE), create: g.getACL().hasPermission2(u, hudson.model.Item.CREATE)])""")


def browser_move(item, dest, shot):
    """r30-mover opens the item's Move page in a new browser context, picks `dest` and presses Move. Returns (destination
    offered, HTTP status of the answer, page text)."""
    s = Session(MV, fresh=True)
    s.go(J(item) + "/move/")
    sel = s.page.locator("select[name=destination]").first
    values = [o.get_attribute("value") for o in sel.locator("option").all()] if sel.count() else []
    pick = [v for v in values if (v or "").rstrip("/") == "/" + dest]
    status, text = None, ""
    if pick:
        sel.select_option(pick[0])
        with s.page.expect_navigation(timeout=30000) as nav:
            s.page.locator("#main-panel button[name=Submit], #main-panel button.jenkins-button--primary").first.click()
        s.page.wait_for_load_state("load")
        status = nav.value.status if nav.value else None
        text = s.text()
    s.shot("#main-panel" if s.page.locator("#main-panel").count() else "body", shot)
    s.done()
    return bool(pick), status, text, values


def sec_A():
    S["acct"] = lib.L29.ensure_account(MV, ["RequestGrant"])
    S["move"] = lib.ensure_user(MV, ["hudson.model.Item.Move"])
    for f in (SRC, DST, CLI, "rrrx", SLOW):
        lib.delete(f)
    made = {f: lib.create(f, lib.FOLDER_XML) for f in (SRC, DST, CLI)}
    for job in (OK, BAD, f"{CLI}/r30-cli-src"):
        made[job] = lib.L29.fresh_job(job, lib.fs_xml(description=f"e2e-30 {job}", shell="echo r30 move"), approval=False)
    p = {OK: perms(OK, DST), BAD: perms(BAD, DST)}
    check("A", "arrangement: r30-mover holds Read and Move natively but neither Delete on the jobs nor Create in r30-mdst; "
          "the folders and jobs are fresh", all(made.values()) and all(v == {"read": True, "move": True, "delete": False,
                                                                             "create": False} for v in p.values()),
          account=S["acct"], move=S["move"], made=made, perms=p)


def refusals(mark, target):
    return [r for r in lib.records(["GRANT_VIOLATION"], mark) if r["target"] == target]


def sec_M():
    d_ok = window(OK, ["DELETE"], "e2e-30 move: delete r30-mv-ok")
    d_bad = window(BAD, ["DELETE"], "e2e-30 move: delete r30-mv-bad")
    c = window(DST, ["CREATE"], "e2e-30 move: create r30-mv-ok in r30-mdst", pattern="r30-mv-ok")
    S.update(d_ok=d_ok, d_bad=d_bad, c=c)
    mark = lib.now_ms()
    offered, st, text, values = browser_move(BAD, DST, "R30-MV-M-01-move-refused")
    recs = refusals(mark, BAD)
    check("M", "[D-59, D-40] the move of r30-mv-bad into r30-mdst is refused: 403, the message names the CREATE window and "
          "that it only allows the name 'r30-mv-ok', nothing moved, one GRANT_VIOLATION record names the restriction",
          offered and st == 403 and f"(grant {c}) only allows the name 'r30-mv-ok', which does not include 'r30-mv-bad'" in text
          and "nothing was moved" in text and lib.exists(BAD) and not lib.exists(f"{DST}/r30-mv-bad") and len(recs) == 1
          and "outside the name restriction 'r30-mv-ok'" in recs[0]["detail"] and recs[0]["grantId"] == c,
          offered=offered, status=st, values=values, page=text[:700], records=recs)
    mark = lib.now_ms()
    offered, st, text, values = browser_move(OK, DST, "R30-MV-M-02-moved")
    moved = f"{DST}/r30-mv-ok"
    recs = [r for r in lib.records(None, mark) if r["type"] in ("MOVE", "HELD", "GRANT_VIOLATION")]
    prop = lib.gv(f"""def j = jenkins.model.Jenkins.get().getItemByFullName('{moved}')
def p = j?.getProperty(jenkins.model.Jenkins.get().pluginManager.uberClassLoader.loadClass('{lib.BC}.config.BatchControlJobProperty'))
return String.valueOf(p?.approvalRequired)""")
    check("M", "[D-59] the move of r30-mv-ok, whose name the restriction admits, succeeds: the job is r30-mdst/r30-mv-ok, "
          "one MOVE record names r30-mover, no refusal", offered and st == 200 and lib.exists(moved) and not lib.exists(OK)
          and [r["user"] for r in recs if r["type"] == "MOVE"] == [MV] and not [r for r in recs if r["type"] == "GRANT_VIOLATION"],
          status=st, records=recs)
    check("M", "[D-59a] it starts over as a new job: on hold (not activated), approval required (D-34 lock), a HELD record "
          "names the move", lib.activation(moved) in ("on hold", "not activated") and prop == "true"
          and any(r["type"] == "HELD" and r["target"] == moved for r in recs), activation=lib.activation(moved),
          approval=prop, records=recs)
    lib.revoke_open(MV, BAD)
    mark = lib.now_ms()
    r = api(MV, J(BAD) + "/move/move", "POST", data={"destination": "/" + DST})
    text = lib.text_of(r.text)
    check("M", "guard: with the DELETE window on r30-mv-bad revoked, a move of it is refused for the missing Delete",
          r.status_code == 403 and f"You lack Delete on '{BAD}'" in text and lib.exists(BAD), status=r.status_code,
          page=text[:400])


def sec_L():
    c = window(CLI, ["CREATE"], "e2e-30 CLI create", pattern="/r30-cli-ok.*/")
    # core's copy asks Job/Configure (Extended Read) on the source: a window on the source supplies it
    src = window(f"{CLI}/r30-cli-src", ["CONFIGURE"], "e2e-30 CLI copy: read the source")
    S.update(cli=c, src=src)
    xml = lib.fs_xml(description="e2e-30 created through the CLI", shell="echo r30 cli")
    mark = lib.now_ms()
    out = {"create ok": lib.cli(MV, "create-job", f"{CLI}/r30-cli-ok-1", stdin=xml),
           "create bad": lib.cli(MV, "create-job", f"{CLI}/r30-cli-bad", stdin=xml),
           "copy bad": lib.cli(MV, "copy-job", f"{CLI}/r30-cli-src", f"{CLI}/r30-cli-bad-2"),
           "copy ok": lib.cli(MV, "copy-job", f"{CLI}/r30-cli-src", f"{CLI}/r30-cli-ok-2")}
    made = {n: lib.exists(f"{CLI}/{n}") for n in ("r30-cli-ok-1", "r30-cli-bad", "r30-cli-bad-2", "r30-cli-ok-2")}
    creates = sorted(r["target"] for r in lib.records(["CREATE"], mark) if r["user"] == MV)
    note("L", "the CLI's answers", **{k: (v[0], v[1][-300:]) for k, v in out.items()})
    check("L", "[D-40, SPEC 9] on the restricted CREATE window, CLI create-job and copy-job of names the restriction admits "
          "succeed (exit 0, the jobs exist, CREATE records by r30-mover); names it refuses are refused (non-zero exit, "
          "nothing created)", out["create ok"][0] == 0 and out["copy ok"][0] == 0 and out["create bad"][0] != 0
          and out["copy bad"][0] != 0 and made == {"r30-cli-ok-1": True, "r30-cli-bad": False, "r30-cli-bad-2": False,
                                                   "r30-cli-ok-2": True}
          and creates == [f"{CLI}/r30-cli-ok-1", f"{CLI}/r30-cli-ok-2"], exits={k: v[0] for k, v in out.items()},
          made=made, creates=creates)
    refused = refusals(mark, f"{CLI}/r30-cli-bad") + refusals(mark, f"{CLI}/r30-cli-bad-2")
    note("L", "what the refused CLI creations recorded", records=refused)
    lib.revoke_open(MV, CLI)
    after = lib.cli(MV, "create-job", f"{CLI}/r30-cli-ok-3", stdin=xml)
    check("L", "guard: with the window revoked, create-job r30-cli/r30-cli-ok-3 is refused", after[0] != 0
          and not lib.exists(f"{CLI}/r30-cli-ok-3"), exit=after[0], output=after[1][-300:])


def form_create(name, shot):
    """r30-mover types `name` on r30-cli's New Item page (new browser context), picks Freestyle and presses OK when the
    page lets her. Returns {ok_enabled, hint (the page's name check), status, seconds, text}."""
    s = Session(MV, fresh=True)
    s.go(J(CLI) + "/newJob")
    t0 = time.time()
    s.page.locator("input#name, input[name=name]").first.fill(name)
    radio = s.page.locator("input[name=mode][value='hudson.model.FreeStyleProject']").first
    radio.locator("xpath=..").click()  # the item type's entry, as a person clicks it (r17/s39.py)
    if not radio.is_checked():
        radio.check(force=True)
    s.page.wait_for_timeout(1500)  # core's name check (checkJobName) answers while the name is typed
    ok = s.page.locator("#ok-button").first
    out = {"ok_enabled": ok.is_enabled(), "check_seconds": round(time.time() - t0, 1),
           "hint": " ".join(s.page.locator("#itemname-invalid, #itemname-required, .input-validation-message, "
                                            ".error").all_inner_texts()).strip()}
    s.shot("#main-panel" if s.page.locator("#main-panel").count() else "body", shot)
    if out["ok_enabled"]:
        with s.page.expect_navigation(timeout=60000) as nav:
            ok.click()
        s.page.wait_for_load_state("load")
        out["status"] = nav.value.status if nav.value else None
    s.done()
    return out


def sec_T():
    c = window(CLI, ["CREATE"], "e2e-30 slow restriction", pattern="/((r+)+)\\2x/")
    since = lib.docker_now_iso()
    page = form_create(SLOW, "R30-MV-T-01-slow-name-refused")
    t0 = time.time()
    r = api(MV, J(CLI) + f"/createItem?name={SLOW}", "POST", data=lib.fs_xml().encode("utf-8"), headers=lib.H_XML)
    took = round(time.time() - t0, 1)
    body = lib.text_of(r.text)
    log = lib.log_since(since)
    line = f"The name restriction /((r+)+)\\2x/ took longer than 50 ms on a name of {len(SLOW)} characters; treated as no match"
    check("T", "[D-40a] a name on which the restriction backtracks is refused, quickly (the match is cut off): the New Item "
          "page's name check refuses it and keeps OK disabled, a direct createItem POST is refused within seconds, nothing "
          "is created, and the controller log says the restriction took longer than 50 ms and was treated as no match",
          not page["ok_enabled"] and "not allowed here" in page["hint"] and r.status_code in (400, 403)
          and "not allowed here" in body and took < 10 and not lib.exists(f"{CLI}/{SLOW}") and line in log, page=page,
          status=r.status_code, body=body[:400], seconds=took, log_line=line in log)
    ok = form_create("rrrx", "R30-MV-T-02-matching-name-created")
    check("T", "guard: a name the same restriction matches ('rrrx') is accepted by the name check and created through the "
          "same form", ok["ok_enabled"] and ok.get("status") == 200 and lib.exists(f"{CLI}/rrrx"), page=ok)
    lib.revoke_open(MV, CLI)


def cleanup():
    out = {"revoked": {**lib.revoke_open(MV, SRC), **lib.revoke_open(MV, DST), **lib.revoke_open(MV, CLI)},
           "deleted": {f: lib.delete(f) for f in (SRC, DST, CLI)}}
    note("cleanup", "r30-mover's windows revoked, the folders deleted", **out)


if __name__ == "__main__":
    lib.run(sys.argv, {"A": sec_A, "M": sec_M, "L": sec_L, "T": sec_T}, cleanup)
