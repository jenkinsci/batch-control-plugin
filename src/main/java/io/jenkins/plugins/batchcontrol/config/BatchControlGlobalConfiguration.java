package io.jenkins.plugins.batchcontrol.config;

import hudson.Extension;
import hudson.ExtensionList;
import hudson.BulkChange;
import hudson.Util;
import hudson.model.Descriptor;
import hudson.model.listeners.SaveableListener;
import hudson.security.Permission;
import hudson.util.FormValidation;
import io.jenkins.plugins.batchcontrol.Messages;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.ops.ChannelNotifier;
import io.jenkins.plugins.batchcontrol.ops.NotificationChannel;
import io.jenkins.plugins.batchcontrol.ops.export.ExportTarget;
import io.jenkins.plugins.batchcontrol.ops.export.RecordExporter;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.Store;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import jenkins.model.GlobalConfiguration;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;

/**
 * Global plugin configuration (SPEC section 5 keys and defaults). Nothing is active until an
 * administrator turns a switch on; toggling either switch writes a
 * {@code ChangeRecord(CONFIG_TOGGLE)} to the store (SPEC item 1).
 *
 * <p>e2e-03 DEF-08: the web form is validated before anything is bound. Each field has a
 * {@code doCheck*} method, so the message appears next to the field while typing, and
 * {@link #configure} refuses a submission holding an invalid value with a
 * {@link hudson.model.Descriptor.FormException} naming that field; nothing is saved then. The
 * setters (JCasC, scripts) still ignore non-positive values, so an invalid value can never be
 * persisted on any path.
 *
 * <p>e2e-03 DEF-10: {@code BatchControl/Manage} is enough to open and save this configuration
 * ({@link #getRequiredGlobalConfigPagePermission()}, and {@link BatchControlConfigurationLink} for
 * a holder who cannot open core's system configuration page).
 */
@Extension
@Symbol("batchControl")
@Restricted(NoExternalUse.class) // configured via the global form / JCasC, not a code-level API
public class BatchControlGlobalConfiguration extends GlobalConfiguration {

    private static final Logger LOGGER = Logger.getLogger(BatchControlGlobalConfiguration.class.getName());

    /** SPEC 11: the default results that open an incident. */
    static final List<String> DEFAULT_INCIDENT_RESULTS = List.of("FAILURE", "UNSTABLE");

    /** SPEC 11 / issue #91: the only results that may open an incident (ABORTED may be added). */
    static final List<String> INCIDENT_RESULT_NAMES = List.of("FAILURE", "UNSTABLE", "ABORTED");

    // volatile: read lock-free by the queue gate and the ACL on other threads; written under
    // this instance's monitor.
    private volatile boolean runControlEnabled;
    private volatile boolean changeControlEnabled;
    private List<String> approvers = new ArrayList<>();
    private boolean allowAdminSelfApproval = true;
    private int pendingTimeoutHours = 72;
    private int approvedRunTimeoutMinutes = 60;
    private List<Integer> grantDurationOptions = new ArrayList<>(Arrays.asList(15, 30, 60));
    private int maxGrantMinutes = 240;
    private List<String> incidentResults = new ArrayList<>(DEFAULT_INCIDENT_RESULTS);
    private int retentionMonths = 24;
    /** D-36: send notification e-mail through Mailer (off by default, so an upgrade changes nothing). */
    private boolean emailNotifications;
    /** D-36: how long before an expiry the EXPIRING / GRANT_EXPIRING notification fires. */
    private int notifyBeforeExpiryMinutes = 10;
    /**
     * D-88: the chat and webhook channels; empty by default, so an upgrade sends nothing. Replaced as
     * a whole (never changed in place), so the dispatcher thread reads it without the monitor.
     */
    private volatile List<NotificationChannel> notificationChannels = new ArrayList<>();
    /**
     * D-89: the record export targets; empty by default, so an upgrade writes no outbox and opens
     * no connection. Replaced as a whole (never changed in place).
     */
    private volatile List<ExportTarget> exportTargets = new ArrayList<>();

    /**
     * D-89: the target list the last save applied (the loaded one at startup). A name in the list
     * that is not here is new: the next save applies its start point (design section 9).
     */
    private transient volatile List<ExportTarget> appliedExportTargets = new ArrayList<>();

    /**
     * Set only on the throw-away copy {@link #configure} binds the form into. On a candidate
     * the switch setters are plain assignments: no toggle record and no side effect happen until
     * the bound state has been written to disk.
     */
    private transient boolean candidate;

    public BatchControlGlobalConfiguration() {
        load();
    }

    /** Detached copy for transactional binding; never registered, never loaded from disk. */
    private BatchControlGlobalConfiguration(BatchControlGlobalConfiguration source) {
        this.candidate = true;
        copyFrom(source);
    }

    /**
     * A detached copy of this configuration with {@code json} bound onto it, for re-showing a
     * refused form with what the user typed (D-53). Never registered, saved or used for any
     * decision; {@code null} when the submission cannot even be bound (then the plain refusal
     * stands).
     */
    @edu.umd.cs.findbugs.annotations.CheckForNull
    static BatchControlGlobalConfiguration draftOf(StaplerRequest2 req, JSONObject json) {
        try {
            BatchControlGlobalConfiguration draft = new BatchControlGlobalConfiguration(get());
            JSONObject form = normalizeListFields(json);
            boolean channelsSubmitted = channelsSubmitted(form);
            Object channels = form.remove(CHANNELS_KEY);
            boolean targetsSubmitted = exportTargetsSubmitted(form);
            Object targets = form.remove(EXPORT_TARGETS_KEY);
            req.bindJSON(draft, form);
            if (mayConfigureChannels() && channelsSubmitted) {
                try {
                    draft.notificationChannels = channelsOf(req, channels);
                } catch (FormException | RuntimeException e) {
                    LOGGER.log(Level.FINE, "Could not bind the channels of the refused configuration form", e);
                }
            }
            if (mayConfigureChannels() && targetsSubmitted) {
                try {
                    draft.exportTargets = exportTargetsOf(req, targets);
                } catch (FormException | RuntimeException e) {
                    LOGGER.log(Level.FINE, "Could not bind the record export targets of the refused configuration form", e);
                }
            }
            return draft;
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not bind the refused configuration form for re-display", e);
            return null;
        }
    }

    /**
     * Issue #91: a value stored before the upgrade may hold SUCCESS or NOT_BUILT, which cannot open
     * an incident (SPEC 11). They are dropped once, here on read, with one warning naming them; the
     * allowed names keep their order, and with none left the default [FAILURE, UNSTABLE] applies.
     * The next save stores the cleaned value.
     */
    @Override
    public synchronized void load() {
        List<NotificationChannel> previousChannels = channels();
        super.load();
        if (!previousChannels.isEmpty()) {
            // D-88 A5, R2: a reload from disk replaces the channel list like a save does (never at
            // construction, when the list is still empty).
            ChannelNotifier.channelsReplaced(previousChannels, channels());
        }
        // D-89: the loaded targets exist already; none of them is new.
        appliedExportTargets = new ArrayList<>(targets());
        if (!candidate) {
            RecordExporter.get().configurationLoaded(targets());
        }
        List<String> stored = incidentResults == null ? List.of() : incidentResults;
        List<String> kept = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        for (String name : stored) {
            if (name == null) {
                continue;
            }
            String upper = name.trim().toUpperCase(Locale.ROOT);
            if (INCIDENT_RESULT_NAMES.contains(upper)) {
                kept.add(upper);
            } else {
                dropped.add(name);
            }
        }
        if (kept.isEmpty()) {
            kept.addAll(DEFAULT_INCIDENT_RESULTS);
        }
        if (!dropped.isEmpty()) {
            LOGGER.log(Level.WARNING, "The stored setting ''Results that open an incident'' held {0}, which cannot"
                    + " open an incident; they were dropped and the setting now reads {1}. Only FAILURE, UNSTABLE"
                    + " and ABORTED are allowed; the next save stores the cleaned value.",
                    new Object[] {dropped, kept});
        }
        incidentResults = kept;
    }

    /** S-25-06: a detached draft or candidate is never written to {@code config.xml}. */
    @Override
    public synchronized void save() {
        if (candidate || BulkChange.contains(this)) {
            return;
        }
        // D-89 (design section 9, "Applied once"): the save that adds a target applies its start
        // point, writing the first cursor before the configuration that names the target.
        List<ExportTarget> before = new ArrayList<>(appliedExportTargets);
        List<ExportTarget> after = targets();
        RecordExporter.get().writeFirstCursors(addedTargets(before, after));
        super.save();
        applyExportTargets(before, after);
        String changes = describeTargetChanges(before, after);
        if (!changes.isEmpty()) {
            recordConfigChange(changes);
        }
    }

    public static BatchControlGlobalConfiguration get() {
        return ExtensionList.lookupSingleton(BatchControlGlobalConfiguration.class);
    }

    @Override
    public String getDisplayName() {
        return Messages.BatchControlGlobalConfiguration_DisplayName();
    }

    /**
     * The form submission is a transaction. The form is bound into a detached copy (the
     * setters still validate), the copy is written to {@code config.xml}, and only after that
     * write succeeded is the new state applied to this instance, followed by the CONFIG_TOGGLE
     * records and the side effects (cache invalidation, revoking active grants when change control
     * goes off). If the write fails nothing in memory has changed and the error is surfaced.
     */
    /**
     * e2e-03 DEF-10: this section is shown and saved for {@code BatchControl/Manage} holders
     * (implied by {@code Overall/Administer}) rather than for administrators only.
     */
    @Override
    public Permission getRequiredGlobalConfigPagePermission() {
        return BatchControlPermissions.MANAGE;
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        // e2e-03 DEF-08: an invalid value refuses the whole submission, before anything is bound.
        // S-25-02: validation (which may ask a slow security realm) runs before the monitor is
        // taken, so it never holds up the switch setters; binding, write and apply stay one
        // transaction under the monitor.
        JSONObject form = normalizeListFields(json);
        validate(form);
        validateApprovers(form);
        // D-88: the channel list is never bound by bindJSON. Only an Overall/Administer holder's
        // submission replaces it; for anyone else (a BatchControl/Manage holder) it stays as stored,
        // whatever the submission carries. R1: so does a submission that carries no channel list
        // (neither the list nor the page's marker that it showed one).
        boolean channelsSubmitted = channelsSubmitted(form);
        Object submittedChannels = form.remove(CHANNELS_KEY);
        List<NotificationChannel> channels = null;
        if (mayConfigureChannels() && channelsSubmitted) {
            channels = channelsOf(req, submittedChannels);
            ChannelProblem problem = channelsProblem(channels);
            if (problem != null) {
                throw new FormException(problem.message(), problem.field());
            }
        }
        // D-89: the record export targets follow the same rules as the channels: only an
        // Overall/Administer holder's submission that carries the list (or its marker) replaces it.
        boolean targetsSubmitted = exportTargetsSubmitted(form);
        Object submittedTargets = form.remove(EXPORT_TARGETS_KEY);
        List<ExportTarget> targets = null;
        if (mayConfigureChannels() && targetsSubmitted) {
            targets = exportTargetsOf(req, submittedTargets);
            keepStartPoints(targets, appliedExportTargets);
            TargetProblem problem = exportTargetsProblem(targets);
            if (problem != null) {
                throw new FormException(problem.message(), problem.field());
            }
        }
        boolean recordingTurnedOn;
        synchronized (this) {
            boolean wasRecording = isRecording();
            bindWriteApply(req, form, channels, targets);
            recordingTurnedOn = !wasRecording && isRecording();
        }
        if (recordingTurnedOn) {
            seedSnapshots();
        }
        return true;
    }

    /** Whether change recording is active: either switch on (SPEC item 9, D-13). */
    private boolean isRecording() {
        return runControlEnabled || changeControlEnabled;
    }

    /**
     * SPEC item 9: recording has just become active, so the snapshot of every item that exists now
     * is brought up to date (nothing kept them current while recording was off) and becomes the
     * diff baseline its next change is compared with. Called once the new state is applied and
     * outside this instance's monitor, so a long refresh never holds up the switches. Never throws.
     */
    private static void seedSnapshots() {
        try {
            io.jenkins.plugins.batchcontrol.ops.SnapshotSeeding.recordingTurnedOn();
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not seed the configuration snapshots after change recording was turned on", e);
        }
    }

    /**
     * @param channels the submitted channel list, or {@code null} to keep the stored one (a save by
     *                 a user without Overall/Administer, D-88)
     */
    private boolean bindWriteApply(StaplerRequest2 req, JSONObject form,
                                   @edu.umd.cs.findbugs.annotations.CheckForNull List<NotificationChannel> channels,
                                   @edu.umd.cs.findbugs.annotations.CheckForNull List<ExportTarget> targets)
            throws FormException {
        BatchControlGlobalConfiguration bound = new BatchControlGlobalConfiguration(this);
        req.bindJSON(bound, form);
        if (channels != null) {
            bound.notificationChannels = new ArrayList<>(channels);
        }
        if (targets != null) {
            bound.exportTargets = new ArrayList<>(targets);
        }
        // S-26-02: the empty-list rule again on the bound state, under the monitor (no realm call),
        // so a switch turned on meanwhile cannot leave the instance without approvers.
        if (bound.approvers.isEmpty() && (bound.runControlEnabled || bound.changeControlEnabled)) {
            throw new FormException(LABEL_APPROVERS + ": at least one approver is required while run control"
                    + " or change control is on.", "approversText");
        }
        // D-89: a new target's first cursor is written before the configuration that names it.
        List<ExportTarget> appliedBefore = new ArrayList<>(appliedExportTargets);
        RecordExporter.get().writeFirstCursors(addedTargets(appliedBefore, bound.targets()));
        try {
            bound.writeConfigFile();
        } catch (IOException e) {
            RecordExporter.get().saveFailed();
            LOGGER.log(Level.WARNING, "Failed to save the Batch Control configuration; nothing was applied", e);
            throw new FormException("The Batch Control configuration could not be saved, so no "
                    + "change was applied: " + e.getMessage(), e, "");
        }
        boolean previousRun = runControlEnabled;
        boolean previousChange = changeControlEnabled;
        List<NotificationChannel> previousChannels = channels();
        String changes = describeChanges(this, bound);
        copyFrom(bound);
        SaveableListener.fireOnChange(this, getConfigFile());
        afterSwitchesChanged(previousRun, previousChange);
        if (channels != null) {
            // D-88 A5, R2: a removed, renamed or changed channel's queued deliveries stop here.
            ChannelNotifier.channelsReplaced(previousChannels, channels());
        }
        applyExportTargets(appliedBefore, targets());
        if (!changes.isEmpty()) {
            recordConfigChange(changes);
        }
        return true;
    }

    // ---------------------------------------------------------------- switches

    public boolean isRunControlEnabled() {
        return runControlEnabled;
    }

    /**
     * Direct switch change (JCasC, script console). D-42 / security-09 S-01: this never fails
     * the caller. The new value is applied in memory, the toggle record and side effects follow,
     * and the configuration is then persisted; a failed write is logged at SEVERE and swallowed,
     * so a boot-time JCasC apply cannot abort startup and a switch JCasC turns on is on. The web
     * form path ({@link #configure}) stays transactional.
     */
    public void setRunControlEnabled(boolean enabled) {
        if (this.runControlEnabled == enabled) {
            return;
        }
        if (this.candidate) {
            this.runControlEnabled = enabled;
            return;
        }
        boolean recordingTurnedOn;
        synchronized (this) {
            boolean previousRun = this.runControlEnabled;
            if (previousRun == enabled) {
                return;
            }
            boolean wasRecording = isRecording();
            this.runControlEnabled = enabled;
            afterSwitchesChanged(previousRun, this.changeControlEnabled);
            persistBestEffort();
            recordingTurnedOn = !wasRecording && isRecording();
        }
        if (recordingTurnedOn) {
            seedSnapshots();
        }
    }

    public boolean isChangeControlEnabled() {
        return changeControlEnabled;
    }

    /**
     * S-15: turning change control off is a kill switch, not just a stop on new windows. Setting
     * the field false makes {@code security.GrantAwareACL} stop consulting grants immediately, and
     * the revocation in {@link #afterSwitchesChanged} closes the windows that are already open, so
     * they cannot come back to life when the switch is turned on again.
     *
     * <p>The accepted cost, and the owner's deliberate choice: every change that is underway inside
     * a permission window right now is cut off with no warning. A switch that instead left windows
     * quietly conferring {@code Item/Configure} for up to {@code maxGrantMinutes} afterwards was
     * judged the worse of the two, so long as the cut is recorded — which
     * {@code GrantService#revokeAllActive} does, one {@code GRANT_REVOKE} record per closed window.
     *
     * <p>On the form path the revocation runs only once the new value is durable; per D-42 a
     * direct call revokes even if persisting then fails (revocation only removes permissions).
     */
    public void setChangeControlEnabled(boolean enabled) {
        if (this.changeControlEnabled == enabled) {
            return;
        }
        if (this.candidate) {
            this.changeControlEnabled = enabled;
            return;
        }
        boolean recordingTurnedOn;
        synchronized (this) {
            boolean previousChange = this.changeControlEnabled;
            if (previousChange == enabled) {
                return;
            }
            boolean wasRecording = isRecording();
            this.changeControlEnabled = enabled;
            afterSwitchesChanged(this.runControlEnabled, previousChange);
            persistBestEffort();
            recordingTurnedOn = !wasRecording && isRecording();
        }
        if (recordingTurnedOn) {
            seedSnapshots();
        }
    }

    /**
     * D-42: persists after a direct switch change. A write failure is logged at SEVERE and does
     * not throw; the in-memory value stays applied.
     */
    private void persistBestEffort() {
        try {
            writeConfigFile();
            SaveableListener.fireOnChange(this, getConfigFile());
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE, "Failed to save the Batch Control configuration after a switch "
                    + "change; the change is applied in memory but will not survive a restart", e);
        }
    }

    /**
     * Toggle records and side effects of a switch change (on the form path only after the
     * new state is on disk; D-42: on a direct setter call before the best-effort write). The toggle record is written before the revocations, so the audit
     * history reads in causal order: the switch went off, and then these windows were closed.
     *
     * <p>R3-01: never throws. The switch is already applied when this runs; a toggle record that
     * cannot be written is logged ({@link #recordToggle}) and the revocation still runs, and so do
     * the form's CONFIG_CHANGE record and the setter's persistence after it. A revocation that
     * fails as a whole is logged at SEVERE: the windows confer nothing while change control is off
     * ({@code GrantAwareACL}), and the switch change stands.
     */
    private void afterSwitchesChanged(boolean previousRun, boolean previousChange) {
        if (previousRun != this.runControlEnabled) {
            recordToggle("runControlEnabled", previousRun, this.runControlEnabled);
        }
        if (previousChange != this.changeControlEnabled) {
            recordToggle("changeControlEnabled", previousChange, this.changeControlEnabled);
            // S-05: the standing-permission warning caches its expensive scan; a toggle must show
            // the fresh state on the next admin page render, not after the TTL.
            io.jenkins.plugins.batchcontrol.ops.ConfigureWithoutGrantMonitor.invalidateCache();
            if (!this.changeControlEnabled) {
                try {
                    io.jenkins.plugins.batchcontrol.security.GrantService.get().revokeAllActive();
                } catch (RuntimeException e) {
                    LOGGER.log(Level.SEVERE, "Change control was turned off, but revoking the active permission"
                            + " windows failed; they confer nothing while change control is off, and an administrator"
                            + " must revoke them before turning it on again", e);
                }
            }
        }
    }

    /** Writes this instance to {@code config.xml}, throwing instead of logging on failure. */
    private void writeConfigFile() throws IOException {
        getConfigFile().write(this);
    }

    /** Copies every persisted setting from {@code source} (lists are copied, not shared). */
    private void copyFrom(BatchControlGlobalConfiguration source) {
        this.runControlEnabled = source.runControlEnabled;
        this.changeControlEnabled = source.changeControlEnabled;
        this.approvers = new ArrayList<>(source.approvers);
        this.allowAdminSelfApproval = source.allowAdminSelfApproval;
        this.pendingTimeoutHours = source.pendingTimeoutHours;
        this.approvedRunTimeoutMinutes = source.approvedRunTimeoutMinutes;
        this.grantDurationOptions = new ArrayList<>(source.grantDurationOptions);
        this.maxGrantMinutes = source.maxGrantMinutes;
        this.incidentResults = new ArrayList<>(source.incidentResults);
        this.retentionMonths = source.retentionMonths;
        this.emailNotifications = source.emailNotifications;
        this.notifyBeforeExpiryMinutes = source.notifyBeforeExpiryMinutes;
        this.notificationChannels = new ArrayList<>(source.channels());
        this.exportTargets = new ArrayList<>(source.targets());
    }

    /** The {@code target} of a {@link ChangeType#CONFIG_CHANGE} record (D-52). */
    public static final String CONFIG_CHANGE_TARGET = "batch-control-configuration";

    /**
     * D-52: every field besides the two switches that differs between {@code before} and
     * {@code after}, as {@code "label: old -> new"} joined by {@code "; "} (the approver list in
     * full); {@code ""} when nothing changed.
     */
    static String describeChanges(BatchControlGlobalConfiguration before, BatchControlGlobalConfiguration after) {
        List<String> changes = new ArrayList<>();
        diff(changes, "approvers", before.approvers, after.approvers);
        diff(changes, "allowAdminSelfApproval", before.allowAdminSelfApproval, after.allowAdminSelfApproval);
        diff(changes, "pendingTimeoutHours", before.pendingTimeoutHours, after.pendingTimeoutHours);
        diff(changes, "approvedRunTimeoutMinutes", before.approvedRunTimeoutMinutes, after.approvedRunTimeoutMinutes);
        diff(changes, "grantDurationOptions", before.grantDurationOptions, after.grantDurationOptions);
        diff(changes, "maxGrantMinutes", before.maxGrantMinutes, after.maxGrantMinutes);
        diff(changes, "incidentResults", before.incidentResults, after.incidentResults);
        diff(changes, "retentionMonths", before.retentionMonths, after.retentionMonths);
        diff(changes, "emailNotifications", before.emailNotifications, after.emailNotifications);
        diff(changes, "notifyBeforeExpiryMinutes", before.notifyBeforeExpiryMinutes, after.notifyBeforeExpiryMinutes);
        // D-88: each channel by type, name, credential ids, folder, events, includeReason and
        // mentionGroupId; a channel holds credential ids only, so no URL or secret can appear here.
        diff(changes, "notificationChannels", describeChannels(before.channels()), describeChannels(after.channels()));
        // D-89 (design section 8, security-42 S-42-04): each added, removed or changed target by kind
        // and name, a new one with its start point, a changed one with the names of the changed
        // fields only; no host, port, database, schema, TLS mode, credential id, URL or secret.
        String targets = ExportTarget.describeChanges(before.targets(), after.targets());
        if (!targets.isEmpty()) {
            changes.add("exportTargets: " + targets);
        }
        return String.join("; ", changes);
    }

    private static void diff(List<String> changes, String field, Object before, Object after) {
        if (!java.util.Objects.equals(before, after)) {
            changes.add(field + ": " + before + " -> " + after);
        }
    }

    /**
     * D-52: one {@link ChangeType#CONFIG_CHANGE} record for the save. Written after the new state is
     * durable; a store failure is logged and does not undo the save (as for the toggle records).
     */
    private static void recordConfigChange(String changes) {
        try {
            Store.get().appendChangeRecord(ChangeRecord.create(ChangeType.CONFIG_CHANGE, CONFIG_CHANGE_TARGET,
                    Jenkins.getAuthentication2().getName(), "Batch Control configuration changed: " + changes));
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not record the Batch Control configuration change: " + changes, e);
        }
    }

    /**
     * The CONFIG_TOGGLE record of a switch change. R3-01: a record that cannot be written (the
     * change log unwritable, for one) is logged at SEVERE and never stops or reverses the switch
     * change, its revocations or the save that follow: the switch is what protects, the record only
     * reports it.
     */
    private static void recordToggle(String key, boolean previous, boolean current) {
        String user = Jenkins.getAuthentication2().getName();
        try {
            Store.get().appendChangeRecord(
                    ChangeRecord.create(ChangeType.CONFIG_TOGGLE, key, user, previous + " -> " + current));
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE, "Could not record the switch change " + key + ": " + previous + " -> " + current
                    + " by '" + user + "'; the change is in effect all the same", e);
        }
    }

    // ---------------------------------------------------------------- approvers

    public List<String> getApprovers() {
        return new ArrayList<>(approvers);
    }

    public void setApprovers(List<String> approvers) {
        // S-26-03: stored de-duplicated (first occurrence wins), as validated.
        this.approvers = new ArrayList<>(new java.util.LinkedHashSet<>(sanitizeStrings(approvers)));
    }

    public String getApproversText() {
        return String.join("\n", approvers);
    }

    public void setApproversText(String text) {
        this.approvers = new ArrayList<>(new java.util.LinkedHashSet<>(parseStrings(text))); // S-26-03
    }

    public boolean isAllowAdminSelfApproval() {
        return allowAdminSelfApproval;
    }

    public void setAllowAdminSelfApproval(boolean allowAdminSelfApproval) {
        this.allowAdminSelfApproval = allowAdminSelfApproval;
    }

    // ---------------------------------------------------------------- timeouts and limits

    public int getPendingTimeoutHours() {
        return pendingTimeoutHours;
    }

    public void setPendingTimeoutHours(int pendingTimeoutHours) {
        if (pendingTimeoutHours > 0) {
            this.pendingTimeoutHours = pendingTimeoutHours;
        }
    }

    public int getApprovedRunTimeoutMinutes() {
        return approvedRunTimeoutMinutes;
    }

    public void setApprovedRunTimeoutMinutes(int approvedRunTimeoutMinutes) {
        if (approvedRunTimeoutMinutes > 0) {
            this.approvedRunTimeoutMinutes = approvedRunTimeoutMinutes;
        }
    }

    public List<Integer> getGrantDurationOptions() {
        return new ArrayList<>(grantDurationOptions);
    }

    public void setGrantDurationOptions(List<Integer> grantDurationOptions) {
        List<Integer> sanitized = new ArrayList<>();
        if (grantDurationOptions != null) {
            for (Integer option : grantDurationOptions) {
                if (option != null && option > 0) {
                    sanitized.add(option);
                }
            }
        }
        if (!sanitized.isEmpty()) {
            this.grantDurationOptions = sanitized;
        }
    }

    public String getGrantDurationOptionsText() {
        return grantDurationOptions.stream().map(String::valueOf).collect(Collectors.joining(", "));
    }

    public void setGrantDurationOptionsText(String text) {
        List<Integer> parsed = new ArrayList<>();
        for (String token : parseStrings(text)) {
            try {
                parsed.add(Integer.parseInt(token));
            } catch (NumberFormatException ignored) {
                // Invalid entries are dropped; validation keeps only positive numbers below.
            }
        }
        setGrantDurationOptions(parsed);
    }

    public int getMaxGrantMinutes() {
        return maxGrantMinutes;
    }

    public void setMaxGrantMinutes(int maxGrantMinutes) {
        if (maxGrantMinutes > 0) {
            this.maxGrantMinutes = maxGrantMinutes;
        }
    }

    // ---------------------------------------------------------------- incidents and retention

    public List<String> getIncidentResults() {
        return new ArrayList<>(incidentResults);
    }

    public void setIncidentResults(List<String> incidentResults) {
        List<String> sanitized = new ArrayList<>();
        for (String result : sanitizeStrings(incidentResults)) {
            // Build results are upper case (hudson.model.Result); "failure" means FAILURE.
            String upper = result.toUpperCase(Locale.ROOT);
            // Issue #91: SUCCESS, NOT_BUILT and unknown names never open an incident (JCasC, scripts).
            if (INCIDENT_RESULT_NAMES.contains(upper)) {
                sanitized.add(upper);
            } else {
                LOGGER.log(Level.WARNING, "Ignoring ''{0}'' for ''Results that open an incident''; only FAILURE,"
                        + " UNSTABLE and ABORTED are allowed", result);
            }
        }
        if (!sanitized.isEmpty()) {
            this.incidentResults = sanitized;
        }
    }

    public String getIncidentResultsText() {
        return String.join(", ", incidentResults);
    }

    public void setIncidentResultsText(String text) {
        setIncidentResults(parseStrings(text));
    }

    public int getRetentionMonths() {
        return retentionMonths;
    }

    public void setRetentionMonths(int retentionMonths) {
        if (retentionMonths > 0) {
            this.retentionMonths = retentionMonths;
        }
    }

    // ---------------------------------------------------------------- notifications (D-36)

    public boolean isEmailNotifications() {
        return emailNotifications;
    }

    @DataBoundSetter
    public void setEmailNotifications(boolean emailNotifications) {
        this.emailNotifications = emailNotifications;
    }

    public int getNotifyBeforeExpiryMinutes() {
        return notifyBeforeExpiryMinutes;
    }

    @DataBoundSetter
    public void setNotifyBeforeExpiryMinutes(int notifyBeforeExpiryMinutes) {
        if (notifyBeforeExpiryMinutes > 0) {
            this.notifyBeforeExpiryMinutes = notifyBeforeExpiryMinutes;
        }
    }

    /**
     * Whether the Mailer plugin is installed and active; the configuration page shows the
     * {@code emailNotifications} option only then (D-36).
     */
    public boolean isMailerAvailable() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null) {
            return false;
        }
        hudson.PluginWrapper mailer = jenkins.getPluginManager().getPlugin("mailer");
        return mailer != null && mailer.isActive();
    }

    // ---------------------------------------------------------------- chat and webhook channels (D-88)

    /** The form key (and JCasC attribute) of the channel list. */
    static final String CHANNELS_KEY = "notificationChannels";

    /**
     * R1: the form key of the hidden marker the page sends while it shows the editable channel
     * list; never bound or stored.
     */
    static final String CHANNELS_SHOWN_KEY = "notificationChannelsShown";

    /** The label of the channel section in validation messages. */
    static final String LABEL_CHANNELS = "Chat and webhook notifications";

    /** The configured chat and webhook channels; never {@code null}, empty by default. */
    public List<NotificationChannel> getNotificationChannels() {
        return new ArrayList<>(channels());
    }

    /**
     * Replaces the channel list (JCasC, scripts). {@code null} is an empty list and {@code null}
     * entries are dropped. The web form does not come through here: {@link #configure} replaces the
     * list only for an {@code Overall/Administer} holder, with the same checks.
     *
     * @throws IllegalArgumentException when a channel has no name, two channels have the same
     *                                  (trimmed, case-sensitive) name (D-88 A1), a channel has no
     *                                  credential or a Slack user group id is not one (R4); the
     *                                  message names the channel. The list is then unchanged, and a
     *                                  JCasC import fails with this message
     */
    @DataBoundSetter
    public void setNotificationChannels(List<NotificationChannel> notificationChannels) {
        List<NotificationChannel> sanitized = new ArrayList<>();
        if (notificationChannels != null) {
            for (NotificationChannel channel : notificationChannels) {
                if (channel != null) {
                    sanitized.add(channel);
                }
            }
        }
        ChannelProblem problem = channelsProblem(sanitized);
        if (problem != null) {
            throw new IllegalArgumentException(problem.message());
        }
        List<NotificationChannel> previous = channels();
        this.notificationChannels = sanitized;
        if (!candidate) {
            // D-88 A5, R2: a removed, renamed or changed channel's queued deliveries stop here.
            ChannelNotifier.channelsReplaced(previous, sanitized);
        }
    }

    /** A refused channel list: the message, and the form field it is shown next to. */
    record ChannelProblem(String message, String field) {
    }

    /**
     * The one check of a channel list, for the form save and for {@link #setNotificationChannels}
     * (JCasC, scripts) alike (R6), channel by channel in the page's order:
     * <ul>
     *   <li>D-88 A1 (spec review B-1, m-5; security-41 S-41-03): executors and the failure monitor
     *       are keyed by channel name, so every channel needs a name and no two may share one
     *       (compared trimmed and case-sensitively). A duplicate names both positions (UX-3);</li>
     *   <li>R4: every channel needs the credential holding its webhook URL, and a Slack user group
     *       id must be {@code S} followed by up to 19 uppercase letters and digits.</li>
     * </ul>
     * Returns the first problem, or {@code null}.
     */
    @edu.umd.cs.findbugs.annotations.CheckForNull
    static ChannelProblem channelsProblem(List<NotificationChannel> channels) {
        Map<String, Integer> firstPosition = new HashMap<>();
        int position = 0;
        for (NotificationChannel channel : channels) {
            position++;
            String name = Util.fixEmptyAndTrim(channel.getName());
            if (name == null) {
                return new ChannelProblem(blankNameMessage(position), "name");
            }
            Integer first = firstPosition.putIfAbsent(name, position);
            if (first != null) {
                return new ChannelProblem(duplicateNameMessage(first, position, name), "name");
            }
            String which = "channel " + position + " ('" + name + "')";
            if (Util.fixEmptyAndTrim(channel.getCredentialsId()) == null) {
                return new ChannelProblem(LABEL_CHANNELS + ": " + which + " needs a credential holding the webhook URL.",
                        "credentialsId");
            }
            if (channel instanceof SlackChannel) {
                String mention = ((SlackChannel) channel).getMentionGroupId();
                if (mention != null && !SlackChannel.isValidMentionGroupId(mention)) {
                    return new ChannelProblem(LABEL_CHANNELS + ": " + which + ": '" + mention + "' is not a Slack user"
                            + " group id. It starts with S followed by up to 19 uppercase letters and digits, for"
                            + " example S0614TZR7.", "mentionGroupId");
                }
            }
        }
        return null;
    }

    static String blankNameMessage(int position) {
        return LABEL_CHANNELS + ": channel " + position + " needs a name.";
    }

    /** UX-3: {@code first} and {@code second} are 1-based positions on the page. */
    static String duplicateNameMessage(int first, int second, String name) {
        return LABEL_CHANNELS + ": channels " + first + " and " + second + " are both named '" + name
                + "'. Each channel needs a name of its own.";
    }

    private List<NotificationChannel> channels() {
        List<NotificationChannel> channels = notificationChannels;
        return channels == null ? Collections.emptyList() : channels;
    }

    /**
     * Whether the current user may add, change or remove channels: {@code Overall/Administer} only
     * (D-88). The configuration page shows the list read-only to everyone else.
     */
    public boolean isNotificationChannelsEditable() {
        return mayConfigureChannels();
    }

    private static boolean mayConfigureChannels() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        return jenkins != null && jenkins.hasPermission(Jenkins.ADMINISTER);
    }

    /**
     * R1: whether a submission carries a channel list: the list itself under {@link #CHANNELS_KEY}
     * (an object, an array or JSON null), or the page's {@link #CHANNELS_SHOWN_KEY} marker, which
     * says an editable list was shown, so no list means its last channel was deleted. Without
     * either (a partial submission) the stored list is kept, like every other field the submission
     * does not carry. The marker is removed from {@code form} here, so it is never bound or stored.
     */
    private static boolean channelsSubmitted(JSONObject form) {
        boolean shown = form.remove(CHANNELS_SHOWN_KEY) != null;
        return form.has(CHANNELS_KEY) || shown;
    }

    /**
     * The channels of a submission: the hetero list under {@link #CHANNELS_KEY}, one object or an
     * array; no value is an empty list (as for every hetero list in Jenkins, the page sends nothing
     * once the last channel is deleted).
     */
    private static List<NotificationChannel> channelsOf(StaplerRequest2 req, Object submitted) throws FormException {
        if (submitted == null || submitted instanceof net.sf.json.JSONNull) {
            return new ArrayList<>();
        }
        List<NotificationChannel> channels = new ArrayList<>();
        for (NotificationChannel channel
                : Descriptor.newInstancesFromHeteroList(req, submitted, NotificationChannel.all())) {
            if (channel != null) {
                channels.add(channel);
            }
        }
        return channels;
    }

    // ---------------------------------------------------------------- record export targets (D-89)

    /** The form key (and JCasC attribute) of the target list. */
    static final String EXPORT_TARGETS_KEY = "exportTargets";

    /** The form key of the marker the page sends while it shows the editable target list; never bound or stored. */
    static final String EXPORT_TARGETS_SHOWN_KEY = "exportTargetsShown";

    /** The label of the target section in validation messages. */
    static final String LABEL_EXPORT = "Record export";

    /** The configured record export targets; never {@code null}, empty by default. */
    public List<ExportTarget> getExportTargets() {
        return new ArrayList<>(targets());
    }

    /**
     * Replaces the target list (JCasC, scripts); the next save applies it (a new target's start
     * point, a removed target's hold). {@code null} is an empty list and {@code null} entries are
     * dropped. A target that keeps its name keeps the start point it was created with.
     *
     * @throws IllegalArgumentException when a target is refused (contract section 2: name, schema,
     *                                  start month, TLS to a host that is not a loopback address,
     *                                  a webhook without a signing secret or with a URL that is
     *                                  neither https nor http to a loopback address); the stored list
     *                                  is then unchanged, and a JCasC import fails with the message
     */
    @DataBoundSetter
    public void setExportTargets(List<ExportTarget> exportTargets) {
        List<ExportTarget> sanitized = new ArrayList<>();
        if (exportTargets != null) {
            for (ExportTarget target : exportTargets) {
                if (target != null) {
                    sanitized.add(target);
                }
            }
        }
        keepStartPoints(sanitized, appliedExportTargets);
        TargetProblem problem = exportTargetsProblem(sanitized);
        if (problem != null) {
            throw new IllegalArgumentException(problem.message());
        }
        this.exportTargets = sanitized;
    }

    /** Whether the current user may add, change or remove targets: {@code Overall/Administer} only (D-89). */
    public boolean isExportTargetsEditable() {
        return mayConfigureChannels();
    }

    /** The kinds the "Add target" menu offers (the database kind only with the PostgreSQL API plugin). */
    public List<hudson.model.Descriptor<ExportTarget>> getExportTargetDescriptors() {
        return ExportTarget.availableDescriptors();
    }

    /** A refused target list: the message, and the form field it is shown next to. */
    record TargetProblem(String message, String field) {
    }

    /** The one check of a target list, for the form save and for {@link #setExportTargets} alike. */
    @edu.umd.cs.findbugs.annotations.CheckForNull
    static TargetProblem exportTargetsProblem(List<ExportTarget> targets) {
        Map<String, Integer> firstPosition = new HashMap<>();
        int position = 0;
        for (ExportTarget target : targets) {
            position++;
            String problem = target.problem();
            if (problem != null) {
                return new TargetProblem(LABEL_EXPORT + ": " + problem, target.problemField());
            }
            Integer first = firstPosition.putIfAbsent(target.getName().toLowerCase(Locale.ROOT), position);
            if (first != null) {
                return new TargetProblem(duplicateTargetNameMessage(first, targets.get(first - 1).getName(), position,
                        target.getName()), "name");
            }
        }
        return null;
    }

    /**
     * Two targets whose names differ only in case clash (D-89). Each is named as written
     * (e2e-24 UX-10), so the clash shows when the spellings differ; {@code first} and
     * {@code second} are 1-based positions on the page.
     */
    static String duplicateTargetNameMessage(int first, String firstName, int second, String secondName) {
        if (firstName.equals(secondName)) {
            return LABEL_EXPORT + ": targets " + first + " and " + second + " are both named '" + secondName
                    + "'. Each target needs a name of its own.";
        }
        return LABEL_EXPORT + ": target " + first + " is named '" + firstName + "' and target " + second + " '"
                + secondName + "', the same name, since names are compared without case. Each target needs a name"
                + " of its own.";
    }

    /** A target that keeps its name keeps the start point it was created with (design section 9). */
    private static void keepStartPoints(List<ExportTarget> targets, List<ExportTarget> applied) {
        for (ExportTarget target : targets) {
            for (ExportTarget existing : applied) {
                if (existing.getName().equals(target.getName())) {
                    target.keepStartPointOf(existing);
                }
            }
        }
    }

    private List<ExportTarget> targets() {
        List<ExportTarget> targets = exportTargets;
        return targets == null ? Collections.emptyList() : targets;
    }

    private static Set<String> targetNames(List<ExportTarget> targets) {
        Set<String> names = new HashSet<>();
        for (ExportTarget t : targets) {
            names.add(t.getName());
        }
        return names;
    }

    /** The targets of {@code after} that {@code before} does not name. */
    private static List<ExportTarget> addedTargets(List<ExportTarget> before, List<ExportTarget> after) {
        Set<String> old = targetNames(before);
        List<ExportTarget> added = new ArrayList<>();
        for (ExportTarget t : after) {
            if (!old.contains(t.getName())) {
                added.add(t);
            }
        }
        return added;
    }

    /** After a save: removed targets lose their cursors, the writers follow the list. */
    private void applyExportTargets(List<ExportTarget> before, List<ExportTarget> after) {
        Set<String> removed = targetNames(before);
        removed.removeAll(targetNames(after));
        appliedExportTargets = new ArrayList<>(after);
        try {
            RecordExporter.get().apply(new ArrayList<>(after), removed);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not apply the record export targets: {0}", e.getClass().getName());
        }
    }

    /** The CONFIG_CHANGE text of a direct save that changed the targets (field names only, S-42-04), or {@code ""}. */
    private static String describeTargetChanges(List<ExportTarget> before, List<ExportTarget> after) {
        String targets = ExportTarget.describeChanges(before, after);
        return targets.isEmpty() ? "" : "exportTargets: " + targets;
    }

    /** R1, as for the channels: the list itself, or the page's marker that it showed an editable list. */
    private static boolean exportTargetsSubmitted(JSONObject form) {
        boolean shown = form.remove(EXPORT_TARGETS_SHOWN_KEY) != null;
        return form.has(EXPORT_TARGETS_KEY) || shown;
    }

    /** The targets of a submission: the hetero list under {@link #EXPORT_TARGETS_KEY}; no value is an empty list. */
    private static List<ExportTarget> exportTargetsOf(StaplerRequest2 req, Object submitted) throws FormException {
        if (submitted == null || submitted instanceof net.sf.json.JSONNull) {
            return new ArrayList<>();
        }
        List<ExportTarget> targets = new ArrayList<>();
        for (ExportTarget target : Descriptor.newInstancesFromHeteroList(req, submitted, ExportTarget.all())) {
            if (target != null) {
                targets.add(target);
            }
        }
        return targets;
    }

    /** D-52: the channels as described in a CONFIG_CHANGE record (no URL or secret). */
    private static List<String> describeChannels(List<NotificationChannel> channels) {
        List<String> descriptions = new ArrayList<>();
        for (NotificationChannel channel : channels) {
            descriptions.add(channel.describe());
        }
        return descriptions;
    }

    // ---------------------------------------------------------------- validation (e2e-03 DEF-08)

    /** Field labels as the form shows them, used in every validation message. */
    static final String LABEL_PENDING = "Pending request timeout (hours)";
    static final String LABEL_APPROVED_RUN = "Approved-but-not-run timeout (minutes)";
    static final String LABEL_DURATIONS = "Grant duration options";
    static final String LABEL_MAX_GRANT = "Maximum grant duration (minutes)";
    static final String LABEL_INCIDENT_RESULTS = "Results that open an incident";
    static final String LABEL_RETENTION = "Retention period (months)";
    static final String LABEL_NOTIFY = "Notify before expiry (minutes)";

    /** Every {@code hudson.model.Result} name (an incident opens only for {@link #INCIDENT_RESULT_NAMES}). */
    static final List<String> RESULT_NAMES =
            List.of("FAILURE", "UNSTABLE", "ABORTED", "NOT_BUILT", "SUCCESS");

    /**
     * The form may name the two list settings by their SPEC keys ({@code grantDurationOptions},
     * {@code incidentResults}) with the comma-separated text as the value; they are bound through
     * the text setters. A copy is returned; {@code json} is not changed.
     */
    static JSONObject normalizeListFields(JSONObject json) {
        JSONObject form = JSONObject.fromObject(json);
        for (String key : new String[] {"grantDurationOptions", "incidentResults"}) {
            Object value = form.opt(key);
            if (value instanceof String) {
                form.remove(key);
                form.put(key + "Text", value);
            }
        }
        return form;
    }

    /**
     * Refuses a form submission holding an invalid value, naming the field (its JSON key) and
     * saying what is expected. A field the submission does not carry is left alone.
     */
    static void validate(JSONObject json) throws FormException {
        requireValid(json, "pendingTimeoutHours", v -> positiveError(v, LABEL_PENDING));
        requireValid(json, "approvedRunTimeoutMinutes", v -> positiveError(v, LABEL_APPROVED_RUN));
        requireValid(json, "maxGrantMinutes", v -> positiveError(v, LABEL_MAX_GRANT));
        requireValid(json, "retentionMonths", v -> positiveError(v, LABEL_RETENTION));
        requireValid(json, "notifyBeforeExpiryMinutes", v -> positiveError(v, LABEL_NOTIFY));
        String max = json.has("maxGrantMinutes") ? String.valueOf(json.get("maxGrantMinutes")) : null;
        requireValid(json, "grantDurationOptionsText", v -> durationOptionsError(v, max));
        requireValid(json, "incidentResultsText", BatchControlGlobalConfiguration::incidentResultsError);
    }

    private static void requireValid(JSONObject json, String field, UnaryOperator<String> errorOf)
            throws FormException {
        if (!json.has(field)) {
            return;
        }
        Object raw = json.get(field);
        String error = errorOf.apply(raw == null ? null : String.valueOf(raw));
        if (error != null) {
            throw new FormException(error, field);
        }
    }

    private static FormValidation toValidation(String error) {
        return error == null ? FormValidation.ok() : FormValidation.error(error);
    }

    /** A whole number of at least 1; the plain-text error, or {@code null} when valid. */
    static String positiveError(String value, String label) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            return label + ": a value is required (a whole number of 1 or more).";
        }
        try {
            if (Integer.parseInt(text) >= 1) {
                return null;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        return label + ": '" + text + "' is not allowed; enter a whole number of 1 or more.";
    }

    /** Comma- or newline-separated whole minutes, each at least 1 and at most {@code maxText}. */
    static String durationOptionsError(String value, String maxText) {
        List<String> tokens = parseStrings(value);
        if (tokens.isEmpty()) {
            return LABEL_DURATIONS + ": at least one duration is required, for example 15, 30, 60.";
        }
        Integer max = null;
        try {
            max = maxText == null ? null : Integer.valueOf(maxText.trim());
        } catch (NumberFormatException e) {
            // the maximum field reports its own error
        }
        for (String token : tokens) {
            int minutes;
            try {
                minutes = Integer.parseInt(token);
            } catch (NumberFormatException e) {
                return LABEL_DURATIONS + ": '" + token + "' is not a whole number of minutes. "
                        + "Enter minutes separated by commas, for example 15, 30, 60.";
            }
            if (minutes < 1) {
                return LABEL_DURATIONS + ": '" + token + "' is not allowed; each duration must be 1 minute or more.";
            }
            if (max != null && max >= 1 && minutes > max) {
                return LABEL_DURATIONS + ": " + minutes + " minutes exceeds the maximum grant duration of "
                        + max + " minutes. Lower the option or raise the maximum.";
            }
        }
        return null;
    }

    /** Comma- or newline-separated build result names. */
    static String incidentResultsError(String value) {
        List<String> tokens = parseStrings(value);
        if (tokens.isEmpty()) {
            return LABEL_INCIDENT_RESULTS + ": at least one result is required, for example FAILURE, UNSTABLE.";
        }
        for (String token : tokens) {
            String upper = token.toUpperCase(Locale.ROOT);
            if (!RESULT_NAMES.contains(upper)) {
                return LABEL_INCIDENT_RESULTS + ": '" + token + "' is not a build result. Use "
                        + String.join(", ", INCIDENT_RESULT_NAMES) + ".";
            }
            if (!INCIDENT_RESULT_NAMES.contains(upper)) {
                return LABEL_INCIDENT_RESULTS + ": '" + token + "' cannot open an incident. Use "
                        + String.join(", ", INCIDENT_RESULT_NAMES) + ".";
            }
        }
        return null;
    }

    static final String LABEL_APPROVERS = "Approvers";

    /**
     * D-53: refuses the submission when its approver list names an unknown id, or is empty while
     * either switch is (or will be) on. A field the submission does not carry is left alone.
     */
    private void validateApprovers(JSONObject json) throws FormException {
        if (!json.has("approversText")) {
            return;
        }
        boolean switchOn = json.optBoolean("runControlEnabled", runControlEnabled)
                || json.optBoolean("changeControlEnabled", changeControlEnabled);
        ApproversCheck check = approversCheck(String.valueOf(json.get("approversText")), switchOn);
        if (check.kind() == FormValidation.Kind.ERROR) {
            throw new FormException(check.text(), "approversText"); // plain text (FD-14)
        }
    }

    /**
     * D-53: each id must name an existing Jenkins user or one the security realm resolves. An
     * unknown id is an error naming it; an id the realm could not be asked about (an error other
     * than "not found") is accepted with a warning. An empty list is an error while
     * {@code switchOn}. The message is plain text (FormValidation escapes it).
     */
    static FormValidation approversValidation(String text, boolean switchOn) {
        return approversCheck(text, switchOn).toValidation();
    }

    /**
     * The approver check's outcome with a plain-text message (e2e-04 FD-14): a FormException must
     * carry plain text, because the banner and core's error page escape it themselves, while
     * {@code FormValidation#getMessage()} is already HTML-escaped.
     */
    record ApproversCheck(FormValidation.Kind kind, String text) {
        static final ApproversCheck OK = new ApproversCheck(FormValidation.Kind.OK, null);

        static ApproversCheck error(String text) {
            return new ApproversCheck(FormValidation.Kind.ERROR, text);
        }

        static ApproversCheck warning(String text) {
            return new ApproversCheck(FormValidation.Kind.WARNING, text);
        }

        FormValidation toValidation() {
            switch (kind) {
                case ERROR:
                    return FormValidation.error(text);
                case WARNING:
                    return FormValidation.warning(text);
                default:
                    return FormValidation.ok();
            }
        }
    }

    static ApproversCheck approversCheck(String text, boolean switchOn) {
        // S-25-02: de-duplicated and capped before any lookup.
        List<String> ids = new ArrayList<>(new java.util.LinkedHashSet<>(parseStrings(text)));
        if (ids.size() > MAX_APPROVERS) {
            return ApproversCheck.error(LABEL_APPROVERS + ": at most " + MAX_APPROVERS + " approvers can be listed.");
        }
        for (String id : ids) {
            if (id.length() > MAX_ID_LENGTH) {
                // S-26-03: never sent to the realm.
                return ApproversCheck.error(LABEL_APPROVERS + ": an id longer than " + MAX_ID_LENGTH
                        + " characters is not a user id.");
            }
        }
        if (ids.isEmpty()) {
            return switchOn
                    ? ApproversCheck.error(LABEL_APPROVERS + ": at least one approver is required while run control"
                            + " or change control is on.")
                    : ApproversCheck.OK;
        }
        List<String> unknown = new ArrayList<>();
        List<String> unchecked = new ArrayList<>();
        boolean stoppedEarly = false;
        for (String id : ids) {
            if (unknown.size() >= MAX_UNKNOWN_REPORTED || !unchecked.isEmpty()) {
                // S-25-02, S-26-03: after a few unknown ids, or once the realm failed to answer (an
                // unreachable realm will not answer the next id either), the rest is not asked.
                stoppedEarly = true;
                break;
            }
            switch (resolve(id)) {
                case UNKNOWN:
                    unknown.add(id);
                    break;
                case UNCHECKED:
                    unchecked.add(id);
                    break;
                default:
                    break;
            }
        }
        if (!unknown.isEmpty()) {
            return ApproversCheck.error(LABEL_APPROVERS + ": " + quoted(unknown)
                    + (unknown.size() == 1 ? " is not a known Jenkins user" : " are not known Jenkins users")
                    + (stoppedEarly ? " (the remaining ids were not checked)" : "")
                    + ". Enter existing user ids, one per line. Nothing was saved.");
        }
        if (!unchecked.isEmpty()) {
            return ApproversCheck.warning(LABEL_APPROVERS + ": " + quoted(unchecked) + " could not be checked"
                    + " against the security realm right now" + (stoppedEarly ? " (nor the ids after it)" : "")
                    + "; make sure the ids are correct.");
        }
        return ApproversCheck.OK;
    }

    /** S-25-02: the most approver ids a list may hold. */
    static final int MAX_APPROVERS = 100;

    /** S-25-02: after this many unknown ids the realm is not asked any more. */
    static final int MAX_UNKNOWN_REPORTED = 5;

    /** S-26-03: the longest approver id that is looked up. */
    static final int MAX_ID_LENGTH = 256;

    private enum Resolution { KNOWN, UNKNOWN, UNCHECKED }

    private static Resolution resolve(String id) {
        if (hudson.model.User.getById(id, false) != null) {
            return Resolution.KNOWN;
        }
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null || jenkins.getSecurityRealm() == hudson.security.SecurityRealm.NO_AUTHENTICATION) {
            return Resolution.UNCHECKED; // no realm to ask
        }
        try {
            jenkins.getSecurityRealm().loadUserByUsername2(id);
            return Resolution.KNOWN;
        } catch (hudson.security.UserMayOrMayNotExistException2 e) {
            // S-25-05: the realm cannot tell (for example AD without a bind account): D-53 accepts
            // the id with a warning. This subclass of UsernameNotFoundException is caught first.
            return Resolution.UNCHECKED;
        } catch (org.springframework.security.core.userdetails.UsernameNotFoundException e) {
            return Resolution.UNKNOWN;
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "The security realm could not be asked about approver '" + id + "'", e);
            return Resolution.UNCHECKED;
        }
    }

    private static String quoted(List<String> ids) {
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            out.add("'" + id + "'");
        }
        return String.join(", ", out);
    }

    /** Stapler form validation of the approver list (read-only, D-53). */
    @POST
    public FormValidation doCheckApproversText(@QueryParameter String value) {
        // S-25-09: the lookup reveals whether an account exists, so a caller without
        // BatchControl/Manage is refused (403), not answered; @POST refuses a GET.
        Jenkins.get().checkPermission(BatchControlPermissions.MANAGE);
        return approversValidation(value, runControlEnabled || changeControlEnabled);
    }

    /*
     * The form's inline checks below answer only a user who may save the form (BatchControl/Manage);
     * anyone else gets an empty OK. The permission test is inline in each method so the Jenkins
     * Security Scan (jenkins/no-permission-check) can see it.
     */

    /** Stapler form validation (read-only). */
    @POST
    public FormValidation doCheckPendingTimeoutHours(@QueryParameter String value) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return toValidation(positiveError(value, LABEL_PENDING));
    }

    /** Stapler form validation (read-only). */
    @POST
    public FormValidation doCheckApprovedRunTimeoutMinutes(@QueryParameter String value) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return toValidation(positiveError(value, LABEL_APPROVED_RUN));
    }

    /** Stapler form validation (read-only). */
    @POST
    public FormValidation doCheckMaxGrantMinutes(@QueryParameter String value) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return toValidation(positiveError(value, LABEL_MAX_GRANT));
    }

    /** Stapler form validation (read-only). */
    @POST
    public FormValidation doCheckRetentionMonths(@QueryParameter String value) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return toValidation(positiveError(value, LABEL_RETENTION));
    }

    /** Stapler form validation (read-only). */
    @POST
    public FormValidation doCheckNotifyBeforeExpiryMinutes(@QueryParameter String value) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return toValidation(positiveError(value, LABEL_NOTIFY));
    }

    /** Stapler form validation (read-only); re-run when the maximum changes. */
    @POST
    public FormValidation doCheckGrantDurationOptionsText(@QueryParameter String value,
                                                          @QueryParameter String maxGrantMinutes) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return toValidation(durationOptionsError(value, maxGrantMinutes));
    }

    /** Stapler form validation (read-only). */
    @POST
    public FormValidation doCheckIncidentResultsText(@QueryParameter String value) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return toValidation(incidentResultsError(value));
    }

    /** Stapler form validation of the field named by its SPEC key (read-only). */
    @POST
    public FormValidation doCheckGrantDurationOptions(@QueryParameter String value,
                                                      @QueryParameter String maxGrantMinutes) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return doCheckGrantDurationOptionsText(value, maxGrantMinutes);
    }

    /** Stapler form validation of the field named by its SPEC key (read-only). */
    @POST
    public FormValidation doCheckIncidentResults(@QueryParameter String value) {
        if (!Jenkins.get().hasPermission(BatchControlPermissions.MANAGE)) {
            return FormValidation.ok();
        }
        return doCheckIncidentResultsText(value);
    }

    // ---------------------------------------------------------------- helpers

    /** Splits a newline- or comma-separated string into trimmed, non-empty entries. */
    static List<String> parseStrings(String text) {
        List<String> values = new ArrayList<>();
        if (text != null) {
            for (String token : text.split("[,\\r\\n]+")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    values.add(trimmed);
                }
            }
        }
        return values;
    }

    private static List<String> sanitizeStrings(List<String> values) {
        List<String> sanitized = new ArrayList<>();
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.trim().isEmpty()) {
                    sanitized.add(value.trim());
                }
            }
        }
        return sanitized;
    }
}
