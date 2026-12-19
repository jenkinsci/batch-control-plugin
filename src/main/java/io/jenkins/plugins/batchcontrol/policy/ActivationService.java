package io.jenkins.plugins.batchcontrol.policy;

import com.cloudbees.hudson.plugins.folder.computed.ComputedFolder;
import hudson.model.Item;
import hudson.model.Job;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ActivationRequest;
import io.jenkins.plugins.batchcontrol.model.ActivationState;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.model.PendingCount;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.ops.NotificationDispatcher;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.security.ItemIdentity;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.Store;
import io.jenkins.plugins.batchcontrol.store.XmlChars;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

/**
 * Activation approval (SPEC item 6a, D-39): whether a run-controlled job may run unattended, and
 * the single entry point for every {@link ActivationRequest} state transition and every
 * {@link ActivationState} write. No other class changes either.
 *
 * <p>The activation lives in the plugin store, outside the job's {@code config.xml}, so none of
 * the configuration write paths (web form, REST, CLI, script, JCasC) can activate a job. It is
 * changed only by an approved {@code ACTIVATE}/{@code HOLD} request and, once, by the upgrade
 * seeding ({@link #seedExistingJobs()}).
 *
 * <p><b>Concurrency</b>: as in {@link RunRequestService}, every load, validate, transition and
 * persist sequence runs under one {@link ReentrantLock}, so a transition is an effective
 * compare-and-set. {@link #isActivated(Job)} takes no lock: the queue gate calls it while Jenkins
 * holds the queue lock, and it is answered from an in-memory cache (filled from the store on first
 * use per job and kept in step by every write here).
 *
 * <p><b>Failure families</b>: {@link IllegalArgumentException} for input validation,
 * {@link IllegalStateException} for wrong-state transitions, {@link AccessDeniedException} (403)
 * for authorization refusals.
 */
@Restricted(NoExternalUse.class)
public final class ActivationService {

    private static final Logger LOGGER = Logger.getLogger(ActivationService.class.getName());

    /** Same reason size cap as run and grant requests (D-22). */
    private static final int MAX_REASON_LENGTH = 4000;

    private static final ActivationService INSTANCE = new ActivationService();

    private final ReentrantLock lock = new ReentrantLock();
    private final Store store = Store.get();

    /**
     * Invalidations (rename, move, deletion, a superseding approval) of PENDING requests whose file
     * could not be read, or whose end could not be written, when they happened. Such a request cannot
     * be approved, and it is ended INVALIDATED as soon as it can be read and written
     * ({@link #applyMissedInvalidations}). Memory only.
     */
    private final MissedInvalidations missedInvalidations = new MissedInvalidations();

    /**
     * A cached state: whether it is activated, the directory marker it is bound to, and when the
     * activation last ended (S-25-03: read by the queue gate from memory, never from disk).
     */
    private record Cached(boolean activated, String identity, Long deactivatedAtMillis) {
        static final Cached NOT_ACTIVATED = new Cached(false, null, null);

        static Cached of(ActivationState state) {
            java.time.Instant ended = state.getDeactivatedAt();
            return new Cached(state.isActivated(), state.getItemIdentity(), ended == null ? null : ended.toEpochMilli());
        }
    }

    /** Item full name to its cached state, for the current Jenkins session only. */
    private final Map<String, Cached> activatedCache = new ConcurrentHashMap<>();
    private final Object cacheMonitor = new Object();
    /**
     * security-13 S-13-04: bumped by every cache write, under {@link #cacheMonitor}. A reader fills
     * the cache from the store only if no write happened since it started reading, so a HOLD or a
     * deletion can never be overwritten by a value read before it.
     */
    private final AtomicLong generation = new AtomicLong();
    private volatile WeakReference<Jenkins> cacheFor = new WeakReference<>(null);

    private ActivationService() {
    }

    public static ActivationService get() {
        return INSTANCE;
    }

    // ---------------------------------------------------------------- read API

    /**
     * Whether an approved activation is stored for this very item. The answer is
     * truthful: a computed child, which nobody activates, reports not activated; whether it may run
     * is {@link #mayRunUnattended(Job)}, which asks its computed-folder ancestor (D-46c).
     *
     * <p>Fails closed: a state that cannot be read, one bound to another directory than the
     * item's current one (a re-created item under an old name, S-13-09), or one whose directory
     * marker is missing or cannot be read now (D-80), counts as not activated.
     */
    public boolean isActivated(Item item) {
        Objects.requireNonNull(item, "item");
        String fullName = item.getFullName();
        Cached cached = cache().get(fullName);
        if (cached == null) {
            long before = generation.get();
            try {
                ActivationState state = store.loadActivationState(fullName);
                cached = state == null ? Cached.NOT_ACTIVATED : Cached.of(state);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, e, () -> "Could not read the activation state of '" + fullName
                        + "'; treating it as not activated");
                return false;
            }
            synchronized (cacheMonitor) {
                if (generation.get() == before) {
                    cache().putIfAbsent(fullName, cached);
                }
            }
        }
        if (!cached.activated()) {
            return false;
        }
        // D-80: the state counts only for the directory whose marker id it stores. A state stored
        // without one (the marker could not be written) or with a pre-D-80 file key (not converted,
        // D-69) cannot be shown to be this item's own.
        String current = ItemIdentity.of(item.getRootDir());
        if (current == null) {
            // SPEC 6a "fails closed": without the directory's marker the state cannot be shown to
            // be this item's own, so it does not count.
            LOGGER.warning(() -> "The activation marker in the directory of '" + fullName + "' is missing or "
                    + "cannot be read, so its activation cannot be confirmed as its own; treating the item as "
                    + "not activated");
            return false;
        }
        if (!current.equals(cached.identity())) {
            LOGGER.fine(() -> "The activation stored for '" + fullName + "' belongs to another directory; "
                    + "treating the item as not activated");
            return false;
        }
        return true;
    }

    /**
     * e2e-04 FD-07, security-25 S-25-03: the part of a refusal record's coalescing key that changes
     * when the item's activation ends: {@code never-activated}, {@code held-<epoch millis>}, or
     * {@code unknown} when the state cannot be read. Answered from the activation cache that
     * {@link #isActivated(Item)} fills, so the queue gate does not read the disk; never throws.
     */
    public String holdEpoch(Item item) {
        try {
            Cached cached = cache().get(item.getFullName());
            if (cached == null) {
                isActivated(item); // fills the cache (or fails closed and leaves it empty)
                cached = cache().get(item.getFullName());
            }
            if (cached == null) {
                return "unknown";
            }
            return cached.deactivatedAtMillis() == null ? "never-activated" : "held-" + cached.deactivatedAtMillis();
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not tell when the activation of '" + item.getFullName() + "' ended", e);
            return "unknown";
        }
    }

    /** Job form of {@link #isActivated(Item)}. */
    public boolean isActivated(Job<?, ?> job) {
        return isActivated((Item) job);
    }

    /**
     * The queue gate's activation input (SPEC item 6a, D-46): whether the job may start on a cause
     * that is not a human submission. A computed child asks the item that carries its activation
     * ({@link #activationSubject}); any other job asks itself.
     */
    public boolean mayRunUnattended(Job<?, ?> job) {
        return isActivated(activationSubject(job));
    }

    /**
     * The item whose activation governs {@code item} (D-46c, D-82): the item itself, or for a
     * computed child its nearest computed-folder ancestor, or for a job's sub-item (a matrix
     * configuration, a Maven module) its parent job, resolved again while the item reached is
     * itself such a child (a repository project of an organization folder is carried by the
     * organization folder, which is the item that was created and can be requested on; a
     * configuration of a matrix project inside a multibranch project by that project).
     */
    public static Item activationSubject(Item item) {
        Item subject = item;
        while (subject.getParent() instanceof ComputedFolder || isSubItem(subject)) {
            subject = (Item) subject.getParent();
        }
        return subject;
    }

    /**
     * Whether the item carries an activation of its own: a job or a computed folder that is not
     * itself a computed child (D-46) nor a job's sub-item (D-82).
     */
    public static boolean isSubject(Item item) {
        return (item instanceof Job || item instanceof ComputedFolder) && !isComputedChild(item)
                && !isSubItem(item);
    }

    /**
     * D-82: whether {@code item} is a sub-item of a job (a multi-configuration project's
     * configuration, a Maven module): its parent is itself a job. It has no activation or approval
     * state of its own; the queue gate applies its parent job's ({@link #governingJob}).
     */
    public static boolean isSubItem(Item item) {
        return item.getParent() instanceof Job;
    }

    /**
     * D-82: the job whose approval property governs {@code job} at the queue gate: the job itself,
     * or for a sub-item the topmost job among its parents (a configuration's matrix project).
     */
    public static Job<?, ?> governingJob(Job<?, ?> job) {
        Job<?, ?> governing = job;
        while (governing.getParent() instanceof Job) {
            governing = (Job<?, ?>) governing.getParent();
        }
        return governing;
    }

    /** The stored activation state of an item, or {@code null} if none is stored. */
    public ActivationState getState(String jobFullName) {
        return store.loadActivationState(jobFullName);
    }

    /** The stored activation state of an item (a job or a computed folder), or {@code null}. */
    public ActivationState getState(Item item) {
        return getState(item.getFullName());
    }

    /** Job form of {@link #getState(Item)}. */
    public ActivationState getState(Job<?, ?> job) {
        return getState((Item) job);
    }

    /** Loads an activation request by id, or {@code null}. */
    public ActivationRequest load(String id) {
        return store.loadActivationRequest(id);
    }

    /** All stored activation requests, in creation order. */
    public List<ActivationRequest> list() {
        return store.listActivationRequests();
    }

    /**
     * D-38b: whether {@code auth} filed at least one activation or hold request, in any status
     * (the requester always sees their own, P-09). Answered from the store's in-memory index; no
     * item is visited.
     */
    public boolean hasOwnRequests(org.springframework.security.core.Authentication auth) {
        if (auth == null || ACL.isAnonymous2(auth)) {
            return false;
        }
        return store.hasActivationRequestBy(auth.getName());
    }

    /**
     * D-38b: whether the current user could request an activation or hold of {@code item}: the
     * permission checks of {@link #create(Item, ActivationRequest.Action, String, List)}, namely
     * {@code BatchControl/Request} and {@code Item/Read} on the item. Screens use it to show the
     * request form; {@code create} still checks for real.
     */
    public boolean canRequest(Item item) {
        return item != null && item.hasPermission(BatchControlPermissions.REQUEST)
                && item.hasPermission(Item.READ);
    }

    /**
     * D-38b: whether the current user may cancel {@code request}: its requester holding
     * {@code BatchControl/Request} on the item, or a Manage holder. Permission only.
     */
    public boolean canCancel(ActivationRequest request) {
        return ApprovalPolicy.callerIsRequesterWithRequest(request.getRequester(), request.getJobFullName())
                || Jenkins.get().hasPermission(BatchControlPermissions.MANAGE);
    }

    /**
     * D-38b: whether the current user may change the approvers of {@code request}: its requester
     * holding {@code BatchControl/Request} on the item. Permission only.
     */
    public boolean canChangeApprovers(ActivationRequest request) {
        return ApprovalPolicy.callerIsRequesterWithRequest(request.getRequester(), request.getJobFullName());
    }

    /** The PENDING activation and hold requests, in creation order (the approval inbox). */
    public List<ActivationRequest> listPending() {
        List<ActivationRequest> pending = new ArrayList<>();
        for (ActivationRequest request : store.listOpenActivationRequests()) {
            if (request.getStatus() == RequestStatus.PENDING) {
                pending.add(request);
            }
        }
        return pending;
    }

    /** The PENDING requests on which {@code userId} is a designated approver. */
    public List<ActivationRequest> listPendingFor(String userId) {
        List<ActivationRequest> mine = new ArrayList<>();
        for (ActivationRequest request : listPending()) {
            if (request.isDesignatedApprover(userId)) {
                mine.add(request);
            }
        }
        return mine;
    }

    /**
     * D-61: the PENDING activation and hold requests that concern {@code auth}, read from the open-request index only
     * (no history scan): those awaiting their decision as a designated approver holding
     * Jenkins-level {@code BatchControl/Approve}, else their own. Every counted request is visible
     * to {@code auth} under P-09. The single source for the tab badge and the section.
     */
    public PendingCount countPendingFor(Authentication auth) {
        return PendingCounter.count(store.listOpenActivationRequests(), auth, ActivationRequest::getStatus, ActivationRequest::isDesignatedApprover,
                ActivationRequest::getRequester);
    }

    /**
     * The PENDING requests counted as {@link PendingCount#getAwaitingDecision()} by
     * {@link #countPendingFor(Authentication)}, in creation order (oldest, the one closest to its
     * timeout, first): empty unless {@code auth} holds Jenkins-level {@code BatchControl/Approve}.
     */
    public List<ActivationRequest> listAwaitingDecision(Authentication auth) {
        if (!PendingCounter.isCountable(auth) || !PendingCounter.isApprover(auth)) {
            return List.of();
        }
        return listPendingFor(auth.getName());
    }

    /** The PENDING requests of one job, in creation order. */
    public List<ActivationRequest> listPendingForJob(String jobFullName) {
        List<ActivationRequest> forJob = new ArrayList<>();
        for (ActivationRequest request : listPending()) {
            if (request.getJobFullName().equals(jobFullName)) {
                forJob.add(request);
            }
        }
        return forJob;
    }

    // ---------------------------------------------------------------- creation (SPEC 6a)

    /** Job form of {@link #create(Item, ActivationRequest.Action, String, List)}. */
    public ActivationRequest create(Job<?, ?> job, ActivationRequest.Action action, String reason,
                                    List<String> approvers) {
        return create((Item) job, action, reason, approvers);
    }

    /**
     * Creates a PENDING activation or hold request for the job. The requester is the current
     * authentication and needs {@code BatchControl/Request} plus {@code Item/Read} on the job
     * (D-39). Validation as for run requests: a reason of at most {@value #MAX_REASON_LENGTH}
     * characters and a designated approver set that passes the SPEC item 3 rules, including the
     * job's own approver list (D-37).
     *
     * <p>{@code ACTIVATE} is refused for a job that is already activated and {@code HOLD} for a job
     * that is not, since neither could change anything. A computed child (D-32) is not controlled
     * and cannot be the subject of a request.
     */
    public ActivationRequest create(Item job, ActivationRequest.Action action, String reason,
                                    List<String> approvers) {
        Objects.requireNonNull(job, "job");
        Objects.requireNonNull(action, "action");
        // D-38b: Request is checked on the item (granted there, on a folder, or globally).
        job.checkPermission(BatchControlPermissions.REQUEST);
        job.checkPermission(Item.READ);
        String requester = Jenkins.getAuthentication2().getName();

        if (reason == null || reason.trim().isEmpty()) {
            throw new IllegalArgumentException("A reason is required to create an activation request.");
        }
        if (reason.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("The reason must not exceed "
                    + MAX_REASON_LENGTH + " characters.");
        }
        // R1-01: the reason is written into the request file, which XML 1.0 must be able to read back.
        XmlChars.requireStorable(reason, "reason");
        if (!isSubject(job)) {
            Item carrier = activationSubject(job);
            throw new IllegalArgumentException("'" + job.getFullName() + "' does not carry an activation of "
                    + "its own" + (carrier != job ? "; request it on '" + carrier.getFullName() + "'" : "")
                    + ".");
        }
        boolean activated = isActivated(job);
        if (action == ActivationRequest.Action.ACTIVATE && activated) {
            throw new IllegalArgumentException("Job '" + job.getFullName() + "' is already activated.");
        }
        if (action == ActivationRequest.Action.HOLD && !activated) {
            throw new IllegalArgumentException("Job '" + job.getFullName() + "' is not activated, so it "
                    + "cannot be put on hold.");
        }
        List<String> designated = ApprovalPolicy.checkDesignation(requester, approvers,
                job instanceof Job ? (Job<?, ?>) job : null);

        ActivationRequest request = ActivationRequest.create(job.getFullName(), action, reason,
                requester, designated);
        lock.lock();
        try {
            store.saveActivationRequest(request);
        } finally {
            lock.unlock();
        }
        NotificationDispatcher.activation(NotificationEvent.REQUEST_CREATED, request);
        return request;
    }

    // ---------------------------------------------------------------- decisions (SPEC 3, 6a)

    /**
     * Approves a PENDING request and applies it: {@code ACTIVATE} marks the job activated and
     * writes an {@link ChangeType#ACTIVATED} record, {@code HOLD} marks it not activated and writes
     * a {@link ChangeType#HELD} record. The caller must be a designated approver holding
     * {@code BatchControl/Approve} (or the administrator self-approval path), exactly as for a run
     * request. A request past its pending timeout is expired instead; a request whose job no
     * longer exists is invalidated.
     */
    public ActivationRequest approve(String id, String comment) {
        // R1-01: refused before anything changes, as for run requests (D-72b (2)).
        XmlChars.requireStorable(comment, "comment");
        ActivationRequest request;
        lock.lock();
        try {
            request = require(id);
            if (request.getStatus() != RequestStatus.PENDING) {
                throw new IllegalStateException("Activation request " + id + " is "
                        + request.getStatus() + " and can no longer be approved.");
            }
            boolean selfApproval = ApprovalPolicy.checkJobDecision(request.getId(), request.getRequester(),
                    request.getApprovers(), request.getJobFullName());
            // Its job was renamed, moved or deleted, or another request of it was approved, while its
            // file could not be read: it ends now instead.
            String missed = missedInvalidations.reasonFor(id, request.getJobFullName());
            if (missed != null) {
                invalidate(request, missed);
                throw new IllegalStateException("Activation request " + id + " is now INVALIDATED: " + missed);
            }
            Instant now = BatchClock.now();
            if (pendingExpired(request, now)) {
                String reason = EndReasons.pendingExpired();
                request.setStatus(RequestStatus.EXPIRED);
                request.setDecisionComment(reason);
                store.saveActivationRequest(request);
                NotificationDispatcher.activationEnded(NotificationEvent.EXPIRED, request, true, reason);
                throw new IllegalStateException("Activation request " + id
                        + " passed its pending timeout and is now EXPIRED.");
            }
            // The decision checks are complete; jobForPolicy looks the job up as SYSTEM so an
            // approver without Item/Read on the job can still decide (the same rule as for run requests).
            Item subject = ApprovalPolicy.itemForPolicy(request.getJobFullName());
            if (subject == null || !isSubject(subject)) {
                request.setStatus(RequestStatus.INVALIDATED);
                request.setDecisionComment("Target job no longer exists");
                store.saveActivationRequest(request);
                NotificationDispatcher.activationEnded(NotificationEvent.INVALIDATED, request, true,
                        "Target job no longer exists");
                throw new IllegalStateException("Job '" + request.getJobFullName()
                        + "' no longer exists; activation request " + id + " is now INVALIDATED.");
            }
            // D-80: the state is bound to the marker in the item's directory, written now if there is
            // none. An activation without it would never count, so an ACTIVATE is not approved then:
            // the request stays PENDING and can be approved once the directory is writable.
            String identity = ItemIdentity.ensure(subject.getRootDir());
            if (identity == null && request.getAction() == ActivationRequest.Action.ACTIVATE) {
                throw new IllegalStateException("The activation marker of '" + request.getJobFullName()
                        + "' cannot be written in its directory, so activation request " + id
                        + " cannot be approved now; it stays PENDING.");
            }
            String decider = Jenkins.getAuthentication2().getName();
            // #36: the new state is written before the request is saved as APPROVED. A state that
            // cannot be written refuses the approval with nothing changed: the request stays PENDING,
            // memory and the state file keep the old state, no record is written and no other
            // request is invalidated.
            ActivationState previous = applyApprovedState(request, decider, now, identity);
            request.setStatus(RequestStatus.APPROVED);
            request.setDecidedAt(now);
            request.setDecidedBy(decider);
            request.setDecisionComment(comment);
            request.setSelfApproved(selfApproval);
            try {
                store.saveActivationRequest(request);
            } catch (RuntimeException e) {
                // The request stays PENDING, so the state goes back to what it was.
                restoreState(request.getJobFullName(), previous, e);
                throw e;
            }
            recordApproved(request, decider, selfApproval);
            // S-13-07: the other pending requests of the item were asked against the state before
            // this decision; a stale ACTIVATE must not be able to undo this HOLD (or the reverse).
            invalidatePending(request.getJobFullName(), false, "Superseded by the approval of activation request "
                    + request.getId());
        } finally {
            lock.unlock();
        }
        NotificationDispatcher.activation(NotificationEvent.APPROVED, request);
        return request;
    }

    /**
     * Writes the state of a request being approved, before the request is saved (#36); under
     * {@link #lock}. A write that fails throws {@link io.jenkins.plugins.batchcontrol.store.StoreWriteException}
     * and leaves the state file as it was (the write is atomic) and memory following that file.
     *
     * @return the state it replaced; {@code null} when there was none or it could not be read
     */
    private ActivationState applyApprovedState(ActivationRequest request, String decider, Instant now, String identity) {
        String fullName = request.getJobFullName();
        ActivationState state;
        ActivationState previous;
        if (request.getAction() == ActivationRequest.Action.ACTIVATE) {
            previous = loadStateQuietly(fullName);
            state = ActivationState.activated(fullName, decider, now, request.getId(), identity);
        } else {
            previous = store.loadActivationState(fullName);
            state = previous == null
                    ? ActivationState.notActivated(fullName, identity).heldBy(decider, now, request.getId())
                    : previous.heldBy(decider, now, request.getId());
        }
        String key = state.getJobFullName();
        // S-13-04/05: memory says "not activated" while the file is replaced ...
        setCached(key, Cached.NOT_ACTIVATED);
        try {
            store.saveActivationState(state);
        } catch (RuntimeException e) {
            // ... and #36: a refused write left the file as it was, so memory follows the file again.
            forgetCached(key);
            throw e;
        }
        setCached(key, Cached.of(state));
        return previous;
    }

    /**
     * Writes the change record of an approval whose state and request are saved; under
     * {@link #lock}. A change record that cannot be written does not fail the approval
     * ({@link #appendRecord}): the caller still invalidates the other pending requests (S-13-07)
     * and sends the approval notification.
     */
    private void recordApproved(ActivationRequest request, String decider, boolean selfApproval) {
        String fullName = request.getJobFullName();
        boolean activate = request.getAction() == ActivationRequest.Action.ACTIVATE;
        String detail = (activate ? "Activated" : "Put on hold") + " by approval of activation request "
                + request.getId() + " (" + request.getAction() + ", requested by " + request.getRequester()
                + (selfApproval ? ", self-approved" : "") + ")";
        appendRecord(ChangeRecord.create(activate ? ChangeType.ACTIVATED : ChangeType.HELD,
                fullName, decider, detail));
        LOGGER.info(() -> "Job '" + fullName + "' " + (activate ? "activated" : "put on hold")
                + " by '" + decider + "' (activation request " + request.getId() + ")");
    }

    /**
     * Puts back the state an approval replaced when the approved request could not be saved (#36),
     * so the PENDING request and the state agree. A state that cannot be put back is logged; the
     * item is then left not activated at worst, never activated (S-13-05).
     */
    private void restoreState(String fullName, ActivationState previous, RuntimeException cause) {
        try {
            if (previous == null) {
                deleteState(fullName);
            } else {
                saveState(previous);
            }
        } catch (RuntimeException again) {
            cause.addSuppressed(again);
            LOGGER.log(Level.SEVERE, again, () -> "The approved activation request of '" + fullName + "' could not be"
                    + " saved, and its activation state could not be put back; it stays not activated");
        }
    }

    /** The stored state of {@code fullName}, or {@code null} when there is none or it cannot be read. */
    private ActivationState loadStateQuietly(String fullName) {
        try {
            return store.loadActivationState(fullName);
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, e, () -> "Could not read the activation state of '" + fullName + "'");
            return null;
        }
    }

    /** Rejects a PENDING request; the comment is mandatory (SPEC item 5 rule). Nothing else changes. */
    public ActivationRequest reject(String id, String comment) {
        if (comment == null || comment.trim().isEmpty()) {
            throw new IllegalArgumentException("A comment is required to reject an activation request.");
        }
        XmlChars.requireStorable(comment, "comment"); // R1-01
        ActivationRequest request;
        lock.lock();
        try {
            request = require(id);
            if (request.getStatus() != RequestStatus.PENDING) {
                throw new IllegalStateException("Activation request " + id + " is "
                        + request.getStatus() + " and can no longer be rejected.");
            }
            ApprovalPolicy.checkJobDecision(request.getId(), request.getRequester(), request.getApprovers(),
                    request.getJobFullName());
            request.setStatus(RequestStatus.REJECTED);
            request.setDecidedAt(BatchClock.now());
            request.setDecidedBy(Jenkins.getAuthentication2().getName());
            request.setDecisionComment(comment);
            store.saveActivationRequest(request);
        } finally {
            lock.unlock();
        }
        NotificationDispatcher.activation(NotificationEvent.REJECTED, request);
        return request;
    }

    /** Cancels a PENDING request; requester or a Manage holder only (SPEC item 7 rule). */
    public ActivationRequest cancel(String id) {
        String caller = Jenkins.getAuthentication2().getName();
        lock.lock();
        try {
            ActivationRequest request = require(id);
            if (!canCancel(request)) {
                throw new AccessDeniedException("Only the requester, holding BatchControl/Request on the job, "
                        + "or a Manage holder may cancel activation request " + id + ".");
            }
            if (request.getStatus() != RequestStatus.PENDING) {
                throw new IllegalStateException("Activation request " + id + " is "
                        + request.getStatus() + "; only PENDING requests can be cancelled.");
            }
            request.setStatus(RequestStatus.CANCELLED);
            // e2e-03 DEF-13: the history names who cancelled and when (the requester or a
            // Manage holder), in the same fields a decision uses.
            request.setDecidedAt(BatchClock.now());
            request.setDecidedBy(caller);
            store.saveActivationRequest(request);
            NotificationDispatcher.activationEnded(NotificationEvent.CANCELLED, request, true, "Cancelled by " + caller);
            return request;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Replaces the designated approver set of a PENDING request; requester only (D-26, D-37).
     * Recorded as (previous set, new set, changed by, time).
     */
    public ActivationRequest changeApprovers(String id, List<String> newApprovers) {
        String caller = Jenkins.getAuthentication2().getName();
        ActivationRequest request;
        lock.lock();
        try {
            request = require(id);
            if (!canChangeApprovers(request)) {
                throw new AccessDeniedException("Only the requester, holding BatchControl/Request on the job, "
                        + "may change the approvers of activation request " + id + ".");
            }
            if (request.getStatus() != RequestStatus.PENDING) {
                throw new RequestNotPendingException("activation request", request.getStatus());
            }
            // Resolved as SYSTEM after the requester check above (ApprovalPolicy.jobForPolicy).
            Job<?, ?> job = ApprovalPolicy.jobForPolicy(request.getJobFullName());
            List<String> designated = ApprovalPolicy.checkDesignation(request.getRequester(), newApprovers, job);
            request.addApproverChange(new ActivationRequest.ApproverChange(
                    request.getApprovers(), designated, caller, BatchClock.now()));
            request.setApprovers(designated);
            store.saveActivationRequest(request);
        } finally {
            lock.unlock();
        }
        NotificationDispatcher.activation(NotificationEvent.APPROVERS_CHANGED, request);
        return request;
    }

    // ---------------------------------------------------------------- expiry (SPEC 7)

    /**
     * Expires PENDING requests past {@code pendingTimeoutHours}, the run-request timeout. Called
     * by the periodic work; the truth stays the clock comparison ({@link #approve} expires a late
     * request on its own).
     */
    public void expireOverduePending() {
        Instant now = BatchClock.now();
        for (ActivationRequest snapshot : store.listOpenActivationRequests()) {
            if (snapshot.getStatus() != RequestStatus.PENDING) {
                continue;
            }
            lock.lock();
            try {
                ActivationRequest request = store.loadActivationRequest(snapshot.getId());
                if (request != null && request.getStatus() == RequestStatus.PENDING
                        && pendingExpired(request, now)) {
                    String reason = EndReasons.pendingExpired();
                    request.setStatus(RequestStatus.EXPIRED);
                    request.setDecisionComment(reason);
                    store.saveActivationRequest(request);
                    NotificationDispatcher.activationEnded(NotificationEvent.EXPIRED, request, true, reason);
                    LOGGER.info(() -> "Activation request " + request.getId() + " expired (pending timeout)");
                }
            } catch (RuntimeException e) {
                // One request that cannot be read or written never ends the expiry of the others; it
                // is tried again on the next run (an approval compares the clock meanwhile).
                LOGGER.log(Level.WARNING, e, () -> "Could not expire activation request " + snapshot.getId()
                        + "; it is tried again on the next run");
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * D-36: sends {@link NotificationEvent#EXPIRING} once per PENDING request close to its timeout.
     * Each request is handled on its own: one that cannot be read or written is logged and tried
     * again on the next run, and never keeps the others from their notice.
     */
    public void notifyExpiring() {
        Instant now = BatchClock.now();
        Duration lead = Duration.ofMinutes(
                BatchControlGlobalConfiguration.get().getNotifyBeforeExpiryMinutes());
        for (ActivationRequest snapshot : store.listOpenActivationRequests()) {
            if (snapshot.getStatus() != RequestStatus.PENDING || snapshot.isExpiringNotified()) {
                continue;
            }
            ActivationRequest notified = null;
            lock.lock();
            try {
                ActivationRequest request = store.loadActivationRequest(snapshot.getId());
                if (request != null && request.getStatus() == RequestStatus.PENDING
                        && !request.isExpiringNotified()) {
                    Instant expiresAt = pendingExpiry(request);
                    if (now.isBefore(expiresAt) && !now.isBefore(expiresAt.minus(lead))) {
                        request.setExpiringNotified(true);
                        store.saveActivationRequest(request);
                        notified = request;
                    }
                }
            } catch (RuntimeException e) {
                // Not marked (the flag is only ever stored before the dispatch), so the next run tries again.
                LOGGER.log(Level.WARNING, "Could not send the EXPIRING notification of activation request "
                        + snapshot.getId() + "; it is tried again on the next run", e);
            } finally {
                lock.unlock();
            }
            if (notified != null) {
                NotificationDispatcher.activation(NotificationEvent.EXPIRING, notified);
            }
        }
    }

    // ---------------------------------------------------------------- item lifecycle (SPEC 6a)

    /**
     * A job was renamed or moved: its activation follows it, and PENDING requests
     * on the old name end INVALIDATED, as run requests do (D-21: the approver reviewed another
     * identity). Runs regardless of the switches; it is bookkeeping, not control.
     */
    public void relocate(String oldFullName, String newFullName) {
        lock.lock();
        try {
            ActivationState state = store.loadActivationState(oldFullName);
            if (state != null) {
                // #32: decided before the write, while only the old name's file exists. Asked after
                // it, a Linux kernel over a case-insensitive host directory can still answer from the
                // entry it cached for the old spelling ("another file"), and deleting that name then
                // deletes the state just written.
                boolean oneFile = store.isSameActivationFile(oldFullName, newFullName);
                // D-89: the new key's record export event names the old one (previousKey).
                try (io.jenkins.plugins.batchcontrol.store.ExportingStore.Scope renamed =
                             io.jenkins.plugins.batchcontrol.store.ExportingStore.relocating(oldFullName)) {
                    saveState(state.copyFor(newFullName));
                }
                if (oneFile) {
                    // A case-only rename on a case-insensitive file system: the atomic write replaced
                    // the one file both names find, so it is never deleted (that would end the
                    // activation at the next restart), only given the new name's case.
                    setCached(oldFullName, Cached.NOT_ACTIVATED);
                    store.matchActivationFileCase(newFullName);
                } else {
                    deleteState(oldFullName);
                }
            } else {
                // A state left behind under the new name by an earlier job must not be inherited.
                deleteState(newFullName);
            }
            invalidatePending(oldFullName, false, "Target job renamed or moved: '" + oldFullName
                    + "' -> '" + newFullName + "'");
        } finally {
            lock.unlock();
        }
    }

    /**
     * D-59a (SPEC 6a): {@code item} was moved from {@code oldFullName} by {@code mover}, a user
     * without Overall/Administer, while run control and change control were on. It starts over
     * like a newly created item: it is no longer activated, and a {@link ChangeType#HELD} record
     * naming the move and the mover is written. Called after the move completed (the state has
     * already followed the item through {@link #relocate}). A computed child or a job's sub-item
     * carries no activation of its own (D-46, D-82) and is skipped; a computed folder, which
     * carries its children's, is held.
     * The D-34 configuration lock is applied by the caller. The caller checks the switches.
     *
     * @return whether the item was handled (a job or computed folder that is not a computed child)
     */
    public boolean holdAfterMove(Item item, String oldFullName, String mover) {
        Objects.requireNonNull(item, "item");
        if (!isSubject(item)) {
            return false;
        }
        String fullName = item.getFullName();
        lock.lock();
        try {
            Instant now = BatchClock.now();
            ActivationState existing = store.loadActivationState(fullName);
            boolean wasActivated = existing != null && existing.isActivated();
            ActivationState state = existing == null
                    ? ActivationState.notActivated(fullName, ItemIdentity.ensure(item.getRootDir())).heldBy(mover, now, null)
                    : existing.heldBy(mover, now, null);
            saveState(state);
            // The hold is applied: a record that cannot be written does not keep the caller from
            // the D-34 lock (appendRecord).
            appendRecord(ChangeRecord.create(ChangeType.HELD, fullName, mover,
                    moveHoldDetail(oldFullName, fullName, mover, wasActivated, item instanceof Job)));
            LOGGER.info(() -> "Job '" + fullName + "' moved from '" + oldFullName + "' by '" + mover
                    + "' under change control: no longer activated (D-59a)");
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** The detail of the {@link ChangeType#HELD} record of {@link #holdAfterMove}. */
    static String moveHoldDetail(String oldFullName, String newFullName, String mover, boolean wasActivated,
                                 boolean job) {
        return "Put on hold by a move: moved from '" + oldFullName + "' to '" + newFullName + "' by '" + mover
                + "' while change control is on; " + (wasActivated ? "it is no longer activated" : "it stays not activated")
                + (job ? " and starts locked like a new job (approvalRequired, blockTimer and blockUpstream on, no"
                        + " allowed upstream jobs)" : "");
    }

    /**
     * A job was deleted: its activation is removed and its PENDING requests end
     * INVALIDATED, so a later job of the same name starts not activated and cannot be activated by
     * a request that was about another job. For a deleted folder the same applies to everything
     * stored below it.
     */
    public void remove(String fullName, boolean withDescendants) {
        lock.lock();
        try {
            deleteState(fullName);
            invalidatePending(fullName, false, "Target job deleted: '" + fullName + "'");
            if (withDescendants) {
                String prefix = fullName + "/";
                for (ActivationState state : store.listActivationStates()) {
                    if (state.getJobFullName() != null && state.getJobFullName().startsWith(prefix)) {
                        deleteState(state.getJobFullName());
                    }
                }
                // Everything below the folder, in one pass over the open requests (the folder's own
                // requests were ended just above).
                invalidatePending(fullName, true, "Target job deleted with its folder: '" + fullName + "'");
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * An item was created (SPEC item 6a, D-45, D-46). For an item that carries its own activation
     * (a job or a computed folder that is not a computed child):
     * <ul>
     *   <li>run control on: an explicit not-activated state is stored (S-13-06), so a retried
     *       seeding never activates it and nothing left under the name is inherited (S-13-04);</li>
     *   <li>run control off: it is recorded as activated by {@link ActivationState#UNCONTROLLED}
     *       with an {@link ChangeType#ACTIVATED} record (S-13-10), so turning run control on later
     *       never stops a schedule created in between.</li>
     * </ul>
     * A computed child or a job's sub-item (D-82) carries no state of its own; anything stored
     * under its name is discarded.
     * The state is bound to the item's directory marker (S-13-09).
     */
    public void onItemCreated(Item item) {
        Objects.requireNonNull(item, "item");
        String fullName = item.getFullName();
        lock.lock();
        try {
            if (!isSubject(item)) {
                // S-14-03: whatever the item is, a state left under its name is not its own.
                if (store.loadActivationState(fullName) != null) {
                    deleteState(fullName);
                }
                return;
            }
            // D-80: a new item's directory has no marker (Jenkins' copy copies only config.xml), so
            // this writes one with a new id; nothing stored for an earlier item of the name matches it.
            String identity = ItemIdentity.ensure(item.getRootDir());
            if (BatchControlGlobalConfiguration.get().isRunControlEnabled()) {
                saveState(ActivationState.notActivated(fullName, identity));
                return;
            }
            saveState(ActivationState.activated(fullName, ActivationState.UNCONTROLLED, BatchClock.now(), null,
                    identity));
            appendRecord(ChangeRecord.create(ChangeType.ACTIVATED, fullName,
                    ActivationState.UNCONTROLLED, "Activated at creation: '" + fullName + "' was created while "
                            + "run control was off, so it counts as in service"));
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- upgrade seeding (SPEC 6a)

    /**
     * One-time upgrade seeding: when {@code activations/.schema} is absent, every job that exists
     * now (other than a computed child, D-32) is recorded as activated with
     * {@code activatedBy = upgrade} and one {@link ChangeType#ACTIVATED} record, and then the marker
     * is written. With the marker present this does nothing, so it never re-seeds, not even after
     * the activation files are removed. A job that already has a stored state is left alone, so a
     * seeding interrupted before the marker was written completes without duplicates.
     *
     * <p>Seeding does not depend on the switches: installing with run control off and turning it
     * on later must not stop an existing schedule either. With run control off the state has no
     * effect.
     *
     * <p>Must run with every job visible: it is called from an initializer, which runs as SYSTEM.
     *
     * @return the number of jobs seeded, or {@code -1} when the marker was already present
     */
    public int seedExistingJobs() {
        // ACL.SYSTEM2 switch (S-13-11): seeding must see every job and computed folder whoever the
        // calling thread runs as. No permission check precedes it because nothing is decided for a
        // user here: it only records the items that exist at first install, once.
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            return seedAsSystem();
        }
    }

    private int seedAsSystem() {
        lock.lock();
        try {
            if (store.isActivationSchemaMarked()) {
                return -1;
            }
            Instant now = BatchClock.now();
            int seeded = 0;
            for (Item item : Jenkins.get().allItems(Item.class)) {
                if (!isSubject(item)) {
                    continue;
                }
                String fullName = item.getFullName();
                if (store.loadActivationState(fullName) != null) {
                    continue;
                }
                saveState(ActivationState.activated(fullName, ActivationState.UPGRADE, now, null,
                        ItemIdentity.ensure(item.getRootDir())));
                // A record that cannot be written does not stop the seeding before the schema marker
                // (markActivationSchema below).
                appendRecord(ChangeRecord.create(ChangeType.ACTIVATED, fullName,
                        ActivationState.UPGRADE, "Activated by upgrade: the job existed when activation "
                                + "approval was installed, so its schedule keeps running"));
                seeded++;
            }
            store.markActivationSchema();
            int count = seeded;
            LOGGER.info(() -> "Activation approval installed: " + count + " existing jobs recorded as activated "
                    + "(activatedBy=upgrade); jobs created from now on start not activated");
            return seeded;
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- internals

    /**
     * D-32: a job its parent computes for itself (a multibranch branch job, an organization
     * folder's repositories) is not controlled and needs no activation. Same test as the D-31/D-34
     * default in {@code listener.ItemChangeListener}.
     */
    public static boolean isComputedChild(Item item) {
        return item.getParent() instanceof ComputedFolder;
    }

    private void saveState(ActivationState state) {
        // S-13-04/05: the cache is reset before the write, so a failed write can only leave the
        // item not activated in memory, never activated.
        setCached(state.getJobFullName(), Cached.NOT_ACTIVATED);
        store.saveActivationState(state);
        setCached(state.getJobFullName(), Cached.of(state));
    }

    /**
     * Removes the stored state (S-13-05): the cache says "not activated" first, and when the file
     * cannot be deleted an explicit not-activated state is written over it, so a failure never
     * leaves the item activated.
     */
    private void deleteState(String fullName) {
        setCached(fullName, Cached.NOT_ACTIVATED);
        try {
            store.deleteActivationState(fullName);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, e, () -> "Could not delete the activation state of '" + fullName
                    + "'; overwriting it with a not-activated state");
            try {
                store.saveActivationState(ActivationState.notActivated(fullName, null));
            } catch (RuntimeException again) {
                e.addSuppressed(again);
                LOGGER.log(Level.SEVERE, e, () -> "The activation state of '" + fullName + "' could neither be "
                        + "deleted nor overwritten; it stays not activated until the next restart reads the file");
            }
        }
    }

    private void setCached(String fullName, Cached value) {
        synchronized (cacheMonitor) {
            generation.incrementAndGet();
            cache().put(fullName, value);
        }
    }

    /** Drops the cached state of {@code fullName}: the next read takes it from its file again. */
    private void forgetCached(String fullName) {
        synchronized (cacheMonitor) {
            generation.incrementAndGet();
            cache().remove(fullName);
        }
    }

    /**
     * Appends the change record of an activation change that is already applied (its state is
     * saved). A record that cannot be written is logged at SEVERE and never stops, reverses or
     * half-applies the change it reports (the R3-01 rule): the state is what decides, the record
     * only reports it.
     */
    private void appendRecord(ChangeRecord record) {
        try {
            store.appendChangeRecord(record);
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE, e, () -> "Could not record " + record.getType() + " of '" + record.getTarget()
                    + "' by '" + record.getUser() + "'; the change is in effect all the same: " + record.getDetail());
        }
    }

    /**
     * Ends the PENDING requests of one job (with {@code withDescendants}, also of the items below it)
     * as INVALIDATED; under {@link #lock}. Fail safe: a request whose file cannot be read (which job it
     * names is unknown) or whose end cannot be written is not ended here; the invalidation is
     * remembered ({@link MissedInvalidations}), so it cannot be approved, and it is ended once it can be
     * read and written if the invalidation applies to it ({@link #applyMissedInvalidations}). One such
     * request never keeps the others from being invalidated.
     */
    private void invalidatePending(String jobFullName, boolean withDescendants, String reason) {
        String prefix = jobFullName + "/";
        List<String> unreadable = new ArrayList<>();
        for (ActivationRequest request : store.listOpenActivationRequests(unreadable::add)) {
            String job = request.getJobFullName();
            if (request.getStatus() != RequestStatus.PENDING
                    || !(job.equals(jobFullName) || withDescendants && job.startsWith(prefix))) {
                continue;
            }
            try {
                invalidate(request, reason);
            } catch (RuntimeException e) {
                missedInvalidations.add(request.getId(), jobFullName, withDescendants, reason);
                LOGGER.log(Level.WARNING, e, () -> "Could not invalidate activation request " + request.getId() + " ("
                        + reason + "); it cannot be approved, and it is invalidated as soon as it can be written");
            }
        }
        for (String id : unreadable) {
            missedInvalidations.add(id, jobFullName, withDescendants, reason);
        }
    }

    /** Ends one PENDING request as INVALIDATED for {@code reason}; under {@link #lock}. */
    private void invalidate(ActivationRequest request, String reason) {
        request.setStatus(RequestStatus.INVALIDATED);
        request.setDecisionComment(reason);
        request.setDecidedAt(BatchClock.now());
        store.saveActivationRequest(request);
        missedInvalidations.forget(request.getId());
        NotificationDispatcher.activationEnded(NotificationEvent.INVALIDATED, request, true, reason);
        LOGGER.info(() -> "Activation request " + request.getId() + " invalidated: " + reason);
    }

    /**
     * Ends, as INVALIDATED, every PENDING request that missed an invalidation while its file could not
     * be read or written ({@link #invalidatePending}) and can now be, when the invalidation applies to
     * the job it names; forgets the others. Run by the periodic work every minute; a request that still
     * cannot be read stays for the next run.
     */
    public void applyMissedInvalidations() {
        if (missedInvalidations.isEmpty()) {
            return;
        }
        for (String id : missedInvalidations.ids()) {
            lock.lock();
            try {
                ActivationRequest request = store.loadActivationRequest(id);
                String reason = null;
                if (request != null && request.getStatus() == RequestStatus.PENDING) {
                    reason = missedInvalidations.reasonFor(id, request.getJobFullName());
                }
                if (request != null && reason != null) {
                    invalidate(request, reason);
                } else {
                    missedInvalidations.forget(id); // gone, no longer open, or not about its job
                }
            } catch (RuntimeException e) {
                LOGGER.log(Level.FINE, e, () -> "Activation request " + id + " still cannot be read or written; its"
                        + " missed invalidation is applied on a later run");
            } finally {
                lock.unlock();
            }
        }
    }

    /** The cache of the current Jenkins session; a new session (restart, next test) starts empty. */
    private Map<String, Cached> cache() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (cacheFor.get() != jenkins) {
            synchronized (cacheMonitor) {
                if (cacheFor.get() != jenkins) {
                    activatedCache.clear();
                    cacheFor = new WeakReference<>(jenkins);
                }
            }
        }
        return activatedCache;
    }

    private ActivationRequest require(String id) {
        ActivationRequest request = store.loadActivationRequest(id);
        if (request == null) {
            throw new IllegalArgumentException("No such activation request: " + id);
        }
        return request;
    }

    private static boolean pendingExpired(ActivationRequest request, Instant now) {
        return pendingExpiry(request).isBefore(now);
    }

    private static Instant pendingExpiry(ActivationRequest request) {
        Duration timeout = Duration.ofHours(
                BatchControlGlobalConfiguration.get().getPendingTimeoutHours());
        return request.getCreatedAt().plus(timeout);
    }
}
