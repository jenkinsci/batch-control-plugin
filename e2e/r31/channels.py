"""e2e-31 (D-88, issue #207): chat and webhook channels on a real Jenkins, in a browser, against a mock receiver on the
compose network (r31/Receiver.java, started by this driver as a container of the e2e image; README "e2e-31 driver").

What the JenkinsRule tests (T-13-24..100) cannot show, and this driver does: the credentials UI and the channel list of
the Batch Control page driven by a person (hetero list, credential drop-down, the Global-scope warning, Send test message,
Save, the duplicate-name refusal, a reload), the read-only table a BatchControl/Manage holder sees and what their save
and a crafted POST from their session do to the stored file, the three roles' real flow in a browser with the bodies a
receiver on another host gets (folder routing, names, link, reason, the guide's own signature snippet), user text with
mentions, links and a bidi override through the real request form, the failure warning on Manage Jenkins with the real
retry schedule, the container's log and JENKINS_HOME without the webhook URL, the guide's JCasC block applied as written,
and no connection at all while no channel is configured.

Sections (run in this order; `channels.py CF` runs only those, A first and Z last are always added):
  A  arrangement: the receiver container, folders r31-pay, r31-other, r31-flaky with jobs, the account r31-inj
  B  administrator: eight Secret text credentials through the credentials UI (seven System, one Global)
  C  no channel configured: a request is created and mailed, the receiver sees no connection (D-12; green on main too)
  D  administrator: six channels of the four types on the Batch Control page; Escape closes the Add channel menu
     (UX-4); credentials listed as '<id> (<description>)' (UX-6); Global warning; a credential added with the form's Add
     button and the dialog's default scope warns at once (UX-8, UX-7); the event boxes carry the channel titles
     (UX-1); a test per type; save (no <events> for a default subscription, UX-9); a duplicate name marked while typed,
     refused naming both positions and marked again on the re-shown page (UX-3); reload keeps every field; Manage
     Jenkins > System shows the list, its save keeps it
  E  manager (BatchControl/Manage, no Administer): read-only table with the channel titles, no inputs, no wrapped name,
     id or folder and a table that scrolls in its own box at 760 px (UX-5); their save and a crafted POST of a changed
     list keep the stored list byte for byte; an administrator's partial configSubmit from curl keeps it too (R1)
  F  requester, approver-1, approver-2: create (folder routing), approve, reject, cancel, re-route; bodies per type; the
     channel titles in each type's title place while the e-mail keeps its own (UX-1); the generic signature checked
     with the USER-GUIDE's Python snippet; the approved run ran
  G  a requester whose full name and reason carry mentions, links, addresses and U+202E: what each type receives
  H  failures: 500 for three deliveries (three attempts each, 2 s and 10 s apart), the Manage Jenkins warning names the
     channel and HTTP 500 and no URL, its time in the plugin clock's zone (UX-2); recovery clears it
  K  a receiver that accepts and holds its answer: one attempt, no retry after the request timeout (R3); a save that
     re-points r31-fail under the same name drops the deliveries queued behind a held one (R2)
  M  a deleted credential: '<id> (not found)' first and selected, with the warning (UX-6, UX-7); every channel deleted
     in the browser and saved empties the list (R1's marker)
  J  the USER-GUIDE's "Configuration as Code" block applied as written (credentials and channels), then a delivery
  L  the container log and JENKINS_HOME hold neither a webhook URL nor a signing secret
  Z  cleanup: channels emptied, credentials and settings put back, pending requests cancelled, receiver removed

Verdict lines as in r16..r29: "PASS {...}" / "FAIL {...}" per assertion (ci/shard.py fails the step on a FAIL line or a
non-zero exit), "NOTE {...}" for an observation. Each check is labelled with the task item it covers ([1] .. [6], [JCasC];
e2e-23: the D-88 UX follow-up items [UX-1] .. [UX-9] and the code-review fixes [R1] .. [R3], with the matrix row where
there is one) and pairs the positive assertion with a guard where one exists. BC_R31_DOC_IMAGES=1 also writes the three documentation
images to docs/images/ (local only, needs Pillow)."""
import base64
import importlib.util
import json
import os
import pathlib
import re
import secrets
import subprocess
import sys
import time

import requests
from requests.structures import CaseInsensitiveDict

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent.parent
_spec = importlib.util.spec_from_file_location("r29lib", HERE.parent / "r29" / "lib.py")
L = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(L)
R6 = L.L19._r6
for _m in (R6, L.L19._l):  # r29/lib.py points r6/lib.py and r16/lib.py at run-29 and r29/out; this pass writes its own
    _m.SHOTS = HERE.parent / "screenshots" / "run-31"
    _m.OUT = HERE / "out"
R6.SHOTS.mkdir(parents=True, exist_ok=True)
R6.OUT.mkdir(parents=True, exist_ok=True)
L.L19._l.LOGNAME[0] = "r31"
N = L.L19._l.N

Session, api, gv, facts, J, BC, CFG, CONTAINER = L.Session, L.api, L.gv, L.facts, L.J, L.BC, L.CFG, L.CONTAINER
check, note, poll = L.check, L.note, R6.poll

TOK = secrets.token_hex(4)
MARK = "E2E31URL"                       # in every webhook URL's path; must never show up in a page, the log or a file
SIG_SECRET = f"E2E31SIG-{TOK}-hmac"     # the generic channel's signing secret
ALIAS = "r31-receiver"
HOOK = f"http://{ALIAS}:8000/hook"
RECEIVER = CONTAINER + "-r31-receiver"
RESPONSE_MARK = "E2E31-RESPONSE-BODY"   # the receiver's answer body; Jenkins must never show it
URLS = {k: f"{HOOK}/{k}/{MARK}-{TOK}-{k}" for k in ("slack", "teams", "gchat", "generic", "other", "fail", "global",
                                                     "fail2", "dialog")}
CREDS = [  # (id, secret, scope)
    ("r31-slack-url", URLS["slack"], "SYSTEM"), ("r31-teams-url", URLS["teams"], "SYSTEM"),
    ("r31-gchat-url", URLS["gchat"], "SYSTEM"), ("r31-generic-url", URLS["generic"], "SYSTEM"),
    ("r31-generic-sig", SIG_SECRET, "SYSTEM"), ("r31-other-url", URLS["other"], "SYSTEM"),
    ("r31-fail-url", URLS["fail"], "SYSTEM"), ("r31-global-url", URLS["global"], "GLOBAL")]
PAY, OTHER, FLAKY = "r31-pay", "r31-other", "r31-flaky"
JOB, FLAKY_JOB = "r31-pay/nightly", "r31-flaky/job"
INJ_USER = "r31-inj"
INJ_TAIL = "<!channel> @here <at>x</at> https://evil.example www.evil.example a@b.example ‮nimda"
INJ_NAME = "R31INJ " + INJ_TAIL
INJ_REASON = "R31RSN " + INJ_TAIL
WJ = "⁠"
BIDI = re.compile("[‎‏؜‪-‮⁦-⁩]")
# The channel titles (D-88 UX-1, NotificationEvent#getChannelTitle): what a channel's payload and its event check boxes
# say. Two differ from the e-mail's titles (MAIL_TITLES), which speak to one approver; no channel payload or form says
# "your decision" or "routed to you" (SECOND_PERSON).
TITLES = {"REQUEST_CREATED": "New request awaiting a decision", "APPROVERS_CHANGED": "Request routed to new approvers",
          "APPROVED": "Request approved", "REJECTED": "Request rejected", "CANCELLED": "Request cancelled",
          "EXPIRING": "Pending request expires soon", "EXPIRED": "Request expired",
          "INVALIDATED": "Request invalidated", "GRANT_EXPIRING": "Change window ends soon",
          "TEST": "Test message from Batch Control"}
MAIL_TITLES = {"REQUEST_CREATED": "New request awaiting your decision", "APPROVERS_CHANGED": "Request routed to you"}
SECOND_PERSON = ("your decision", "routed to you")
# the event check boxes of a channel block, in the page's order
FORM_EVENTS = ["REQUEST_CREATED", "APPROVERS_CHANGED", "APPROVED", "REJECTED", "EXPIRING", "GRANT_EXPIRING", "CANCELLED",
               "EXPIRED", "INVALIDATED"]
CHANNEL_CLASS = {"slack": f"{BC}.ops.SlackChannel", "teams": f"{BC}.ops.TeamsChannel",
                 "gchat": f"{BC}.ops.GoogleChatChannel", "generic": f"{BC}.ops.GenericWebhookChannel"}
TYPE_LABEL = {"slack": "Slack", "teams": "Microsoft Teams (Workflows)", "gchat": "Google Chat",
              "generic": "Generic JSON webhook"}
# The six channels section D adds through the form: (name, type, url credential, folder, includeReason, extra)
CHANNELS = [
    ("r31-slack", "slack", "r31-slack-url", PAY, False, {"mentionGroupId": "S0614TZR7"}),
    ("r31-teams", "teams", "r31-teams-url", PAY, True, {"uncheck": ["CANCELLED"]}),
    ("r31-gchat", "gchat", "r31-gchat-url", PAY, True, {"check": ["GRANT_EXPIRING"]}),
    ("r31-generic", "generic", "r31-generic-url", PAY, True, {"signing": "r31-generic-sig"}),
    ("r31-other", "generic", "r31-other-url", OTHER, False, {}),
    ("r31-fail", "generic", "r31-fail-url", FLAKY, False, {}),
]
DEFAULT_EVENTS = ["REQUEST_CREATED", "APPROVERS_CHANGED", "APPROVED", "REJECTED", "EXPIRING", "CANCELLED", "EXPIRED",
                  "INVALIDATED"]
STATE = {"port": None, "jenkins_ip": None, "jurl": None, "cred_backup": None, "settings": None, "flow": {},
         "filed": []}
CONFIG_FILE = "io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration.xml"
DOC_IMAGES = os.environ.get("BC_R31_DOC_IMAGES") == "1"
ACCENT = "#c026d3"  # the documentation images' frame colour (e2e/readme-screenshots/capture.py)


# ---------------------------------------------------------------- the receiver container
def sh(*cmd, timeout=180):
    p = subprocess.run(list(cmd), capture_output=True, text=True, timeout=timeout)
    return p.returncode, (p.stdout + p.stderr).strip()


def receiver_start():
    """The mock receiver: a container of the Jenkins container's own image, on its compose network under the alias
    r31-receiver, its port 8000 published on 127.0.0.1 (a free port) for the driver's control calls."""
    sh("docker", "rm", "-f", RECEIVER)
    _, image = sh("docker", "inspect", "-f", "{{.Config.Image}}", CONTAINER)
    _, nets = sh("docker", "inspect", "-f", "{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}", CONTAINER)
    net = nets.split()[0]
    _, ip = sh("docker", "inspect", "-f", "{{(index .NetworkSettings.Networks \"" + net + "\").IPAddress}}", CONTAINER)
    rc, out = sh("docker", "create", "--name", RECEIVER, "--label", "bc-r31-receiver=1", "--network", net,
                 "--network-alias", ALIAS, "-p", "127.0.0.1::8000", "--memory", "384m", "--entrypoint", "java", image,
                 "-Xmx128m", "/tmp/Receiver.java")
    assert rc == 0, out
    rc, out = sh("docker", "cp", str(HERE / "Receiver.java"), f"{RECEIVER}:/tmp/Receiver.java")
    assert rc == 0, out
    rc, out = sh("docker", "start", RECEIVER)
    assert rc == 0, out
    _, port = sh("docker", "port", RECEIVER, "8000")
    STATE["port"] = int(port.splitlines()[0].rsplit(":", 1)[1])
    STATE["jenkins_ip"] = ip
    ok = poll(lambda: _ctl_ok(), timeout=60, interval=1, what="receiver health")
    return dict(image=image, network=net, jenkins_ip=ip, port=STATE["port"], healthy=bool(ok))


def _ctl_ok():
    try:
        return requests.get(f"http://127.0.0.1:{STATE['port']}/_ctl/health", timeout=3).text == "ok"
    except Exception:
        return False


def ctl(path, method="GET"):
    r = requests.request(method, f"http://127.0.0.1:{STATE['port']}{path}", timeout=10)
    r.raise_for_status()
    return r


def rule(prefix, code, hold=0):
    """The receiver answers `code` on paths under `prefix` (0 removes the rule); with `hold` (ms) it records the delivery
    and holds the answer that long or until release(): a receiver that accepted the request and does not answer."""
    return ctl(f"/_ctl/rule?prefix={prefix}&code={code}&hold={hold}", "POST").text


def release():
    """Every held delivery is answered now (with its rule's code)."""
    return ctl("/_ctl/release", "POST").text


def received(kind=None):
    """The deliveries the receiver recorded (oldest first), optionally of one channel path /hook/<kind>/: dicts with
    kind, path, t, headers (case-insensitive), body (bytes), text, doc (parsed JSON or None), event, title, remote."""
    raw = ctl("/_ctl/log").json()
    out = []
    for r in raw["requests"]:
        parts = r["path"].split("/")
        k = parts[2] if len(parts) > 2 else ""
        if kind is not None and k != kind:
            continue
        body = base64.b64decode(r["body_b64"])
        text = body.decode("utf-8", "replace")
        try:
            doc = json.loads(text)
        except ValueError:
            doc = None
        hdr = CaseInsensitiveDict({h[0]: h[1] for h in r["headers"]})
        strs = list(strings(doc)) if doc is not None else []
        # design 7 (2026-12-22): Slack's header and fallback hold "<symbol> <title>: <job>" and "<title>: Run request
        # <short id>", the Teams band and the Google Chat header "<symbol> <title>"; the generic title is the title
        event = hdr.get("X-Batch-Control-Event") or next(
            (e for e, t in TITLES.items()
             if any(x == t or x.startswith(t + ": ") or x.endswith(" " + t) or f" {t}: " in x for x in strs)), None)
        out.append(dict(kind=k, path=r["path"], t=r["t"], headers=hdr, body=body, text=text, doc=doc, event=event,
                        remote=r["remote"], method=r["method"], seq=r["seq"]))
    return out


def connections():
    return ctl("/_ctl/log").json()["connections"]


def of(rows, event=None, rid=None):
    return [r for r in rows if (event is None or r["event"] == event) and (rid is None or rid in r["text"])]


def strings(o):
    if isinstance(o, str):
        yield o
    elif isinstance(o, dict):
        for v in o.values():
            yield from strings(v)
    elif isinstance(o, list):
        for v in o:
            yield from strings(v)


def objects(o):
    if isinstance(o, dict):
        yield o
        for v in o.values():
            yield from objects(v)
    elif isinstance(o, list):
        for v in o:
            yield from objects(v)


def wait_deliveries(kinds, event, rid, timeout=45):
    """Waits until each channel path in `kinds` has received `event` of request `rid`; returns {kind: [rows]}."""
    def got():
        rows = received()
        found = {k: of([r for r in rows if r["kind"] == k], event, rid) for k in kinds}
        return found if all(found.values()) else None
    found = poll(got, timeout=timeout, interval=1, what=f"{event} of {rid} at {kinds}")
    if not found:
        rows = received()
        found = {k: of([r for r in rows if r["kind"] == k], event, rid) for k in kinds}
    return found


# ---------------------------------------------------------------- the guide's own snippets
def guide_section(heading):
    text = (ROOT / "docs" / "USER-GUIDE.md").read_text(encoding="utf-8")
    start = text.index(heading)
    end = text.find("\n### ", start + len(heading))
    return text[start:end if end > 0 else len(text)]


def guide_verifier():
    """is_authentic(secret, headers, body) exactly as docs/USER-GUIDE.md prints it under "Receiving the generic
    webhook" (the first ```python block of that section)."""
    sec = guide_section("### Receiving the generic webhook")
    code = re.search(r"```python\n(.*?)```", sec, re.S).group(1)
    ns = {}
    exec(compile(code, "USER-GUIDE.md#receiving-the-generic-webhook", "exec"), ns)  # noqa: S102 (our own document)
    return ns["is_authentic"]


def guide_casc_block():
    sec = guide_section("### Configuration as Code")
    return re.search(r"```yaml\n(.*?)```", sec, re.S).group(1)


# ---------------------------------------------------------------- server state (script console: reading, arranging)
def has_channels_feature():
    return gv(CFG + "return cfg.metaClass.respondsTo(cfg, 'getNotificationChannels') ? 'yes' : 'no'") == "yes"


def stored_channels():
    """describe() of every stored channel (type, name, credential ids, folder, events, includeReason, type settings);
    None on a build without the channel feature."""
    if not has_channels_feature():
        return None
    return facts(CFG + "return groovy.json.JsonOutput.toJson(cfg.notificationChannels.collect { it.describe() })")


def channels_xml():
    """The <notificationChannels> element of the stored configuration file, exactly as on disk."""
    raw = gv("def f = new File(jenkins.model.Jenkins.get().rootDir, '" + CONFIG_FILE + "')\n"
             "return java.util.Base64.encoder.encodeToString(f.bytes)")
    text = base64.b64decode(raw).decode("utf-8")
    m = re.search(r"<notificationChannels(?:/>|>.*?</notificationChannels>)", text, re.S)
    return m.group(0) if m else None


def set_channels_empty():
    if has_channels_feature():
        return gv(CFG + "cfg.setNotificationChannels([]); cfg.save(); return cfg.notificationChannels.size()")
    return "no feature"


def system_credentials():
    return facts("""def p = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
return groovy.json.JsonOutput.toJson(p.getCredentials().collect { c -> [id: c.id, scope: c.scope.toString(),
  type: c.class.simpleName, matches: (c.hasProperty('secret') ? c.secret.plainText : null)] })""")


def remove_credentials(prefix):
    return gv("""def p = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
def gone = p.getCredentials().findAll { it.id.startsWith(""" + json.dumps(prefix) + """) }
gone.each { p.getCredentials().remove(it) }; p.save(); return gone*.id.join(',')""")


def credentials_backup():
    return gv("""def p = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
return java.util.Base64.encoder.encodeToString(jenkins.model.Jenkins.XSTREAM2.toXML(p.getDomainCredentialsMap()).getBytes('UTF-8'))""")


def credentials_restore(b64):
    return gv("""def p = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
def m = jenkins.model.Jenkins.XSTREAM2.fromXML(new String(java.util.Base64.decoder.decode('""" + b64 + """'), 'UTF-8'))
p.setDomainCredentialsMap(m); p.save(); return p.getCredentials()*.id.join(',')""")


def settings():
    return L.config("runControlEnabled", "changeControlEnabled", "approvers", "retentionMonths", "pendingTimeoutHours",
                    "emailNotifications")


def jenkins_url():
    return gv("return jenkins.model.JenkinsLocationConfiguration.get().getUrl()")


def cancel_pending():
    out = {}
    for user in ("requester", INJ_USER):
        out.update(L.cancel_pending(user, "r31-"))
    return out


# ---------------------------------------------------------------- browser helpers
def frame_and_write(page, name, regions, area, pad=(24, 24)):
    """A documentation image (local only): the page with its sticky header and form button bar made static (so neither
    lies over the picture), scrolled to the top, one accent frame per region, the full-width clip from `pad[0]` px above
    `area` to `pad[1]` px below it, then 256 colours (Pillow), as e2e/readme-screenshots/capture.py does."""
    style = page.add_style_tag(content="#page-header, header.page-header, #bottom-sticker, .bottom-sticker-inner,"
                               " .jenkins-bottom-app-bar { position: static !important; }")
    page.evaluate("window.scrollTo(0, 0)")
    page.wait_for_timeout(300)
    js = """([boxes, colour]) => { for (const f of boxes) { const d = document.createElement('div');
      d.className = 'r31-doc-frame';
      d.style.cssText = `position:absolute;left:${f.x + scrollX}px;top:${f.y + scrollY}px;width:${f.w}px;height:${f.h}px;`
        + `box-sizing:border-box;border:3px solid ${colour};border-radius:8px;pointer-events:none;z-index:2147483647;`;
      document.body.appendChild(d); } }"""
    boxes = []
    for loc in regions:
        b = loc.bounding_box()
        boxes.append({"x": round(b["x"] - 9), "y": round(b["y"] - 9), "w": round(b["width"] + 18),
                      "h": round(b["height"] + 18)})
    page.evaluate(js, [boxes, ACCENT])
    a = area.bounding_box()
    clip = {"x": 0, "y": max(0, round(a["y"] - pad[0])), "width": 1280, "height": round(a["height"] + pad[0] + pad[1])}
    path = ROOT / "docs" / "images" / f"{name}.png"
    page.screenshot(path=str(path), clip=clip, full_page=True)
    page.evaluate("() => document.querySelectorAll('.r31-doc-frame').forEach(e => e.remove())")
    style.evaluate("e => e.remove()")  # the page goes on as before (Save in its sticky bar)
    page.wait_for_timeout(300)
    try:
        from PIL import Image
        Image.open(path).convert("RGB").quantize(colors=256, method=Image.Quantize.MEDIANCUT,
                                                 dither=Image.Dither.NONE).save(path, optimize=True)
    except ImportError:
        note("doc", "Pillow missing: the image is not quantised", path=str(path))
    note("doc", f"docs/images/{name}.png written", bytes=path.stat().st_size, clip=clip)


def shoot(s, target, name):
    """s.shot() at scroll 0: r6's shot() clips a full-page capture with the viewport-relative bounding box, which
    matches the page only while the page is not scrolled (a block far down the form came out as the page top)."""
    try:
        s.page.wait_for_load_state("load")
        s.page.evaluate("window.scrollTo(0, 0)")
    except Exception as e:  # noqa: evidence only; a navigation in flight must not fail the section
        note("shot", f"{name}: not scrolled to the top", error=repr(e)[:200])
    return s.shot(target, name)


CHUNK_CSS = "div.repeated-chunk:has(input[name='stapler-class'][value^='" + BC + ".ops.'])"


def chunks(page):
    """The channel blocks of the hetero list, in order."""
    return page.locator(CHUNK_CSS)


def live_count(page):
    """The channel blocks not being deleted (core's "fade-out"), counted in one evaluation of the page."""
    return page.evaluate("(sel) => [...document.querySelectorAll(sel)].filter(b => !b.classList.contains('fade-out'))"
                         ".length", CHUNK_CSS)


def tick_box(box, on=True):
    if box.is_checked() != on:
        box.locator("xpath=following-sibling::label").first.click()


def pick_credential(chunk, field, cid, timeout=15000):
    sel = chunk.locator(f"select[name='_.{field}']")
    sel.locator(f"option[value='{cid}']").wait_for(state="attached", timeout=timeout)
    sel.select_option(cid)
    return sel


def validation_text(chunk, field):
    """The text of the field check under `field` of a channel block ('' when none)."""
    sel = chunk.locator(f"select[name='_.{field}']")
    area = sel.locator("xpath=ancestor::div[contains(@class,'setting-main')][1]/following-sibling::*[contains(@class,'validation-error-area')][1]")
    if area.count() == 0:
        area = sel.locator("xpath=ancestor::div[contains(@class,'jenkins-form-item')][1]//div[contains(@class,'validation-error-area')]")
    return area.first.inner_text().strip() if area.count() else ""


def test_result(chunk, page, timeout=30):
    """Presses the block's Send test message and returns the result text shown under it."""
    btn = chunk.get_by_role("button", name="Send test message")
    btn.scroll_into_view_if_needed()
    area = btn.locator("xpath=ancestor::*[contains(@class,'validate-button')][1]/following-sibling::*[1]")
    before = area.first.inner_text() if area.count() else ""
    btn.click()
    t0 = time.time()
    text = ""
    while time.time() - t0 < timeout:
        cand = chunk.locator(".validation-error-area, .ok, .error, .warning")
        texts = [c.inner_text().strip() for c in cand.all() if c.is_visible()]
        hit = [x for x in texts if "test message" in x]
        if hit:
            text = hit[-1]
            break
        page.wait_for_timeout(300)
    return text or before


def menu_open(page):
    """Core's hetero-list menu under Add channel (a second click on the button closes it; since D-88 UX-4 Escape does
    too)."""
    if page.locator(".jenkins-dropdown:visible").count() == 0:
        page.get_by_role("button", name="Add channel").click()
    page.locator(".jenkins-dropdown button.jenkins-dropdown__item").first.wait_for(state="visible")


def menu_closed(page):
    if page.locator(".jenkins-dropdown:visible").count():
        page.mouse.click(8, 400)  # a click outside closes core's menu (works with and without UX-4)
    poll(lambda: page.locator(".jenkins-dropdown:visible").count() == 0, timeout=5, interval=0.2, what="menu closed")


def choose_type(page, kind):
    """Add channel, then the type in the menu; returns the new channel block."""
    before = chunks(page).count()
    for attempt in range(4):
        menu_closed(page)
        page.get_by_role("button", name="Add channel").scroll_into_view_if_needed()
        page.wait_for_timeout(300)  # the page settles after the scroll; core's menu closes when the page moves under it
        menu_open(page)
        try:
            page.locator(".jenkins-dropdown button.jenkins-dropdown__item",
                         has_text=TYPE_LABEL[kind]).first.click(timeout=4000)
            break
        except Exception:  # noqa: the menu was re-rendered or closed under the click; open it again
            note("D", f"menu click retried ({kind})", attempt=attempt)
    poll(lambda: chunks(page).count() == before + 1, timeout=10, interval=0.2, what="new channel block")
    return chunks(page).nth(before)


FOCUS_JS = "b => document.activeElement === b"


def menu_escape(page, sec, shot_name):
    """T-E2E-90 (UX-4): the Add channel menu opened by a click, Escape pressed; then opened again with the focus moved
    into the menu (its filter field when it has one, else its first item), Escape pressed. Returns what happened."""
    btn = page.get_by_role("button", name="Add channel")
    out = {}
    for case in ("button", "inside"):
        menu_closed(page)
        btn.scroll_into_view_if_needed()
        page.wait_for_timeout(300)
        menu_open(page)
        inside = page.locator(".jenkins-dropdown:visible .jenkins-dropdown__filter-input")
        if case == "inside":
            if inside.count():
                inside.first.focus()
                page.keyboard.type("Sl")
                out["inside_target"] = "filter"
            else:
                page.locator(".jenkins-dropdown:visible button.jenkins-dropdown__item").first.focus()
                out["inside_target"] = "first item"
        else:
            out["expanded_before"] = btn.get_attribute("data-expanded")
            if shot_name:
                page.screenshot(path=str(R6.SHOTS / f"{shot_name}-open.png"))
        page.keyboard.press("Escape")
        closed = poll(lambda: page.locator(".jenkins-dropdown:visible").count() == 0, timeout=3, interval=0.1,
                      what=f"menu closed by Escape ({case})")
        out[case] = {"closed": bool(closed), "focus_on_button": btn.evaluate(FOCUS_JS),
                     "expanded": btn.get_attribute("data-expanded")}
        if case == "button" and shot_name:
            page.screenshot(path=str(R6.SHOTS / f"{shot_name}-escaped.png"))
    menu_closed(page)
    return out


def options_of(blk, field="credentialsId"):
    """(value, label, selected) of every option of a channel block's credential list, in order."""
    return blk.locator(f"select[name='_.{field}'] option").evaluate_all(
        "os => os.map(o => [o.value, o.textContent.trim(), o.selected])")


# UX-3 (b), evaluated in the page in one go: the blocks and their marks are read in the same task, so a block that
# core removes at the end of its fade-out cannot vanish between counting the blocks and reading one of them (e2e-23:
# on CI the deleted block left the page while a per-block read was under way, and the read waited for it for 20 s).
# {position: [texts]} counts a mark only where it is in the block's Name field (the form item holding _.name);
# "stray" is every mark outside the live blocks' (a block being deleted keeps its own until it leaves the page).
MARKS_FN = """(sel) => {
  const all = document.querySelectorAll('.batch-control-duplicate-name').length;
  const live = [...document.querySelectorAll(sel)].filter(b => !b.classList.contains('fade-out'));
  const at = {};
  let inside = 0;
  live.forEach((b, i) => {
    const marks = [...b.querySelectorAll('.batch-control-duplicate-name')];
    inside += marks.length;
    const texts = marks.filter(m => {
      const item = m.closest('.jenkins-form-item');
      return item !== null && b.contains(item) && item.querySelector("input[name='_.name']") !== null;
    }).map(m => m.innerText.trim());
    if (texts.length) at[i + 1] = texts;
  });
  return {at: at, stray: all - inside};
}"""


def marks_at(page):
    """UX-3 (b): {1-based position of a channel block (not one being deleted): [mark texts under its Name field]}, only
    blocks with a mark; and the marks found anywhere else in the list (expected none)."""
    r = page.evaluate(MARKS_FN, CHUNK_CSS)
    return {int(k): v for k, v in r["at"].items()}, r["stray"]


def delete_watched(page, index):
    """T-E2E-89: deletes the index-th (0-based) live channel block with a real click and records, in the page, the
    marks of the other blocks while the deleted one is still on the page: once in the same task as the click (a
    document listener added now runs after core's listener on the button, which starts the fade-out, and after the
    adjunct's, which re-marks), then at every animation frame until core removes the block. Waits for the removal.
    Returns {"armed", "click": {...}, "last_on_page": {...}, "frames", "removed"}; each snapshot has "at" (as
    marks_at), "fading" (the block has "fade-out") and "connected"."""
    armed = page.evaluate("""([sel, index]) => {
      const marks = """ + MARKS_FN + """;
      const live = [...document.querySelectorAll(sel)].filter(b => !b.classList.contains('fade-out'));
      const block = live[index];
      const button = block ? block.querySelector('button.repeatable-delete') : null;
      const rec = {armed: button !== null, click: null, last_on_page: null, frames: 0, removed: false};
      window.__r31Delete = rec;
      if (button === null) return false;
      const take = () => ({at: marks(sel).at, fading: block.classList.contains('fade-out'),
                           connected: block.isConnected});
      const frame = () => {
        if (block.isConnected) {
          rec.frames += 1;
          rec.last_on_page = take();
          requestAnimationFrame(frame);
        } else {
          rec.removed = true;
        }
      };
      const onClick = (e) => {
        if (!(e.target instanceof Node) || !button.contains(e.target)) return;
        document.removeEventListener('click', onClick);
        rec.click = take();
        rec.last_on_page = rec.click;
        requestAnimationFrame(frame);
      };
      document.addEventListener('click', onClick);
      button.setAttribute('data-r31-delete', 'armed');
      return true;
    }""", [CHUNK_CSS, index])
    if armed:
        page.locator("button[data-r31-delete=armed]").click()
        poll(lambda: page.evaluate("() => window.__r31Delete.removed"), timeout=10, interval=0.2,
             what="the deleted block left the page")
    rec = page.evaluate("() => window.__r31Delete")
    for key in ("click", "last_on_page"):
        if rec.get(key):
            rec[key]["at"] = {int(k): v for k, v in rec[key]["at"].items()}
    return rec


def csp_violations(session):
    return [c for c in session.console if "Content Security Policy" in c or "Refused to" in c]


def add_from_form(page, blk, cid, secret, calls):
    """T-E2E-92 (UX-8, UX-7): the credentials plugin's Add button beside the block's Webhook URL credential list, the
    store chosen in its menu, a Secret text added in the dialog with its default scope, then chosen in the list.
    Returns what each step showed."""
    out = {"add_button": blk.locator("button.credentials-add-menu").count()}
    if not out["add_button"]:
        return out
    add = blk.locator("button.credentials-add-menu").first
    add.scroll_into_view_if_needed()
    add.click()
    item = page.locator("[data-type=credentials-add-store-item]").first
    item.wait_for(state="visible", timeout=10000)
    menu = page.locator("[data-tippy-root]:visible").last
    out["menu"] = re.sub(r"\s+", " ", menu.inner_text()).strip() if menu.count() else ""
    page.screenshot(path=str(R6.SHOTS / "R31-D-06-credential-add-menu.png"))
    item.click()
    dlg = page.locator("dialog[open]").last
    dlg.wait_for(timeout=15000)
    dlg.locator("label, .jenkins-choice-list__item").filter(has_text="Secret text").first.click()
    dlg.get_by_role("button", name="Next").click()
    scope = dlg.locator("select[name='_.scope']")
    scope.wait_for(timeout=15000)
    # the scope list is filled by a call after the form appears: its value once filled is the dialog's default
    out["scope_default"] = poll(lambda: scope.input_value(), timeout=10, interval=0.2, what="the scope list filled")
    out["scope_options"] = scope.locator("option").all_inner_texts()
    dlg.locator("[name='_.secret']").first.fill(secret)
    dlg.locator("input[name='_.id']").fill(cid)
    dlg.locator("input[name='_.description']").fill("e2e-31 " + cid)
    page.screenshot(path=str(R6.SHOTS / "R31-D-07-credential-dialog.png"))
    dlg.get_by_role("button", name="Create").click()
    out["dialog_closed"] = bool(poll(lambda: page.locator("dialog[open]").count() == 0, timeout=15, interval=0.2,
                                     what="credential dialog closed"))
    sel = blk.locator("select[name='_.credentialsId']")
    out["offered"] = bool(poll(lambda: sel.locator(f"option[value='{cid}']").count() > 0, timeout=15, interval=0.2,
                               what="new credential offered"))
    out["label"] = next((o[1] for o in options_of(blk) if o[0] == cid), None)
    out["selected_after_create"] = sel.input_value()
    n = len(calls)
    sel.select_option(cid)
    t0 = time.time()
    warn = poll(lambda: "System" in validation_text(blk, "credentialsId") and validation_text(blk, "credentialsId"),
                timeout=10, interval=0.2, what="the UX-7 warning for the new credential")
    out["warning"] = warn or validation_text(blk, "credentialsId")
    out["warning_seconds"] = round(time.time() - t0, 1)
    out["check_after_select"] = [m for m, u in calls[n:] if "checkCredentialsId" in u]
    shoot_target = sel.locator("xpath=ancestor::div[contains(@class,'jenkins-form-item')][1]")
    shoot_target.screenshot(path=str(R6.SHOTS / "R31-D-08-new-credential-warning.png"))
    return out


def add_channel(page, name, kind, cred, folder, include_reason, extra):
    blk = choose_type(page, kind)
    blk.locator(f"input[name='stapler-class'][value='{CHANNEL_CLASS[kind]}']").wait_for(state="attached")
    blk.locator("input[name='_.name']").fill(name)
    pick_credential(blk, "credentialsId", cred)
    if extra.get("mentionGroupId"):
        blk.locator("input[name='_.mentionGroupId']").fill(extra["mentionGroupId"])
    if extra.get("signing"):
        pick_credential(blk, "signingCredentialsId", extra["signing"])
    blk.locator("input[name='_.folder']").fill(folder)
    for e in extra.get("uncheck", []):
        tick_box(blk.locator(f"input[name=events][json={e}]"), False)
    for e in extra.get("check", []):
        tick_box(blk.locator(f"input[name=events][json={e}]"), True)
    tick_box(blk.locator("input[name='_.includeReason']"), include_reason)
    return blk


def save_config(page):
    with page.expect_navigation(timeout=30000):
        page.locator("form[name=config] button[name=Submit]").first.click()
    page.wait_for_load_state("load")


def block_state(blk):
    """What a channel block shows: name, credential, group id, signing credential, folder, events, includeReason."""
    def val(sel):
        loc = blk.locator(sel)
        return loc.first.input_value() if loc.count() else None
    return {"class": blk.locator("input[name='stapler-class']").first.get_attribute("value").rsplit(".", 1)[1],
            "name": val("input[name='_.name']"), "credentialsId": val("select[name='_.credentialsId']"),
            "mentionGroupId": val("input[name='_.mentionGroupId']"),
            "signingCredentialsId": val("select[name='_.signingCredentialsId']"), "folder": val("input[name='_.folder']"),
            "events": [b.get_attribute("json") for b in blk.locator("input[name=events][type=checkbox]").all() if b.is_checked()],
            "includeReason": blk.locator("input[name='_.includeReason']").first.is_checked()}


def file_request(user, job, reason, approvers, shot=None):
    """The requester's real Request Run page: reason, the approvers ticked, Submit; returns the new request's id."""
    s = Session(user)
    s.go(J(job) + "/batch-control/")
    form = s.page.locator("form[name=batch-control-request]")
    form.locator("textarea[name=reason]").fill(reason)
    for box in form.locator("input[name=approvers]").all():
        tick_box(box, box.get_attribute("value") in approvers)
    if shot:
        shoot(s, form, shot)
    with s.page.expect_navigation(timeout=30000):
        form.locator("button[name=Submit]").click()
    s.page.wait_for_load_state("load")
    m = re.search(r"/batch-control/requests/([^/]+)/", s.page.url)
    s.done()
    rid = m.group(1) if m else None
    if rid:
        STATE["filed"].append((user, rid))
    return rid


def browser_cancel(user, rid, shot=None):
    s = Session(user)
    s.go(f"/batch-control/requests/{rid}/")
    s.page.locator("a", has_text="Cancel Request").first.click()
    dlg = s.page.locator("dialog[open]").first
    dlg.wait_for(timeout=10000)
    with s.page.expect_navigation(timeout=20000):
        dlg.locator("button[data-id=ok]").click()
    s.page.wait_for_load_state("load")
    if shot:
        shoot(s, "#main-panel", shot)
    t = s.text()
    s.done()
    return t


# ---------------------------------------------------------------- A arrangement
def sec_A():
    info = receiver_start()
    check("A", "[1] mock receiver container on the Jenkins container's compose network, healthy", info["healthy"], **info)
    jenkins_reach = subprocess.run(["docker", "exec", CONTAINER, "curl", "-s", "-o", "/dev/null", "-w", "%{http_code}",
                                    f"http://{ALIAS}:8000/_ctl/health"], capture_output=True, text=True, timeout=60).stdout
    ctl("/_ctl/reset", "POST")
    check("A", "[1] Jenkins reaches the receiver by its network alias (curl in the Jenkins container: 200); log reset",
          jenkins_reach == "200", status=jenkins_reach)
    for f in (PAY, OTHER, FLAKY):
        L.ensure_folder(f)
    for job in (JOB, FLAKY_JOB):
        if not L.exists(job):
            L.create(job, L.fs_xml(description="e2e-31", shell="echo e2e-31 run"))
        L.L24.set_property(job, approval=True, timer=False, upstream=False)
    perms = L.ensure_account(INJ_USER, ["Request"])
    gv(f"hudson.model.User.getById({json.dumps(INJ_USER)}, true).setFullName({json.dumps(INJ_NAME)}); return 'ok'")
    full = gv(f"return hudson.model.User.getById({json.dumps(INJ_USER)}, false).getFullName()")
    STATE["jurl"] = jenkins_url()
    STATE["settings"] = settings()
    removed = remove_credentials("r31-")
    STATE["cred_backup"] = credentials_backup()
    sw = STATE["settings"]
    ok = (all(L.exists(x) for x in (PAY, OTHER, FLAKY, JOB, FLAKY_JOB)) and full == INJ_NAME and sw["runControlEnabled"]
          and {"approver-1", "approver-2"} <= set(sw["approvers"]) and bool(STATE["jurl"]))
    check("A", "arrangement: folders r31-pay, r31-other, r31-flaky; approval-required jobs; r31-inj (Request, no Build) "
          "with the injection full name; run control on, approver-1 and -2 listed; Jenkins URL set",
          ok, perms=perms, full_name_ok=full == INJ_NAME, settings=sw, jenkins_url=STATE["jurl"], old_r31_creds=removed)
    emptied = set_channels_empty()
    note("A", "channel list emptied before the pass (a rerun on the same stack)", result=emptied)


# ---------------------------------------------------------------- B credentials through the UI
def add_secret_text(page, cid, secret, scope):
    page.get_by_role("button", name="Add Credentials").first.click()
    d = page.locator("dialog[open]")
    d.locator("input[name=kind][value$='StringCredentialsImpl']").locator("xpath=..").click()
    d.get_by_role("button", name="Next").click()
    d.locator("select[name='_.scope']").wait_for()
    d.locator("select[name='_.scope']").select_option(scope)
    d.locator("input[name='_.secret']").fill(secret)
    d.locator("input[name='_.id']").fill(cid)
    d.locator("input[name='_.description']").fill("e2e-31 " + cid)
    with page.expect_navigation(timeout=30000):
        d.get_by_role("button", name="Create").click()
    page.wait_for_load_state("load")
    # the store's page again, settled (a page.evaluate right after the navigation once hit a second one, on main)
    page.wait_for_url(re.compile(r".*/domain/_/?$"), timeout=30000)
    page.get_by_role("button", name="Add Credentials").first.wait_for(state="visible", timeout=30000)
    poll(lambda: cid in page.locator("#main-panel").inner_text(), timeout=15, interval=0.3, what=f"{cid} listed")


def sec_B():
    s = Session("admin")
    s.go("/manage/credentials/store/system/domain/_/")
    for i, (cid, secret, scope) in enumerate(CREDS):
        add_secret_text(s.page, cid, secret, scope)
        if i == 0:
            shoot(s, "#main-panel", "R31-B-01-first-credential")
    listed = s.text()
    shoot(s, "#main-panel", "R31-B-02-credentials")
    html = s.page.content()
    s.done()
    stored = {c["id"]: c for c in system_credentials()}
    want = {cid: (secret, scope) for cid, secret, scope in CREDS}
    ok = all(cid in stored and stored[cid]["type"] == "StringCredentialsImpl" and stored[cid]["scope"] == scope
             and stored[cid]["matches"] == secret for cid, (secret, scope) in want.items())
    check("B", "[1] eight Secret text credentials created through Manage Jenkins > Credentials > System > Global > Add "
          "Credentials: seven with scope System, r31-global-url with scope Global; stored with those values",
          ok, stored={k: v["scope"] for k, v in stored.items() if k.startswith("r31-")})
    check("B", "[1] the store's page lists every id and shows no secret", all(c in listed for c in want)
          and MARK not in html and SIG_SECRET not in html)


# ---------------------------------------------------------------- C no channel: no connection (green on main too)
def sec_C():
    pre = stored_channels()
    check("C", "[6] premise: no channel configured (on a build without the feature there is no channel list at all)",
          pre in (None, []), stored=pre, feature=pre is not None)
    ctl("/_ctl/reset", "POST")
    rid = file_request("requester", JOB, f"R31-C no channel {TOK}", ("approver-1",))
    mail = poll(lambda: L.mails_for("approver-1@e2e.local", rid or "-"), timeout=60, interval=2, what="REQUEST_CREATED mail")
    t_mail = time.time()
    time.sleep(8)  # negative window: a channel delivery would start within milliseconds of the mail's dispatch
    st = L.decide("requester", "requests", rid, "cancel", "e2e-31 C") if rid else None
    time.sleep(5)  # negative window after the CANCELLED event
    reqs = received()
    conns = [c for c in connections() if c["remote"] == STATE["jenkins_ip"]]
    check("C", "[6] (green on main and on the branch) with credentials holding the receiver's URL but no channel: the "
          "request was created and mailed to approver-1, then cancelled, and the receiver saw no connection from the "
          "Jenkins container and no request", bool(rid) and bool(mail) and st in (200, 302) and not reqs and not conns,
          rid=rid, mail=bool(mail), cancel=st, requests=len(reqs), jenkins_connections=len(conns),
          seconds_watched=round(time.time() - t_mail))


# ---------------------------------------------------------------- D administrator: the channel list
def sec_D():
    rule("/hook/teams/", 202)
    s = Session("admin")
    p = s.page
    calls = []  # the credential fill and check calls the page makes (method, url)
    p.on("request", lambda q: calls.append((q.method, q.url))
         if re.search(r"/(fill(Signing)?CredentialsIdItems|check(Signing)?CredentialsId)\b", q.url) else None)
    s.go("/manage/batch-control-configuration/")
    entry_label = p.locator(".jenkins-form-label", has_text="Chat and webhook notifications")
    check("D", "[1] the Batch Control page has the entry 'Chat and webhook notifications' with an 'Add channel' button "
          "for the administrator", entry_label.count() > 0 and p.get_by_role("button", name="Add channel").count() == 1,
          entry=entry_label.count())
    if p.get_by_role("button", name="Add channel").count() == 0:
        s.done()
        raise RuntimeError("no Add channel button: the channel feature is not on this page")
    menu_open(p)
    offered = [x.strip() for x in p.locator(".jenkins-dropdown button").all_inner_texts()]
    menu_closed(p)
    check("D", "[1] Add channel offers exactly the four types", sorted(offered) == sorted(TYPE_LABEL.values()), offered=offered)
    esc = menu_escape(p, "D", "R31-D-00-add-menu")
    check("D", "[UX-4] (T-E2E-90) Escape closes the open Add channel menu and leaves the focus on its button: opened by a "
          "click, and again with the focus inside the menu",
          esc["button"]["closed"] and esc["button"]["focus_on_button"] and esc["inside"]["closed"]
          and esc["inside"]["focus_on_button"], **esc)
    # the Global-scope warning, on the first block before its real credential is chosen
    blk = choose_type(p, "slack")
    pick_credential(blk, "credentialsId", "r31-slack-url")
    opts = options_of(blk)
    want = [(cid, f"{cid} (e2e-31 {cid})") for cid, _, _ in CREDS]
    got = [(v, t) for v, t, _ in opts if v.startswith("r31-")]
    check("D", "[UX-6] the credential list names each credential '<id> (<description>)' with the id as the value: "
          "'r31-slack-url (e2e-31 r31-slack-url)' and so on for the eight", sorted(got) == sorted(want),
          options=[t for _, t, _ in opts])
    pick_credential(blk, "credentialsId", "r31-global-url")
    warn = poll(lambda: "scope Global" in validation_text(blk, "credentialsId") and validation_text(blk, "credentialsId"),
                timeout=15, interval=0.5, what="Global warning")
    shoot(s, blk, "R31-D-01-global-warning")
    pick_credential(blk, "credentialsId", "r31-slack-url")
    gone = poll(lambda: "scope Global" not in validation_text(blk, "credentialsId"), timeout=15, interval=0.5,
                what="warning gone")
    check("D", "[1] choosing the Global credential warns under the field; the System one clears it",
          bool(warn) and "System" in (warn or "") and bool(gone), warning=warn)
    # T-E2E-92: a credential added from the channel form, with the dialog's default scope
    dlg = add_from_form(p, blk, "r31-dialog-url", URLS["dialog"], calls)
    stored = {c["id"]: c for c in system_credentials()}
    check("D", "[UX-8] (T-E2E-92) the Webhook URL credential has the credentials plugin's Add button; its menu offers "
          "the system store (heading 'System', item 'Global', as the USER-GUIDE says); the dialog adds a Secret text "
          "with its default scope Global, and the list offers it as 'r31-dialog-url (e2e-31 r31-dialog-url)'",
          dlg.get("add_button") == 1 and "System" in dlg.get("menu", "") and "Global" in dlg.get("menu", "")
          and dlg.get("scope_default") == "GLOBAL" and dlg.get("dialog_closed") and dlg.get("offered")
          and dlg.get("label") == "r31-dialog-url (e2e-31 r31-dialog-url)"
          and stored.get("r31-dialog-url", {}).get("scope") == "GLOBAL",
          **{k: v for k, v in dlg.items() if k not in ("warning", "check_after_select")})
    check("D", "[doc] as the USER-GUIDE says, after Create the list offers the new credential but does not select it",
          dlg.get("offered") and dlg.get("selected_after_create") not in (None, "r31-dialog-url"),
          selected=dlg.get("selected_after_create"))
    check("D", "[UX-7] (T-E2E-92) choosing the new credential shows the 'System' scope warning at once (one POST check "
          "call, within 10 s)", "System" in (dlg.get("warning") or "") and dlg.get("check_after_select") == ["POST"]
          and dlg.get("warning_seconds", 99) < 10, warning=dlg.get("warning"), checks=dlg.get("check_after_select"),
          seconds=dlg.get("warning_seconds"))
    pick_credential(blk, "credentialsId", "r31-slack-url")
    blk.locator("button.repeatable-delete").first.click()
    poll(lambda: chunks(p).count() == 0, timeout=10, interval=0.3, what="block removed")
    blocks = {}
    for name, kind, cred, folder, reason, extra in CHANNELS:
        blocks[name] = add_channel(p, name, kind, cred, folder, reason, extra)
    adds = {name: blk.locator("button.credentials-add-menu").count() for name, blk in blocks.items()}
    check("D", "[UX-8] every block's Webhook URL credential has the Add button, and the generic one's Signing secret "
          "credential has its own (USER-GUIDE: 'its field has the same Add button')",
          all(n == (2 if CHANNELS[i][1] == "generic" else 1) for i, n in enumerate(adds.values())), add_buttons=adds)
    labels = {name: [b.locator("xpath=following-sibling::label").first.inner_text().strip()
                     for b in blk.locator("input[name=events][type=checkbox]").all()] for name, blk in blocks.items()}
    texts = {name: blk.inner_text() for name, blk in blocks.items()}
    check("D", "[UX-1] every channel block's event check boxes carry the channel titles in order ('New request awaiting "
          "a decision', 'Request routed to new approvers', ...); no block says 'your decision' or 'routed to you'",
          all(v == [TITLES[e] for e in FORM_EVENTS] for v in labels.values())
          and not any(w in t for t in texts.values() for w in SECOND_PERSON), slack=labels.get("r31-slack"))
    # one test message per type
    results = {}
    for name in ("r31-slack", "r31-teams", "r31-gchat", "r31-generic"):
        results[name] = test_result(blocks[name], p)
    shoot(s, blocks["r31-slack"], "R31-D-02-slack-tested")
    shoot(s, blocks["r31-teams"], "R31-D-03-teams-tested")
    if DOC_IMAGES:  # the entry's label, the Slack block with its test result framed
        blk = blocks["r31-slack"]
        btn = blk.get_by_role("button", name="Send test message")
        res = blk.get_by_text("test message was delivered")
        frame_and_write(p, "chat-channel", [blk.locator("select[name='_.credentialsId']"),
                                            res if res.count() else btn], blk, pad=(56, 16))
    page_html = p.content()
    for name, kind in (("r31-slack", "slack"), ("r31-teams", "teams"), ("r31-gchat", "gchat"), ("r31-generic", "generic")):
        want = "HTTP 202: the test message was accepted by Teams" if kind == "teams" else "HTTP 200: the test message was delivered."
        check("D", f"[1] Send test message on {name} ({kind}) shows '{want}' and nothing of the answer or the URL",
              want in results[name] and RESPONSE_MARK not in results[name] and MARK not in results[name]
              and ALIAS not in results[name], result=results[name])
    tests = [r for r in received() if r["event"] == "TEST"]
    by_kind = {k: [r for r in tests if r["kind"] == k] for k in ("slack", "teams", "gchat", "generic")}
    verify = guide_verifier()
    g = by_kind["generic"][0] if by_kind["generic"] else None
    check("D", "[1] the receiver got one test sample per type, with the fixed sample data; the generic one is event TEST "
          "and signed (the guide's snippet verifies it)",
          all(len(v) == 1 for v in by_kind.values())
          # the chat cards name no job on the test message (design 7), only the sample people and "Run request TEST"
          and all(("sample-requester" in v[0]["text"] and "Run request TEST" in v[0]["text"]) if k != "generic"
                  else "example/sample-job" in v[0]["text"] for k, v in by_kind.items())
          and g is not None and g["headers"].get("X-Batch-Control-Event") == "TEST"
          and verify(SIG_SECRET, g["headers"], g["body"]),
          counts={k: len(v) for k, v in by_kind.items()})
    check("D", "[1] the configuration page source never holds a webhook URL or the response", MARK not in page_html
          and RESPONSE_MARK not in page_html and SIG_SECRET not in page_html)
    no_second_person("D", "of the four test messages")
    save_config(p)
    after = p.url
    fills = sorted({(m, re.sub(r".*/descriptorByName/[^/]*\.ops\.([A-Za-z]+)/([A-Za-z]+).*", r"\1/\2", u))
                    for m, u in calls})
    want_calls = {("POST", f"{c.rsplit('.', 1)[1]}/{m}") for c in CHANNEL_CLASS.values()
                  for m in ("fillCredentialsIdItems", "checkCredentialsId")}
    want_calls |= {("POST", "GenericWebhookChannel/fillSigningCredentialsIdItems"),
                   ("POST", "GenericWebhookChannel/checkSigningCredentialsId")}
    check("D", "[UX-8] (T-E2E-92) every credential fill and check call the page made is a POST, and each type calls "
          "its own /descriptorByName/<type>/fillCredentialsIdItems and checkCredentialsId (R6: the URLs are kept), the "
          "generic one its signing variants too", bool(calls) and all(m == "POST" for m, _ in calls)
          and want_calls <= set(fills), calls=len(calls), kinds=fills)
    check("D", "[UX-3] no CSP violation in the console of the administrator's page", not csp_violations(s),
          console=csp_violations(s)[:3])
    s.done()
    stored = stored_channels() or []
    names = [re.search(r"name=([^,]+)", d).group(1) for d in stored]
    check("D", "[1] Save stores the six channels in the order of the page", names == [c[0] for c in CHANNELS],
          names=names, landed=after)
    note("D", "stored channels", stored=stored)
    with_events = events_elements()
    check("D", "[UX-9] the form's save stores no <events> element for the four channels left at the default "
          "subscription, and one for r31-teams (without CANCELLED) and r31-gchat (with GRANT_EXPIRING)",
          with_events == {"r31-teams", "r31-gchat"}, with_events=sorted(with_events or []))
    # duplicate name: marked while typing, refused on save, marked again on the re-shown page
    s = Session("admin")
    p = s.page
    s.go("/manage/batch-control-configuration/")
    before_xml = channels_xml()
    load0, stray0 = marks_at(p)
    blk7 = add_channel(p, "r31-slack", "generic", "r31-other-url", OTHER, False, {})
    p.wait_for_timeout(300)
    typed, stray1 = marks_at(p)
    shoot(s, "#main-panel", "R31-D-09-duplicate-marked")
    name7 = blk7.locator("input[name='_.name']")
    name7.fill("r31-slack-b")
    p.wait_for_timeout(300)
    differ, _ = marks_at(p)
    name7.fill("R31-SLACK")
    p.wait_for_timeout(300)
    case, _ = marks_at(p)
    name7.fill("  r31-slack ")
    p.wait_for_timeout(300)
    padded, _ = marks_at(p)
    name7.fill("r31-slack")
    p.wait_for_timeout(300)
    again, _ = marks_at(p)
    mark = "Another channel in this list has the same name."
    both = {1: [mark], 7: [mark]}
    check("D", "[UX-3 (b)] (T-E2E-89) no mark while the six names differ; typing a seventh channel's name 'r31-slack' "
          "marks blocks 1 and 7 under their Name fields with 'Another channel in this list has the same name.'; another "
          "name clears both marks; as the USER-GUIDE says, 'R31-SLACK' is not marked and '  r31-slack ' (spaces) is; "
          "the same name again marks both", not load0 and typed == both and not differ and not case and padded == both
          and again == both and not stray0 and not stray1,
          on_load=load0, typed=typed, other_name=differ, other_case=case, padded=padded, again=again)
    with p.expect_navigation(timeout=30000) as nav:
        p.locator("form[name=config] button[name=Submit]").first.click()
    p.wait_for_load_state("load")
    status = nav.value.status if nav.value else None
    body = p.locator("body").inner_text()
    shown, _ = marks_at(p)
    shoot(s, "#main-panel" if p.locator("#main-panel").count() else "body", "R31-D-04-duplicate-refused")
    msg = ("Chat and webhook notifications: channels 1 and 7 are both named 'r31-slack'. Each channel needs a name of "
           "its own.")
    check("D", "[1][UX-3 (a)] a seventh channel named r31-slack is refused (HTTP 400) with the message naming both "
          "positions; the stored list is unchanged",
          msg in body and status == 400 and channels_xml() == before_xml, http=status,
          shown=re.sub(r"\s+", " ", body)[:400])
    check("D", "[UX-3 (b)] (T-E2E-89) the re-shown refused page marks blocks 1 and 7 on load", shown == {1: [mark], 7: [mark]},
          marks=shown)
    live = live_count(p)
    watched = delete_watched(p, 6) if live == 7 else {}
    poll(lambda: chunks(p).count() == 6, timeout=10, interval=0.3, what="the seventh block removed")
    settled, _ = marks_at(p)
    on_page = watched.get("last_on_page") or {}
    check("D", "[UX-3 (b)] (T-E2E-89) deleting the seventh block on the re-shown page clears the first block's mark at "
          "once (read in the page while the deleted block is still on it) and after it (premise: both "
          "blocks were marked before the delete)",
          shown == {1: [mark], 7: [mark]} and live == 7 and bool(watched.get("armed")) and on_page.get("connected")
          is True and on_page.get("at") == {} and not settled,
          blocks=live, before=shown, at_click=watched.get("click"), last_on_page=on_page,
          frames=watched.get("frames"), removed=watched.get("removed"), settled=settled)
    check("D", "[UX-3] no CSP violation in the console of the refused page", not csp_violations(s),
          console=csp_violations(s)[:3])
    s.done()
    # reload: every field kept
    s = Session("admin")
    p = s.page
    s.go("/manage/batch-control-configuration/")
    states = [block_state(b) for b in chunks(p).all()]
    shoot(s, "#main-panel", "R31-D-05-reloaded")
    s.done()
    want_states = []
    for name, kind, cred, folder, reason, extra in CHANNELS:
        ev = [e for e in FORM_EVENTS
              if (e in DEFAULT_EVENTS or e in extra.get("check", [])) and e not in extra.get("uncheck", [])]
        want_states.append({"class": CHANNEL_CLASS[kind].rsplit(".", 1)[1], "name": name, "credentialsId": cred,
                            "mentionGroupId": extra.get("mentionGroupId", "") if kind == "slack" else None,
                            "signingCredentialsId": extra.get("signing", "") if kind == "generic" else None,
                            "folder": folder, "events": ev, "includeReason": reason})
    diff = [(w["name"], {k: (w[k], g.get(k)) for k in w if w[k] != g.get(k)}) for w, g in zip(want_states, states)
            if w != g]
    check("D", "[1] after a reload every block shows what was entered: name, credential, Slack group id, signing "
          "credential, folder, events, include reason", len(states) == len(CHANNELS) and not diff,
          blocks=len(states), differences=diff)
    # the other page that renders the list: Manage Jenkins > System, saved unchanged by the administrator
    xml0 = channels_xml()
    s = Session("admin")
    p = s.page
    s.go("/manage/configure")
    sys_names = [b.locator("input[name='_.name']").first.input_value() for b in chunks(p).all()]
    save_config(p)
    s.done()
    check("D", "[1] Manage Jenkins > System shows the same six channels to the administrator, and its unchanged save "
          "keeps <notificationChannels> byte for byte", sys_names == [c[0] for c in CHANNELS] and channels_xml() == xml0,
          names=sys_names)
    ctl("/_ctl/reset", "POST")
    rule("/hook/teams/", 202)


def events_elements():
    """UX-9: the names of the stored channels that have an <events> element in the configuration file on disk."""
    import xml.etree.ElementTree as ET
    xml = channels_xml()
    if not xml:
        return None
    root = ET.fromstring(xml)
    return {c.findtext("name") for c in root if c.find("events") is not None}


# ---------------------------------------------------------------- E manager: read-only
def sec_E():
    xml0 = channels_xml()
    stored0 = stored_channels()
    # premise of the two "kept byte for byte" checks: the six channels of D are on disk (without it, as on main, where
    # there is no <notificationChannels> at all, "unchanged" would hold vacuously)
    six = bool(xml0) and all(f"<name>{c[0]}</name>" in xml0 for c in CHANNELS)
    s = Session("manager")
    p = s.page
    s.go("/manage/batch-control-configuration/")
    table = p.locator("table[data-batch-control-channels=read-only]")
    rows = [[c.strip() for c in r.locator("td").all_inner_texts()] for r in table.locator("tbody tr").all()]
    entry = p.locator(".jenkins-form-item:has(table[data-batch-control-channels])")
    inputs = entry.locator("input:not([type=hidden]), select, textarea, button").count() if entry.count() else -1
    hint = "Only a Jenkins administrator (Overall/Administer) can add, change or remove channels."
    text = s.text()
    shoot(s, entry if entry.count() else "#main-panel", "R31-E-01-read-only")
    if DOC_IMAGES and table.count():  # the entry with the read-only table, the administrator-only note framed
        frame_and_write(p, "chat-channels-read-only", [entry.first.get_by_text(hint)], entry.first, pad=(16, 16))
    exp = [[n, TYPE_LABEL[k], c, f] for n, k, c, f, _, _ in CHANNELS]
    got = [[r[0], r[1].split("\n")[0].strip(), r[2], r[3]] for r in rows]
    check("E", "[2] the manager sees the read-only table: one row per channel with name, type, credential id and folder; "
          "the Slack row names its user group, the generic one its signing credential; the note says who may change them",
          table.count() == 1 and got == exp and "S0614TZR7" in rows[0][1] and "r31-generic-sig" in rows[3][1]
          and hint in text, rows=rows)
    check("E", "[2] no input, select, button or Add channel in the channel entry; no Send test message "
          "on the page", inputs == 0 and p.get_by_role("button", name="Add channel").count() == 0
          and p.get_by_role("button", name="Send test message").count() == 0, inputs=inputs)
    events_cells = [r[4] for r in rows if len(r) > 4]
    check("E", "[UX-1] the read-only table names the events by their channel titles ('New request awaiting a "
          "decision', 'Request routed to new approvers'); no cell says 'your decision' or 'routed to you'",
          len(events_cells) == len(CHANNELS) and all(TITLES["REQUEST_CREATED"] in c and TITLES["APPROVERS_CHANGED"] in c
                                                     for c in events_cells)
          and not any(w in table.inner_text() for w in SECOND_PERSON), first=events_cells[:1])
    wide = layout(p)
    p.set_viewport_size({"width": 760, "height": 900})
    p.wait_for_timeout(300)
    narrow = layout(p)
    shoot(s, entry if entry.count() else "#main-panel", "R31-E-02-read-only-760")
    p.set_viewport_size({"width": 1280, "height": 900})
    p.wait_for_timeout(300)
    one_line = bool(wide) and all(v == 1 for row in wide["rows"] for v in row.values())
    check("E", "[UX-5] (T-E2E-91) at 1280 px every Name, credential id and Folder cell, and the ids in the Type notes, "
          "render on one line (not broken at a hyphen)", one_line, rows=wide and wide["rows"])
    check("E", "[UX-5] (T-E2E-91) at 760 px the table scrolls inside its own box (box wider inside than outside) and "
          "the page itself does not scroll sideways; the cells still render on one line",
          bool(narrow) and narrow["box"] is not None and narrow["box"][0] > narrow["box"][1]
          and narrow["page"][0] <= narrow["page"][1] + 1
          and all(v == 1 for row in narrow["rows"] for v in row.values()),
          page=narrow and narrow["page"], box=narrow and narrow["box"])
    # the manager's own save, with a real change of another setting (the guard that the save went through)
    ret = p.locator("input[name='_.retentionMonths']")
    old_ret = ret.input_value()
    ret.fill(str(int(old_ret) + 1))
    save_config(p)
    s.done()
    xml1 = channels_xml()
    ret_now = L.config("retentionMonths")["retentionMonths"]
    check("E", "[2] the manager's save stores their change (retention) and keeps <notificationChannels> in the "
          "configuration file byte for byte (premise: the six channels are stored)",
          six and xml1 == xml0 and str(ret_now) == str(int(old_ret) + 1), six_stored=six, retention=(old_ret, ret_now))
    # a crafted POST of a changed list from the manager's own session
    s = Session("manager")
    p = s.page
    s.go("/manage/batch-control-configuration/")
    crafted = [{"stapler-class": CHANNEL_CLASS["generic"], "$class": CHANNEL_CLASS["generic"], "name": "intruder",
                "credentialsId": "r31-global-url", "folder": "", "events": ["REQUEST_CREATED"], "includeReason": True},
               {"stapler-class": CHANNEL_CLASS["slack"], "$class": CHANNEL_CLASS["slack"], "name": "r31-slack",
                "credentialsId": "r31-other-url", "folder": "", "mentionGroupId": "", "events": [], "includeReason": True}]
    seen = {}

    def tamper(route, request):
        from urllib.parse import parse_qsl, urlencode
        pairs = parse_qsl(request.post_data or "", keep_blank_values=True)
        out = []
        for k, v in pairs:
            if k == "json":
                doc = json.loads(v)
                doc["notificationChannels"] = crafted
                v = json.dumps(doc)
                seen["json"] = True
            out.append((k, v))
        route.continue_(post_data=urlencode(out))
    p.route("**/configSubmit", tamper)
    p.locator("input[name='_.retentionMonths']").fill(str(int(old_ret) + 2))  # guard: the crafted POST is processed
    with p.expect_navigation(timeout=30000):
        p.locator("form[name=config] button[name=Submit]").first.click()
    p.wait_for_load_state("load")
    status_page = p.url
    s.done()
    xml2 = channels_xml()
    ret2 = L.config("retentionMonths")["retentionMonths"]
    check("E", "[2] a crafted POST from the manager's session (an intruder channel, r31-slack re-pointed, four removed) "
          "keeps the stored list byte for byte; guard: the same POST's retention change is stored (premise: the six "
          "channels are stored)",
          six and seen.get("json") and xml2 == xml0 and stored_channels() == stored0 and str(ret2) == str(int(old_ret) + 2),
          tampered=bool(seen.get("json")), landed=status_page, retention=ret2)
    L.set_config(retentionMonths=old_ret)
    # R1: an administrator's partial submission (a script posting one field, as curl does) keeps the channels
    xml3 = channels_xml()
    six = bool(xml3) and all(f"<name>{c[0]}</name>" in xml3 for c in CHANNELS)
    kept_list = gv(CFG + "return java.util.Base64.encoder.encodeToString(jenkins.model.Jenkins.XSTREAM2.toXML("
                   "new ArrayList(cfg.notificationChannels)).getBytes('UTF-8'))") if six else None
    status, body = curl_partial_submit({"retentionMonths": str(int(old_ret) + 3)})
    ret3 = L.config("retentionMonths")["retentionMonths"]
    xml4 = channels_xml()
    check("E", "[R1] a partial configSubmit from curl as the administrator, carrying only retentionMonths (no "
          "notificationChannels, no notificationChannelsShown), stores the retention and keeps <notificationChannels> "
          "byte for byte (premise: the six channels are stored)",
          six and status in ("200", "302") and str(ret3) == str(int(old_ret) + 3) and xml4 == xml3
          and stored_channels() == stored0, http=status, retention=(old_ret, ret3), kept=xml4 == xml3,
          channels_after=len(stored_channels() or []), body=re.sub(r"\s+", " ", body)[:200])
    L.set_config(retentionMonths=old_ret)
    if kept_list and channels_xml() != xml3:  # a build without R1 emptied the list: put it back for F and later
        note("E", "the partial submission changed the stored list; put back for the later sections",
             result=gv(CFG + "cfg.setNotificationChannels(jenkins.model.Jenkins.XSTREAM2.fromXML(new String("
                       "java.util.Base64.decoder.decode('" + kept_list + "'), 'UTF-8'))); cfg.save(); "
                       "return cfg.notificationChannels.size()"))


def curl_partial_submit(form):
    """POST the Batch Control page's configSubmit as admin with curl: a crumb from the same cookie session, then
    json=<form> and Submit. Returns (HTTP status, body text). The password is passed as curl passes it (-u)."""
    jar = R6.OUT / "r31-curl-admin.jar"
    jar.unlink(missing_ok=True)
    auth = ["-u", "admin:" + L.pw("admin")]
    c = subprocess.run(["curl", "-sS", "-c", str(jar), "-b", str(jar), *auth, L.BASE + "/crumbIssuer/api/json"],
                       capture_output=True, text=True, timeout=60)
    crumb = json.loads(c.stdout)
    r = subprocess.run(["curl", "-sS", "-c", str(jar), "-b", str(jar), *auth, "-o", "-", "-w", "\n%{http_code}",
                        "-H", f"{crumb['crumbRequestField']}: {crumb['crumb']}",
                        "--data-urlencode", "json=" + json.dumps(form), "--data-urlencode", "Submit=Save",
                        L.BASE + "/manage/batch-control-configuration/configSubmit"],
                       capture_output=True, text=True, timeout=60)
    jar.unlink(missing_ok=True)
    body, _, status = r.stdout.rpartition("\n")
    note("E", "curl -X POST .../manage/batch-control-configuration/configSubmit (json=" + json.dumps(form) + ")",
         http=status, body=re.sub(r"\s+", " ", body)[:300])
    return status.strip(), body


LAYOUT_JS = """() => {
  const t = document.querySelector('table[data-batch-control-channels]');
  if (!t) return null;
  // the line boxes of an element's text: distinct tops of its text nodes' client rects (3 px apart at least)
  const lines = (el) => { const tops = [];
    const w = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
    for (let n = w.nextNode(); n; n = w.nextNode()) { if (!n.textContent.trim()) continue;
      const r = document.createRange(); r.selectNodeContents(n);
      for (const q of r.getClientRects()) { if (q.width > 0 && !tops.some(t => Math.abs(t - q.top) < 3)) tops.push(q.top); } }
    return tops.length; };
  const rows = Array.from(t.tBodies[0].rows).map(row => { const out = {name: lines(row.cells[0]),
      credential: lines(row.cells[2]), folder: lines(row.cells[3])};
    row.cells[1].querySelectorAll('code').forEach((c, i) => { out['type_id_' + i] = lines(c); });
    return out; });
  let box = t.parentElement;
  while (box && box !== document.body && !['auto', 'scroll'].includes(getComputedStyle(box).overflowX)) box = box.parentElement;
  return {rows, page: [document.documentElement.scrollWidth, document.documentElement.clientWidth],
          box: box && box !== document.body ? [box.scrollWidth, box.clientWidth] : null};
}"""


def layout(page):
    return page.evaluate(LAYOUT_JS)


# ---------------------------------------------------------------- F the three roles' real flow
def content_checks(sec, ev, rid, found, requester_name, requester_id, actor=None, actor_id=None, reason=None):
    jurl = STATE["jurl"]
    link = f"{jurl}batch-control/requests/{rid}"
    approvers = ["E2E Approver One", "E2E Approver Two"]
    # D-88a: a chat message with a decider or canceller names them and the requester, not the designated approvers
    names = [requester_name] + ([actor] if actor else approvers)
    absent = [a for a in approvers if actor and a != actor]
    verify = guide_verifier()
    for kind, rows in found.items():
        if not rows:
            check(sec, f"[3] {kind} received {ev} of {rid}", False)
            continue
        r = rows[0]
        d = r["doc"] or {}
        txt = r["text"]
        strs = list(strings(d))
        if kind == "generic":
            ok = (d.get("event") == ev and d.get("subject") == JOB and d.get("requester") == requester_id
                  and sorted(d.get("approvers") or []) == ["approver-1", "approver-2"] and d.get("actor") == actor_id
                  and (d.get("url") or "").startswith(link) and d.get("reason") == reason
                  and r["headers"].get("X-Batch-Control-Event") == ev
                  and r["headers"].get("X-Batch-Control-Delivery") == d.get("deliveryId"))
            sig = verify(SIG_SECRET, r["headers"], r["body"])
            tamper = verify(SIG_SECRET, r["headers"], r["body"] + b" ")
            check(sec, f"[3] generic {ev}: subject {JOB}, requester and approver ids, actor {actor_id}, the request link, "
                  "the reason verbatim, the event and delivery headers", ok,
                  doc={k: d.get(k) for k in ("event", "subject", "requester", "approvers", "actor", "url", "notices")})
            check(sec, f"[3] generic {ev}: the USER-GUIDE's is_authentic() accepts the delivery as received and refuses "
                  "the body with one byte more", sig and not tamper)
            continue
        has_names = all(any(n in x for x in strs) for n in names) and not any(a in x for a in absent for x in strs)
        has_link = any(link in x for x in strs)
        has_reason = any("R31-FLOW" in x for x in strs)
        actor_ok = True
        if actor:
            label = {"APPROVED": "Approved by", "REJECTED": "Rejected by", "CANCELLED": "Cancelled by"}[ev]
            if kind == "slack":
                # design 7 (owner decision 2026-12-21): the people line's bold label element and the actor's own element
                actor_ok = any(o.get("type") == "rich_text_section"
                               and [e.get("text") for e in o.get("elements", [])][:2] == [f"{label} ", actor]
                               for o in objects(d))
            elif kind == "teams":
                # design 7 (owner decision 2026-12-22): one RichTextBlock per role, the bold label and the value
                actor_ok = any(o.get("type") == "RichTextBlock" and [i.get("text") for i in o.get("inlines", [])]
                               == [f"{label} ", actor] for o in objects(d))
            else:
                # the roles widget: "<b>label</b> value" lines joined with <br>, the actor's first
                actor_ok = any(isinstance(o.get("decoratedText"), dict)
                               and o["decoratedText"].get("text", "").startswith(f"<b>{label}</b> {actor}<br>")
                               for o in objects(d))
        want_reason = kind != "slack"
        check(sec, f"[3] {kind} {ev}: the job, '{requester_name}'"
              + (f", '{actor}' as the {ev.lower()} actor and no other approver (D-88a)" if actor else ", both approvers")
              + ", the request link; reason "
              + ("included" if want_reason else "absent (includeReason off)"),
              any(JOB in x for x in strs) and has_names and has_link and actor_ok and has_reason == want_reason,
              names=has_names, link=has_link, actor=actor_ok, reason=has_reason, bytes=len(txt))


def title_of(kind, d):
    """Where each type shows the event's title (UX-1): Slack's header block and fallback text, the first Teams
    TextRun, the Google Chat card header's title, the generic webhook's title."""
    if kind == "slack":
        hdr = next((o for o in objects(d) if o.get("type") == "header"), {})
        return [(hdr.get("text") or {}).get("text"), d.get("text")]
    if kind == "teams":
        return [next((o.get("text") for o in objects(d) if o.get("type") == "TextRun"), None)]
    if kind == "gchat":
        return [next((o["header"].get("title") for o in objects(d) if isinstance(o.get("header"), dict)), None)]
    return [d.get("title")]


def title_checks(sec, ev, rid, found):
    want = TITLES[ev]
    got = {}
    for kind, rows in found.items():
        d = (rows[0]["doc"] if rows else None) or {}
        got[kind] = title_of(kind, d)
    ok = (all(found.values())
          and all(want in (t or "") for t in got.get("slack", [None]))
          and want in (got.get("teams", [None])[0] or "")
          and (got.get("gchat", [None])[0] or "").endswith(" " + want) and got.get("generic", [None])[0] == want)
    check(sec, f"[UX-1] {ev} of {rid}: the channel title '{want}' in Slack's header block and fallback text, the first "
          "Teams TextRun, the Google Chat header title (after the symbol) and the generic title (exactly)", ok, titles=got)


def no_second_person(sec, what):
    rows = received()
    hits = [(r["kind"], r["event"]) for r in rows if any(w in r["text"] for w in SECOND_PERSON)]
    check(sec, f"[UX-1] no channel payload {what} says 'your decision' or 'routed to you'", bool(rows) and not hits,
          payloads=len(rows), hits=hits[:5])


def mail_says(to, rid, phrase):
    """approver mail of request `rid` to `to` (mailpit): whether its subject or plain text holds `phrase`."""
    for m in L.mails_for(to, rid or "-"):
        text = requests.get(L.MAIL + f"/api/v1/message/{m['id']}", timeout=20).json().get("Text", "")
        if phrase in (m.get("subject") or "") or phrase in text:
            return m.get("subject") or True
    return None


def sec_F():
    ctl("/_ctl/reset", "POST")
    rule("/hook/teams/", 202)
    chat = ("slack", "teams", "gchat", "generic")
    reason_a = f"R31-FLOW-A {TOK} approve me"
    rid_a = file_request("requester", JOB, reason_a, ("approver-1", "approver-2"), shot="R31-F-01-request-form")
    found = wait_deliveries(chat, "REQUEST_CREATED", rid_a or "-")
    time.sleep(3)
    rows = received()
    stray = [r["kind"] for r in rows if r["kind"] in ("other", "fail")]
    check("F", "[3] the requester's request on r31-pay/nightly reaches the four r31-pay channels once each; r31-other "
          "(folder r31-other) and r31-fail (folder r31-flaky) receive nothing",
          bool(rid_a) and all(len(v) == 1 for v in found.values()) and not stray,
          rid=rid_a, counts={k: len(v) for k, v in found.items()}, stray=stray)
    content_checks("F", "REQUEST_CREATED", rid_a, found, "E2E Requester", "requester", reason=reason_a)
    title_checks("F", "REQUEST_CREATED", rid_a, found)
    mailed = poll(lambda: mail_says("approver-1@e2e.local", rid_a, MAIL_TITLES["REQUEST_CREATED"]), timeout=40,
                  interval=2, what="approver-1's mail")
    check("F", "[UX-1] guard: the e-mail keeps its own title: approver-1's mail of the same request says 'New request "
          "awaiting your decision'", bool(mailed), subject=mailed)
    g = (found.get("generic") or [{}])[0].get("doc") or {}
    slack = (found.get("slack") or [{}])[0].get("doc") or {}
    check("F", "[3] requester holds Job/Build: no D-38a notice (generic notices empty); Slack mentions the user group "
          "S0614TZR7", g.get("notices") == [] and any(x == "<!subteam^S0614TZR7>" for x in strings(slack)),
          notices=g.get("notices"))
    # approve (approver-1, browser)
    L.browser_decide("approver-1", rid_a, "approve", "e2e-31 approve", shot="R31-F-02-approved")
    found = wait_deliveries(chat, "APPROVED", rid_a)
    content_checks("F", "APPROVED", rid_a, found, "E2E Requester", "requester", actor="E2E Approver One",
                   actor_id="approver-1", reason=reason_a)
    end = L.L19.wait_executed(rid_a, timeout=150)
    b = L.L19.builds(JOB)
    num = b[0]["number"] if b else None
    rest = api("admin", J(JOB) + f"/{num}/api/json").status_code if num else None
    check("F", "[3] (core flow, green on main too) the approved run executed: request EXECUTED and the build answers "
          "200 over REST",
          end and end[0] == "EXECUTED" and rest == 200, status=end and end[0], build=num, rest=rest)
    # reject (approver-2, browser)
    reason_r = f"R31-FLOW-R {TOK} reject me"
    rid_r = file_request("requester", JOB, reason_r, ("approver-1", "approver-2"))
    wait_deliveries(chat, "REQUEST_CREATED", rid_r or "-")
    L.browser_decide("approver-2", rid_r, "reject", "e2e-31 reject", shot="R31-F-03-rejected")
    found = wait_deliveries(chat, "REJECTED", rid_r)
    content_checks("F", "REJECTED", rid_r, found, "E2E Requester", "requester", actor="E2E Approver Two",
                   actor_id="approver-2", reason=reason_r)
    # cancel (requester, browser)
    reason_c = f"R31-FLOW-C {TOK} cancel me"
    rid_c = file_request("requester", JOB, reason_c, ("approver-1", "approver-2"))
    wait_deliveries(chat, "REQUEST_CREATED", rid_c or "-")
    browser_cancel("requester", rid_c, shot="R31-F-04-cancelled")
    found = wait_deliveries(("slack", "gchat", "generic"), "CANCELLED", rid_c)
    time.sleep(3)
    teams_cancel = of(received("teams"), "CANCELLED", rid_c)
    content_checks("F", "CANCELLED", rid_c, found, "E2E Requester", "requester", actor="E2E Requester",
                   actor_id="requester", reason=reason_c)
    check("F", "[1][3] r31-teams, saved with 'Request cancelled' unchecked, receives no CANCELLED; the others do",
          not teams_cancel and all(found.values()), teams=len(teams_cancel))
    # re-route (APPROVERS_CHANGED, UX-1): a request for approver-1 that the requester routes to approver-2
    rid_x = file_request("requester", JOB, f"R31-FLOW-X {TOK} reroute me", ("approver-1",))
    wait_deliveries(chat, "REQUEST_CREATED", rid_x or "-")
    st_x = api("requester", f"/batch-control/requests/{rid_x}/changeApprover", "POST",
               data={"approvers": "approver-2"}).status_code if rid_x else None
    found = wait_deliveries(chat, "APPROVERS_CHANGED", rid_x or "-")
    check("F", "[UX-1] the requester routes a pending request from approver-1 to approver-2 (changeApprover): "
          "APPROVERS_CHANGED reaches the four r31-pay channels", st_x in (200, 302) and all(found.values()),
          rid=rid_x, status=st_x, counts={k: len(v) for k, v in found.items()})
    title_checks("F", "APPROVERS_CHANGED", rid_x, found)
    mailed = poll(lambda: mail_says("approver-2@e2e.local", rid_x, MAIL_TITLES["APPROVERS_CHANGED"]), timeout=40,
                  interval=2, what="approver-2's mail")
    check("F", "[UX-1] guard: approver-2's e-mail of the re-route keeps 'Request routed to you'", bool(mailed),
          subject=mailed)
    if rid_x:
        L.decide("requester", "requests", rid_x, "cancel", "e2e-31 F reroute")
        wait_deliveries(("slack", "gchat", "generic"), "CANCELLED", rid_x)
    no_second_person("F", "of the flow (created, re-routed, approved, rejected, cancelled)")
    rows = received()
    per = {}
    for r in rows:
        key = (r["kind"], r["event"], next((x for x in (rid_a, rid_r, rid_c, rid_x) if x and x in r["text"]), None))
        per[key] = per.get(key, 0) + 1
    dup = {f"{k}": v for k, v in per.items() if v > 1}
    check("F", "[3] each channel received each subscribed event of each request exactly once", not dup and len(rows) > 0,
          duplicates=dup, deliveries=len(rows))
    STATE["flow"] = dict(a=rid_a, r=rid_r, c=rid_c)


# ---------------------------------------------------------------- G injection end to end
def sec_G():
    ctl("/_ctl/reset", "POST")
    rule("/hook/teams/", 202)
    chat = ("slack", "teams", "gchat")
    rid = file_request(INJ_USER, JOB, INJ_REASON, ("approver-1",), shot="R31-G-01-injection-form")
    stored = L.run_request(rid).get("reason") if rid else None
    # by the request id, whatever the event's title (UX-1 is F's subject): nothing but REQUEST_CREATED precedes the cancel
    found = wait_deliveries(chat + ("generic",), None, rid or "-")
    check("G", "[4] the request filed through the form by r31-inj stores the reason exactly as typed (premise)",
          stored == INJ_REASON, rid=rid, stored=stored)
    for kind in chat:
        rows = found.get(kind) or []
        if not rows:
            check("G", f"[4] {kind} received the request", False)
            continue
        d, txt = rows[0]["doc"] or {}, rows[0]["text"]
        strs = list(strings(d))
        user = [x for x in strs if "R31INJ" in x or "R31RSN" in x]
        joined = " ".join(user)
        joiners = (f"https:{WJ}//evil.{WJ}example" in joined and f"www.{WJ}evil.{WJ}example" in joined
                   and f"a@{WJ}b.{WJ}example" in joined)
        no_raw = not re.search(r"https://evil|evil\.example|a@b", joined)
        no_bidi = not BIDI.search(json.dumps(d, ensure_ascii=False))
        check("G", f"[4] {kind}: addresses carry U+2060 joiners (https:⁠//, www.⁠evil.⁠example, "
              "a@⁠b.⁠example), none survives unbroken, and no bidirectional control is in the payload",
              bool(user) and joiners and no_raw and no_bidi, values=[u[:160] for u in user][:4])
        if kind == "slack":
            holders = [o for o in objects(d) if isinstance(o.get("text"), str) and ("R31INJ" in o["text"] or "R31RSN" in o["text"])]
            mrk = [o for o in objects(d) if o.get("type") == "mrkdwn"]
            # design 7 (owner decision 2026-12-21): plain_text objects, or text elements of rich_text, which hold
            # only type, text and style (a link or mention would be an element type of its own)
            slots = all(o.get("type") == "plain_text" or (o.get("type") == "text" and set(o) <= {"type", "text", "style"})
                        for o in holders)
            rich_only_text = all(e.get("type") == "text" for o in objects(d) if o.get("type") in ("rich_text_section", "rich_text_quote")
                                 for e in o.get("elements", []))
            ok = (holders and slots and rich_only_text
                  and not any("R31INJ" in o.get("text", "") for o in mrk) and "R31INJ" not in d.get("text", "")
                  and d.get("unfurl_links") is False and d.get("unfurl_media") is False
                  and "<!channel>" not in json.dumps(d, ensure_ascii=False) and "R31RSN" not in txt)
            check("G", "[4] Slack: user text only in plain_text objects and rich_text text elements (never mrkdwn or "
                  "the fallback text), rich_text holds only text elements, unfurl_links and unfurl_media false, no raw "
                  "<!channel>; no reason (includeReason off)", ok,
                  types=sorted({o.get("type") for o in holders}), unfurl=(d.get("unfurl_links"), d.get("unfurl_media")))
        elif kind == "teams":
            runs = [o.get("text", "") for o in objects(d) if o.get("type") == "TextRun"]
            bad = [x for x in runs if re.search("<(?!" + WJ + ")", x)]
            ok = (any("R31INJ" in x for x in runs) and any("R31RSN" in x for x in runs) and not bad
                  and "<at" not in json.dumps(d, ensure_ascii=False))
            check("G", "[4] Teams: the name and the reason are TextRuns in which every '<' is followed by U+2060; no "
                  "'<at' anywhere", ok, unjoined=bad[:3])
        else:
            texts = [o["decoratedText"].get("text", "") for o in objects(d) if isinstance(o.get("decoratedText"), dict)]
            ok = (any("&lt;!channel&gt;" in x and "&lt;at&gt;x&lt;/at&gt;" in x for x in texts)
                  and not any("<at>" in x or "<!channel>" in x for x in strs)
                  and any("R31RSN" in x for x in texts))
            check("G", "[4] Google Chat: name and reason HTML-escaped in decoratedText (&lt;!channel&gt;, "
                  "&lt;at&gt;x&lt;/at&gt;), no raw markup anywhere", ok, sample=[x[:120] for x in texts if "R31" in x][:2])
    g = (found.get("generic") or [{}])[0]
    gd = g.get("doc") or {}
    check("G", "[4] generic: the raw values: reason exactly as typed (U+202E and the addresses unbroken), requester the "
          "id r31-inj, no U+2060 anywhere; the D-38a notice for a requester without Job/Build",
          gd.get("reason") == INJ_REASON and gd.get("requester") == INJ_USER and bool(gd)
          and WJ not in json.dumps(gd, ensure_ascii=False)
          and len(gd.get("notices") or []) >= 1, notices=gd.get("notices"))
    if rid:
        L.decide(INJ_USER, "requests", rid, "cancel", "e2e-31 G")


# ---------------------------------------------------------------- H failures and the monitor
def manage_page():
    s = Session("admin")
    s.go("/manage/")
    alert = s.page.locator(".jenkins-alert:has-text('chat and webhook channels')")
    text = alert.first.inner_text() if alert.count() else ""
    src = s.page.content()
    return s, alert, text, src


def sec_H():
    ctl("/_ctl/reset", "POST")
    rule("/hook/teams/", 202)
    rule("/hook/fail/", 500)
    t0 = time.time()
    rids = []
    for i in range(3):
        st, rid, _ = L.run_req("requester", FLAKY_JOB, f"R31-FAIL-{i} {TOK}")
        rids.append(rid)
        STATE["filed"].append(("requester", rid))
    nine = poll(lambda: len(received("fail")) >= 9 or None, timeout=120, interval=2, what="nine attempts")
    rows = received("fail")
    groups = {}
    for r in rows:
        groups.setdefault(r["headers"].get("X-Batch-Control-Delivery"), []).append(r["t"])
    gaps = [[round((ts[i + 1] - ts[i]) / 1000, 1) for i in range(len(ts) - 1)] for ts in groups.values()]
    check("H", "[5] with the receiver answering 500, each of the three deliveries is tried three times under one "
          "delivery id, the retries about 2 s and 10 s apart (the default schedule)",
          bool(nine) and len(groups) == 3 and all(len(v) == 3 for v in groups.values())
          and all(g[0] >= 1.8 and g[1] >= 9.5 for g in gaps), attempts=len(rows), gaps=gaps,
          seconds=round(time.time() - t0))
    shown = poll(lambda: "r31-fail" in (api("admin", "/manage/").text), timeout=30, interval=1, what="monitor")
    s, alert, text, src = manage_page()
    shoot(s, alert if alert.count() else "#main-panel", "R31-H-01-failure-warning")
    if DOC_IMAGES and alert.count():  # the warning alone, the channel's line framed
        frame_and_write(s.page, "chat-channel-warning", [alert.first.locator("li").first], alert.first, pad=(4, 4))
    s.done()
    flat = re.sub(r"\s+", " ", text)
    check("H", "[5] Manage Jenkins warns: 'Channel r31-fail: not delivered since ... (3 deliveries in a row). Last "
          "failure: HTTP 500.' with a Review channels button; healthy channels are not named",
          bool(shown) and "Channel r31-fail" in flat and "HTTP 500" in flat and "3 deliveries in a row" in flat
          and "r31-slack" not in flat and "Review channels" in flat, warning=flat[:500])
    check("H", "[5] the page source of Manage Jenkins holds no webhook URL: no marker, no receiver host, no /hook/ path, "
          "no response body (guard: it is the page with the warning for r31-fail)",
          "Channel r31-fail" in flat and MARK not in src and ALIAS not in src and "/hook/" not in src
          and RESPONSE_MARK not in src)
    # UX-2: the failure time in the plugin clock's zone, as every other Batch Control page shows times (Dates#format)
    zone = facts("""def z = io.jenkins.plugins.batchcontrol.store.BatchClock.clock().getZone()
def f = java.time.format.DateTimeFormatter.ofPattern('z', Locale.US).withZone(z)
return groovy.json.JsonOutput.toJson([id: z.id, token: f.format(java.time.Instant.now())])""")
    m = re.search(r"since (\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) (\S+) \(", flat)
    page = api("admin", f"/batch-control/requests/{rids[1]}/", headers={"Accept-Language": "en-US"}).text if rids[1] else ""
    other = sorted(set(re.findall(r"\d{4}-\d\d-\d\d \d\d:\d\d:\d\d ([A-Za-z][\w+:-]*)", L.text_of(page))))
    shown_at = None
    if m:
        from datetime import datetime
        from zoneinfo import ZoneInfo
        shown_at = datetime.strptime(m.group(1), "%Y-%m-%d %H:%M:%S").replace(tzinfo=ZoneInfo(zone["id"])).timestamp()
    t_rows = sorted(r["t"] / 1000 for r in rows)
    in_window = shown_at is not None and bool(t_rows) and t_rows[0] - 2 <= shown_at <= t_rows[-1] + 2
    if zone["token"] in ("UTC", "GMT", "Z"):
        note("H", "the plugin clock's zone is UTC here, so the UX-2 check cannot tell the clock's zone from UTC", zone=zone)
    check("H", "[UX-2] the warning's time is in the plugin clock's zone, named as on the other Batch Control pages: "
          "'yyyy-MM-dd HH:mm:ss <zone>' with the zone token of the clock (not UTC unless the clock is), the same token "
          "as the request page's times, and the instant of the first failed delivery",
          bool(m) and m.group(2) == zone["token"] and other == [zone["token"]] and in_window
          and (zone["token"] != "UTC" or zone["id"] in ("UTC", "Etc/UTC", "Z")),
          shown=m and m.group(0), clock_zone=zone, request_page_zones=other, within_attempts=in_window)
    # an unchanged save of the Batch Control page leaves the warning alone (R2 compares the settings; a guard, green
    # before R2 too, where only a removed or renamed channel was retired)
    s = Session("admin")
    s.go("/manage/batch-control-configuration/")
    save_config(s.page)
    s.done()
    kept = "Channel r31-fail" in L.text_of(api("admin", "/manage/").text)
    check("H", "[R2] guard: the administrator saves the Batch Control page without changing a channel; the warning "
          "for r31-fail stays (USER-GUIDE: 'Saving the page without changing a channel leaves its queue and its "
          "warning alone')", kept)
    # recovery
    rule("/hook/fail/", 0)
    st = L.decide("requester", "requests", rids[0], "cancel", "e2e-31 H recovery") if rids[0] else None
    ok_rows = poll(lambda: of(received("fail"), "CANCELLED") or None, timeout=40, interval=1, what="CANCELLED to r31-fail")
    cleared = poll(lambda: "r31-fail" not in api("admin", "/manage/").text, timeout=30, interval=1, what="monitor cleared")
    s, alert, text, src = manage_page()
    shoot(s, "#main-panel", "R31-H-02-warning-cleared")
    s.done()
    check("H", "[5] after the receiver answers 200 again, the next delivery (CANCELLED, one attempt) succeeds and the "
          "warning is gone from Manage Jenkins", st in (200, 302) and bool(ok_rows) and len(ok_rows) == 1 and bool(cleared)
          and "r31-fail" not in text, cancelled=st, attempts=len(ok_rows or []))
    for rid in rids[1:]:
        if rid:
            L.decide("requester", "requests", rid, "cancel", "e2e-31 H")
    rc, log = sh("docker", "logs", CONTAINER, timeout=120)
    warn = [x for x in log.splitlines() if "r31-fail" in x and "500" in x]
    check("H", "[5] the Jenkins container log has WARNING lines for r31-fail with HTTP 500 (guard) and never the "
          "webhook path marker or the signing secret", bool(warn) and MARK not in log and SIG_SECRET not in log,
          warning_lines=len(warn), sample=warn[:1])


# ---------------------------------------------------------------- K a receiver that accepts and does not answer
def container_log():
    return sh("docker", "logs", CONTAINER, timeout=120)[1]


def add_system_secret(cid, secret, description):
    """Arrangement (the credentials UI itself is B's subject): a System Secret text credential in the system store."""
    return gv("""import com.cloudbees.plugins.credentials.*
import com.cloudbees.plugins.credentials.domains.Domain
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl
def store = SystemCredentialsProvider.getInstance().getStore()
def old = SystemCredentialsProvider.getInstance().getCredentials().find { it.id == """ + json.dumps(cid) + """ }
if (old) store.removeCredentials(Domain.global(), old)
store.addCredentials(Domain.global(), new StringCredentialsImpl(CredentialsScope.SYSTEM, """ + json.dumps(cid) + """,
  """ + json.dumps(description) + """, hudson.util.Secret.fromString(""" + json.dumps(secret) + """)))
return 'ok'""")


def sec_K():
    """R3 (no retry once the request may have been received) and R2 (a save that changes a channel under the same name
    drops what it has queued), both with the receiver holding its answer on r31-fail's path. r31-fail (folder r31-flaky)
    is the only channel a request on r31-flaky/job reaches."""
    ctl("/_ctl/reset", "POST")
    rule("/hook/teams/", 202)
    stored = stored_channels() or []
    fail = next((d for d in stored if "name=r31-fail," in d), "")
    listed = "r31-fail" in api("admin", "/manage/").text
    # premise: while a channel is listed as failing, every message gets one attempt anyway (D-88), so "one attempt"
    # below would hold without R3; H's recovery cleared the warning
    check("K", "[R3] premise: r31-fail is stored on r31-fail-url and Manage Jenkins does not list it as failing",
          "credentialsId=r31-fail-url" in fail and not listed, channel=fail[:200], listed=listed)
    # ---- R3: one request, the receiver records it and never answers (Jenkins' request timeout, 10 s, runs out)
    rule("/hook/fail/", 200, hold=60000)
    st, rid, _ = L.run_req("requester", FLAKY_JOB, f"R31-HOLD {TOK}")
    STATE["filed"].append(("requester", rid))
    first = poll(lambda: of(received("fail"), "REQUEST_CREATED", rid or "-") or None, timeout=30, interval=0.5,
                 what="the held delivery")
    t_first = time.time()
    rule("/hook/fail/", 0)  # the first connection stays held; a retry, if any, is answered at once (the channel is idle for R2)
    # Bounded watch for something that must not happen: before R3 a request timeout was retried after 2 s and 10 s, so
    # a second attempt would arrive about 12 s after the first (10 s timeout + 2 s), a third about 32 s after it.
    time.sleep(25)
    attempts = of(received("fail"), "REQUEST_CREATED", rid or "-")
    release()
    log = container_log()
    timed_out = [x for x in log.splitlines() if f"of request {rid}" in x and "r31-fail" in x and "timed out" in x]
    check("K", "[R3] a receiver that accepts the request and never answers gets exactly one attempt (no retry after "
          "the 10 s request timeout; watched 25 s, past the old second attempt at about 12 s)",
          st in (200, 302) and bool(first) and len(attempts) == 1, rid=rid, attempts=len(attempts),
          delivery_ids=sorted({a["headers"].get("X-Batch-Control-Delivery") for a in attempts}),
          watched=round(time.time() - t_first))
    check("K", "[R3] guard: the delivery failed as a timeout: the Jenkins log has the WARNING 'Channel 'r31-fail', "
          "REQUEST_CREATED of request <id>: not delivered to http://r31-receiver: timed out', without the URL marker",
          bool(timed_out) and not any(MARK in x for x in timed_out), sample=timed_out[:1])
    # ---- R2: three requests queued behind a held one; the administrator re-points r31-fail and saves
    add_system_secret("r31-fail2-url", URLS["fail2"], "e2e-31 r31-fail2-url")
    ctl("/_ctl/reset", "POST")
    rule("/hook/teams/", 202)
    rule("/hook/fail/", 200, hold=60000)
    s = Session("admin")
    p = s.page
    s.go("/manage/batch-control-configuration/")
    blk = next((b for b in chunks(p).all() if b.locator("input[name='_.name']").first.input_value() == "r31-fail"), None)
    if blk is None:
        s.done()
        raise RuntimeError("no r31-fail block on the Batch Control page")
    pick_credential(blk, "credentialsId", "r31-fail2-url")  # not saved yet
    rids = []
    for i in range(3):
        st, rid, _ = L.run_req("requester", FLAKY_JOB, f"R31-QUEUED-{i} {TOK}")
        rids.append(rid)
        STATE["filed"].append(("requester", rid))
    held = poll(lambda: of(received("fail"), "REQUEST_CREATED", rids[0] or "-") or None, timeout=30, interval=0.3,
                what="the first delivery held")
    t_held = time.time()
    # The channel notifier runs first on the dispatcher thread, before the e-mail (D-88), so once approver-1's mail of
    # the third request has arrived, all three deliveries were handed to r31-fail's queue.
    mailed = poll(lambda: L.mails_for("approver-1@e2e.local", rids[2] or "-") or None, timeout=8, interval=0.3,
                  what="the third request's mail")
    def ours(rows, kind):  # the deliveries of this step's three requests to one path
        return [r for r in rows if r["kind"] == kind and any(x and x in r["text"] for x in rids)]
    before = received()
    queued_premise = (bool(held) and bool(mailed) and all(rids)
                      and [r["seq"] for r in ours(before, "fail")] == [r["seq"] for r in of(before, "REQUEST_CREATED", rids[0])]
                      and not ours(before, "fail2"))
    elapsed = round(time.time() - t_held, 1)
    shoot(s, blk, "R31-K-01-repointed-before-save")
    save_config(p)
    s.done()
    t_save = time.time()
    release()          # the delivery in flight is answered now (200): "a message already being sent finishes"
    rule("/hook/fail/", 0)
    check("K", "[R2] premise: when the administrator saved, the first request's delivery was held at r31-fail's old "
          "URL and the other two were queued behind it (their e-mail had gone out; the receiver had nothing else), "
          "within the 10 s request timeout", queued_premise and elapsed < 9, rids=rids, seconds_held_before_save=elapsed)
    time.sleep(12)  # bounded watch: a queued delivery not dropped would be posted within a second of the release
    after = received()
    old_url = [(r["event"], next(x for x in rids if x and x in r["text"])) for r in ours(after, "fail")]
    new_url = [(r["event"], next(x for x in rids if x and x in r["text"])) for r in ours(after, "fail2")]
    check("K", "[R2] a save that changes r31-fail's credential under the same name drops what it had queued: after the "
          "save neither the old URL nor the new one receives the second or third request (the old URL has only the "
          "first, sent before the save)", old_url == [("REQUEST_CREATED", rids[0])] and not new_url,
          old_url=old_url, new_url=new_url, watched=round(time.time() - t_save))
    log = container_log()
    first_failed = [x for x in log.splitlines() if f"of request {rids[0]}" in x and "not delivered" in x]
    check("K", "[R2] the delivery in flight at the save finishes: answered after the save (within the 10 s request "
          "timeout), it has no 'not delivered' WARNING", bool(held) and not first_failed, warnings=first_failed[:1])
    drops = {rid: [x for x in log.splitlines() if "r31-fail" in x and "dropping the REQUEST_CREATED message of request "
                   + str(rid) in x] for rid in rids[1:]}
    check("K", "[R2] the Jenkins log names each drop with the channel, the event and the request id (requests 2 and 3), "
          "and no URL marker", all(drops.values()) and not any(MARK in x for v in drops.values() for x in v),
          sample=[v[0] for v in drops.values() if v][:2])
    stored = stored_channels() or []
    fail = next((d for d in stored if "name=r31-fail," in d), "")
    st4, rid4, _ = L.run_req("requester", FLAKY_JOB, f"R31-AFTER {TOK}")
    STATE["filed"].append(("requester", rid4))
    got = wait_deliveries(("fail2",), "REQUEST_CREATED", rid4 or "-", timeout=30)
    time.sleep(2)
    rows = received()
    check("K", "[R2] guard: the save stored r31-fail on r31-fail2-url, and a request filed after it reaches the new "
          "URL once and the old one never",
          "credentialsId=r31-fail2-url" in fail and len(got.get("fail2") or []) == 1
          and not of([r for r in rows if r["kind"] == "fail"], None, rid4 or "-"), channel=fail[:200], rid=rid4)
    for rid in [r for r in rids + [rid4] if r]:
        L.decide("requester", "requests", rid, "cancel", "e2e-31 K")


# ---------------------------------------------------------------- M a deleted credential; every channel deleted
def delete_credential_ui(cid):
    """The administrator deletes a credential as on screen: its page, More actions, Delete credential, Yes."""
    s = Session("admin")
    p = s.page
    s.go(f"/manage/credentials/store/system/domain/_/credential/{cid}/")
    p.locator("#more-credential-actions").click()
    p.locator("[data-tippy-root]:visible .jenkins-dropdown__item", has_text="Delete").first.click()
    dlg = p.locator("dialog[open]").first
    dlg.wait_for(timeout=10000)
    with p.expect_navigation(timeout=20000):
        dlg.locator("button[data-id=ok]").click()
    p.wait_for_load_state("load")
    s.done()


def block_named(page, name):
    return next((b for b in chunks(page).all() if b.locator("input[name='_.name']").first.input_value() == name), None)


def sec_M():
    """UX-6 and UX-7 with a stored channel whose credential was deleted (r31-other: folder r31-other, which no job is
    in, so it never receives anything); then the administrator deletes every channel in the browser and saves (R1:
    the page says it showed the list, so the list becomes empty)."""
    delete_credential_ui("r31-other-url")
    gone = "r31-other-url" not in [c["id"] for c in system_credentials()]
    s = Session("admin")
    p = s.page
    s.go("/manage/batch-control-configuration/")
    blk, slack = block_named(p, "r31-other"), block_named(p, "r31-slack")
    if blk is None or slack is None:
        s.done()
        raise RuntimeError("no r31-other or r31-slack block on the Batch Control page")
    poll(lambda: len(options_of(blk)) > 2, timeout=15, interval=0.3, what="the credential list filled")
    opts = options_of(blk)
    warn = poll(lambda: "not found" in validation_text(blk, "credentialsId") and validation_text(blk, "credentialsId"),
                timeout=15, interval=0.3, what="the not-found warning")
    shoot(s, blk, "R31-M-01-credential-not-found")
    slack_sel = next((o for o in options_of(slack) if o[2]), None)
    s.done()
    check("M", "[UX-6] r31-other's credential r31-other-url, deleted through its page (More actions > Delete "
          "credential > Yes), is the first option of r31-other's list, labelled 'r31-other-url (not found)' and "
          "selected, and listed once; guard: r31-slack still shows 'r31-slack-url (e2e-31 r31-slack-url)' selected",
          gone and bool(opts) and opts[0] == ["r31-other-url", "r31-other-url (not found)", True]
          and sum(1 for o in opts if o[0] == "r31-other-url") == 1
          and slack_sel == ["r31-slack-url", "r31-slack-url (e2e-31 r31-slack-url)", True],
          deleted=gone, first=opts[:2], r31_slack=slack_sel)
    check("M", "[UX-7] the field warns that the credential is not found", "not found" in (warn or ""), warning=warn)
    add_system_secret("r31-other-url", URLS["other"], "e2e-31 r31-other-url")  # put back for the later sections
    # every channel deleted in the browser, then Save
    s = Session("admin")
    p = s.page
    sent = {}

    def on_request(q):
        if q.url.endswith("/configSubmit") and q.method == "POST":
            from urllib.parse import parse_qsl
            form = dict(parse_qsl(q.post_data or "", keep_blank_values=True))
            sent["json"] = json.loads(form.get("json") or "{}")
    p.on("request", on_request)
    s.go("/manage/batch-control-configuration/")
    n = chunks(p).count()
    for b in reversed(chunks(p).all()):
        b.locator("button.repeatable-delete").first.click()
    poll(lambda: chunks(p).count() == 0, timeout=15, interval=0.3, what="every block removed")
    save_config(p)
    s.done()
    doc = sent.get("json") or {}
    check("M", "[R1] with every channel deleted the page sends no notificationChannels and says it showed the list "
          "(notificationChannelsShown)", n == len(CHANNELS) and bool(doc) and "notificationChannels" not in doc
          and str(doc.get("notificationChannelsShown")).lower() == "true", blocks=n,
          keys=sorted(k for k in doc if "otification" in k))
    left = stored_channels()
    check("M", "[R1] guard (green before R1 too): that save empties the stored list", left == [], stored=left)


# ---------------------------------------------------------------- J the guide's JCasC block
def sec_J():
    yaml = guide_casc_block()
    env = {"SLACK_OPS_APPROVALS_WEBHOOK": f"{HOOK}/casc-slack/{MARK}-{TOK}", "TEAMS_PAYMENTS_WEBHOOK": f"{HOOK}/casc-teams/{MARK}-{TOK}",
           "GCHAT_DATA_WEBHOOK": f"{HOOK}/casc-gchat/{MARK}-{TOK}", "APPROVAL_SYSTEM_URL": f"{HOOK}/casc-generic/{MARK}-{TOK}",
           "APPROVAL_SYSTEM_HMAC": f"E2E31SIG-{TOK}-casc"}
    missing = [k for k in env if "${" + k + "}" not in yaml]
    check("J", "premise: the guide's block reads the five values from ${...} variables", not missing, missing=missing)
    before = settings()
    backup = credentials_backup()
    # JCasC's configureWith(YamlSource) merges the source with the instance's own CASC_JENKINS_CONFIG (here
    # /var/jenkins_casc/jenkins.yaml), as when an operator adds the block to their file and reloads: the container's
    # file is applied again with it. That re-application resets what the arrangement changed since the start (the CI
    # arrangement's pendingTimeoutHours 24, the authorization strategy with r31-inj's and the setup's permissions), so
    # both are kept here and put back in `finally`.
    strategy = gv("return java.util.Base64.encoder.encodeToString(jenkins.model.Jenkins.XSTREAM2.toXML("
                  "jenkins.model.Jenkins.get().getAuthorizationStrategy()).getBytes('UTF-8'))")
    own = facts("""def f = new File(System.getenv('CASC_JENKINS_CONFIG') ?: '/var/jenkins_casc/jenkins.yaml')
def m = f.exists() ? new org.yaml.snakeyaml.Yaml().load(f.text) : [:]
return groovy.json.JsonOutput.toJson([file: f.path, batchControl: (m?.unclassified?.batchControl ?: [:])])""")
    old_ids = sorted(c["id"] for c in system_credentials())
    try:
        gv("".join(f"System.setProperty({json.dumps(k)}, {json.dumps(v)}); " for k, v in env.items()) + "return 'ok'")
        b64 = base64.b64encode(yaml.encode("utf-8")).decode()
        out = gv("""import io.jenkins.plugins.casc.ConfigurationAsCode
import io.jenkins.plugins.casc.yaml.YamlSource
def y = new String(java.util.Base64.decoder.decode('""" + b64 + """'), 'UTF-8')
try { ConfigurationAsCode.get().configureWith(YamlSource.of(new ByteArrayInputStream(y.getBytes('UTF-8')))); return 'applied' }
catch (Throwable e) { def m = []; def c = e; while (c != null) { m << c.toString().take(300); c = c.cause }; return 'error: ' + m.join(' <- ') }""")
        stored = stored_channels() or []
        creds = {c["id"]: c for c in system_credentials()}
        want_creds = {"slack-ops-approvals-webhook": env["SLACK_OPS_APPROVALS_WEBHOOK"],
                      "teams-payments-webhook": env["TEAMS_PAYMENTS_WEBHOOK"], "gchat-data-webhook": env["GCHAT_DATA_WEBHOOK"],
                      "approval-system-url": env["APPROVAL_SYSTEM_URL"], "approval-system-hmac": env["APPROVAL_SYSTEM_HMAC"]}
        cred_ok = all(k in creds and creds[k]["scope"] == "SYSTEM" and creds[k]["matches"] == v for k, v in want_creds.items())
        joined = " | ".join(stored)
        chan_ok = (len(stored) == 4 and "slack(name=ops-approvals, credentialsId=slack-ops-approvals-webhook" in joined
                   and "mentionGroupId=S0614TZR7" in joined and "teams(name=payments-approvals" in joined
                   and "folder=payments" in joined and "events=[REQUEST_CREATED, APPROVERS_CHANGED, APPROVED, REJECTED, EXPIRING]" in joined
                   and "googleChat(name=data-approvals" in joined and "folder=data/nightly" in joined
                   and "genericWebhook(name=approval-system, credentialsId=approval-system-url, signingCredentialsId=approval-system-hmac" in joined
                   and "includeReason=true" in joined)
        check("J", "[JCasC] the USER-GUIDE block applies as written in the e2e container: five System Secret text "
              "credentials with the values of the ${...} variables, the four channels with the guide's fields",
              out == "applied" and cred_ok and chan_ok, result=out[:600], channels=stored)
        after = settings()
        own_bc = own.get("batchControl") or {}
        want = {k: (own_bc[k] if k in own_bc else v) for k, v in before.items()}
        check("J", "[JCasC] the block's batchControl entry merges with the instance's own JCasC file: every other Batch "
              "Control setting is the file's value where the file sets it and unchanged where it does not",
              after == want, file=own.get("file"), before=before, after=after, expected=want)
        new_ids = sorted(c["id"] for c in system_credentials())
        note("J", "JCasC replaces the system store's credentials with the block's list: the ones created before (in "
             "the UI) are gone until put back below; an operator keeps every system credential in the same "
             "domainCredentials list", before=old_ids, after=new_ids)
        ctl("/_ctl/reset", "POST")
        rid = file_request("requester", JOB, f"R31-CASC {TOK}", ("approver-1",))
        found = wait_deliveries(("casc-slack", "casc-generic"), None, rid or "-")  # by id, whatever the title
        time.sleep(3)
        kinds = sorted({r["kind"] for r in received()})
        g = (found.get("casc-generic") or [{}])[0]
        verify = guide_verifier()
        check("J", "[JCasC] a request on r31-pay/nightly reaches ops-approvals and approval-system (no folder), not "
              "payments-approvals (payments) or data-approvals (data/nightly); the delivery verifies with the block's "
              "signing secret and carries the reason", kinds == ["casc-generic", "casc-slack"] and bool(g)
              and verify(env["APPROVAL_SYSTEM_HMAC"], g["headers"], g["body"])
              and (g.get("doc") or {}).get("reason") == f"R31-CASC {TOK}", receivers=kinds)
        if rid:
            L.decide("requester", "requests", rid, "cancel", "e2e-31 J")
    finally:
        gv("".join(f"System.clearProperty({json.dumps(k)}); " for k in env) + "return 'ok'")
        restored = credentials_restore(backup)
        gv("""def j = jenkins.model.Jenkins.get()
j.setAuthorizationStrategy(jenkins.model.Jenkins.XSTREAM2.fromXML(new String(java.util.Base64.decoder.decode('"""
           + strategy + """'), 'UTF-8'))); j.save(); return 'ok'""")
        now = settings()
        put = {k: ("[" + ", ".join(json.dumps(a) for a in v) + "]") if isinstance(v, list)
               else str(v).lower() if isinstance(v, bool) else json.dumps(v)
               for k, v in before.items() if now.get(k) != v}
        put = L.set_config(**put) if put else "nothing to put back"
        note("J", "credentials, authorization strategy and settings put back (the channels are emptied in Z)",
             credentials=restored, settings=put)


# ---------------------------------------------------------------- L no URL in the log or JENKINS_HOME
def sec_L():
    rc, log = sh("docker", "logs", CONTAINER, timeout=120)
    rc2, hits = sh("docker", "exec", CONTAINER, "sh", "-c",
                   f"grep -rIl -e '{MARK}' -e 'E2E31SIG' /var/jenkins_home --exclude-dir=plugins --exclude-dir=war "
                   "--exclude-dir=jacoco 2>/dev/null; true")
    rc3, creds = sh("docker", "exec", CONTAINER, "sh", "-c", "grep -c 'r31-slack-url' /var/jenkins_home/credentials.xml; true")
    check("L", "[5] (a negative check, green on main too) after the whole pass the container log and every "
          "JENKINS_HOME file (plugins, war and the coverage data excluded) hold neither a webhook URL marker nor a "
          "signing secret; guard: credentials.xml names the credential id", MARK not in log and "E2E31SIG" not in log and not hits.strip() and creds.strip() not in ("", "0"),
          files=hits.splitlines()[:5], id_in_credentials_xml=creds.strip())


# ---------------------------------------------------------------- Z cleanup
def sec_Z():
    out = {}
    try:
        out["channels"] = set_channels_empty()
        out["cancelled"] = cancel_pending()
        if STATE.get("cred_backup"):
            out["credentials"] = credentials_restore(STATE["cred_backup"])
        out["r31_credentials_left"] = remove_credentials("r31-")
        gv(f"def u = hudson.model.User.getById({json.dumps(INJ_USER)}, false); if (u) u.setFullName('R31 injection (e2e-31)'); return 'ok'")
        if STATE.get("settings"):
            L.set_config(retentionMonths=STATE["settings"]["retentionMonths"])
    finally:
        out["receiver"] = sh("docker", "rm", "-f", RECEIVER)[0]
    note("Z", "cleanup", **out)


SECTIONS = {"A": sec_A, "B": sec_B, "C": sec_C, "D": sec_D, "E": sec_E, "F": sec_F, "G": sec_G, "H": sec_H,
            "K": sec_K, "M": sec_M, "J": sec_J, "L": sec_L}


def main():
    want = sys.argv[1] if len(sys.argv) > 1 else "ABCDEFGHKMJL"
    want = "A" + want.replace("A", "").replace("Z", "")
    try:
        for sec in want:
            try:
                SECTIONS[sec]()
            except Exception as e:  # noqa: a section that raises is one FAIL, the others still run
                check(sec, "section raised", False, error=repr(e)[:600])
    finally:
        if os.environ.get("BC_R31_KEEP") != "1":
            try:
                sec_Z()
            except Exception as e:  # noqa
                check("Z", "cleanup raised", False, error=repr(e)[:600])
        R6.close()
    print(f"SUMMARY r31 {N}", flush=True)
    sys.exit(1 if N["fail"] else 0)


if __name__ == "__main__":
    main()
