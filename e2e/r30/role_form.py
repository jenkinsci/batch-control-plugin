"""e2e-30: choosing "Batch Control: Role-Based Strategy" on Configure Global Security (SPEC 2: Batch Control works with
the role-based strategy; D-35a the Batch Control variants of the strategies; D-52 a strategy change is recorded).

usage: python role_form.py [AFSC]   rows: out/role_form.jsonl, shots: screenshots/run-30/R30-RF-*.png
Every CI stack installs the role variant through JCasC or the script console (r14/role), so the security page's own
path, BatchControlRoleBasedAuthorizationStrategy.DescriptorImpl.newInstance, was at 0 %. This driver changes the global
strategy and puts the one before back at the end (its XML kept in a system property, as r28 does), also after a failure.

A  arrangement: the installed strategy is the Batch Control project matrix (JCasC); its XML kept for the cleanup.
F  [SPEC 2, D-35a] the administrator picks "Batch Control: Role-Based Strategy" in the Authorization list and saves: the
   installed strategy is the Batch Control role variant, with an admin role holding Overall/Administer assigned to the
   saver (role-strategy's own first-install behaviour, kept by the variant), so the administrator still reaches
   /manage/; the requester (no role) is now refused Overall/Read. The STRATEGY_CHANGE records are noted (LIMITATIONS 43:
   a change on the Security page writes none).
S  a role added and assigned through role-strategy's own endpoints (as its Manage and Assign Roles page posts them)
   survives a second save of the security page with the role strategy still selected (T-GAP-260 in the browser).
C  cleanup: the strategy before is installed again; the requester holds her JCasC permissions again."""
import sys

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, Session  # noqa: E402

lib.LOGNAME[0] = "role_form"
ROLE = "Batch Control: Role-Based Strategy"
KEY = "r30.role_form.strategy"
S = {}


def strategy():
    return lib.facts("""def s = jenkins.model.Jenkins.get().authorizationStrategy
def cl = jenkins.model.Jenkins.get().pluginManager.uberClassLoader
def out = [cls: s.class.name]
try { def m = s.getRoleMap(Enum.valueOf(cl.loadClass('com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType'), 'Global'))
  out.roles = m.roles.collect { r -> [name: r.name, perms: r.permissions*.id.sort(), sids: (m.grantedRolesEntries[r] ?: [])*.sid.sort()] }
} catch (Throwable t) { out.roles = null; out.err = String.valueOf(t) }
return groovy.json.JsonOutput.toJson(out)""")


def save_security(shot, pick=True):
    s = Session("admin", fresh=True)
    s.go("/manage/configureSecurity/")
    sel = s.page.locator(f"select.dropdownList:has(option:text-is('{ROLE}'))").first
    if pick:
        sel.select_option(label=ROLE)
    selected = sel.evaluate("e => e.options[e.selectedIndex].text")
    s.shot("#main-panel", shot)
    with s.page.expect_navigation(timeout=60000) as nav:
        s.page.locator("button[name=Submit]").first.click()
    s.page.wait_for_load_state("load")
    status = nav.value.status if nav.value else None
    s.done()
    return selected, status


def sec_A():
    before = strategy()
    saved = lib.gv(f"""def j = jenkins.model.Jenkins.get()
System.getProperties().put('{KEY}', jenkins.model.Jenkins.XSTREAM2.toXML(j.authorizationStrategy))
return 'saved'""")
    check("A", "arrangement: the Batch Control project matrix strategy is installed (JCasC) and kept for the cleanup",
          before["cls"] == f"{lib.BC}.security.BatchControlMatrixAuthorizationStrategy" and saved == "saved", before=before)


def sec_F():
    mark = lib.now_ms()
    selected, status = save_security("R30-RF-F-01-role-strategy-picked")
    after = strategy()
    admin_role = [r for r in (after.get("roles") or []) if "hudson.model.Hudson.Administer" in r["perms"]]
    recs = lib.records(["STRATEGY_CHANGE"], mark)
    manage = api("admin", "/manage/").status_code
    req = api("requester", "/api/json").status_code
    check("F", "[SPEC 2, D-35a] the security page's save installs the Batch Control role variant with an admin role "
          "(Overall/Administer) assigned to the administrator, who still reaches /manage/",
          selected == ROLE and status == 200 and after["cls"] == f"{lib.BC}.security.BatchControlRoleBasedAuthorizationStrategy"
          and len(admin_role) == 1 and "admin" in admin_role[0]["sids"] and manage == 200, status=status, after=after,
          manage=manage)
    check("F", "guard: the requester, who has no role, is now refused Overall/Read (the role strategy is in force)",
          req in (401, 403), requester=req)
    note("F", "STRATEGY_CHANGE records written by the security page's save: none expected (LIMITATIONS 43: only the "
         "monitor's install and revert are recorded)", records=recs)
    lib.shot_page("admin", "/manage/", "R30-RF-F-02-manage-after", target="body")


def sec_S():
    # role-strategy's own endpoints, as its Manage and Assign Roles page posts them
    added = [api("admin", "/role-strategy/strategy/addRole", "POST", data={
                 "type": "globalRoles", "roleName": "r30-readers", "permissionIds": "hudson.model.Hudson.Read",
                 "overwrite": "false"}).status_code,
             api("admin", "/role-strategy/strategy/assignUserRole", "POST", data={
                 "type": "globalRoles", "roleName": "r30-readers", "user": "requester"}).status_code]
    before = strategy()
    selected, status = save_security("R30-RF-S-01-second-save", pick=False)
    after = strategy()
    kept = [r for r in (after.get("roles") or []) if r["name"] == "r30-readers"]
    check("S", "a second save of the security page with the role strategy still selected keeps the installed roles (the "
          "added r30-readers role and its requester assignment survive; the requester reads Jenkins again)",
          added == [200, 200] and selected == ROLE and status == 200 and after == before and len(kept) == 1
          and kept[0]["sids"] == ["requester"] and api("requester", "/api/json").status_code == 200,
          added=added, before=before, after=after)


def cleanup():
    back = lib.gv(f"""def j = jenkins.model.Jenkins.get(); def x = System.getProperties().remove('{KEY}')
if (x == null) return 'nothing kept'
j.setAuthorizationStrategy(jenkins.model.Jenkins.XSTREAM2.fromXML(x)); j.save(); return j.authorizationStrategy.class.name""")
    out = {"strategy": back, "requester": api("requester", "/api/json").status_code}
    note("cleanup", "the strategy before is installed again", **out)
    check("cleanup", "the Batch Control project matrix strategy is back and the requester reads Jenkins with her JCasC "
          "permissions", back == f"{lib.BC}.security.BatchControlMatrixAuthorizationStrategy"
          and out["requester"] == 200, **out)


if __name__ == "__main__":
    lib.run(sys.argv, {"A": sec_A, "F": sec_F, "S": sec_S}, cleanup)
