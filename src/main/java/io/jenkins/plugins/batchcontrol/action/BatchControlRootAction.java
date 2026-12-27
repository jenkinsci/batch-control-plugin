package io.jenkins.plugins.batchcontrol.action;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.AdministrativeMonitor;
import hudson.model.RootAction;
import hudson.security.Permission;
import io.jenkins.plugins.batchcontrol.config.BatchControlConfigurationLink;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.ops.BatchControlStrategyMonitor;
import io.jenkins.plugins.batchcontrol.ops.ConfigureWithoutGrantMonitor;
import io.jenkins.plugins.batchcontrol.ui.ExportScreens;
import io.jenkins.plugins.batchcontrol.ui.GrantRequestLinks;
import io.jenkins.plugins.batchcontrol.ui.GuardInfo;
import io.jenkins.plugins.batchcontrol.ui.Paging;
import io.jenkins.plugins.batchcontrol.ui.ParameterLines;
import io.jenkins.plugins.batchcontrol.ui.ReplayedRuns;
import io.jenkins.plugins.batchcontrol.ui.RunCell;
import io.jenkins.plugins.batchcontrol.ui.SectionAccess;
import io.jenkins.plugins.batchcontrol.ui.SectionTabs;
import io.jenkins.plugins.batchcontrol.ui.StatusLabels;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import jenkins.model.ModelObjectWithContextMenu;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;

/**
 * Global "Batch Control" page at {@code /batch-control}.
 *
 * <p>URL space (fixed contract, asserted by tests):
 * <ul>
 *   <li>{@code /batch-control/} — landing page</li>
 *   <li>{@code /batch-control/requests/} — run request list (paged, newest first)</li>
 *   <li>{@code /batch-control/requests/<id>/} — request detail with decision endpoints</li>
 *   <li>{@code /batch-control/activations/} — activation approval inbox and list;
 *       {@code <id>/} detail with approve/reject/cancel/changeApprover endpoints (SPEC item 6a)</li>
 *   <li>{@code /batch-control/grants/} — grant request list, active grants, create/decision/revoke
 *       endpoints</li>
 *   <li>{@code /batch-control/changes/} — change record list (per month, read-only)</li>
 *   <li>{@code /batch-control/dashboard/} — run record dashboard (last 7 days by default)</li>
 *   <li>{@code /batch-control/incidents/} — incident list; {@code <id>/} detail with
 *       acknowledge/resolve/comment/rerun endpoints</li>
 *   <li>{@code /batch-control/history/} — filtered history, {@code summary} JSON and CSV
 *       exports</li>
 * </ul>
 *
 * <p>The action is <em>absent</em> for a user who holds none of the Batch Control permissions
 * (SPEC item 2): {@link #getIconFileName()} and {@link #getUrlName()} both return
 * {@code null}, so it is not listed and {@code /batch-control/} and every URL beneath it answer
 * 404. A user who holds some Batch Control permission but not the one a section needs gets 403
 * from that section's gate.
 *
 * <p>Hosting review 2026-10-02 (PR6): the sections are reached through a tab bar
 * ({@code bc:tabs}, built from {@link SectionTabs}) instead of a side panel, and the action is a
 * {@link ModelObjectWithContextMenu}, so its breadcrumb offers the same sections as a dropdown
 * on every subpage.
 */
@Extension
@Restricted(NoExternalUse.class)
public class BatchControlRootAction implements RootAction, ModelObjectWithContextMenu {

    /** Whether the current user may use this action at all. */
    private static boolean isVisible() {
        // D-38b: also for a user whose Request is held only on some jobs or folders and who has
        // requests of their own to see (an index lookup, no scan of all items).
        return SectionAccess.canOpenRoot();
    }

    @Override
    @CheckForNull
    public String getIconFileName() {
        return isVisible() ? "symbol-shield-checkmark-outline plugin-ionicons-api" : null;
    }

    @Override
    public String getDisplayName() {
        return "Batch Control";
    }

    /**
     * {@code null} without any Batch Control permission: per {@link hudson.model.Action#getUrlName()}
     * that makes the action unreachable, so the URL space answers 404 instead of disclosing it.
     */
    @Override
    @CheckForNull
    public String getUrlName() {
        return isVisible() ? "batch-control" : null;
    }

    /**
     * The breadcrumb dropdown: the same tabs, in the same order and with the same badges, as the
     * tab bar ({@link SectionTabs#current()}, permission-filtered by {@link SectionAccess}), plus
     * the configuration page for a {@code BatchControl/Manage} holder. Read-only; empty for a
     * user the page does not admit ({@link SectionAccess#canOpenRoot()}, the gate of the tab bar
     * too), who gets 404 before reaching it anyway.
     */
    // Read-only: served by GET to core's breadcrumb context-menu script; lists only sections the caller may open.
    @SuppressWarnings({"lgtm[jenkins/csrf]", "lgtm[jenkins/no-permission-check]"})
    @Override
    public ContextMenu doContextMenu(StaplerRequest2 request, StaplerResponse2 response) {
        ContextMenu menu = new ContextMenu();
        // #41: the page's own gate (D-38b), so a requester whose Request is held only on some jobs
        // or folders gets the same sections as the tab bar, not an empty menu.
        if (!isVisible()) {
            return menu; // cannot open the page: nothing to list (the URL is 404 anyway)
        }
        String base = request.getContextPath() + "/" + "batch-control/";
        for (SectionTabs.Tab tab : SectionTabs.current()) {
            String iconXml = new MenuItem().withIconClass(tab.getIconFileName()).getIconXml();
            menu.add(base + tab.getUrlName(), tab.getIconFileName(), iconXml, tab.getDisplayName(),
                    false, false, tab.getBadge(), null);
        }
        BatchControlConfigurationLink configuration = getConfigurationLink();
        if (configuration != null) {
            String icon = "symbol-settings-outline plugin-ionicons-api";
            menu.add(request.getContextPath() + "/" + configuration.getUrlName() + "/", icon,
                    new MenuItem().withIconClass(icon).getIconXml(), "Configuration", false, false, null, null);
        }
        return menu;
    }

    /** Permissions for the landing page's {@code l:layout}: any Batch Control permission. */
    public Permission[] getViewPermissions() {
        return SectionAccess.viewPermissions(SectionAccess.anyPermission(), SectionAccess.canOpenRoot());
    }

    /**
     * #45: the query string of a {@code bc:pager} link to {@code page} of the list paged with
     * {@code parameter}, keeping the current URL's other parameters ({@link Paging#query}). The
     * tag reaches it through this action, as {@code bc:tabs} does, because {@code j:invokeStatic}
     * loads classes with core's class loader and cannot see plugin classes in a real Jenkins.
     * {@code long}, so the view's arithmetic on the page number binds whatever its number type.
     */
    public String pagerQuery(String parameter, long page) {
        return Paging.query(parameter, page);
    }

    /**
     * #18.2: the readable label of a status or cause for {@code bc:status} ({@link StatusLabels}),
     * reached through this action for the same reason as {@link #pagerQuery}. With
     * {@code runRequest}, a run request's APPROVED reads "Approved, waiting to run".
     */
    public String statusLabel(@CheckForNull Enum<?> value, boolean runRequest) {
        return runRequest && value instanceof RequestStatus status ? StatusLabels.ofRunRequest(status) : StatusLabels.of(value);
    }

    /**
     * #18.2 (owner decision 2026-10-14): the readable label of a build result for {@code bc:result}
     * ({@link StatusLabels#ofResult}), reached through this action for the same reason as
     * {@link #pagerQuery}. A result is plain text, never a badge.
     */
    public String resultLabel(@CheckForNull String result) {
        return StatusLabels.ofResult(result);
    }

    /**
     * #18.2 (colour badges): the tone of the badge {@code bc:status} renders for a request or
     * incident status ({@link StatusLabels#tone}); {@code null} for anything else (a run cause,
     * a value that is not an enum constant), which the tag then shows as plain text. With
     * {@code ended}, the badge is in an Ended table, where an approved request is no longer in
     * effect and is neutral ({@link StatusLabels#endedTone}).
     */
    @CheckForNull
    public String statusTone(@CheckForNull Object value, boolean ended) {
        if (!(value instanceof Enum<?> constant)) {
            return null;
        }
        return ended ? StatusLabels.endedTone(constant) : StatusLabels.tone(constant);
    }

    /**
     * #6 (Wave D, D3): the Run cell of a run record for {@code bc:runCell} ({@link RunCell}); the
     * job and run links follow the viewer's Item/Read (D-44). Reached through this action for the
     * same reason as {@link #pagerQuery}.
     */
    public RunCell runCell(RunRecord record) {
        return RunCell.of(record.getJobFullName(), record.getNumber(), record.getRunId(), record.getResult(),
                record.getAbortedBy());
    }

    /** #6 (Wave D, D3): the Run cell of an incident's run for {@code bc:runCell}, as {@link #runCell(RunRecord)}. */
    public RunCell incidentRunCell(Incident incident) {
        return RunCell.of(incident.getJobFullName(), 0, incident.getRunId(), incident.getResult(), null);
    }

    /** #6, #18.1 (Wave D, D3): the Parameters cell of a run record for {@code bc:parameters} ({@link ParameterLines}). */
    public ParameterLines parameterLines(@CheckForNull Map<String, String> parameters) {
        return ParameterLines.of(parameters);
    }

    /**
     * D-89: the words of the record export screens ({@link ExportScreens}): the status line of a
     * target's block, the read-only target table, the line under "Retention period" and the Manage
     * Jenkins warnings. Reached through this action for the same reason as {@link #pagerQuery}. Not
     * a getter, so it is no URL of this action; the views that call it are gated by their own page
     * (the Batch Control configuration, an administrative monitor).
     */
    public ExportScreens exportScreens() {
        return ExportScreens.current();
    }

    /**
     * D-86 (#7): the monitors whose findings the overview's "Administrator checks" section lists,
     * for an Overall/Administer holder only; empty for anyone else, so nobody else sees the
     * section. Each is listed while its condition holds ({@code isActivated()}), whether or not
     * it is enabled or dismissed on Manage Jenkins. Read-only: the section's controls post to the
     * monitors' own endpoints, which check Administer themselves.
     */
    public List<AdministrativeMonitor> getAdminCheckMonitors() {
        if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
            return List.of();
        }
        List<AdministrativeMonitor> out = new ArrayList<>();
        for (AdministrativeMonitor m : List.of(
                ExtensionList.lookupSingleton(BatchControlStrategyMonitor.class),
                ExtensionList.lookupSingleton(ConfigureWithoutGrantMonitor.class))) {
            if (m.isActivated()) {
                out.add(m);
            }
        }
        return out;
    }

    /** D-86 (#7): whether the viewer may see the "Administrator checks" section (Overall/Administer). */
    public boolean isAdminChecksVisible() {
        return Jenkins.get().hasPermission(Jenkins.ADMINISTER);
    }

    /** The tabs the viewer may open, with their open-item badges (overview page). */
    public List<SectionTabs.Tab> getTabs() {
        return SectionTabs.current();
    }

    /** Link predicates of the overview: each entry is shown only if it can be opened. */
    public SectionAccess getLinks() {
        return new SectionAccess();
    }

    /**
     * e2e-03 DEF-10: the Batch Control configuration page for a {@code BatchControl/Manage}
     * holder, who may not reach Manage Jenkins; {@code null} (no link) for anyone else, or while
     * the page is not shipped.
     */
    @CheckForNull
    public BatchControlConfigurationLink getConfigurationLink() {
        BatchControlConfigurationLink link =
                ExtensionList.lookup(BatchControlConfigurationLink.class).stream().findFirst().orElse(null);
        return link != null && link.isCanManage() && link.isPageAvailable() ? link : null;
    }

    /** Stapler: serves {@code /batch-control/requests/...}. */
    public RequestsSection getRequests() {
        return new RequestsSection();
    }

    /** Stapler: serves {@code /batch-control/activations/...}. */
    public ActivationsSection getActivations() {
        return new ActivationsSection();
    }

    /** Stapler: serves {@code /batch-control/grants/...}. */
    public GrantsSection getGrants() {
        return new GrantsSection();
    }

    /** Stapler: serves {@code /batch-control/changes/...}. */
    public ChangesSection getChanges() {
        return new ChangesSection();
    }

    /** Stapler: serves {@code /batch-control/dashboard/...}. */
    public DashboardSection getDashboard() {
        return new DashboardSection();
    }

    /** Stapler: serves {@code /batch-control/incidents/...}. */
    public IncidentsSection getIncidents() {
        return new IncidentsSection();
    }

    /** Stapler: serves {@code /batch-control/history/...}. */
    public HistorySection getHistory() {
        return new HistorySection();
    }

    /**
     * D-58c, for the batch-control-strategy monitor's view (reached there through
     * {@code app.getExtensionList}): the runs of the item named {@code itemFullName} replayed
     * under a permission window. Not a Stapler route (no {@code get}/{@code do} prefix); the
     * monitor is Administer-only, and the item is resolved as the viewer.
     */
    public List<ReplayedRuns.Row> markedRuns(String itemFullName) {
        return ReplayedRuns.of(itemFullName == null ? null : Jenkins.get().getItemByFullName(itemFullName));
    }

    /**
     * For refusal pages outside this action (reached through
     * {@code app.getExtensionList}, since {@code j:invokeStatic} cannot load plugin classes):
     * whether the viewer may open the Grants screen and submit a grant request. Not a Stapler
     * route (an {@code is} getter of a boolean is never dispatched to).
     */
    public boolean isCanRequestGrants() {
        return GrantRequestLinks.canRequest();
    }

    /**
     * Root-relative URL of the new grant request form prefilled for the item and the
     * action, or {@code null} when the viewer cannot see the item or it cannot carry a window.
     * Not a Stapler route (no {@code get}/{@code do} prefix).
     */
    @CheckForNull
    public String grantRequestUrl(String fullName, String action) {
        return GrantRequestLinks.url(fullName, action);
    }

    /**
     * For the batch-control-strategy monitor's view: the permission window that
     * recorded a change to the item (or a folder above it), or {@code null}. Not a Stapler route.
     */
    @CheckForNull
    public GuardInfo.Changed changedUnderGrant(String itemFullName) {
        return GuardInfo.changedUnder(itemFullName);
    }

    /**
     * For the monitor's {@code reviewed} view: what still guards the item after it
     * was marked as reviewed, or {@code null} when that is not true now. Not a Stapler route.
     */
    @CheckForNull
    public GuardInfo.Outcome reviewOutcome(String itemFullName) {
        return GuardInfo.reviewed(itemFullName);
    }
}
