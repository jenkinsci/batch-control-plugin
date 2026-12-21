package io.jenkins.plugins.batchcontrol.config;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Descriptor.FormException;
import hudson.model.ManagementLink;
import hudson.security.Permission;
import hudson.util.FormApply;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.ops.export.ExportStatus;
import io.jenkins.plugins.batchcontrol.ops.export.ExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.Store;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.time.YearMonth;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * e2e-03 DEF-10 (SPEC section 6, usability): {@code BatchControl/Manage} is enough to open and
 * save the Batch Control configuration. Core's system configuration page needs
 * {@code Overall/Manage}, which a {@code BatchControl/Manage} holder may not have, so the same
 * configuration is also served at {@code /batch-control-configuration/} (Jenkins resolves a
 * management link at the root URL too). It is listed on "Manage Jenkins" for users who can open
 * that page, and linked from the Batch Control page for everyone else holding the permission.
 *
 * <p>The form is the configuration's own {@code config.jelly}; saving goes through
 * {@link BatchControlGlobalConfiguration#configure}, so validation (DEF-08), the transactional
 * write and the toggle records are exactly those of the system configuration page.
 */
@Extension
@Restricted(NoExternalUse.class)
public class BatchControlConfigurationLink extends ManagementLink {

    /** URL of the page, relative to the Jenkins root (and to {@code /manage/}). */
    public static final String URL_NAME = "batch-control-configuration";

    /**
     * The entry is listed only once its page ({@code index.jelly}) is shipped, so the link can
     * never lead to a 404 (SPEC section 6).
     */
    @Override
    @CheckForNull
    public String getIconFileName() {
        return isPageAvailable() ? "symbol-shield-checkmark-outline plugin-ionicons-api" : null;
    }

    /** Whether the page's view exists (Jelly: the Batch Control page links here only then). */
    public boolean isPageAvailable() {
        return BatchControlConfigurationLink.class.getResource("BatchControlConfigurationLink/index.jelly") != null;
    }

    @Override
    public String getDisplayName() {
        return "Batch Control";
    }

    @Override
    public String getDescription() {
        return "Run and change control switches, approvers, timeouts, grant durations, incidents and retention.";
    }

    @Override
    public String getUrlName() {
        return URL_NAME;
    }

    @NonNull
    @Override
    public Permission getRequiredPermission() {
        return BatchControlPermissions.MANAGE;
    }

    @NonNull
    @Override
    public Category getCategory() {
        return Category.CONFIGURATION;
    }

    /** Whether the current user may open and save this page. */
    public boolean isCanManage() {
        return Jenkins.get().hasPermission(BatchControlPermissions.MANAGE);
    }

    /** Request attribute carrying the refused submission's draft (D-53, e2e-04 FD-03). */
    static final String DRAFT = BatchControlConfigurationLink.class.getName() + ".draft";

    /** Request attribute carrying the refusal message of the submission. */
    static final String SAVE_ERROR = BatchControlConfigurationLink.class.getName() + ".error";

    /**
     * The configuration the page edits (Jelly binds its fields to it). While a refused submission
     * is being answered, the submitted values instead (a detached draft that is never saved), so
     * the page keeps what the user typed and the field checks show the message next to the field.
     */
    public BatchControlGlobalConfiguration getConfiguration() {
        org.kohsuke.stapler.StaplerRequest2 req = org.kohsuke.stapler.Stapler.getCurrentRequest2();
        Object draft = req == null ? null : req.getAttribute(DRAFT);
        return draft instanceof BatchControlGlobalConfiguration
                ? (BatchControlGlobalConfiguration) draft : BatchControlGlobalConfiguration.get();
    }

    /** The refusal message of the submission being answered, or {@code null} (for the view). */
    @CheckForNull
    public String getSaveError() {
        org.kohsuke.stapler.StaplerRequest2 req = org.kohsuke.stapler.Stapler.getCurrentRequest2();
        Object error = req == null ? null : req.getAttribute(SAVE_ERROR);
        return error instanceof String ? (String) error : null;
    }

    /**
     * POST {@code configSubmit}: saves the form. An invalid value is refused by
     * {@link BatchControlGlobalConfiguration#configure} with a {@link FormException} naming the
     * field, and nothing is saved.
     */
    @RequirePOST
    public void doConfigSubmit(StaplerRequest2 req, StaplerResponse2 rsp)
            throws IOException, ServletException, FormException {
        Jenkins.get().checkPermission(BatchControlPermissions.MANAGE);
        BatchControlGlobalConfiguration configuration = getConfiguration();
        JSONObject json = req.getSubmittedForm();
        String key = configuration.getJsonSafeClassName();
        JSONObject section = json.has(key) ? json.getJSONObject(key) : json;
        try {
            configuration.configure(req, section);
        } catch (FormException e) {
            // D-53 / SPEC 6 usability: the refused form is shown again with the submitted values
            // (HTTP 400); nothing was saved.
            BatchControlGlobalConfiguration draft = BatchControlGlobalConfiguration.draftOf(req, section);
            if (draft == null) {
                throw e;
            }
            jakarta.servlet.RequestDispatcher view = req.getView(this, "index.jelly");
            if (view == null) {
                throw e; // S-25-06: no page to show it on; the plain refusal stands
            }
            req.setAttribute(DRAFT, draft);
            req.setAttribute(SAVE_ERROR, e.getMessage());
            rsp.setStatus(jakarta.servlet.http.HttpServletResponse.SC_BAD_REQUEST);
            view.forward(req, rsp);
            return;
        }
        FormApply.success(".").generateResponse(req, rsp, null);
    }

    // ---------------------------------------------------------------- record export actions (D-89)

    /**
     * Retry now (docs/DESIGN-RECORD-EXPORT.md section 8): the target's pending batch is sent at once
     * instead of after the backoff. It changes nothing else and is not recorded. 404 for a target
     * that is not saved.
     */
    @RequirePOST
    public HttpResponse doExportRetry(@QueryParameter String target) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        if (target == null || !RecordExporter.get().retry(target)) {
            return HttpResponses.notFound();
        }
        return HttpResponses.redirectTo(".");
    }

    /**
     * Resend from a month (design section 9): every cursor of the saved target goes back to the
     * month (or the oldest retained month if that is later) and a snapshot pass runs. Recorded as a
     * {@code CONFIG_CHANGE} naming the target and the month. 404 for a target that is not saved, or
     * whose writer has not started yet (Jenkins is still starting; security-42 S-42-09), 400 for a
     * month that is malformed or not retained.
     */
    @RequirePOST
    public HttpResponse doExportResend(@QueryParameter String target, @QueryParameter String month) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        RecordExporter exporter = RecordExporter.get();
        if (target == null || !exporter.isSaved(target)) {
            return HttpResponses.notFound();
        }
        YearMonth from = ExportTarget.parseMonth(month);
        if (from == null || !exporter.retainedMonths().contains(from)) {
            return HttpResponses.errorWithoutStack(400, "Choose a retained month, written YYYY-MM.");
        }
        try {
            exporter.resend(target, from);
        } catch (IllegalStateException e) {
            return HttpResponses.notFound();
        } catch (IllegalArgumentException e) {
            // retention deleted the month since it was checked
            return HttpResponses.errorWithoutStack(400, "Choose a retained month, written YYYY-MM.");
        }
        try {
            Store.get().appendChangeRecord(ChangeRecord.create(ChangeType.CONFIG_CHANGE,
                    BatchControlGlobalConfiguration.CONFIG_CHANGE_TARGET, Jenkins.getAuthentication2().getName(),
                    "Record export target " + target + ": resend from " + from));
        } catch (RuntimeException e) {
            java.util.logging.Logger.getLogger(BatchControlConfigurationLink.class.getName()).log(java.util.logging.Level.WARNING,
                    "Could not record the resend of a record export target: {0}", e.getClass().getName());
        }
        return HttpResponses.redirectTo(".");
    }

    /** The months a resend may start from (for the Resend dialog). */
    public java.util.List<YearMonth> getExportRetainedMonths() {
        return RecordExporter.get().retainedMonths();
    }

    /** The status of a configured target, or {@code null} (for the status line of its block). */
    @edu.umd.cs.findbugs.annotations.CheckForNull
    public ExportStatus exportStatus(String target) {
        return RecordExporter.get().status(target);
    }

    /** Month to the targets that keep it from retention (for the line below "Retention period"). */
    public java.util.Map<YearMonth, java.util.List<String>> getExportHeldMonths() {
        return RecordExporter.get().heldMonths();
    }
}
