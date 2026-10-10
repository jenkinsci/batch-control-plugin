"""e2e-27 D4 (Wave D, issue #7, SPEC 8 / D-86): holders of Overall/Administer see an "Administrator checks" section on the
Batch Control overview listing the findings of the administrative monitors batch-control-strategy and
configure-without-grant with their remedies; its buttons post to the existing monitor endpoints; the findings stay listed
while a monitor is dismissed; the monitors link to the section; nobody else sees it; with the Batch Control strategy
missing, the warning comes from batch-control-strategy alone (UX-2).

usage: python admin_checks.py [ASMRDUG]   rows: out/admin_checks.jsonl, shots: screenshots/run-27/R27-D4-*.png
Fixture of every CI shard: change control on, the Batch Control matrix strategy, no build authenticator (so
batch-control-strategy reports that builds run as SYSTEM), and the account configurer holding Job/Configure from the
strategy (so configure-without-grant lists it). Item: r27-q"x'y (core accepts the quotes), saved by the requester under
an approved CONFIGURE window, so batch-control-strategy lists it as changed with "Mark as reviewed".

A  arrangement: monitors enabled and the Batch Control strategy installed (restored if an earlier pass left them); the
   item saved under a window (requester files the window, approver-1 approves, the requester POSTs config.xml); guard:
   both monitors are activated and Manage Jenkins lists the item.
S  #7 the administrator's overview has the "Administrator checks" section; it names configurer (configure-without-grant),
   the SYSTEM build-authorization finding (batch-control-strategy) and r27-q"x'y exactly (escaped), and links the remedy,
   the security configuration.
M  #7 on Manage Jenkins each of the two monitors links to the Batch Control overview (the section); following the link in
   the browser lands on the section.
R  #7 the section's "Mark as reviewed" for r27-q"x'y posts to the existing markReviewed endpoint (core's confirmation,
   OK): the item is no longer listed, in the section nor on Manage Jenkins.
D  #7 the administrator dismisses both monitors on Manage Jenkins (core's Dismiss buttons): both are disabled (server
   state), and the section still lists both monitors' findings. The monitors are enabled again afterwards.
U  #7 / UX-2 with the plain strategy installed (arrangement: the monitor's revert endpoint): Manage Jenkins shows the
   missing-strategy warning once, from batch-control-strategy (configure-without-grant is not shown); the section offers
   the migrate remedy and pressing it (core's confirmation, OK) installs the Batch Control strategy again. Guard: the
   BatchControl/Manage holder (manager) is refused migrate with 403.
G  #7 nobody else sees the section: manager (BatchControl/Manage), requester and reqonly (Request) and approver-1
   (Approve) get the overview (no 5xx) without the heading, a monitor endpoint or a finding, hidden parts included.
cleanup: monitors enabled, the Batch Control strategy restored, the requester's r27-q window revoked."""
import html
import re
import sys
import time
from urllib.parse import unquote

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, Session, norm  # noqa: E402

lib.LOGNAME[0] = "admin_checks"
ITEM = "r27-q\"x'y"
HEADING = "Administrator checks"
SM, CWG = lib.STRATEGY_MONITOR, lib.CWG_MONITOR
S = {}
# The section under the "Administrator checks" heading: its closest <section> in the main panel, else the heading and its
# following siblings up to the next heading of the same or a higher level. Marks the parts with data-r27-sec.
SECTION_JS = """(heading) => { const h = [...document.querySelectorAll('#main-panel h2, #main-panel h3')]
    .find(e => e.textContent.trim() === heading); if (!h) return null;
  let parts = []; for (let p = h.parentElement; p && p.id !== 'main-panel'; p = p.parentElement)
    if (p.tagName === 'SECTION') { parts = [p]; break; }
  if (!parts.length) { parts = [h]; const lvl = +h.tagName[1];
    for (let s = h.nextElementSibling; s; s = s.nextElementSibling) {
      if (/^H[1-6]$/.test(s.tagName) && +s.tagName[1] <= lvl) break; parts.push(s); } }
  parts.forEach((p, i) => p.setAttribute('data-r27-sec', String(i)));
  const targets = []; parts.forEach(p => p.querySelectorAll('*').forEach(e => {
    const t = e.tagName === 'FORM' ? e.getAttribute('action') : (e.getAttribute('formaction') || e.getAttribute('data-url') || e.getAttribute('href'));
    if (t) targets.push({tag: e.tagName.toLowerCase(), target: t, text: e.textContent.replace(/\\s+/g, ' ').trim().slice(0, 80),
      title: e.getAttribute('data-title')}); }));
  return {tag: h.tagName.toLowerCase(), text: parts.map(p => p.textContent).join('\\n'), targets,
          hasItalic: parts.some(p => p.querySelector('i'))}; }"""
MONITOR_JS = """(id) => { const m = document.querySelector(`[data-monitor-id="${id}"]`); if (!m) return null;
  return {text: m.textContent.replace(/\\s+/g, ' ').trim().slice(0, 600),
          links: [...m.querySelectorAll('a[href]')].map(a => new URL(a.href).pathname + new URL(a.href).hash)}; }"""


def section(s):
    return s.page.evaluate(SECTION_JS, HEADING)


def manage_text():
    r = api("admin", "/manage/")
    return html.unescape(lib.text_of(r.text)) if r.status_code == 200 else ""


def sec_A():
    S["enabled"] = lib.enable_monitors()
    S["strategy"] = lib.restore_strategy()
    created = lib.ensure_item(ITEM, lib.job_xml("fs", shell="echo e2e-27 D4"))
    swept = lib.sweep("requester", "r27-q")
    st, gid = lib.submit_grant("requester", ITEM, ["CONFIGURE"], minutes=15, reason="e2e-27 D4 change the item")
    dec = lib.decide("approver-1", "grants", gid, "approve", "e2e-27 D4") if gid else None
    xml = api("admin", lib.jpath(ITEM) + "/config.xml").text
    xml = re.sub(r"<description>.*?</description>", f"<description>e2e-27 D4 edited under a window {int(time.time())}"
                 "</description>", xml, count=1, flags=re.S)
    save = api("requester", lib.jpath(ITEM) + "/config.xml", "POST", data=xml.encode("utf-8"),
               headers={"Content-Type": "application/xml"}).status_code
    mon = lib.monitors()
    listed = ITEM in manage_text()
    check("A", "arrangement: the requester saved r27-q\"x'y under an approved CONFIGURE window; guard: both monitors are "
          "enabled and activated, and Manage Jenkins lists the changed item", gid and dec is not None and dec < 400
          and save < 400 and all(m and m["enabled"] and m["activated"] for m in mon.values()) and listed,
          created=created, swept=swept, grant=[st, gid, dec], save=save, monitors=mon, listed=listed,
          restored=[S["enabled"], S["strategy"]])


def sec_S():
    s = Session("admin")
    r = s.go("/batch-control/")
    sec = section(s)
    lib.page_shot(s, "R27-D4-S-01-overview-admin")
    if sec:
        s.shot("[data-r27-sec='0']", "R27-D4-S-02-admin-checks-section")
    s.done()
    text = (sec or {}).get("text") or ""
    S["section"] = sec
    check("S", "D4 #7 the administrator's overview has the 'Administrator checks' section", r is not None
          and r.status == 200 and sec is not None, status=r.status if r else None, heading=(sec or {}).get("tag"))
    check("S", "D4 #7 the section lists configure-without-grant's finding (configurer holds Job/Configure from the "
          "strategy) and batch-control-strategy's (builds run as SYSTEM)", "configurer" in text
          and "system" in text.lower(), text=norm(text)[:600])
    check("S", "D4 #7 the section names the changed item r27-q\"x'y exactly (escaped in text)", ITEM in text,
          text=norm(text)[:600])
    targets = [t["target"] for t in (sec or {}).get("targets", [])]
    check("S", "D4 #7 the section links the findings' remedy, the security configuration",
          any(t.rstrip("/").endswith("/manage/configureSecurity") for t in targets), targets=targets[:20])


def sec_M():
    s = Session("admin")
    s.go("/manage/")
    mon = {i: s.page.evaluate(MONITOR_JS, i) for i in (SM, CWG)}
    s.shot(f"[data-monitor-id='{SM}']", "R27-D4-M-01-strategy-monitor")
    s.shot(f"[data-monitor-id='{CWG}']", "R27-D4-M-02-configure-without-grant-monitor")
    want = f"{lib.PREFIX}/batch-control/"
    for i, m in mon.items():
        check("M", f"D4 #7 the {i.rsplit('.', 1)[-1]} monitor on Manage Jenkins links to the Batch Control overview's "
              "section", bool(m) and any(l.split("#")[0] == want for l in m["links"]), links=(m or {}).get("links"))
    link = s.page.locator(f"[data-monitor-id='{SM}'] a[href]").filter(
        has_not=s.page.locator("xpath=self::*[@data-url]"))
    target = None
    for i in range(link.count()):
        href = link.nth(i).get_attribute("href") or ""
        if href.split("#")[0].rstrip("/").endswith("/batch-control"):
            target = link.nth(i)
            break
    landed, sec = None, None
    if target is not None:
        with s.page.expect_navigation(timeout=20000):
            target.click()
        landed = s.page.url
        sec = section(s)
        s.shot("[data-r27-sec='0']" if sec else "#main-panel", "R27-D4-M-03-followed-to-section")
    s.done()
    check("M", "D4 #7 following the strategy monitor's link in the browser lands on the overview with the section",
          landed is not None and sec is not None, landed=landed)


def sec_R():
    s = Session("admin")
    s.go("/batch-control/")
    sec = section(s)
    ctl = [t for t in (sec or {}).get("targets", []) if f"{SM}/markReviewed" in t["target"]
           and (ITEM in html.unescape(t.get("title") or "") or ITEM in unquote(t["target"]))]
    how = None
    if ctl:
        loc = s.page.locator("[data-r27-sec] [data-url*='markReviewed'], [data-r27-sec] [formaction*='markReviewed'], "
                             "[data-r27-sec] form[action*='markReviewed'] button")
        pick = None
        for i in range(loc.count()):
            el = loc.nth(i)
            t = " ".join(filter(None, [el.get_attribute("data-title"), el.get_attribute("data-url"),
                                       el.get_attribute("formaction"), el.evaluate("e => e.form ? e.form.action : ''")]))
            if ITEM in html.unescape(unquote(t)):
                pick = el
                break
        if pick is not None:
            pick.scroll_into_view_if_needed()
            pick.click()
            if lib.opened(s.page, 3000):
                s.shot("dialog[open]", "R27-D4-R-01-mark-reviewed-confirmation")
                before = s.page.url
                s.page.locator("dialog[open] button[data-id=ok]").click()
                how = lib.react(s.page, before, timeout=15000) or "posted"
            else:
                how = lib.react(s.page, timeout=10000) or "clicked"
    s.done()
    check("R", "D4 #7 the section offers 'Mark as reviewed' for r27-q\"x'y, posting to the existing markReviewed endpoint",
          bool(ctl), controls=ctl[:3], all_targets=[t["target"] for t in (sec or {}).get("targets", [])][:12])
    s = Session("admin")
    s.go("/batch-control/")
    after = section(s)
    s.shot("[data-r27-sec='0']" if after else "#main-panel", "R27-D4-R-02-section-after-review")
    s.done()
    still = ITEM in manage_text()
    check("R", "D4 #7 after Mark as reviewed from the section, r27-q\"x'y is listed neither in the section nor on Manage "
          "Jenkins", how is not None and after is not None and ITEM not in after["text"] and not still,
          reaction=how, on_manage=still)


def sec_D():
    s = Session("admin")
    s.go("/manage/")
    clicked = []
    for i in (SM, CWG):
        b = s.page.locator(f"[data-monitor-id='{i}'] .app-adminmonitor-dismiss-button, "
                           f"[data-monitor-id='{i}'] [data-url$='/disable'], [data-monitor-id='{i}'] form[action$='/disable'] button")
        if b.count():
            b.first.click()
            lib.wait_until(lambda: not (lib.monitors().get(i) or {}).get("enabled", True), 15, 0.5)
            clicked.append(i)
    lib.page_shot(s, "R27-D4-D-01-manage-after-dismiss")
    s.done()
    mon = lib.monitors()
    check("D", "guard: the administrator dismissed both monitors with core's Dismiss buttons: both disabled",
          clicked == [SM, CWG] and all(m and not m["enabled"] for m in mon.values()), clicked=clicked, monitors=mon)
    s = Session("admin")
    s.go("/batch-control/")
    sec = section(s)
    s.shot("[data-r27-sec='0']" if sec else "#main-panel", "R27-D4-D-02-section-while-dismissed")
    s.done()
    text = (sec or {}).get("text") or ""
    check("D", "D4 #7 with both monitors dismissed the section still lists configure-without-grant's finding "
          "(configurer) and batch-control-strategy's (SYSTEM)", sec is not None and "configurer" in text
          and "system" in text.lower(), text=norm(text)[:400])
    S["reenabled"] = lib.enable_monitors()
    mon = lib.monitors()
    check("D", "arrangement: both monitors enabled again", all(m and m["enabled"] for m in mon.values()),
          monitors=mon, reenabled=S["reenabled"])


def sec_U():
    rv = api("admin", f"/manage/administrativeMonitor/{SM}/revert", "POST").status_code
    plain = lib.strategy()
    mig403 = api("manager", f"/manage/administrativeMonitor/{SM}/migrate", "POST").status_code
    s = Session("admin")
    s.go("/manage/")
    mon = {i: s.page.evaluate(MONITOR_JS, i) for i in (SM, CWG)}
    lib.page_shot(s, "R27-D4-U-01-manage-plain-strategy")
    s.done()
    check("U", "arrangement: the plain strategy installed through the monitor's revert endpoint; guard: the manager is "
          "refused migrate (403)", plain == "ProjectMatrixAuthorizationStrategy" and mig403 == 403, revert=rv,
          strategy=plain, manager_migrate=mig403)
    check("U", "D4 #7 / UX-2 Manage Jenkins shows the missing-strategy warning once, from batch-control-strategy "
          "(configure-without-grant is not shown)", mon[SM] is not None and mon[CWG] is None,
          strategy_monitor=(mon[SM] or {}).get("text", "")[:240], cwg=(mon[CWG] or {}).get("text", "")[:240],
          activated=lib.monitors())
    s = Session("admin")
    s.go("/batch-control/")
    sec = section(s)
    if sec:
        s.shot("[data-r27-sec='0']", "R27-D4-U-02-section-missing-strategy")
    loc = s.page.locator("[data-r27-sec] [data-url$='/migrate'], [data-r27-sec] [formaction$='/migrate'], "
                         "[data-r27-sec] form[action$='/migrate'] button")
    how = None
    if loc.count():
        loc.first.scroll_into_view_if_needed()
        loc.first.click()
        if lib.opened(s.page, 3000):
            s.shot("dialog[open]", "R27-D4-U-03-migrate-confirmation")
            before = s.page.url
            s.page.locator("dialog[open] button[data-id=ok]").click()
            how = lib.react(s.page, before, timeout=15000) or "posted"
        else:
            how = lib.react(s.page, timeout=10000) or "clicked"
        s.page.wait_for_load_state("load")
    s.done()
    after = lib.strategy()
    check("U", "D4 #7 the section offers the missing strategy's remedy (migrate) and pressing it installs the Batch "
          "Control strategy", sec is not None and loc is not None and how is not None
          and after.startswith("BatchControl"), reaction=how, strategy=after,
          targets=[t["target"] for t in (sec or {}).get("targets", [])][:12])
    S["u_restore"] = lib.restore_strategy()


def sec_G():
    for who in ("manager", "requester", "reqonly", "approver-1"):
        s = Session(who)
        r = s.go("/batch-control/")
        page = s.page.content()
        lib.page_shot(s, f"R27-D4-G-{who}-overview")
        s.done()
        found = [x for x in (HEADING, "administrativeMonitor/", "configurer", html.escape(ITEM), ITEM) if x in page]
        check("G", f"D4 #7 {who} gets the overview without the Administrator checks section (no heading, no monitor "
              "endpoint, no finding, hidden parts included)", r is not None and r.status < 500 and not found,
              status=r.status if r else None, found=found)


def cleanup():
    note("cleanup", "restore", monitors=lib.enable_monitors(), strategy=lib.restore_strategy(),
         swept=lib.sweep("requester", "r27-q"))


lib.run(sys.argv, {"A": sec_A, "S": sec_S, "M": sec_M, "R": sec_R, "D": sec_D, "U": sec_U, "G": sec_G}, cleanup)
