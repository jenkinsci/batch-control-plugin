package io.jenkins.plugins.batchcontrol;

import hudson.init.InitMilestone;
import hudson.init.InitReactorListener;
import hudson.model.Executor;
import hudson.model.Job;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.queue.WorkUnit;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import jenkins.model.Jenkins;
import org.jvnet.hudson.reactor.Milestone;

/**
 * Holds the executor that starts one restored queue item inside core's start of a build, after
 * the build exists and before the item's actions are copied onto it, while Jenkins completes its
 * startup and the restart recovery runs (matrix notes 383 and 404, issue #203), or, armed by
 * {@link #armUntilReleased}, holds the executor that starts one queue item there until the test
 * releases it or the executor is interrupted (matrix notes 385 and 387, issues #204 and #206).
 *
 * <p>Core 2.568.3's {@code hudson.model.Executor#run} starts a queue item in two steps. Under the
 * queue lock ({@code Queue.callWithLock}) it removes the item from the pending list
 * ({@code Queue#onStartExecuting}), so the item is no longer in {@code Queue#getItems()}, creates
 * the build ({@code createExecutable()} adds it to the job's build list) and sets the build's
 * queue id ({@code WorkUnit#setExecutable}). After releasing the lock it calls
 * {@code synchronizeStart()}, then {@code executable.getEstimatedDuration()}, which
 * {@code Run#getEstimatedDuration()} answers with the job's public, non-final
 * {@code Job#getEstimatedDuration()}, and only then copies the item's actions onto the build.
 * The test's job type calls {@link #estimatedDurationAsked} from its {@code getEstimatedDuration()},
 * so the hold sits exactly in that gap.
 *
 * <p>Two parts, both inert unless a test arms them ({@link #arm}, then {@link #disarm} in a
 * {@code finally}):
 * <ul>
 *   <li>The hold. On an {@link Executor} thread whose current work unit is the armed restored
 *       item, it holds the first call until Jenkins has reached {@code InitMilestone.COMPLETED}
 *       and the test's signal of the restart recovery (the {@code recoveryActed} given to
 *       {@link #arm}) has turned true, and then {@link #MARGIN_MILLIS} more, which bound the rest
 *       of the recovery's pass. It waits for the two at most {@link #RECOVERY_LIMIT_SECONDS} from
 *       the catch, then lets the executor go without the margin. Calls on other threads, for other
 *       jobs or for other queue items pass at once (the other executors' calls are counted).</li>
 *   <li>The gate. Registered in {@code META-INF/services/hudson.init.InitReactorListener} (core
 *       reads that file with a {@code ServiceLoader} when it builds the startup reactor, and calls
 *       those listeners before its own, which sets {@code Jenkins#getInitLevel()}), it holds the
 *       {@code COMPLETED} milestone until the hold has caught the executor, at most
 *       {@link #GATE_LIMIT_SECONDS}. Core restores {@code queue.xml} without dispatching it, and
 *       its periodic queue maintenance (every 5 s) may dispatch the item before or after startup
 *       completes; the gate makes it "before", which a slow startup also produces.</li>
 * </ul>
 *
 * <p>A test that arms it must assert {@link #restoredCatches()} is 1, {@link #completedWhileHeld()}
 * is true and {@link #recoveryActedWhileHeld()} is true: otherwise the hold never sat in the gap
 * while startup completed, or the restart recovery, which runs after startup has completed (since
 * issue #200, from a timer), did not run while the executor was held (matrix note 404), and the
 * test measured nothing.
 *
 * <p>The second mode, {@link #armUntilReleased}, is for a running Jenkins (no restart). The hold
 * catches the executor of the armed queue item in the same place, and holds it until the test
 * calls {@link #release}, at most {@link #HOLD_LIMIT_SECONDS} from the catch; the gate stays inert.
 * The test waits for the catch with {@link #awaitCatch}, acts while {@link #holding} is true, then
 * releases; it must assert {@link #restoredCatches()} is 1 and {@link #releasedByTest()} is true,
 * otherwise the executor was not held while the test acted. An interruption of the held executor
 * ({@code Executor#interrupt}, as core's deletion of a job does) also ends the hold: the interrupt
 * status is restored for the executor's code that follows, {@link #releasedByTest()} is false and
 * {@link #interruptedWhileHeld()} is true. A test whose action may interrupt the executor asserts
 * that one of the two is true, so the hold never ended by its limit.
 *
 * <p>Written from docs/ARCHITECTURE.md section 2, docs/SPEC.md items 4 and 7, issues #203 and #204
 * and core 2.568.3's {@code hudson.model.Executor#run}, {@code hudson.model.Run#getEstimatedDuration},
 * {@code hudson.model.Queue#init} and {@code jenkins.InitReactorRunner} (no src/main knowledge).
 */
public final class ExecutorStartHold implements InitReactorListener {

    /** The longest the executor is held, from the catch. */
    static final long HOLD_LIMIT_SECONDS = 15;

    /**
     * How long the startup hold keeps the executor after Jenkins has reached {@code COMPLETED} and
     * the recovery's signal has turned true (the later of the two).
     */
    static final long MARGIN_MILLIS = 2_000;

    /** The longest the startup hold waits for {@code COMPLETED} and the recovery's signal, from the catch. */
    static final long RECOVERY_LIMIT_SECONDS = 30;

    /** The longest the {@code COMPLETED} milestone waits for the catch. */
    static final long GATE_LIMIT_SECONDS = 15;

    private static final long POLL_MILLIS = 20;

    private static volatile Armed armed;

    /** The armed job and item, and what the hold and the gate observed. */
    private static final class Armed {
        final String job;
        final long restoredItemId;
        final Predicate<Queue.Item> marked;
        /** Ends a hold armed by {@link #armUntilReleased}; {@code null} for the startup hold of {@link #arm}. */
        final CountDownLatch release;
        final CountDownLatch caught = new CountDownLatch(1);
        final AtomicInteger restoredCatches = new AtomicInteger();
        final AtomicInteger otherExecutorCalls = new AtomicInteger();
        final AtomicInteger gatesSeen = new AtomicInteger();
        volatile Boolean gateReleasedByCatch;
        volatile InitMilestone levelAtCatch;
        volatile InitMilestone levelAtRelease;
        volatile Boolean buildListedAtCatch;
        volatile Boolean itemQueuedAtCatch;
        volatile Long heldMillis;
        volatile Long completedAfterMillis;
        volatile int markedItemsSeen;
        volatile Long markedItemFirstSeenMillis;
        volatile boolean holding;
        volatile Boolean releasedByTest;
        volatile Boolean interruptedWhileHeld;
        /** The test's signal that the restart recovery has acted; {@code null} for {@link #armUntilReleased}. */
        final BooleanSupplier recoveryActed;
        volatile Boolean recoveryActedAtCatch;
        volatile Long recoveryActedAfterMillis;
        volatile Long recoveryActedAfterCompletedMillis;
        volatile Boolean marginHeld;
        volatile String recoverySignalFailure;

        Armed(String job, long restoredItemId, Predicate<Queue.Item> marked, CountDownLatch release,
                BooleanSupplier recoveryActed) {
            this.job = job;
            this.restoredItemId = restoredItemId;
            this.marked = marked;
            this.release = release;
            this.recoveryActed = recoveryActed;
        }
    }

    /**
     * Arms the hold for the executor that starts queue item {@code restoredItemId} of
     * {@code jobFullName}. {@code marked} tells which queue items carry the request's marker; the
     * hold counts them while it holds. {@code recoveryActed} turns true, and stays true, once the
     * restart recovery has had an observable effect; the hold reads it at the catch and while it
     * holds, and holds until it is true (see the class comment).
     */
    static void arm(String jobFullName, long restoredItemId, Predicate<Queue.Item> marked, BooleanSupplier recoveryActed) {
        armed = new Armed(jobFullName, restoredItemId, marked, null, recoveryActed);
    }

    /**
     * Arms the hold for the executor that starts queue item {@code itemId} of {@code jobFullName}
     * in a running Jenkins: it holds until {@link #release} is called, at most
     * {@link #HOLD_LIMIT_SECONDS} from the catch. The startup gate stays inert.
     */
    static void armUntilReleased(String jobFullName, long itemId) {
        armed = new Armed(jobFullName, itemId, item -> false, new CountDownLatch(1), null);
    }

    /** Waits until the hold has caught the armed item's executor; false if it did not within the time given. */
    static boolean awaitCatch(long timeout, TimeUnit unit) throws InterruptedException {
        Armed a = armed;
        return a != null && a.caught.await(timeout, unit);
    }

    /** Whether the armed item's executor is held at this moment. */
    static boolean holding() {
        Armed a = armed;
        return a != null && a.holding;
    }

    /** Ends a hold armed by {@link #armUntilReleased} (also before the catch: the hold then does not wait). */
    static void release() {
        Armed a = armed;
        if (a != null && a.release != null) {
            a.release.countDown();
        }
    }

    /**
     * Whether a hold armed by {@link #armUntilReleased} ended by {@link #release} rather than by its
     * limit, or {@code null} if it has not ended.
     */
    static Boolean releasedByTest() {
        Armed a = armed;
        return a == null ? null : a.releasedByTest;
    }

    /**
     * Whether a hold armed by {@link #armUntilReleased} ended because its executor was interrupted,
     * or {@code null} if it has not ended.
     */
    static Boolean interruptedWhileHeld() {
        Armed a = armed;
        return a == null ? null : a.interruptedWhileHeld;
    }

    /** Makes the hold and the gate inert again. */
    static void disarm() {
        armed = null;
    }

    /** Called by the test job's {@code getEstimatedDuration()} before it answers. */
    static void estimatedDurationAsked(Job<?, ?> job) {
        Armed a = armed;
        if (a == null || !a.job.equals(job.getFullName()) || !(Thread.currentThread() instanceof Executor executor)) {
            return;
        }
        WorkUnit unit = executor.getCurrentWorkUnit();
        if (unit == null || unit.context.item.getId() != a.restoredItemId) {
            a.otherExecutorCalls.incrementAndGet();
            return;
        }
        if (a.restoredCatches.incrementAndGet() == 1) {
            if (a.release == null) {
                hold(a, executor, job);
            } else {
                holdUntilReleased(a, executor, job);
            }
        }
    }

    private static void recordCatch(Armed a, Executor executor, Job<?, ?> job) {
        a.levelAtCatch = Jenkins.get().getInitLevel();
        a.buildListedAtCatch = executor.getCurrentExecutable() instanceof Run<?, ?> run && job.getBuildByNumber(run.getNumber()) == run;
        a.itemQueuedAtCatch = Arrays.stream(Jenkins.get().getQueue().getItems()).anyMatch(i -> i.getId() == a.restoredItemId);
    }

    private static void hold(Armed a, Executor executor, Job<?, ?> job) {
        long caughtAt = System.nanoTime();
        long deadline = caughtAt + TimeUnit.SECONDS.toNanos(RECOVERY_LIMIT_SECONDS);
        recordCatch(a, executor, job);
        a.recoveryActedAtCatch = recoveryActed(a);
        a.caught.countDown();
        Long completedAt = null;
        Long actedAt = null;
        try {
            while (true) {
                long now = System.nanoTime();
                if (completedAt == null && Jenkins.get().getInitLevel() == InitMilestone.COMPLETED) {
                    completedAt = now;
                    a.completedAfterMillis = TimeUnit.NANOSECONDS.toMillis(now - caughtAt);
                }
                if (actedAt == null && recoveryActed(a)) {
                    actedAt = now;
                    a.recoveryActedAfterMillis = TimeUnit.NANOSECONDS.toMillis(now - caughtAt);
                    if (completedAt != null) {
                        a.recoveryActedAfterCompletedMillis = TimeUnit.NANOSECONDS.toMillis(now - completedAt);
                    }
                }
                long marked = Arrays.stream(Jenkins.get().getQueue().getItems()).filter(a.marked).count();
                if (marked > 0 && a.markedItemFirstSeenMillis == null) {
                    a.markedItemFirstSeenMillis = TimeUnit.NANOSECONDS.toMillis(now - caughtAt);
                }
                a.markedItemsSeen = Math.max(a.markedItemsSeen, (int) marked);
                if (completedAt != null && actedAt != null) {
                    long readyAt = completedAt - actedAt > 0 ? completedAt : actedAt;
                    if (now - readyAt >= TimeUnit.MILLISECONDS.toNanos(MARGIN_MILLIS)) {
                        a.marginHeld = true;
                        break;
                    }
                } else if (now - deadline >= 0) {
                    a.marginHeld = false;
                    break;
                }
                Thread.sleep(POLL_MILLIS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        a.levelAtRelease = Jenkins.get().getInitLevel();
        a.heldMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - caughtAt);
    }

    /** Reads the test's recovery signal; a signal that throws counts as false and is reported by {@link #observed()}. */
    private static boolean recoveryActed(Armed a) {
        try {
            return a.recoveryActed.getAsBoolean();
        } catch (RuntimeException e) {
            if (a.recoverySignalFailure == null) {
                a.recoverySignalFailure = e.toString();
            }
            return false;
        }
    }

    private static void holdUntilReleased(Armed a, Executor executor, Job<?, ?> job) {
        long caughtAt = System.nanoTime();
        recordCatch(a, executor, job);
        a.holding = true;
        a.caught.countDown();
        boolean released = false;
        boolean interrupted = false;
        try {
            released = a.release.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
            Thread.currentThread().interrupt();
        } finally {
            a.heldMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - caughtAt);
            a.levelAtRelease = Jenkins.get().getInitLevel();
            a.releasedByTest = released;
            a.interruptedWhileHeld = interrupted;
            a.holding = false;
        }
    }

    @Override
    public void onAttained(Milestone milestone) {
        Armed a = armed;
        if (a == null || a.release != null || milestone != InitMilestone.COMPLETED) {
            return;
        }
        a.gatesSeen.incrementAndGet();
        boolean released;
        try {
            released = a.caught.await(GATE_LIMIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            released = false;
        }
        a.gateReleasedByCatch = released;
    }

    /** How many times the restored item's executor asked for the estimated duration (the hold held the first). */
    static int restoredCatches() {
        Armed a = armed;
        return a == null ? 0 : a.restoredCatches.get();
    }

    /** How many times executors of other queue items of the armed job asked (they were not held). */
    static int otherExecutorCalls() {
        Armed a = armed;
        return a == null ? 0 : a.otherExecutorCalls.get();
    }

    /** Whether Jenkins had not completed its startup at the catch and had at the release. */
    static boolean completedWhileHeld() {
        Armed a = armed;
        return a != null && a.levelAtCatch != null && a.levelAtCatch != InitMilestone.COMPLETED
                && a.levelAtRelease == InitMilestone.COMPLETED;
    }

    /**
     * Whether the restart recovery acted while the restored item's executor was held (matrix note
     * 404): the test's signal was false at the catch, turned true before the release, and the hold
     * then kept the executor {@link #MARGIN_MILLIS} more. False if the recovery acted before the
     * catch, only after the release, or not at all.
     */
    static boolean recoveryActedWhileHeld() {
        Armed a = armed;
        return a != null && Boolean.FALSE.equals(a.recoveryActedAtCatch) && a.recoveryActedAfterMillis != null
                && Boolean.TRUE.equals(a.marginHeld);
    }

    /** Whether the build was in the job's build list at the catch, or {@code null} if nothing was caught. */
    static Boolean buildListedAtCatch() {
        Armed a = armed;
        return a == null ? null : a.buildListedAtCatch;
    }

    /** Whether the restored item was still in the queue at the catch, or {@code null} if nothing was caught. */
    static Boolean itemQueuedAtCatch() {
        Armed a = armed;
        return a == null ? null : a.itemQueuedAtCatch;
    }

    /** The most queue items carrying the request's marker seen at once while the executor was held. */
    static int markedItemsSeenWhileHeld() {
        Armed a = armed;
        return a == null ? 0 : a.markedItemsSeen;
    }

    /** What the hold and the gate saw, for failure messages. */
    static String observed() {
        Armed a = armed;
        if (a == null) {
            return "not armed";
        }
        if (a.release != null) {
            return "armed item's executor caught " + a.restoredCatches.get() + " time(s), other executors' calls "
                    + a.otherExecutorCalls.get() + "; held now: " + a.holding + "; held " + a.heldMillis
                    + " ms, released by the test: " + a.releasedByTest + ", interrupted: " + a.interruptedWhileHeld
                    + "; at the catch the build was listed: "
                    + a.buildListedAtCatch + ", the item was queued: " + a.itemQueuedAtCatch;
        }
        return "gate seen " + a.gatesSeen.get() + " time(s), released by the catch: " + a.gateReleasedByCatch
                + "; restored item's executor caught " + a.restoredCatches.get() + " time(s), other executors' calls "
                + a.otherExecutorCalls.get() + "; init level at the catch " + a.levelAtCatch + ", at the release "
                + a.levelAtRelease + "; COMPLETED " + a.completedAfterMillis + " ms after the catch; held "
                + a.heldMillis + " ms; at the catch the build was listed: " + a.buildListedAtCatch
                + ", the item was queued: " + a.itemQueuedAtCatch + "; marked queue items seen while held: "
                + a.markedItemsSeen + " (the first " + a.markedItemFirstSeenMillis + " ms after the catch)"
                + "; the recovery's signal at the catch: " + a.recoveryActedAtCatch + ", first true "
                + a.recoveryActedAfterMillis + " ms after the catch (" + a.recoveryActedAfterCompletedMillis
                + " ms after COMPLETED), margin held: " + a.marginHeld
                + (a.recoverySignalFailure == null ? "" : ", signal failed: " + a.recoverySignalFailure);
    }
}
