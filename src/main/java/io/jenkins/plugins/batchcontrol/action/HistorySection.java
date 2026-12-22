package io.jenkins.plugins.batchcontrol.action;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.model.ModelObject;
import hudson.security.Permission;
import io.jenkins.plugins.batchcontrol.model.Approvers;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.model.Incident;
import io.jenkins.plugins.batchcontrol.model.IncidentStatus;
import io.jenkins.plugins.batchcontrol.model.RequestStatus;
import io.jenkins.plugins.batchcontrol.model.RunRecord;
import io.jenkins.plugins.batchcontrol.model.RunRequest;
import io.jenkins.plugins.batchcontrol.ops.IncidentService;
import io.jenkins.plugins.batchcontrol.policy.RunRequestService;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.IncidentSummary;
import io.jenkins.plugins.batchcontrol.store.Period;
import io.jenkins.plugins.batchcontrol.store.RecordPage;
import io.jenkins.plugins.batchcontrol.store.RequestSummary;
import io.jenkins.plugins.batchcontrol.store.RunMonthStats;
import io.jenkins.plugins.batchcontrol.store.Store;
import io.jenkins.plugins.batchcontrol.ui.CsvWriter;
import io.jenkins.plugins.batchcontrol.ui.Dates;
import io.jenkins.plugins.batchcontrol.ui.FilterOptions;
import io.jenkins.plugins.batchcontrol.ui.FilterParser;
import io.jenkins.plugins.batchcontrol.ui.RunLinks;
import io.jenkins.plugins.batchcontrol.ui.HttpVerbs;
import io.jenkins.plugins.batchcontrol.ui.Paging;
import io.jenkins.plugins.batchcontrol.ui.SectionAccess;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerProxy;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;

/**
 * The history browser at {@code /batch-control/history/} (SPEC item 12): filtered listings of
 * run records, incidents, change records and run requests, a monthly aggregate JSON endpoint,
 * and CSV exports.
 *
 * <p>Blocked approval-marker re-use attempts (D-30) are an exception to the one-table-per-kind
 * layout: they are shown on every tab as an alert above the selected table, because they produce
 * no run record and so would otherwise be invisible on the default {@code runs} tab. See
 * {@link #getMarkerReuseItems()}.
 *
 * <p>URL space (fixed contract, asserted by tests):
 * <ul>
 *   <li>{@code /batch-control/history/} — filter form + one selectable table
 *       ({@code ?kind=runs|incidents|changes|requests}, filters {@code from, to, job, user,
 *       result, status}, paging {@code ?page=N})</li>
 *   <li>{@code GET /batch-control/history/summary?month=YYYY-MM} — monthly aggregate JSON with
 *       exactly the keys {@code runs, success, failure, unstable, incidentsOpen,
 *       incidentsResolved, requestsApproved, requestsRejected}</li>
 *   <li>{@code GET /batch-control/history/runs.csv|incidents.csv|changes.csv|requests.csv} —
 *       CSV exports honoring the same filter parameters (D-18 formula-injection sanitization
 *       via {@link CsvWriter})</li>
 * </ul>
 *
 * <p>Everything under this section requires {@code ViewHistory}; {@link #getTarget()} rejects
 * the whole subtree with 403 otherwise (T-12-01, T-12-05). All URLs are read-only: PUT/DELETE/PATCH
 * get 405 everywhere, and the JSON and CSV exports refuse every verb except GET/HEAD. Query parsing and validation live in {@link FilterParser}.
 */
@Restricted(NoExternalUse.class)
public class HistorySection implements ModelObject, StaplerProxy {

    /** Page size for every table. */
    public static final int PAGE_SIZE = Paging.PAGE_SIZE;

    /** How many blocked marker re-use attempts the always-visible alert lists at most. */
    public static final int REUSE_ALERT_LIMIT = 10;

    /** Most CSV exports that may run at the same time, instance-wide (S-05). */
    public static final int MAX_CONCURRENT_EXPORTS = 2;

    private static final Logger LOGGER = Logger.getLogger(HistorySection.class.getName());

    private static final java.util.concurrent.Semaphore CSV_EXPORTS =
            new java.util.concurrent.Semaphore(MAX_CONCURRENT_EXPORTS);

    private static final int TOO_MANY_REQUESTS = 429;

    private static final List<String> KINDS = List.of("runs", "incidents", "changes", "requests");

    private FilterParser.Filter filter;
    private Listing listing;
    private RecordPage<ChangeRecord> markerReuse;
    private List<YearMonth> storedMonths;

    @Override
    public Object getTarget() {
        // Gate the entire /batch-control/history/** subtree, CSV and JSON included
        // (SPEC item 12: without ViewHistory every history screen and CSV is 403).
        Jenkins.get().checkAnyPermission(SectionAccess.history());
        HttpVerbs.refuseUnsupported();
        return this;
    }

    @Override
    public String getDisplayName() {
        return "History";
    }


    /** Permissions for this screen's {@code l:layout} (the same set its section gate checks). */
    public Permission[] getViewPermissions() {
        return SectionAccess.history();
    }

    /** Link predicates: a link to another screen is rendered only if the user may open it. */
    public SectionAccess getLinks() {
        return new SectionAccess();
    }

    // ---------------------------------------------------------------- monthly aggregate JSON

    /**
     * GET {@code summary?month=YYYY-MM} — the monthly aggregate as JSON (T-12-04). Absent month
     * defaults to the current month; a malformed month is a 400.
     */
    // Read-only GET view; permission enforced in getTarget(), non-GET answered 405.
    @SuppressWarnings({"lgtm[jenkins/csrf]", "lgtm[jenkins/no-permission-check]"})
    public void doSummary(StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter String month)
            throws IOException {
        if (HttpVerbs.refuseNonGet(req, rsp)) {
            return;
        }
        YearMonth target;
        if (month == null || month.trim().isEmpty()) {
            target = YearMonth.now(BatchClock.clock());
        } else {
            try {
                target = YearMonth.parse(month.trim());
            } catch (DateTimeParseException e) {
                rsp.sendError(HttpServletResponse.SC_BAD_REQUEST,
                        "The month parameter must have the form YYYY-MM");
                return;
            }
        }
        JSONObject json = new JSONObject();
        for (Map.Entry<String, Long> entry : summarize(target).entrySet()) {
            json.put(entry.getKey(), entry.getValue());
        }
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.getWriter().print(json.toString());
    }

    // ---------------------------------------------------------------- CSV exports

    /**
     * Serves the four CSV export URLs ({@code runs.csv}, {@code incidents.csv},
     * {@code changes.csv}, {@code requests.csv}); anything else under this section is a 404.
     * Stapler cannot route dotted tokens to {@code do*} methods, hence the dynamic dispatch.
     */
    // Read-only CSV export (GET/HEAD only); ViewHistory enforced in getTarget(), no state change.
    @SuppressWarnings({"lgtm[jenkins/csrf]", "lgtm[jenkins/no-permission-check]"})
    public void doDynamic(StaplerRequest2 req, StaplerResponse2 rsp)
            throws IOException, ServletException {
        String rest = req.getRestOfPath();
        if (!"/runs.csv".equals(rest) && !"/incidents.csv".equals(rest)
                && !"/changes.csv".equals(rest) && !"/requests.csv".equals(rest)) {
            rsp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if (HttpVerbs.refuseNonGet(req, rsp)) {
            return;
        }
        // #167: the screen lists nothing for dates it refuses, so the export of the same query
        // is refused with the screen's message instead of exporting the fallback period.
        FilterParser.Filter f = getFilter();
        if (!f.isValid()) {
            String message = f.getFromError() == null ? f.getToError()
                    : f.getToError() == null ? f.getFromError() : f.getFromError() + " " + f.getToError();
            rsp.sendError(HttpServletResponse.SC_BAD_REQUEST, message);
            return;
        }
        // S-05: an export has no span cap (it must be complete), so bound how many run at once
        // instance-wide; a further one is refused rather than queued.
        if (!CSV_EXPORTS.tryAcquire()) {
            rsp.setHeader("Retry-After", "30");
            rsp.sendError(TOO_MANY_REQUESTS,
                    "Too many CSV exports are running; try again in a moment");
            return;
        }
        try {
            switch (rest) {
                case "/runs.csv" -> writeRunsCsv(rsp);
                case "/incidents.csv" -> writeIncidentsCsv(rsp);
                case "/changes.csv" -> writeChangesCsv(rsp);
                default -> writeRequestsCsv(rsp);
            }
        } finally {
            CSV_EXPORTS.release();
        }
    }

    /*
     * CSV exports stay complete for the requested span (only months that exist in the
     * store are opened) but are written month by month, newest month first, so at most one
     * month's records are held at a time rather than every row of the span. The store has no
     * row-streaming read yet; see the ui-dev report.
     */

    private void writeRunsCsv(StaplerResponse2 rsp) throws IOException {
        CsvWriter csv = CsvWriter.open(rsp, "runs.csv");
        csv.row("runId", "jobFullName", "number", "causeType", "user", "parameters", "result",
                "startedAt", "durationMs", "abortedBy", "runRequestId");
        Predicate<RunRecord> match = runFilter();
        Comparator<RunRecord> order = Comparator.comparing(RunRecord::getStartedAt)
                .thenComparing(RunRecord::getRunId).reversed();
        for (YearMonth m : newestMonthFirst()) {
            List<RunRecord> month = new ArrayList<>();
            for (RunRecord r : Store.get().listRunRecords(m)) {
                if (match.test(r)) {
                    month.add(r);
                }
            }
            month.sort(order);
            for (RunRecord r : month) {
                csv.row(r.getRunId(), r.getJobFullName(), r.getNumber(), r.getCauseType(),
                        r.getUser(), RunLinks.formatParameters(r.getParameters()), r.getResult(),
                        r.getStartedAt(), r.getDurationMs(), r.getAbortedBy(), r.getRunRequestId());
            }
        }
    }

    private void writeIncidentsCsv(StaplerResponse2 rsp) throws IOException {
        CsvWriter csv = CsvWriter.open(rsp, "incidents.csv");
        csv.row("id", "runId", "jobFullName", "result", "status", "createdAt",
                "resolvedByRunId", "rerunRequestIds");
        Predicate<Incident> match = incidentFilter();
        for (YearMonth m : newestMonthFirst()) {
            List<Incident> month = new ArrayList<>();
            for (Incident i : IncidentService.get().list(m)) {
                if (match.test(i)) {
                    month.add(i);
                }
            }
            month.sort(INCIDENT_ORDER);
            for (Incident i : month) {
                csv.row(i.getId(), i.getRunId(), i.getJobFullName(), i.getResult(), i.getStatus(),
                        IncidentsSection.creationTime(i), i.getResolvedByRunId(),
                        String.join(" ", i.getRerunRequestIds()));
            }
        }
    }

    private void writeChangesCsv(StaplerResponse2 rsp) throws IOException {
        CsvWriter csv = CsvWriter.open(rsp, "changes.csv");
        // The diff column is deliberately omitted: diffs are large multi-line blobs that belong
        // in the change detail screen, not in a spreadsheet.
        csv.row("id", "type", "target", "user", "at", "grantId", "detail");
        Predicate<ChangeRecord> match = changeFilter();
        Comparator<ChangeRecord> order = Comparator.comparing(ChangeRecord::getAt)
                .thenComparing(ChangeRecord::getId).reversed();
        for (YearMonth m : newestMonthFirst()) {
            List<ChangeRecord> month = new ArrayList<>();
            for (ChangeRecord c : Store.get().listChangeRecords(m)) {
                if (match.test(c)) {
                    month.add(c);
                }
            }
            month.sort(order);
            for (ChangeRecord c : month) {
                csv.row(c.getId(), c.getType(), c.getTarget(), c.getUser(), c.getAt(),
                        c.getGrantId(), c.getDetail());
            }
        }
    }

    private void writeRequestsCsv(StaplerResponse2 rsp) throws IOException {
        CsvWriter csv = CsvWriter.open(rsp, "requests.csv");
        csv.row("id", "jobFullName", "parameters", "reason", "requester", "approver", "status",
                "createdAt", "decidedAt", "decisionComment", "selfApproved", "incidentId",
                "executedRunId", "decidedBy");
        // D-37: the existing approver column holds the designated set joined by ';', and
        // decidedBy is appended last so column positions of existing consumers do not move.
        // Every cell still goes through CsvWriter's formula escaping. Filtering runs on the
        // in-memory summaries; each matching request's XML is loaded only to write its row.
        for (RequestSummary summary : matchingRequestSummaries()) {
            RunRequest q = readableRequest(summary.id());
            if (q == null) {
                continue; // deleted by retention since the summary was read, or unreadable
            }
            csv.row(q.getId(), q.getJobFullName(), RunLinks.formatParameters(q.getParameters()),
                    q.getReason(), q.getRequester(), Approvers.csv(q.getApprovers()), q.getStatus(),
                    q.getCreatedAt(), q.getDecidedAt(), q.getDecisionComment(),
                    q.isSelfApproved(), q.getIncidentId(), q.getExecutedRunId(), q.getDecidedBy());
        }
    }

    /** The stored month buckets that may hold a record in the period, including neighbouring buckets (#33; no month cap). */
    private List<YearMonth> storedMonths() {
        if (storedMonths == null) {
            storedMonths = Store.get().listStoredMonths(period());
        }
        return storedMonths;
    }

    private List<YearMonth> newestMonthFirst() {
        List<YearMonth> months = new ArrayList<>(storedMonths());
        java.util.Collections.reverse(months);
        return months;
    }

    // ---------------------------------------------------------------- filter and kind

    /** The validated filter for the current request (parsed once). */
    public FilterParser.Filter getFilter() {
        if (filter == null) {
            filter = FilterParser.parse(Stapler.getCurrentRequest2());
        }
        return filter;
    }

    /** The selected table, from {@code ?kind=}; {@code runs} on absence or garbage. */
    public String getKind() {
        StaplerRequest2 req = Stapler.getCurrentRequest2();
        if (req != null) {
            String raw = req.getParameter("kind");
            if (raw != null && KINDS.contains(raw.trim())) {
                return raw.trim();
            }
        }
        return "runs";
    }

    /**
     * #18.3: the Result dropdown's options, on the tabs whose records carry a result: every build
     * result on runs ({@link FilterOptions#results}), only the results that can open an incident
     * on incidents ({@link FilterOptions#incidentResults}); {@code null} elsewhere, where the view
     * keeps a result from the URL as a hidden field so switching tabs does not drop it.
     */
    @CheckForNull
    public List<FilterOptions.Option> getResultOptions() {
        String kind = getKind();
        FilterParser.Filter f = getFilter();
        if ("runs".equals(kind)) {
            return FilterOptions.results(f.getResult(), f.getIgnoredResult());
        }
        return "incidents".equals(kind) ? FilterOptions.incidentResults(f.getResult(), f.getIgnoredResult()) : null;
    }

    /**
     * #18.3: the Status dropdown's options: the incident statuses on incidents, the run request
     * statuses on requests; {@code null} elsewhere (kept as a hidden field, as the result).
     */
    @CheckForNull
    public List<FilterOptions.Option> getStatusOptions() {
        String kind = getKind();
        String status = getFilter().getStatus();
        if ("incidents".equals(kind)) {
            return FilterOptions.incidentStatuses(status, getFilter().getIgnoredStatus());
        }
        return "requests".equals(kind) ? FilterOptions.runRequestStatuses(status, getFilter().getIgnoredStatus()) : null;
    }

    /** The filter as a query fragment (no kind, no page) for CSV links. */
    public String getBaseQuery() {
        return getFilter().toQueryString();
    }

    /** Full query fragment for a tab link of the given kind (filter preserved, page reset). */
    public String query(String kind) {
        String safe = KINDS.contains(kind) ? kind : "runs";
        return "kind=" + safe + "&" + getBaseQuery();
    }

    /**
     * The complete CSV export of what this screen lists (S-03), relative to this section.
     * Pointed to by the truncation notice: the export is not bound by the per-screen record cap.
     * Only ISO dates and constant names go into it, so no encoding is needed.
     */
    public String getCsvUrl() {
        return getKind() + ".csv?" + getBaseQuery();
    }

    // ---------------------------------------------------------------- filters

    private static final Comparator<Incident> INCIDENT_ORDER = Comparator
            .comparing((Incident i) -> {
                Instant at = IncidentsSection.creationTime(i);
                return at == null ? Instant.EPOCH : at;
            })
            .thenComparing(Incident::getId)
            .reversed();

    private Predicate<RunRecord> runFilter() {
        FilterParser.Filter f = getFilter();
        return r -> f.inRange(r.getStartedAt()) && f.matchesJob(r.getJobFullName())
                && f.matchesUser(r.getUser()) && f.matchesResult(r.getResult());
    }

    private Predicate<Incident> incidentFilter() {
        FilterParser.Filter f = getFilter();
        return i -> f.inRange(IncidentsSection.creationTime(i))
                && f.matchesJob(i.getJobFullName())
                && f.matchesResult(i.getResult())
                && f.matchesStatus(i.getStatus());
    }

    /** The filter's date range as a store period: only records inside it count toward the cap (S-03). */
    private Period period() {
        FilterParser.Filter f = getFilter();
        return new Period(f.fromInstant(), f.toInstantExclusive());
    }

    /**
     * The part of {@link #incidentFilter()} decidable from the index line (S-06), so an incident
     * XML is loaded only when it can match. A line without a creation time is let through and
     * decided by the full filter after loading.
     */
    private Predicate<IncidentSummary> incidentIndexFilter() {
        FilterParser.Filter f = getFilter();
        return s -> (s.createdAt() == null || f.inRange(s.createdAt()))
                && f.matchesJob(s.jobFullName()) && f.matchesResult(s.result());
    }

    private Predicate<ChangeRecord> changeFilter() {
        FilterParser.Filter f = getFilter();
        return c -> f.inRange(c.getAt()) && f.matchesJob(c.getTarget())
                && f.matchesUser(c.getUser());
    }

    /**
     * The run request {@code id}, or {@code null} when it is gone or its file cannot be read (#165):
     * the request is left out, as the Run Requests screen leaves it out, instead of breaking the
     * whole page or export.
     */
    @CheckForNull
    private static RunRequest readableRequest(String id) {
        try {
            return RunRequestService.get().load(id);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, e, () -> "Skipping the run request '" + id + "' in History: its file cannot be read");
            return null;
        }
    }

    /** Request summaries matching the filter (by creation time), newest first. */
    private List<RequestSummary> matchingRequestSummaries() {
        FilterParser.Filter f = getFilter();
        List<RequestSummary> matched = new ArrayList<>();
        for (RequestSummary q : Store.get().listRunRequestSummaries()) {
            if (f.inRange(q.createdAt()) && f.matchesJob(q.jobFullName())
                    && f.matchesUser(q.requester()) && f.matchesStatus(q.status())) {
                matched.add(q);
            }
        }
        matched.sort(Comparator.comparing(RequestSummary::createdAt)
                .thenComparing(RequestSummary::id)
                .reversed());
        return matched;
    }

    /**
     * The blocked approval-marker re-use records matching the filter, newest first, at most
     * {@link #REUSE_ALERT_LIMIT} of them (D-30).
     *
     * <p>A blocked re-use produces no {@link RunRecord}, so on the default {@code runs} tab the
     * attempt would otherwise be invisible; the index view renders these rows as an alert above
     * the selected table on every tab. The period, job and user filters are the Changes tab's,
     * so the alert describes the same window as that tab (which is what makes {@code ?user=u2}
     * a query for "what did this account attempt"). The read is bounded like every page.
     */
    public List<ChangeRecord> getMarkerReuseItems() {
        return markerReusePage().getItems();
    }

    private RecordPage<ChangeRecord> markerReusePage() {
        if (markerReuse == null) {
            Predicate<ChangeRecord> match = changeFilter();
            markerReuse = Store.get().pageChangeRecords(storedMonths(), period(),
                    c -> c.getType() == ChangeType.MARKER_REUSE_BLOCKED && match.test(c),
                    0, REUSE_ALERT_LIMIT, Store.MAX_SCANNED_RECORDS);
        }
        return markerReuse;
    }

    /** How many blocked re-use attempts match the filter (a lower bound when truncated). */
    public int getMarkerReuseCount() {
        return markerReusePage().getMatched();
    }

    /**
     * The re-use rows the alert actually lists: the newest {@link #REUSE_ALERT_LIMIT}. The alert
     * must stay a signal rather than become a second unbounded table when an automation retries
     * in a loop; {@link #getMarkerReuseOverflow()} says how many rows were left out and the
     * Changes tab (and {@code changes.csv}) has all of them.
     */
    public List<ChangeRecord> getMarkerReuseAlertItems() {
        return getMarkerReuseItems();
    }

    /** How many matching re-use records the alert does not list; 0 when it lists them all. */
    public int getMarkerReuseOverflow() {
        return Math.max(0, getMarkerReuseCount() - REUSE_ALERT_LIMIT);
    }

    /** One page of the selected kind: rows, match count, and whether the read was capped. */
    private record Listing(List<?> items, int total, boolean hasNext, boolean truncated,
            int oversized) {
        static Listing of(RecordPage<?> page) {
            return new Listing(page.getItems(), page.getMatched(), page.isHasNext(), page.isTruncated(),
                    page.getOversized());
        }
    }

    private Listing listing() {
        if (listing == null) {
            int offset = Paging.offset(getPage());
            List<YearMonth> months = storedMonths();
            int cap = Store.MAX_SCANNED_RECORDS;
            switch (getKind()) {
                case "incidents" -> listing = Listing.of(Store.get().pageIncidents(
                        months, period(), incidentIndexFilter(), incidentFilter(),
                        offset, PAGE_SIZE, cap));
                case "changes" -> listing = Listing.of(Store.get().pageChangeRecords(
                        months, period(), changeFilter(), offset, PAGE_SIZE, cap));
                case "requests" -> {
                    List<RequestSummary> all = matchingRequestSummaries();
                    List<RunRequest> rows = new ArrayList<>();
                    for (RequestSummary summary : Paging.slice(all, getPage())) {
                        RunRequest q = readableRequest(summary.id());
                        if (q != null) {
                            rows.add(q);
                        }
                    }
                    // Requests are XML entities, not month lines: nothing is ever skipped as oversized.
                    listing = new Listing(rows, all.size(), Paging.hasNext(getPage(), all.size()),
                            false, 0);
                }
                default -> listing = Listing.of(Store.get().pageRunRecords(
                        months, period(), runFilter(), offset, PAGE_SIZE, cap));
            }
        }
        return listing;
    }

    // ---------------------------------------------------------------- paging (used from Jelly)

    /** Current 1-based page, from the {@code page} query parameter ({@link Paging}). */
    public int getPage() {
        return Paging.currentPage();
    }

    /** The rows of the selected kind shown on the current page, newest first. */
    public List<?> getPageItems() {
        return listing().items();
    }

    /** Matching records read (a lower bound when {@link #isTruncated()}). */
    public int getTotal() {
        return listing().total();
    }

    /** Whether the per-request record cap stopped the read: ask to narrow the filter. */
    public boolean isTruncated() {
        return listing().truncated();
    }

    /**
     * Over-long lines (over 1 MiB) skipped while reading this table (security-11 N-02); the CSV
     * export skips the same lines, so the screen says so rather than look complete.
     */
    public int getOversized() {
        return listing().oversized();
    }

    public boolean isHasPrevious() {
        return Paging.hasPrevious(getPage());
    }

    public boolean isHasNext() {
        return listing().hasNext();
    }

    // ---------------------------------------------------------------- monthly summary

    /** The month shown in the on-page summary block and the JSON link: month of the filter end. */
    public String getSummaryMonth() {
        return YearMonth.from(java.time.LocalDate.parse(getFilter().getToValue())).toString();
    }

    /** The on-page monthly aggregate rows for {@link #getSummaryMonth()}. */
    public Map<String, Long> getSummary() {
        return summarize(YearMonth.parse(getSummaryMonth()));
    }

    /**
     * Computes the monthly aggregate (SPEC item 12) with exactly the eight contract keys, in a
     * deterministic order. Requests are attributed to the month of their decision; a request
     * counts as approved when its decision was an approval (status APPROVED or later EXECUTED).
     */
    private Map<String, Long> summarize(YearMonth month) {
        // Run counters are maintained incrementally by the store.
        RunMonthStats stats = Store.get().runMonthStats(month);
        long incidentsOpen = 0;
        long incidentsResolved = 0;
        for (Incident i : IncidentService.get().list(month)) {
            if (i.getStatus() == IncidentStatus.OPEN) {
                incidentsOpen++;
            } else if (i.getStatus() == IncidentStatus.RESOLVED) {
                incidentsResolved++;
            }
        }
        long requestsApproved = 0;
        long requestsRejected = 0;
        for (RequestSummary q : Store.get().listRunRequestSummaries()) {
            Instant decided = q.decidedAt();
            if (decided == null
                    || !YearMonth.from(decided.atZone(BatchClock.clock().getZone())).equals(month)) {
                continue;
            }
            if (q.status() == RequestStatus.REJECTED) {
                requestsRejected++;
            } else if (q.status() == RequestStatus.APPROVED
                    || q.status() == RequestStatus.EXECUTED) {
                requestsApproved++;
            }
        }
        Map<String, Long> summary = new LinkedHashMap<>();
        summary.put("runs", stats.runs());
        summary.put("success", stats.success());
        summary.put("failure", stats.failure());
        summary.put("unstable", stats.unstable());
        summary.put("incidentsOpen", incidentsOpen);
        summary.put("incidentsResolved", incidentsResolved);
        summary.put("requestsApproved", requestsApproved);
        summary.put("requestsRejected", requestsRejected);
        return summary;
    }

    // ---------------------------------------------------------------- Jelly helpers

    /** Row labels of the on-page monthly summary (e2e-03 DEF-22); the JSON keeps the keys. */
    private static final Map<String, String> SUMMARY_LABELS = Map.of(
            "runs", "Runs",
            "success", "Successful runs",
            "failure", "Failed runs",
            "unstable", "Unstable runs",
            "incidentsOpen", "Incidents still open",
            "incidentsResolved", "Incidents resolved",
            "requestsApproved", "Run requests approved",
            "requestsRejected", "Run requests rejected");

    /**
     * The month of the {@code monthly} summary screen (e2e-03 DEF-22, T-12-12), from
     * {@code ?month=YYYY-MM}; anything else (absent, malformed) falls back to
     * {@link #getSummaryMonth()}, so the query string never reaches the page unparsed.
     */
    public String getMonthlyMonth() {
        StaplerRequest2 req = Stapler.getCurrentRequest2();
        String raw = req == null ? null : req.getParameter("month");
        if (raw != null) {
            try {
                return YearMonth.parse(raw.trim()).toString();
            } catch (DateTimeParseException ignored) {
                // Fall back to the filter month.
            }
        }
        return getSummaryMonth();
    }

    /** The rows of the {@code monthly} summary screen for {@link #getMonthlyMonth()}. */
    public Map<String, Long> getMonthlySummary() {
        return summarize(YearMonth.parse(getMonthlyMonth()));
    }

    /** The label of a monthly summary row; an unknown key is shown as it is. */
    public String summaryLabel(String key) {
        return SUMMARY_LABELS.getOrDefault(key, key);
    }

    /** An approver set for display ({@code a1, a2}). */
    public String join(@CheckForNull List<String> approvers) {
        return Approvers.display(approvers);
    }

    /** Human-readable timestamp. */
    public String format(Instant instant) {
        return Dates.format(instant);
    }

    /** Human-readable duration. */
    public String duration(long durationMs) {
        return RunLinks.formatDuration(durationMs);
    }

    /** Creation timestamp of an incident. */
    @CheckForNull
    public Instant incidentCreatedAt(Incident incident) {
        return IncidentsSection.creationTime(incident);
    }}
