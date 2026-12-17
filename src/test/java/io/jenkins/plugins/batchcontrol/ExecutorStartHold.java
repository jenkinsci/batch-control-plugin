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
import java.util.function.Predicate;
import jenkins.model.Jenkins;
import org.jvnet.hudson.reactor.Milestone;

/**
 * Holds the executor that starts one restored queue item inside core's start of a build, after
 * the build exists and before the item's actions are copied onto it, while Jenkins completes its
 * startup (matrix note 383, issue #203).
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
 *       and {@link #MARGIN_MILLIS} more have passed, at most {@link #HOLD_LIMIT_SECONDS} from the
 *       catch. Calls on other threads, for other jobs or for other queue items pass at once (the
 *       other executors' calls are counted).</li>
 *   <li>The gate. Registered in {@code META-INF/services/hudson.init.InitReactorListener} (core
 *       reads that file with a {@code ServiceLoader} when it builds the startup reactor, and calls
 *       those listeners before its own, which sets {@code Jenkins#getInitLevel()}), it holds the
 *       {@code COMPLETED} milestone until the hold has caught the executor, at most
 *       {@link #GATE_LIMIT_SECONDS}. Core restores {@code queue.xml} without dispatching it, and
 *       its periodic queue maintenance (every 5 s) may dispatch the item before or after startup
 *       completes; the gate makes it "before", which a slow startup also produces.</li>
 * </ul>
 *
 * <p>A test that arms it must assert {@link #restoredCatches()} is 1 and
 * {@link #completedWhileHeld()} is true: otherwise the hold never sat in the gap while startup
 * completed, and the test measured nothing.
 *
 * <p>Written from docs/ARCHITECTURE.md section 2, docs/SPEC.md item 4, issue #203 and core
 * 2.568.3's {@code hudson.model.Executor#run}, {@code hudson.model.Run#getEstimatedDuration},
 * {@code hudson.model.Queue#init} and {@code jenkins.InitReactorRunner} (no src/main knowledge).
 */
public final class ExecutorStartHold implements InitReactorListener {

    /** The longest the executor is held, from the catch. */
    static final long HOLD_LIMIT_SECONDS = 15;

    /** How long the executor stays held after Jenkins has reached {@code COMPLETED}. */
    static final long MARGIN_MILLIS = 2_000;

    /** The longest the {@code COMPLETED} milestone waits for the catch. */
    static final long GATE_LIMIT_SECONDS = 15;

    private static final long POLL_MILLIS = 20;

    private static volatile Armed armed;

    /** The armed job and item, and what the hold and the gate observed. */
    private static final class Armed {
        final String job;
        final long restoredItemId;
        final Predicate<Queue.Item> marked;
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

        Armed(String job, long restoredItemId, Predicate<Queue.Item> marked) {
            this.job = job;
            this.restoredItemId = restoredItemId;
            this.marked = marked;
        }
    }

    /**
     * Arms the hold for the executor that starts queue item {@code restoredItemId} of
     * {@code jobFullName}. {@code marked} tells which queue items carry the request's marker; the
     * hold counts them while it holds.
     */
    static void arm(String jobFullName, long restoredItemId, Predicate<Queue.Item> marked) {
        armed = new Armed(jobFullName, restoredItemId, marked);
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
            hold(a, executor, job);
        }
    }

    private static void hold(Armed a, Executor executor, Job<?, ?> job) {
        long caughtAt = System.nanoTime();
        long deadline = caughtAt + TimeUnit.SECONDS.toNanos(HOLD_LIMIT_SECONDS);
        a.levelAtCatch = Jenkins.get().getInitLevel();
        a.buildListedAtCatch = executor.getCurrentExecutable() instanceof Run<?, ?> run && job.getBuildByNumber(run.getNumber()) == run;
        a.itemQueuedAtCatch = Arrays.stream(Jenkins.get().getQueue().getItems()).anyMatch(i -> i.getId() == a.restoredItemId);
        a.caught.countDown();
        Long completedAt = null;
        try {
            while (true) {
                long now = System.nanoTime();
                if (completedAt == null && Jenkins.get().getInitLevel() == InitMilestone.COMPLETED) {
                    completedAt = now;
                    a.completedAfterMillis = TimeUnit.NANOSECONDS.toMillis(now - caughtAt);
                }
                long marked = Arrays.stream(Jenkins.get().getQueue().getItems()).filter(a.marked).count();
                if (marked > 0 && a.markedItemFirstSeenMillis == null) {
                    a.markedItemFirstSeenMillis = TimeUnit.NANOSECONDS.toMillis(now - caughtAt);
                }
                a.markedItemsSeen = Math.max(a.markedItemsSeen, (int) marked);
                if ((completedAt != null && now - completedAt >= TimeUnit.MILLISECONDS.toNanos(MARGIN_MILLIS)) || now >= deadline) {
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

    @Override
    public void onAttained(Milestone milestone) {
        Armed a = armed;
        if (a == null || milestone != InitMilestone.COMPLETED) {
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
        return "gate seen " + a.gatesSeen.get() + " time(s), released by the catch: " + a.gateReleasedByCatch
                + "; restored item's executor caught " + a.restoredCatches.get() + " time(s), other executors' calls "
                + a.otherExecutorCalls.get() + "; init level at the catch " + a.levelAtCatch + ", at the release "
                + a.levelAtRelease + "; COMPLETED " + a.completedAfterMillis + " ms after the catch; held "
                + a.heldMillis + " ms; at the catch the build was listed: " + a.buildListedAtCatch
                + ", the item was queued: " + a.itemQueuedAtCatch + "; marked queue items seen while held: "
                + a.markedItemsSeen + " (the first " + a.markedItemFirstSeenMillis + " ms after the catch)";
    }
}
