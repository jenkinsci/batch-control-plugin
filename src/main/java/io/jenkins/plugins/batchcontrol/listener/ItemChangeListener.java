package io.jenkins.plugins.batchcontrol.listener;

import com.cloudbees.hudson.plugins.folder.computed.ComputedFolder;
import hudson.BulkChange;
import hudson.Extension;
import hudson.XmlFile;
import hudson.model.AbstractItem;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.JobProperty;
import hudson.model.listeners.ItemListener;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.model.Grant;
import io.jenkins.plugins.batchcontrol.model.GrantScope;
import io.jenkins.plugins.batchcontrol.policy.ActivationService;
import io.jenkins.plugins.batchcontrol.security.DeletionAttribution;
import io.jenkins.plugins.batchcontrol.security.GrantService;
import io.jenkins.plugins.batchcontrol.store.Store;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Records item lifecycle events (SPEC item 9): CREATE, DELETE, RENAME and MOVE, with the acting
 * user, the {@link io.jenkins.plugins.batchcontrol.store.BatchClock} timestamp and — when the
 * actor holds an active matching grant — the grant id. Active while ANY global switch is on;
 * with both switches off nothing is written (SPEC item 9 last criterion, D-13).
 *
 * <p>CONFIGURE records (with the unified diff) come from {@link ConfigSnapshotListener}; this
 * listener seeds and relocates the diff baseline snapshots around lifecycle events.
 *
 * <p>D-31 (widening D-17), extended by D-34: while run control is on, every newly created job
 * starts <em>locked</em> — {@code approvalRequired=true}, {@code blockTimer=true},
 * {@code blockUpstream=true} — independently of the creator and of the creation path, so the act
 * of creating a job starts nothing. D-17 only covered jobs created inside an active grant window,
 * which left every job an administrator created in the ordinary course of work uncontrolled, and
 * D-31 only covered the human cause. The internal property save is suppressed from recording (only
 * the CREATE record remains, no recursion). D-32 carves out the one class of job that cannot honour
 * that default — a child a container computes for itself.
 */
@Extension
@Restricted(NoExternalUse.class)
public class ItemChangeListener extends ItemListener {

    private static final Logger LOGGER = Logger.getLogger(ItemChangeListener.class.getName());

    @Override
    public void onCreated(Item item) {
        // D-31/D-34 hang off the run-control switch alone, so the default is applied before the
        // recording gate (which also answers to the change-control switch, D-13).
        applyActivationLockDefault(item);
        if (!ChangeRecording.isActive()) {
            return;
        }
        String user = ChangeRecording.currentUser();
        String fullName = item.getFullName();
        seedSnapshot(item);
        ChangeRecord record = ChangeRecord.create(ChangeType.CREATE, fullName, user, null);
        record.setGrantId(ChangeRecording.createGrantIdFor(user, item));
        Store.get().appendChangeRecord(record);
    }

    @Override
    public void onDeleted(Item item) {
        if (!ChangeRecording.isActive()) {
            return;
        }
        // SPEC 6: core deletes the items below a folder as SYSTEM; their DELETE records name the user
        // who deleted the folder (SYSTEM only when SYSTEM started the deletion).
        String user = DeletionAttribution.deletingUser(item);
        String fullName = item.getFullName();
        ChangeRecord record = ChangeRecord.create(ChangeType.DELETE, fullName, user, null);
        Grant deleteGrant = GrantService.get().findActiveDeleteGrant(user, item);
        record.setGrantId(deleteGrant == null ? null : deleteGrant.getId());
        Store.get().appendChangeRecord(record);
        deleteSnapshot(fullName);
    }

    @Override
    public void onRenamed(Item item, String oldName, String newName) {
        if (!ChangeRecording.isActive()) {
            return;
        }
        String user = ChangeRecording.currentUser();
        String fullName = item.getFullName();
        ChangeRecord record = ChangeRecord.create(ChangeType.RENAME, fullName, user,
                "Renamed from '" + oldName + "' to '" + newName + "'");
        // D-71: a window names one item by its full name, so the window in use names the item's old
        // name (all onRenamed calls precede onLocationChanged, where grant records follow the item):
        // a CONFIGURE or DELETE window on it, or the CREATE window it was created through (D-35c).
        String parent = GrantScope.parentOf(fullName);
        String oldFullName = parent.isEmpty() ? oldName : parent + "/" + oldName;
        // Windows follow the item only in onLocationChanged (D-74), so they still name the old name here.
        String grantId = ChangeRecording.activeGrantIdFor(user, oldFullName, item, null);
        if (grantId == null) {
            Grant creating = GrantService.get().findCreatingGrant(user, oldFullName, item);
            grantId = creating != null ? creating.getId() : ChangeRecording.activeGrantIdFor(user, fullName, item, null);
        }
        record.setGrantId(grantId);
        Store.get().appendChangeRecord(record);
    }

    @Override
    public void onLocationChanged(Item item, String oldFullName, String newFullName) {
        if (!ChangeRecording.isActive()) {
            return;
        }
        // The diff baseline follows the item to its new full name.
        deleteSnapshot(oldFullName);
        seedSnapshot(item);
        // onLocationChanged fires for renames too (which onRenamed already recorded); a MOVE
        // is a location change whose parent path changed.
        if (parentOf(oldFullName).equals(parentOf(newFullName))) {
            return;
        }
        String user = ChangeRecording.currentUser();
        // e2e-08 UX-2: a move across folders is usually authorised by two windows, the
        // Delete window on the source item and the Create window on the destination. grantId
        // keeps one id (the Create window, else the Delete window) so the record still links to a
        // grant; the detail names every window, in the existing fields (no new format).
        String destination = parentOf(newFullName);
        // The Delete window still names the old name (windows follow the item after this listener,
        // D-74); the Create window names the destination folder, which is now the item's parent.
        Grant deleteGrant = GrantService.get().findActiveDeleteGrant(user, item, oldFullName);
        Grant createGrant = destination.isEmpty() ? null
                : GrantService.get().findActiveCreateGrant(user, item.getParent(), item.getName());
        StringBuilder detail = new StringBuilder("Moved from '").append(oldFullName)
                .append("' to '").append(newFullName).append('\'');
        List<String> windows = new ArrayList<>();
        if (deleteGrant != null) {
            windows.add("Delete on '" + oldFullName + "' from grant " + deleteGrant.getId());
        }
        if (createGrant != null) {
            windows.add("Create in '" + destination + "' from grant " + createGrant.getId());
        }
        if (!windows.isEmpty()) {
            detail.append("; permission windows used: ").append(String.join(", ", windows));
        }
        ChangeRecord record = ChangeRecord.create(ChangeType.MOVE, newFullName, user, detail.toString());
        Grant primary = createGrant != null ? createGrant : deleteGrant;
        record.setGrantId(primary != null ? primary.getId()
                : ChangeRecording.activeGrantIdFor(user, newFullName, item, null));
        Store.get().appendChangeRecord(record);
    }

    // ---------------------------------------------------------------- D-31/D-34 (widen D-17)

    /**
     * D-31 + D-34: run control on + the new item is a job → the job starts <em>locked</em>, with
     * {@code approvalRequired}, {@code blockTimer} and {@code blockUpstream} all on and no upstream
     * allow list. No creator and no creation path is exempt, which is why this sits on
     * {@link ItemListener#onCreated}: every creation entry point core offers (the New Item form, a
     * {@code createItem} config.xml POST, the CLI {@code create-job}, a job copy, a Job DSL
     * generation) ends in {@code ItemGroupMixIn}, which fires this event once per created item.
     * D-17 (creation inside a grant window) is the subset that stays covered. A child computed by
     * its container reaches this method through a different door — {@code ChildObserver#created} —
     * and is the one case D-32 turns away.
     *
     * <p>Why all three switches and not just {@code approvalRequired}: that switch refuses human
     * causes only (SPEC item 6, D-25), so a job created with a cron — inside a grant window or
     * not — used to start running immediately and keep running after the window closed, which is
     * the hole D-17 was written to close. D-34 therefore separates creating a job from operating
     * it: bringing the job into service means turning a switch off in its configuration, and that
     * change is itself change-controlled and recorded (SPEC items 8 and 9).
     *
     * <p>A value supplied in the creation payload does not win for any of the three switches, nor
     * for {@code allowedUpstreamJobs}: the default is what SPEC item 8 pins, and letting the
     * payload opt out would reopen the hole through the easiest path (a {@code config.xml} POST, a
     * CLI create, a Job DSL seed, a copy source) while leaving only a CREATE record behind. Opting
     * out is a subsequent configuration change, which is recorded and — while change control is
     * on — gated (P-13 for {@code approvalRequired}, P-14 for the two new switches and the allow
     * list). {@code jobApprovers} is the one setting carried over, because it can only narrow.
     *
     * <p>The property save is a plugin-internal write: it is suppressed from CONFIGURE recording
     * (which also guards against listener recursion through the save fired by
     * {@code addProperty}); the snapshot seeded afterwards already contains it.
     *
     * <p>D-32 is the single exemption: a job a container computes for itself (see
     * {@link #isComputedChild}).
     */
    private static void applyActivationLockDefault(Item item) {
        if (!BatchControlGlobalConfiguration.get().isRunControlEnabled()) {
            return;
        }
        if (!(item instanceof Job)) {
            return;
        }
        applyActivationLock((Job<?, ?>) item, "New job", "creating the job has not put it into service");
    }

    /**
     * Applies the D-34 lock to {@code job} exactly as for a newly created job ({@code approvalRequired},
     * {@code blockTimer} and {@code blockUpstream} on, {@code allowedUpstreamJobs} emptied,
     * {@code jobApprovers} kept), unless it is a computed child (D-32) or already locked. Used for
     * creation and for a job moved under change control (D-59a). The caller decides whether the
     * switches call for it. A failure is logged, never thrown.
     *
     * <p>Fail closed (S-20): the property is replaced in memory as one change and written by one
     * save, so the job is locked in memory whatever happens to the write (every batch-control
     * property it carried goes, not only the first, so a payload with two cannot leave an unlocked
     * one in effect). If the save fails, the lock is in effect but its {@code config.xml} is stale,
     * and the save is retried by the periodic work ({@link UnsavedItemWrites}) until it succeeds.
     *
     * <p>Issue #205: the lock is the job's only copy, so {@link NewestJobPropertyListener} leaves its
     * save alone, and a later save that adds another copy (a Pipeline {@code properties} step)
     * replaces the lock, as a configure-page save of the same values would.
     *
     * @param what    how the log line names the job, for example {@code "New job"}
     * @param outcome the end of the log line, saying what the lock means here
     */
    public static void applyActivationLock(Job<?, ?> job, String what, String outcome) {
        String fullName = job.getFullName();
        if (isComputedChild(job)) {
            LOGGER.fine(() -> "Job '" + fullName + "' is a computed child of '"
                    + job.getParent().getFullName() + "'; the activation lock does "
                    + "not apply to it. Its runs are still recorded.");
            return;
        }
        if (ActivationService.isSubItem(job)) {
            // D-82: a sub-item (a matrix configuration, a Maven module) follows its parent job's
            // property; a lock of its own would be state the queue gate never reads.
            LOGGER.fine(() -> "Job '" + fullName + "' is a sub-item of '" + job.getParent().getFullName()
                    + "'; it follows that job's run control, so the activation lock does not apply to it.");
            return;
        }
        BatchControlJobProperty existing = job.getProperty(BatchControlJobProperty.class);
        List<BatchControlJobProperty> all = NewestJobPropertyListener.copiesOf(job);
        if (existing != null && existing.isActivationLocked() && all.size() == 1) {
            return;
        }
        BatchControlJobProperty applied = existing == null
                ? BatchControlJobProperty.activationLocked()
                : existing.withActivationLock();
        boolean previouslySuppressed = ChangeRecording.beginSuppression();
        try {
            try (BulkChange bc = new BulkChange(job)) {
                for (BatchControlJobProperty property : all) {
                    removeProperty(job, property);
                }
                addProperty(job, applied);
                bc.commit();
            }
            LOGGER.info(() -> what + " '" + fullName + "' starts locked while run control is on: "
                    + "approvalRequired, blockTimer and blockUpstream are all on, so " + outcome);
        } catch (IOException | RuntimeException e) {
            if (job.getProperty(BatchControlJobProperty.class) == applied) {
                UnsavedItemWrites.add(job, "the activation lock");
                LOGGER.log(Level.SEVERE, "The activation lock of the job '" + fullName + "' (approvalRequired,"
                        + " blockTimer and blockUpstream on) is in effect but could not be saved; the save is retried"
                        + " every minute. Until it succeeds, a restart would load the job from its config.xml without"
                        + " the lock", e);
            } else {
                LOGGER.log(Level.SEVERE, "Could not apply the activation lock to the job '" + fullName + "'; an"
                        + " administrator must check its Batch Control settings", e);
            }
        } finally {
            ChangeRecording.endSuppression(previouslySuppressed);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void addProperty(Job job, BatchControlJobProperty property) throws IOException {
        job.addProperty(property);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void removeProperty(Job job, BatchControlJobProperty property) throws IOException {
        job.removeProperty((JobProperty) property);
    }

    /**
     * D-32: is this item a child a container generates and regenerates on its own? Such a child is
     * exempt from the D-31/D-34 default (D-32 survives D-34 unchanged — the switches could never be
     * turned off again), because the two things the default relies on do not hold for it: it
     * has no configuration screen, so the documented way out ("edit the job, and the edit is
     * recorded") does not exist; and the container rebuilds the child's configuration on every
     * recomputation, so the property is not guaranteed to survive — the control would blink on and
     * off. Its runs are still recorded (SPEC item 10).
     *
     * <p>The test is the generic property "my parent computes its children", not "my parent is a
     * multibranch project": the item's parent being a {@code ComputedFolder}. Three facts from the
     * dependency sources make that the exact condition:
     * <ul>
     *   <li>{@code ComputedFolder} (cloudbees-folder) declares {@code computeChildren(ChildObserver,
     *       TaskListener)} abstract and calls it from {@code updateChildren} — being a
     *       {@code ComputedFolder} <em>is</em> the contract "I own and recreate my children".</li>
     *   <li>The creation event this listener answers to is fired by that machinery and nowhere
     *       else for such children: {@code ChildObserver#created(I)}, implemented by
     *       {@code ComputedFolder$FullReindexChildObserver} and
     *       {@code ComputedFolder$EventChildObserver}, calls {@code ItemListener.fireOnCreated}
     *       after adding the child to the folder. So every computed child — and only a computed
     *       child — arrives here with a {@code ComputedFolder} as its parent.</li>
     *   <li>{@code jenkins.branch.MultiBranchProject extends ComputedFolder<P>} (branch-api), which
     *       is what makes a multibranch branch job the case D-32 names, and
     *       {@code jenkins.branch.OrganizationFolder extends ComputedFolder<MultiBranchProject>},
     *       so the same rule covers the repository projects an organization folder computes.</li>
     * </ul>
     *
     * <p>No optional dependency is touched. branch-api and workflow-multibranch are test-scoped
     * here and are never loaded by this check; {@code cloudbees-folder} is a non-optional compile
     * dependency of this plugin, so Jenkins refuses to load batch-control without it and the class
     * is always present. That is why this is a plain {@code instanceof} rather than the class-name
     * match {@link io.jenkins.plugins.batchcontrol.queue.ApprovalQueueDecisionHandler} uses for
     * Pipeline's {@code ReplayCause} (workflow-cps is genuinely absent on some instances).
     *
     * <p>The container itself is never a concern: a {@code ComputedFolder} is an {@code
     * AbstractFolder}, not a {@code Job}, so it is already filtered out above.
     */
    private static boolean isComputedChild(Item item) {
        return item.getParent() instanceof ComputedFolder;
    }

    // ---------------------------------------------------------------- snapshots

    /**
     * Stores the item's current config.xml as the diff baseline (current, so no longer waiting for the
     * refresh after recording was turned on). A failure (also a store failure, T-GAP-385) is logged
     * and never stops the record of the event (SPEC item 9).
     */
    private static void seedSnapshot(Item item) {
        if (!(item instanceof AbstractItem)) {
            return;
        }
        try {
            XmlFile config = ((AbstractItem) item).getConfigFile();
            if (config.exists()) {
                Store.get().saveConfigSnapshot(item.getFullName(), config.asString());
                ConfigSnapshotListener.upToDate(item.getFullName());
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.log(Level.WARNING, "Failed to snapshot config of '" + item.getFullName() + "'", e);
        }
    }

    /** Removes the diff baseline of {@code fullName}; a store failure is logged (T-GAP-385). */
    private static void deleteSnapshot(String fullName) {
        try {
            Store.get().deleteConfigSnapshot(fullName);
            ConfigSnapshotListener.upToDate(fullName);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Failed to remove the config snapshot of '" + fullName + "'", e);
        }
    }

    private static String parentOf(String fullName) {
        int idx = fullName.lastIndexOf('/');
        return idx < 0 ? "" : fullName.substring(0, idx);
    }
}
