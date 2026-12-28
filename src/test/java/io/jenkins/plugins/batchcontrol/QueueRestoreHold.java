package io.jenkins.plugins.batchcontrol;

import hudson.init.InitReactorListener;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jvnet.hudson.reactor.Task;

/**
 * Makes one startup ordering deterministic: core's queue restore runs only after a build of the
 * armed job has started (matrix note 382).
 *
 * <p>Core restores the queue in {@code hudson.model.Queue.init(Jenkins)}, an
 * {@code @Initializer(after = JOB_CONFIG_ADAPTED)}: it clears the in-memory queue, enters every
 * item of {@code $JENKINS_HOME/queue.xml} and renames the file to {@code queue.xml.bak}. Batch
 * Control's restart recovery is an initializer after the same milestone (docs/ARCHITECTURE.md
 * section 2), so the reactor may run the two in either order, on different threads, and the
 * executors already exist. This listener, registered in
 * {@code META-INF/services/hudson.init.InitReactorListener} (core reads that file with a
 * {@code ServiceLoader} when it builds the startup reactor), holds the queue-restore task on its
 * reactor thread until a build of the armed job has started, or until {@link #LIMIT_SECONDS} pass.
 * The other reactor tasks, the recovery among them, keep running meanwhile.
 *
 * <p>The wait is bounded because an implementation that never submits before the queue restore
 * starts no build while the restore is held; the hold then simply expires and startup continues.
 * An expired hold is a valid outcome, never a failure in itself.
 *
 * <p>The listener is inert unless a test arms it ({@link #arm}, then {@link #disarm} in a
 * {@code finally}), so it cannot affect another test in the same JVM. A test that arms it must
 * also assert {@link #restoresSeen()} is 1: it is 0 if core renamed the task or the service file
 * was not read, and the test would then measure nothing.
 *
 * <p>Written from docs/ARCHITECTURE.md section 2, docs/SPEC.md item 4 and core 2.568.3's
 * {@code hudson.model.Queue#init}, {@code hudson.init.InitReactorListener} and
 * {@code jenkins.InitReactorRunner} (no src/main knowledge).
 */
public final class QueueRestoreHold implements InitReactorListener {

    /** The longest the queue restore is held. */
    static final long LIMIT_SECONDS = 10;

    /** Core's display name of the queue-restore task ({@code TaskMethodFinder}: simple class name and method). */
    private static final String RESTORE_DISPLAY_NAME = "Queue.init";

    /** What {@code toString()} of the queue-restore task holds: the fully qualified method. */
    private static final String RESTORE_METHOD = "hudson.model.Queue.init(";

    private static volatile Armed armed;

    /** The armed job and what the hold observed. */
    private static final class Armed {
        final String job;
        final CountDownLatch buildStarted = new CountDownLatch(1);
        final AtomicInteger restoresSeen = new AtomicInteger();
        volatile Boolean releasedByBuildStart;

        Armed(String job) {
            this.job = job;
        }
    }

    /** Arms the hold for {@code jobFullName} until {@link #disarm()}. */
    static void arm(String jobFullName) {
        armed = new Armed(jobFullName);
    }

    /** Makes the listener inert again. */
    static void disarm() {
        armed = null;
    }

    /** Called by the arming test's run listener whenever a build starts. */
    static void buildStarted(String jobFullName) {
        Armed a = armed;
        if (a != null && a.job.equals(jobFullName)) {
            a.buildStarted.countDown();
        }
    }

    /** How many times core's queue-restore task started while armed (the fixture guard). */
    static int restoresSeen() {
        Armed a = armed;
        return a == null ? 0 : a.restoresSeen.get();
    }

    /**
     * Whether the hold ended because a build of the armed job had started ({@code true}), because
     * the bounded wait expired ({@code false}), or never ran ({@code null}).
     */
    static Boolean releasedByBuildStart() {
        Armed a = armed;
        return a == null ? null : a.releasedByBuildStart;
    }

    @Override
    public void onTaskStarted(Task task) {
        Armed a = armed;
        if (a == null || !isQueueRestore(task)) {
            return;
        }
        a.restoresSeen.incrementAndGet();
        boolean released;
        try {
            released = a.buildStarted.await(LIMIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            released = false;
        }
        a.releasedByBuildStart = released;
    }

    private static boolean isQueueRestore(Task task) {
        String displayName;
        try {
            displayName = task.getDisplayName();
        } catch (RuntimeException e) {
            return false;
        }
        return RESTORE_DISPLAY_NAME.equals(displayName) && String.valueOf(task).contains(RESTORE_METHOD);
    }
}
