package io.jenkins.plugins.batchcontrol.listener;

import hudson.BulkChange;
import hudson.Extension;
import hudson.XmlFile;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Job;
import hudson.model.JobProperty;
import hudson.model.Saveable;
import hudson.model.listeners.SaveableListener;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Issue #205: a job holds at most one {@link BatchControlJobProperty}, the newest one, so a
 * Pipeline {@code properties([batchControl(...)])} step has the same effect as saving the same
 * values on the job's configure page.
 *
 * <p>Core's {@code Job#addProperty} appends, and workflow-multibranch's {@code properties} step
 * removes only the properties its own earlier runs added. On a job that already carries a Batch
 * Control property (every job created while run control is on carries the D-31/D-34 lock), the
 * step's first run therefore leaves two copies, the old one first, and {@code Job#getProperty},
 * which every reader uses (the queue gate, the approval policy, the request service, the job page
 * and core itself), returns the old one until the job's next build. When a job holding more than
 * one copy is saved, this listener drops every copy but the last, which is the newest: the one the
 * save added, and the one the configure page shows.
 *
 * <p>Why a save listener: the step ends with one {@code save()} of the job (its {@code BulkChange}
 * commit), and so does every other write path. The property's {@code setOwner} is not usable:
 * {@code Job#addProperty} calls it before the new copy is in the job, so dropping the old copy there
 * would leave the job without any Batch Control property until core appends the new one (a person's
 * Build would pass the queue gate meanwhile), and during {@code Job#onLoad} a removal would save a
 * project that is not loaded yet. Until this listener runs, the job holds both copies with the old
 * one first, so the settings in force are those from before the save, never none.
 *
 * <p>The save is reported once, with the job as it stays. The listener runs right after
 * {@link ConfigSnapshotListener.SaveStart}, ahead of {@link GrantViolationGuard} and
 * {@link ConfigSnapshotListener}: it drops the older copies in memory and writes the job's
 * {@code config.xml} again within the same report, without a second one. Every later listener of
 * this save therefore reads the job with one copy, so the save gets exactly one CONFIGURE record
 * (from the previous configuration to the one that stays), the D-58 guards see what stays, and
 * nothing is suppressed, repeated or recursive. The rewrite is not a change of its own: it completes
 * the save that added the newest copy, as a configure-page save replaces the property. It holds the
 * job's monitor, which a save already holds.
 *
 * <p>Neither switch is consulted: the listener touches only Batch Control's own property, which has
 * no effect while run control is off, and the newest copy must be the one in force when run control
 * is turned on. Activation (SPEC 6a) is stored outside the job and is not touched, so keeping a copy
 * that clears {@code blockTimer}, {@code blockUpstream} or {@code approvalRequired} activates nothing,
 * as after a configure-page save. A save that leaves the job without a Batch Control property (a later
 * {@code properties} step without {@code batchControl}) is left as it is: no copy, and no lock, is
 * added back.
 *
 * <p>A job that already holds more than one copy when Jenkins starts (left by a version without this
 * listener) is handled by {@link #keepNewestAtStartup()} with the same rule.
 *
 * <p>{@link ItemChangeListener#applyActivationLock} replaces every copy with one locked copy, so a
 * save it makes holds one copy and this listener leaves it alone; the lock is the newest copy until a
 * later save adds another.
 */
@Extension(ordinal = Integer.MAX_VALUE - 1)
@Restricted(NoExternalUse.class)
public class NewestJobPropertyListener extends SaveableListener {

    private static final Logger LOGGER = Logger.getLogger(NewestJobPropertyListener.class.getName());

    /** How {@link UnsavedItemWrites} names a rewrite that failed. */
    private static final String UNSAVED = "the newest Batch Control property";

    @Override
    public void onChange(Saveable o, XmlFile file) {
        if (!(o instanceof Job)) {
            return;
        }
        Job<?, ?> job = (Job<?, ?>) o;
        synchronized (job) {
            List<BatchControlJobProperty> copies = copiesOf(job);
            if (copies.size() < 2) {
                return;
            }
            try {
                dropOlderCopies(job, copies);
                job.getConfigFile().write(job);
                LOGGER.fine(() -> "Job '" + job.getFullName() + "' was saved with " + copies.size()
                        + " Batch Control properties; it keeps the newest one only");
            } catch (IOException | RuntimeException e) {
                notSaved(job, e);
            }
        }
    }

    /**
     * Applies the rule of this listener to every job that holds more than one copy when Jenkins
     * starts (issue #205: a job a {@code properties} step left with two copies before this listener
     * existed): the newest copy stays and the job is saved once, like any other configuration change
     * (recorded as a CONFIGURE change by SYSTEM while recording is on). Jobs with at most one copy
     * are not touched. Runs after {@link InitMilestone#JOB_CONFIG_ADAPTED}, when every job is loaded
     * and before the instance is up; initializers run as SYSTEM, so every job is seen. Never throws.
     */
    @Initializer(after = InitMilestone.JOB_CONFIG_ADAPTED)
    public static void keepNewestAtStartup() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null) {
            return;
        }
        for (Job<?, ?> job : jenkins.allItems(Job.class)) {
            try {
                keepNewest(job);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Could not check the Batch Control properties of the job '"
                        + job.getFullName() + "'", e);
            }
        }
    }

    private static void keepNewest(Job<?, ?> job) {
        synchronized (job) {
            List<BatchControlJobProperty> copies = copiesOf(job);
            if (copies.size() < 2) {
                return;
            }
            try {
                dropOlderCopies(job, copies);
                job.save();
                LOGGER.info(() -> "The job '" + job.getFullName() + "' held " + copies.size() + " Batch Control"
                        + " properties; the newest one, the one its configure page shows, is now its only one"
                        + " (issue #205)");
            } catch (IOException | RuntimeException e) {
                notSaved(job, e);
            }
        }
    }

    /**
     * Every {@link BatchControlJobProperty} of {@code job}, in the job's order (the last is the
     * newest: core appends).
     */
    static List<BatchControlJobProperty> copiesOf(Job<?, ?> job) {
        List<BatchControlJobProperty> found = new ArrayList<>();
        for (JobProperty<?> property : job.getAllProperties()) {
            if (property instanceof BatchControlJobProperty) {
                found.add((BatchControlJobProperty) property);
            }
        }
        return found;
    }

    /**
     * Removes every copy but the last from the job in memory. Each removal's own save is held back
     * by a bulk change that is never committed: the caller writes the job once.
     */
    private static void dropOlderCopies(Job<?, ?> job, List<BatchControlJobProperty> copies) throws IOException {
        BulkChange bc = new BulkChange(job);
        try {
            for (BatchControlJobProperty older : copies.subList(0, copies.size() - 1)) {
                removeProperty(job, older);
            }
        } finally {
            bc.abort();
        }
    }

    /**
     * A failure of {@link #dropOlderCopies} or of the write that follows it. If the job holds only
     * the newest copy in memory, that copy is in effect at once and only its {@code config.xml} is
     * stale: the periodic work saves the job again ({@link UnsavedItemWrites}), and a restart before
     * that applies {@link #keepNewestAtStartup()}. Otherwise the job still reads its first copy.
     */
    private static void notSaved(Job<?, ?> job, Exception e) {
        String fullName = job.getFullName();
        if (copiesOf(job).size() == 1) {
            UnsavedItemWrites.add(job, UNSAVED);
            LOGGER.log(Level.WARNING, "The job '" + fullName + "' keeps only its newest Batch Control property,"
                    + " which is in effect, but could not be saved with it; the save is retried every minute", e);
        } else {
            LOGGER.log(Level.SEVERE, "Could not drop the older Batch Control properties of the job '" + fullName
                    + "'; it still reads the first one, so an administrator must save its configuration", e);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void removeProperty(Job job, BatchControlJobProperty property) throws IOException {
        job.removeProperty((JobProperty) property);
    }
}
