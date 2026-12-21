package io.jenkins.plugins.batchcontrol.ops;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.Run;
import hudson.util.Secret;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.IncidentStatus;
import io.jenkins.plugins.batchcontrol.model.IncidentTransition;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.Ids;
import io.jenkins.plugins.batchcontrol.store.ParameterDisplay;
import io.jenkins.plugins.batchcontrol.store.PathCodec;
import io.jenkins.plugins.batchcontrol.store.SecretMasker;
import io.jenkins.plugins.batchcontrol.store.Store;
import io.jenkins.plugins.batchcontrol.store.XmlChars;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * The single entry point for every {@link Incident} lifecycle operation (SPEC item 11, D-10,
 * D-19): automatic registration from completed builds, forward-only handling transitions
 * ({@code OPEN -> ACKNOWLEDGED -> RESOLVED}), comments, rerun requests and the automatic
 * {@code resolvedByRunId} link. No other class may change an incident's status.
 *
 * <p>Every load→validate→mutate→persist sequence runs under one {@link ReentrantLock}, so
 * concurrent transitions serialize and the loser is refused on the already-changed status.
 *
 * <p>Failure families follow {@link RunRequestService}: {@link IllegalArgumentException} for
 * bad input (unknown id, blank comment where required), {@link IllegalStateException} for
 * refused transitions.
 */
@Restricted(NoExternalUse.class)
public final class IncidentService {

    private static final Logger LOGGER = Logger.getLogger(IncidentService.class.getName());

    /** SPEC item 11: the console excerpt keeps at most the last 100 lines. */
    private static final int LOG_TAIL_LINES = 100;

    private static final IncidentService INSTANCE = new IncidentService();

    private final ReentrantLock lock = new ReentrantLock();
    private final Store store = Store.get();

    private IncidentService() {
    }

    public static IncidentService get() {
        return INSTANCE;
    }

    // ---------------------------------------------------------------- read API

    /** Loads an incident by id, or {@code null}. */
    public Incident load(String id) {
        return store.loadIncident(id);
    }

    /** Every incident created in the given month, in creation order. */
    public List<Incident> list(YearMonth month) {
        return store.listIncidents(month);
    }

    // ---------------------------------------------------------------- automatic registration

    /**
     * Opens an incident for a completed build whose result is in the configured
     * {@code incidentResults} — regardless of what caused the build (SPEC item 11, D-10).
     * Called by the run listener; returns {@code null} when the result is outside the
     * configured set.
     *
     * <p>D-19: the stored logTail masks the build's sensitive parameter values and encrypted
     * {@code Secret} payloads; other secrets echoed to the console are a documented detection
     * limit. The stored parameters mask sensitive values entirely.
     */
    public Incident openForRun(Run<?, ?> run) {
        Objects.requireNonNull(run, "run");
        hudson.model.Result rawResult = run.getResult();
        String result = rawResult == null ? null : rawResult.toString();
        if (result == null
                || !BatchControlGlobalConfiguration.get().getIncidentResults().contains(result)) {
            return null;
        }
        String runId = run.getParent().getFullName() + "#" + run.getNumber();
        Incident incident = new Incident(Ids.newId(), runId, run.getParent().getFullName(),
                result, BatchClock.now());
        incident.setParameters(storableMaskedParameters(run));
        // D-72b (6): the build's own timestamp, so a rerun reuses the values of this build only.
        incident.setRunTimestampMillis(run.getTimeInMillis());
        incident.setLogTail(maskedLogTail(run));
        incident.addTransition(new IncidentTransition(IncidentStatus.OPEN,
                Jenkins.getAuthentication2().getName(), BatchClock.now(), null));
        lock.lock();
        try {
            store.createIncident(incident);
        } finally {
            lock.unlock();
        }
        return incident;
    }

    // ---------------------------------------------------------------- handling (SPEC section 4)

    /**
     * {@code OPEN -> ACKNOWLEDGED}; any other current status is refused (forward-only). R1-01: a
     * comment holding a character XML 1.0 cannot store is refused ({@link IllegalArgumentException})
     * before anything changes.
     */
    public Incident acknowledge(String id, String comment) {
        XmlChars.requireStorable(comment, "comment");
        lock.lock();
        try {
            Incident incident = require(id);
            if (incident.getStatus() != IncidentStatus.OPEN) {
                throw new IllegalStateException("Incident " + id + " is " + incident.getStatus()
                        + "; only OPEN incidents can be acknowledged (no reverse transitions).");
            }
            incident.setStatus(IncidentStatus.ACKNOWLEDGED);
            incident.addTransition(new IncidentTransition(IncidentStatus.ACKNOWLEDGED,
                    Jenkins.getAuthentication2().getName(), BatchClock.now(), comment));
            store.saveIncident(incident);
            return incident;
        } finally {
            lock.unlock();
        }
    }

    /**
     * {@code ACKNOWLEDGED -> RESOLVED} only (SPEC section 4: OPEN must pass ACKNOWLEDGED first).
     * R1-01: the comment is checked as for {@link #acknowledge}.
     */
    public Incident resolve(String id, String comment) {
        XmlChars.requireStorable(comment, "comment");
        lock.lock();
        try {
            Incident incident = require(id);
            if (incident.getStatus() != IncidentStatus.ACKNOWLEDGED) {
                throw new IllegalStateException("Incident " + id + " is " + incident.getStatus()
                        + "; only ACKNOWLEDGED incidents can be resolved"
                        + " (OPEN -> ACKNOWLEDGED -> RESOLVED, no skips, no reverse).");
            }
            incident.setStatus(IncidentStatus.RESOLVED);
            incident.addTransition(new IncidentTransition(IncidentStatus.RESOLVED,
                    Jenkins.getAuthentication2().getName(), BatchClock.now(), comment));
            store.saveIncident(incident);
            return incident;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Appends a comment to the incident history without changing the status — allowed in every
     * status, RESOLVED included (SPEC section 4). The entry is recorded against the incident's
     * current status. R1-01: the comment is checked as for {@link #acknowledge}.
     */
    public Incident addComment(String id, String comment) {
        if (comment == null || comment.trim().isEmpty()) {
            throw new IllegalArgumentException("A comment must not be empty.");
        }
        XmlChars.requireStorable(comment, "comment");
        lock.lock();
        try {
            Incident incident = require(id);
            incident.addTransition(new IncidentTransition(incident.getStatus(),
                    Jenkins.getAuthentication2().getName(), BatchClock.now(), comment));
            store.saveIncident(incident);
            return incident;
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- rerun (SPEC item 11)

    /**
     * Creates a rerun {@link RunRequest} carrying the failed run's own parameter values (D-72:
     * taken from the build's {@code ParametersAction}, original secrets and recoverable file
     * values included) and links it both ways: {@code request.incidentId} and
     * {@code incident.rerunRequestIds}. The caller becomes the requester; permission and
     * approver checks are those of {@link RunRequestService#create}.
     *
     * @throws RerunNeedsFormException when a value of the failed run cannot be recovered (a
     *         stashed file, a core file whose copy under the build is gone, a deleted build); no
     *         request is created and the rerun continues on the job's Request Run form
     */
    public RunRequest rerun(String incidentId, String approver) {
        return rerun(incidentId, io.jenkins.plugins.batchcontrol.model.Approvers.of(approver));
    }

    /**
     * Whether the current user could request a rerun of {@code incident} (e2e-03 DEF-12): the
     * incident's job still exists and {@link RunRequestService#canRequest} holds for it, which is
     * what {@link #rerun} and the request creation check. Screens show the rerun form only then.
     */
    public boolean canRerun(Incident incident) {
        if (incident == null) {
            return false;
        }
        try {
            Job<?, ?> job = Jenkins.get().getItemByFullName(incident.getJobFullName(), Job.class);
            return job != null && RunRequestService.get().canRequest(job);
        } catch (org.springframework.security.access.AccessDeniedException e) {
            return false; // discoverable but not readable
        }
    }

    /** Approver-set form (D-37) of {@link #rerun(String, String)}. */
    public RunRequest rerun(String incidentId, java.util.List<String> approvers) {
        Incident incident = require(incidentId);
        Job<?, ?> job = Jenkins.get().getItemByFullName(incident.getJobFullName(), Job.class);
        if (job == null) {
            throw new IllegalArgumentException("The incident's job '" + incident.getJobFullName()
                    + "' no longer exists; a rerun cannot be requested.");
        }
        // D-72: the permission checks of RunRequestService#create, made first, so a caller who may
        // not request this run neither has the failed run's values read for them nor prefilled.
        job.checkPermission(BatchControlPermissions.REQUEST);
        job.checkPermission(Item.READ);
        String reason = "Rerun requested from incident " + incidentId
                + " (failed run " + incident.getRunId() + ")";
        List<ParameterValue> values = RerunParameters.recover(job, incident);
        // Created outside this service's lock: the request service takes its own lock and calls
        // back into this service only after releasing it (#recordRerunRequest, which also links
        // the request to the incident). A refused creation disposes of the file copies made for it.
        return RunRequestService.get().create(job, values, reason, approvers, incidentId);
    }

    /**
     * D-72a (SPEC item 11): the incident a run request submitted from the Request Run form may be
     * linked to, when an incident rerun fell back to that form and the form carried the incident
     * id back. Returns the stored incident's id only when all of these hold, else {@code null}:
     * <ul>
     *   <li>{@code incidentId} has the shape of a store identifier ({@link PathCodec#isId}) and the
     *       incident exists;</li>
     *   <li>it belongs to {@code job} (by full name);</li>
     *   <li>the current user holds {@code BatchControl/ViewHistory} (the Incidents screen, where
     *       the rerun button is) and may request a run of {@code job} ({@code BatchControl/Request}
     *       and {@code Item/Read}, {@link RunRequestService#canRequest}), the rights of a rerun.</li>
     * </ul>
     * The value comes from a form field, so it is never trusted: a bad reference is ignored, never
     * an error, and the answer reveals nothing a rerun would not. The caller passes the result to
     * {@link RunRequestService#create(Job, List, String, List, String)}, which links the request
     * to the incident so a successful run records {@code resolvedByRunId}. Read only.
     */
    @CheckForNull
    public String linkableIncident(@CheckForNull String incidentId, @CheckForNull Job<?, ?> job) {
        // D-72a: the shape is checked before any lookup, with the store's own identifier rule
        // (PathCodec.isId: letters, digits and '-' only), so a form value can only ever name an
        // incident file, never another file of the directory through a '.' (defence in depth: the
        // store checks the same rule again before it builds the path).
        if (incidentId == null || job == null || !PathCodec.isId(incidentId)) {
            return null;
        }
        try {
            if (!Jenkins.get().hasPermission(BatchControlPermissions.VIEW_HISTORY)
                    || !RunRequestService.get().canRequest(job)) {
                return null;
            }
            Incident incident = store.loadIncident(incidentId);
            return incident != null && job.getFullName().equals(incident.getJobFullName())
                    ? incident.getId() : null;
        } catch (RuntimeException e) {
            // An unreadable record (or a realm failure) is a reference that cannot be confirmed.
            LOGGER.log(Level.FINE, e, () -> "Ignoring the incident reference " + incidentId
                    + " of a run request for job '" + job.getFullName() + "'");
            return null;
        }
    }

    /**
     * The incident a run request for {@code job} is linked to (SPEC item 11): it must exist and
     * belong to {@code job}. Called by request creation before anything is stored.
     *
     * @throws IllegalArgumentException when there is no such incident of that job
     */
    public Incident requireRerunTarget(String incidentId, Job<?, ?> job) {
        Objects.requireNonNull(job, "job");
        Incident incident = require(incidentId);
        if (!job.getFullName().equals(incident.getJobFullName())) {
            throw new IllegalArgumentException("Incident " + incidentId + " does not belong to job '"
                    + job.getFullName() + "'.");
        }
        return incident;
    }

    /**
     * Lists the stored run request {@code requestId} among the incident's rerun requests (the
     * link back from the incident; the request itself carries {@code incidentId}). Called by
     * request creation once the request is stored, outside the request service's lock; adding the
     * same id again changes nothing. Never throws: the request is already stored and its
     * {@code incidentId} alone drives {@code resolvedByRunId}, so a failure is only logged.
     */
    public void recordRerunRequest(String incidentId, String requestId) {
        lock.lock();
        try {
            Incident incident = store.loadIncident(incidentId);
            if (incident == null) {
                LOGGER.warning(() -> "Cannot list rerun request " + requestId + " on missing incident " + incidentId);
                return;
            }
            if (!incident.getRerunRequestIds().contains(requestId)) {
                incident.addRerunRequestId(requestId);
                store.saveIncident(incident);
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, e, () -> "Could not list rerun request " + requestId + " on incident "
                    + incidentId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Records the successful linked rerun on the incident (SPEC item 11): sets
     * {@code resolvedByRunId} but never touches the status — resolution stays a human
     * decision. Called by the run listener when a request-linked build ends SUCCESS.
     */
    public void linkResolvedBy(String incidentId, String runId) {
        Objects.requireNonNull(runId, "runId");
        lock.lock();
        try {
            Incident incident = store.loadIncident(incidentId);
            if (incident == null) {
                LOGGER.warning(() -> "Cannot link successful rerun " + runId
                        + " to missing incident " + incidentId);
                return;
            }
            incident.setResolvedByRunId(runId);
            store.saveIncident(incident);
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- capture helpers (D-19)

    /**
     * The build's parameters in their masked display form ({@link ParameterDisplay}, D-72): a
     * sensitive value is the mask, a file value {@code [file] <original file name>}. The plaintext
     * of a sensitive value never leaves this method.
     */
    public static Map<String, String> maskedParameters(Run<?, ?> run) {
        ParametersAction action = run.getAction(ParametersAction.class);
        return ParameterDisplay.masked(action == null ? null : action.getParameters());
    }

    /**
     * The build's masked parameters ({@link #maskedParameters}) as a record stores them: R1-01, the
     * characters XML 1.0 cannot store are removed ({@link #storableParameters}). The run record
     * stores them so too (security-42 S-42-01): a control character such as U+0000 submitted to a
     * build directly would otherwise reach the record export targets, and PostgreSQL refuses it.
     */
    public static Map<String, String> storableMaskedParameters(Run<?, ?> run) {
        return storableParameters(maskedParameters(run));
    }

    /**
     * R1-01: the build's masked parameters with the characters XML 1.0 cannot store removed from
     * names and values ({@link XmlChars#removeInvalid}). They are display text only (a rerun takes
     * the build's own values, D-72), and an incident must never be lost to a stray control
     * character in a value submitted to the build directly.
     */
    private static Map<String, String> storableParameters(Map<String, String> parameters) {
        Map<String, String> storable = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            storable.put(XmlChars.removeInvalid(entry.getKey()), XmlChars.removeInvalid(entry.getValue()));
        }
        return storable;
    }

    /**
     * The last {@value #LOG_TAIL_LINES} console lines with D-19 masking applied: the build's
     * sensitive parameter plaintexts and encrypted {@code Secret} payloads become the mask.
     *
     * <p>R1-01: each line is first reduced to its printable text ({@link #consoleText}): terminal
     * escape sequences (ANSI colours) and any other character XML 1.0 cannot store are removed, so
     * the incident can always be stored and read back. The masking runs on that text, with each
     * secret reduced the same way, so an escape sequence inside an echoed secret does not let it
     * through.
     */
    private static List<String> maskedLogTail(Run<?, ?> run) {
        List<String> lines;
        try {
            lines = run.getLog(LOG_TAIL_LINES);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, e, () -> "Failed to read the console tail of "
                    + run.getFullDisplayName() + "; the incident is stored without a logTail");
            return new ArrayList<>();
        }
        List<String> secrets = new ArrayList<>();
        for (String secret : sensitivePlaintexts(run)) {
            String plain = consoleText(secret);
            if (!plain.isEmpty()) {
                secrets.add(plain);
            }
        }
        List<String> masked = new ArrayList<>(lines.size());
        for (String line : lines) {
            String out = consoleText(line);
            for (String secret : secrets) {
                out = out.replace(secret, SecretMasker.MASK);
            }
            masked.add(SecretMasker.mask(out));
        }
        return masked;
    }

    /**
     * Terminal escape sequences: CSI ({@code ESC [}, parameter and intermediate bytes, a final
     * byte), OSC ({@code ESC ]} up to BEL or {@code ESC \}, or the end of the line), DCS, SOS, PM
     * and APC ({@code ESC P/X/^/_} up to {@code ESC \} or the end of the line) and the other
     * escape sequences ({@code ESC}, intermediate bytes, a final byte).
     */
    private static final Pattern ESCAPE_SEQUENCE = Pattern.compile(
            "\u001B(?:\\[[0-?]*[ -/]*[@-~]"
                    + "|\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)?"
                    + "|[PX^_][^\u001B]*(?:\u001B\\\\)?"
                    + "|[ -/]*[0-~])");

    /**
     * R1-01: the printable text of a console line: terminal escape sequences
     * ({@link #ESCAPE_SEQUENCE}) are removed, then any remaining character XML 1.0 cannot store (a
     * lone {@code ESC} included). Everything else is kept: {@code "ESC[31mERROR ESC[0mfailed"}
     * becomes {@code "ERROR failed"}.
     */
    static String consoleText(@CheckForNull String line) {
        if (line == null) {
            return "";
        }
        String text = line.indexOf('\u001B') < 0 ? line : ESCAPE_SEQUENCE.matcher(line).replaceAll("");
        return XmlChars.removeInvalid(text);
    }

    /** The plaintexts of the build's sensitive parameter values (D-19 masking targets). */
    private static List<String> sensitivePlaintexts(Run<?, ?> run) {
        List<String> secrets = new ArrayList<>();
        ParametersAction action = run.getAction(ParametersAction.class);
        if (action == null) {
            return secrets;
        }
        for (ParameterValue value : action.getParameters()) {
            if (value == null || !value.isSensitive()) {
                continue;
            }
            Object raw = value.getValue();
            String plain;
            if (raw instanceof Secret) {
                plain = ((Secret) raw).getPlainText();
            } else {
                plain = raw == null ? null : String.valueOf(raw);
            }
            if (plain != null && !plain.isEmpty()) {
                secrets.add(plain);
            }
        }
        return secrets;
    }

    // ---------------------------------------------------------------- internals

    private Incident require(String id) {
        Incident incident = store.loadIncident(id);
        if (incident == null) {
            throw new IllegalArgumentException("No such incident: " + id);
        }
        return incident;
    }
}
