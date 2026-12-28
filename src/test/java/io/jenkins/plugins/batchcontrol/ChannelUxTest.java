package io.jenkins.plugins.batchcontrol;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.tasks.Mailer;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Answer;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Hit;
import io.jenkins.plugins.batchcontrol.ChannelFixtures.Str;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.config.BatchControlJobProperty;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.ui.DatesProbe;
import jakarta.mail.Message;
import java.net.URL;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.WebRequest;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.jvnet.mock_javamail.Mailbox;

import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.assertSuccess;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.changeRunApprovers;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.excerpt;
import static io.jenkins.plugins.batchcontrol.ApproverFormFixtures.submitRunOk;
import static io.jenkins.plugins.batchcontrol.BatchControlFixtures.setBatchControl;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.CONFIG_PAGE;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.assertAnswered;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.eventually;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.formClient;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.inputWithValue;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.monitor;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.objects;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.settingsForm;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.storedChannels;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.submitSettings;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.strings;
import static io.jenkins.plugins.batchcontrol.ChannelPayloads.chatCard;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The D-88 UX follow-up (frozen 2026-12-18, the owner's go) on the screens and in the payloads:
 * UX-1 channel titles for events (spec-review-d88 m-2), UX-2 the failure warning's time in the
 * plugin clock's zone (e2e-22), and UX-3 (b) the inline mark on duplicate channel names
 * (e2e-22). Matrix rows T-13-102 .. T-13-105, T-13-108 and T-13-109 (note 400). None of these
 * changes a SPEC 13 criterion; the e-mail's wording and behaviour stay as they are (T-13-104 is
 * that guard).
 *
 * <p>The texts are compared with the frozen literals below rather than through
 * {@code NotificationEvent#getChannelTitle()} (T-13-101 calls it), so the rows run before that
 * method exists and pin the wording, not whatever the method returns.
 *
 * <p>UX-3 (b) is a script adjunct. HtmlUnit runs it on the page load and on an {@code input}
 * event dispatched the way a browser does; adding and deleting a block (core's hetero-list
 * animation), Escape on the add menu (UX-4), the table's wrapping (UX-5) and the credentials
 * plugin's Add button (UX-8) are checked in a browser (T-E2E-89 .. T-E2E-92).
 *
 * <p>Written from the frozen UX follow-up contract (UX-1 .. UX-3), docs/DESIGN-CHAT-NOTIFICATIONS.md
 * section 6, docs/reports/e2e-22.md "UX observations", core's {@code lib/form/hetero-list.jelly}
 * (existing items are {@code div.repeated-chunk}) and docs/SPEC.md item 13; no src/main knowledge.
 */
@WithJenkins
public class ChannelUxTest {

    static final String CHANNEL_REQUEST_CREATED = "New request awaiting a decision";
    static final String CHANNEL_APPROVERS_CHANGED = "Request routed to new approvers";
    static final String MAIL_REQUEST_CREATED = "New request awaiting your decision";
    static final String MAIL_APPROVERS_CHANGED = "Request routed to you";

    /** UX-3 (b): the inline error's class and text. */
    static final String DUPLICATE_MARK = "batch-control-duplicate-name";
    static final String DUPLICATE_TEXT = "Another channel in this list has the same name.";

    private static final String A1_MAIL = "alpha.one@example.com";
    private static final String A2_MAIL = "alpha.two@example.com";
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    private JenkinsRule j;
    private FreeStyleProject job;
    private ChannelFixtures.Receiver receiver;
    private final ChannelFixtures.Tunables tunables = new ChannelFixtures.Tunables();
    private TimeZone savedZone;
    private String mSlack;
    private String mTeams;
    private String mChat;
    private String mGeneric;
    private int reasons;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        savedZone = TimeZone.getDefault();
        Mailbox.clearAll();
        tunables.fast();
        receiver = new ChannelFixtures.Receiver();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.MANAGE).everywhere().to("manager")
                .grant(Jenkins.READ, Item.READ, Item.BUILD, BatchControlPermissions.REQUEST).everywhere().to("u1")
                .grant(Jenkins.READ, Item.READ, BatchControlPermissions.APPROVE).everywhere().to("a1", "a2"));
        User.getById("u1", true).setFullName("Una Requester");
        User.getById("a1", true).setFullName("Alma Approver");
        User.getById("a2", true).setFullName("Abel Approver");
        JenkinsLocationConfiguration.get().setUrl(ChannelFixtures.CONFIGURED_URL);

        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setRunControlEnabled(true);
        cfg.setApprovers(Arrays.asList("a1", "a2"));
        cfg.save();
        job = j.createFreeStyleProject("batch-x");
        setBatchControl(job, new BatchControlJobProperty(true));

        mSlack = marker("slack");
        mTeams = marker("teams");
        mChat = marker("chat");
        mGeneric = marker("generic");
        secretText("slack-hook", receiver.url(mSlack));
        secretText("teams-hook", receiver.url(mTeams));
        secretText("chat-hook", receiver.url(mChat));
        secretText("generic-hook", receiver.url(mGeneric));
    }

    @AfterEach
    public void tearDown() {
        TimeZone.setDefault(savedZone);
        BatchClock.reset();
        if (receiver != null) {
            receiver.close();
        }
        tunables.restore();
        Mailbox.clearAll();
    }

    // ================================================================== UX-1 channel titles

    /**
     * T-13-102 (UX-1): a request created for [a1] and then routed to [a2] reaches each type twice.
     * REQUEST_CREATED carries "New request awaiting a decision" and APPROVERS_CHANGED "Request
     * routed to new approvers" where a title appears: the Slack header block and fallback
     * {@code text}, the first Teams {@code TextRun}, the Google Chat header title (after U+23F3, exactly) and
     * the generic {@code title} (exactly). No string of any payload holds "your decision" or
     * "routed to you". Premise: the generic deliveries are REQUEST_CREATED then APPROVERS_CHANGED
     * (each channel keeps the order, one queue per channel).
     */
    @Test
    public void t_13_102_payloadsCarryTheChannelTitles() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        assertSuccess(changeRunApprovers(j, "u1", id, "a2"), "fixture: u1 routes the request to a2");

        List<Hit> generic = receiver.awaitWhere(mGeneric, h -> h.body().contains(id), 2);
        assertEquals(List.of("REQUEST_CREATED", "APPROVERS_CHANGED"),
                generic.stream().map(h -> h.header("X-Batch-Control-Event")).collect(Collectors.toList()),
                "premise: the two events reach a channel in this order");
        String[] titles = {CHANNEL_REQUEST_CREATED, CHANNEL_APPROVERS_CHANGED};
        for (int k = 0; k < 2; k++) {
            String title = titles[k];
            String event = k == 0 ? "REQUEST_CREATED" : "APPROVERS_CHANGED";

            Map<String, Object> slack = receiver.awaitWhere(mSlack, h -> h.body().contains(id), 2).get(k).json();
            String fallback = String.valueOf(slack.get("text"));
            assertTrue(fallback.contains(title), "Slack " + event + ": the fallback text carries the channel title '" + title + "': "
                    + fallback);
            List<String> headers = objects(slack).stream().filter(o -> "header".equals(o.get("type")))
                    .map(o -> o.get("text") instanceof Map ? String.valueOf(((Map<?, ?>) o.get("text")).get("text")) : "")
                    .collect(Collectors.toList());
            assertTrue(headers.stream().anyMatch(t -> t.contains(title)), "Slack " + event + ": the header block carries the channel"
                    + " title '" + title + "'; headers: " + headers);

            Map<String, Object> teams = receiver.awaitWhere(mTeams, h -> h.body().contains(id), 2).get(k).json();
            Map<String, Object> firstRun = objects(teams).stream().filter(o -> "TextRun".equals(o.get("type"))).findFirst().orElse(null);
            assertTrue(firstRun != null && String.valueOf(firstRun.get("text")).contains(title),
                    "Teams " + event + ": the first TextRun carries the channel title '" + title + "': " + firstRun);

            Map<String, Object> chat = receiver.awaitWhere(mChat, h -> h.body().contains(id), 2).get(k).json();
            @SuppressWarnings("unchecked")
            Map<String, Object> header = (Map<String, Object>) chatCard(chat, "Google Chat " + event).get("header");
            assertEquals("\u23F3 " + title, header.get("title"), "Google Chat " + event + ": the header title is the symbol and the"
                    + " channel title");

            Map<String, Object> genericBody = generic.get(k).json();
            assertEquals(title, genericBody.get("title"), "generic " + event + ": title is the channel title");

            for (Map.Entry<String, Map<String, Object>> p : Map.of("Slack", slack, "Teams", teams, "Google Chat", chat,
                    "generic", genericBody).entrySet()) {
                for (Str s : strings(p.getValue())) {
                    String lower = s.value.toLowerCase(Locale.ROOT);
                    assertFalse(lower.contains("your decision") || lower.contains("routed to you"),
                            p.getKey() + " " + event + ": no channel payload may address the reader as the approver, at " + s);
                }
            }
        }
    }

    /**
     * T-13-103 (UX-1): on the Batch Control page every channel form (one block per type) labels
     * its event check boxes with the channel titles: a label carries each event's channel title
     * ("New request awaiting a decision", "Request routed to new approvers" and the mail's title
     * for the other seven), and no block holds "your decision" or "routed to you". The read-only
     * view of a BatchControl/Manage holder holds neither phrase either. Premise: the four blocks
     * and the read-only table are on the pages.
     */
    @Test
    public void t_13_103_channelFormsLabelEventsWithChannelTitles() throws Exception {
        install(new SlackChannel("ops-slack", "slack-hook"), new TeamsChannel("ops-teams", "teams-hook"),
                new GoogleChatChannel("ops-chat", "chat-hook"), new GenericWebhookChannel("ops-generic", "generic-hook"));
        HtmlPage page = configPage("admin");
        Map<NotificationEvent, String> expected = new LinkedHashMap<>();
        for (NotificationEvent e : NotificationEvent.values()) {
            expected.put(e, e == NotificationEvent.REQUEST_CREATED ? CHANNEL_REQUEST_CREATED
                    : e == NotificationEvent.APPROVERS_CHANGED ? CHANNEL_APPROVERS_CHANGED : e.getTitle());
        }
        for (String name : new String[] {"ops-slack", "ops-teams", "ops-chat", "ops-generic"}) {
            DomElement block = channelBlock(page, name);
            List<String> labels = new ArrayList<>();
            for (DomNode label : block.querySelectorAll("label")) {
                labels.add(label.getTextContent().replaceAll("\\s+", " ").trim());
            }
            for (Map.Entry<NotificationEvent, String> e : expected.entrySet()) {
                assertTrue(labels.stream().anyMatch(l -> l.contains(e.getValue())), name + ": the " + e.getKey()
                        + " check box is labelled with its channel title '" + e.getValue() + "'; labels: " + labels);
            }
            String text = block.getTextContent().toLowerCase(Locale.ROOT);
            assertFalse(text.contains("your decision"), name + ": the channel form must not say 'your decision'; labels: " + labels);
            assertFalse(text.contains("routed to you"), name + ": the channel form must not say 'routed to you'; labels: " + labels);
        }

        HtmlPage readOnly = configPage("manager");
        String managerText = readOnly.asNormalizedText();
        assertTrue(managerText.contains("ops-slack") && managerText.contains("ops-generic"),
                "premise: the Manage holder's page lists the channels read-only: " + excerpt(managerText));
        String lower = managerText.toLowerCase(Locale.ROOT);
        assertFalse(lower.contains("your decision") || lower.contains("routed to you"),
                "the read-only channel table must not use the mail's second-person titles: " + excerpt(managerText));
    }

    /**
     * T-13-104 (UX-1 guard, e-mail unchanged): with e-mail on and a generic channel configured,
     * REQUEST_CREATED mails a1 "New request awaiting your decision" and APPROVERS_CHANGED mails a2
     * "Request routed to you" (subject or body), while the channel receives the same two events
     * titled "New request awaiting a decision" and "Request routed to new approvers".
     */
    @Test
    public void t_13_104_mailKeepsTheSecondPersonTitles() throws Exception {
        JenkinsLocationConfiguration.get().setAdminAddress("batch-control@example.com");
        User.getById("a1", true).addProperty(new Mailer.UserProperty(A1_MAIL));
        User.getById("a2", true).addProperty(new Mailer.UserProperty(A2_MAIL));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setEmailNotifications(true);
        cfg.save();
        install(new GenericWebhookChannel("ops-generic", "generic-hook"));

        String id = submitRunOk(j, "u1", job, "month-end close", "a1");
        String created = awaitMail(A1_MAIL, id);
        assertTrue(created.contains(MAIL_REQUEST_CREATED), "the REQUEST_CREATED mail keeps '" + MAIL_REQUEST_CREATED + "': "
                + excerpt(created));
        assertEquals(CHANNEL_REQUEST_CREATED, receiver.awaitWhere(mGeneric,
                h -> "REQUEST_CREATED".equals(h.header("X-Batch-Control-Event")) && h.body().contains(id), 1).get(0).json().get("title"),
                "the channel's title of the same event");

        assertSuccess(changeRunApprovers(j, "u1", id, "a2"), "fixture: u1 routes the request to a2");
        String routed = awaitMail(A2_MAIL, id);
        assertTrue(routed.contains(MAIL_APPROVERS_CHANGED), "the APPROVERS_CHANGED mail keeps '" + MAIL_APPROVERS_CHANGED + "': "
                + excerpt(routed));
        assertEquals(CHANNEL_APPROVERS_CHANGED, receiver.awaitWhere(mGeneric,
                h -> "APPROVERS_CHANGED".equals(h.header("X-Batch-Control-Event")) && h.body().contains(id), 1).get(0).json().get("title"),
                "the channel's title of the same event");
    }

    // ================================================================== UX-2 failure warning time

    /**
     * T-13-105 (UX-2): with the plugin clock in Asia/Seoul and the JVM's default zone UTC, a
     * channel answered 404 three times is on the monitor, and its warning on {@code manage/} shows
     * the failure's time as every other plugin page does ({@code Dates#format}): the Seoul local
     * time {@code yyyy-MM-dd HH:mm:ss} (ASCII digits) and a zone name, never "UTC". Guard: with the
     * plugin clock switched to UTC and the default zone to Asia/Seoul, the next rendering of the
     * same warning shows the same instant in UTC (the zone is read on each call, and the matched
     * time is the warning's).
     */
    @Test
    public void t_13_105_failureWarningShowsThePluginClockZone() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        BatchClock.setForTest(Clock.system(SEOUL));
        String m = marker("flaky");
        receiver.answerByDefault(m, Answer.status(404));
        secretText("flaky-hook", receiver.url(m));
        install(new GenericWebhookChannel("ux-flaky", "flaky-hook"));

        long from = System.currentTimeMillis();
        for (int k = 0; k < 3; k++) {
            submitRunOk(j, "u1", job, "batch run " + (++reasons), "a1");
        }
        eventually("three failed deliveries put the channel on the monitor", () -> monitor().isActivated());
        long to = System.currentTimeMillis();

        String seoulLine = warning("ux-flaky");
        Instant at = renderedInstant(seoulLine, from, to);
        String rendered = DatesProbe.format(at);
        assertTrue(rendered.matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} \\S+"),
                "UX-2: the time renders as yyyy-MM-dd HH:mm:ss z with ASCII digits: " + rendered);
        assertEquals(LocalDateTime.ofInstant(at, SEOUL).format(LOCAL), rendered.substring(0, 19),
                "UX-2: the warning shows the failure's local time in the plugin clock's zone (Asia/Seoul): " + seoulLine);
        String zone = rendered.substring(20);
        assertFalse(Arrays.asList("UTC", "Z", "GMT", "UTC+00:00", "GMT+00:00").contains(zone),
                "UX-2: the zone name is the plugin clock's, not UTC: " + rendered);
        assertFalse(seoulLine.contains("UTC"), "UX-2: the warning no longer says UTC while the plugin clock is not in UTC: " + seoulLine);

        TimeZone.setDefault(TimeZone.getTimeZone(SEOUL));
        BatchClock.setForTest(Clock.system(ZoneId.of("UTC")));
        String utcLine = warning("ux-flaky");
        String utcRendered = DatesProbe.format(at);
        assertTrue(utcLine.contains(utcRendered), "guard: with the plugin clock in UTC the same warning shows the same instant as "
                + utcRendered + " (the zone is read on each call): " + utcLine);
        assertEquals(LocalDateTime.ofInstant(at, ZoneId.of("UTC")).format(LOCAL), utcRendered.substring(0, 19),
                "guard: the UTC rendering is the UTC local time");
    }

    // ================================================================== UX-3 (b) duplicate names pointed at

    /**
     * T-13-108 (UX-3 (b)): channels ops-a .. ops-d are stored; the administrator renames the fourth
     * to {@code ops-b} and saves. The refused save (HTTP 400) re-shows the page with what was typed
     * (D-53), and after its scripts ran it holds exactly two {@code div.error.batch-control-duplicate-name}
     * elements reading "Another channel in this list has the same name.", one in the second block
     * and one in the fourth, each after the block's Name field; the first and third blocks have
     * none. Guard: the page as stored (unique names) has no such element.
     */
    @Test
    public void t_13_108_refusedSaveMarksBothDuplicateBlocks() throws Exception {
        installFour();
        HtmlPage stored = configPage("admin");
        assertEquals(List.of("ops-a", "ops-b", "ops-c", "ops-d"), blockNames(stored), "premise: the page shows the four blocks in order");
        assertEquals(0, stored.querySelectorAll("." + DUPLICATE_MARK).size(),
                "guard: with unique names no block is marked: " + excerpt(stored.asNormalizedText()));

        JenkinsRule.WebClient wc = formClient(j, "admin");
        HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
        inputWithValue(form, "name", "ops-d").setValue("ops-b");
        Page answer = submitSettings(j, form);
        assertAnswered(400, answer, "premise: the duplicate name is refused (A1)");
        assertTrue(answer instanceof HtmlPage, "premise: the refused save re-shows the page");
        HtmlPage reshown = (HtmlPage) answer;
        wc.waitForBackgroundJavaScript(5_000);
        assertEquals(List.of("ops-a", "ops-b", "ops-c", "ops-b"), blockNames(reshown),
                "premise: the re-shown page keeps what was typed (D-53)");

        List<DomNode> marks = new ArrayList<>(reshown.querySelectorAll("." + DUPLICATE_MARK));
        assertEquals(2, marks.size(), "UX-3 (b): exactly the two offending blocks are marked; marks: " + describe(reshown, marks));
        List<Integer> positions = new ArrayList<>();
        List<DomElement> blocks = channelBlocks(reshown);
        for (DomNode mark : marks) {
            DomElement el = (DomElement) mark;
            assertEquals("div", el.getTagName(), "UX-3 (b): the mark is a div: " + el.asXml());
            assertTrue(classes(el).contains("error"), "UX-3 (b): the mark is an inline error (class error): " + el.asXml());
            assertEquals(DUPLICATE_TEXT, el.getTextContent().replaceAll("\\s+", " ").trim(), "UX-3 (b): the mark's text");
            DomElement block = enclosingBlock(el);
            assertTrue(block != null, "UX-3 (b): the mark sits inside a channel block: " + el.asXml());
            positions.add(blocks.indexOf(block) + 1);
            HtmlInput nameField = nameField(block);
            assertTrue((nameField.compareDocumentPosition(el) & DomNode.DOCUMENT_POSITION_FOLLOWING) != 0,
                    "UX-3 (b): the mark comes after the block's Name field");
        }
        assertEquals(List.of(2, 4), positions.stream().sorted().collect(Collectors.toList()),
                "UX-3 (b): the second and the fourth block are marked, the others not");
    }

    /**
     * T-13-109 (UX-3 (b)): on the page with ops-a, ops-b and ops-c, an {@code input} event in the
     * third block's Name field (dispatched as a browser does) recomputes the marks: {@code ops-a}
     * marks the first and third blocks; {@code " ops-a "} (trimmed) still marks them;
     * {@code OPS-A} (case differs) marks none; two blank names mark none; back to {@code ops-c}
     * marks none. Premise: the page starts with no mark.
     */
    @Test
    public void t_13_109_duplicateMarkFollowsTyping() throws Exception {
        install(new GenericWebhookChannel("ops-a", "generic-hook"), new GenericWebhookChannel("ops-b", "generic-hook"),
                new GenericWebhookChannel("ops-c", "generic-hook"));
        HtmlPage page = configPage("admin");
        assertEquals(List.of("ops-a", "ops-b", "ops-c"), blockNames(page), "premise: three blocks in order");
        List<DomElement> blocks = channelBlocks(page);
        assertEquals(List.of(), markedPositions(page), "premise: no mark with unique names");

        HtmlInput second = nameField(blocks.get(1));
        HtmlInput third = nameField(blocks.get(2));
        typeInto(page, third, "ops-a");
        assertEquals(List.of(1, 3), markedPositions(page), "typing a name the first block has marks the first and third blocks");
        typeInto(page, third, " ops-a ");
        assertEquals(List.of(1, 3), markedPositions(page), "names are compared trimmed");
        typeInto(page, third, "OPS-A");
        assertEquals(List.of(), markedPositions(page), "names are compared case-sensitively: no mark");
        typeInto(page, second, "  ");
        typeInto(page, third, "");
        assertEquals(List.of(), markedPositions(page), "blank names are not marked as duplicates");
        typeInto(page, second, "ops-b");
        typeInto(page, third, "ops-c");
        assertEquals(List.of(), markedPositions(page), "back to unique names: no mark");
    }

    // ---------------------------------------------------------------- helpers

    private void installFour() throws Exception {
        install(new GenericWebhookChannel("ops-a", "generic-hook"), new GenericWebhookChannel("ops-b", "generic-hook"),
                new GenericWebhookChannel("ops-c", "generic-hook"), new GenericWebhookChannel("ops-d", "generic-hook"));
        assertEquals(4, storedChannels().size(), "premise: four channels stored");
    }

    /** The Batch Control page as {@code user}, its scripts run. */
    private HtmlPage configPage(String user) throws Exception {
        JenkinsRule.WebClient wc = formClient(j, user);
        Page page = wc.getPage(new WebRequest(new URL(j.getURL(), CONFIG_PAGE), HttpMethod.GET));
        assertEquals(200, page.getWebResponse().getStatusCode(), "fixture: " + user + " opens " + CONFIG_PAGE);
        assertTrue(page instanceof HtmlPage, "fixture: " + CONFIG_PAGE + " is an HTML page");
        wc.waitForBackgroundJavaScript(5_000);
        return (HtmlPage) page;
    }

    private static List<String> classes(DomElement e) {
        return Arrays.asList(e.getAttribute("class").trim().split("\\s+"));
    }

    /** The nearest {@code div.repeated-chunk} (core's hetero-list item) around {@code node}, or null. */
    private static DomElement enclosingBlock(DomNode node) {
        for (DomNode p = node.getParentNode(); p != null; p = p.getParentNode()) {
            if (p instanceof DomElement && classes((DomElement) p).contains("repeated-chunk")) {
                return (DomElement) p;
            }
        }
        return null;
    }

    /** The channel blocks of the page in document order: the repeated chunks around a Name field. */
    private static List<DomElement> channelBlocks(HtmlPage page) {
        List<DomElement> out = new ArrayList<>();
        for (DomNode n : page.querySelectorAll("input[name='_.name']")) {
            DomElement block = enclosingBlock(n);
            assertTrue(block != null, "fixture: a channel's Name field sits in a hetero-list item (div.repeated-chunk)");
            if (!out.contains(block)) {
                out.add(block);
            }
        }
        return out;
    }

    private static HtmlInput nameField(DomElement block) {
        List<DomNode> inputs = new ArrayList<>(block.querySelectorAll("input[name='_.name']"));
        assertEquals(1, inputs.size(), "fixture: one Name field per channel block");
        return (HtmlInput) inputs.get(0);
    }

    private static List<String> blockNames(HtmlPage page) {
        return channelBlocks(page).stream().map(b -> nameField(b).getValue()).collect(Collectors.toList());
    }

    /** The block named {@code name} (fails if there is none). */
    private static DomElement channelBlock(HtmlPage page, String name) {
        for (DomElement block : channelBlocks(page)) {
            if (name.equals(nameField(block).getValue())) {
                return block;
            }
        }
        fail("fixture: the page shows no channel block named " + name + "; blocks: " + blockNames(page));
        return null;
    }

    /** 1-based positions of the blocks holding a duplicate mark, sorted. */
    private static List<Integer> markedPositions(HtmlPage page) {
        List<DomElement> blocks = channelBlocks(page);
        List<Integer> out = new ArrayList<>();
        for (DomNode mark : page.querySelectorAll("." + DUPLICATE_MARK)) {
            DomElement block = enclosingBlock(mark);
            assertTrue(block != null, "a duplicate mark must sit inside a channel block: " + ((DomElement) mark).asXml());
            out.add(blocks.indexOf(block) + 1);
        }
        out.sort(null);
        return out;
    }

    private static String describe(HtmlPage page, List<DomNode> marks) {
        List<String> out = new ArrayList<>();
        for (DomNode m : marks) {
            DomElement block = enclosingBlock(m);
            out.add((block == null ? "outside any block" : "block " + (channelBlocks(page).indexOf(block) + 1)) + ": "
                    + ((DomElement) m).asXml().trim());
        }
        return out.toString();
    }

    /**
     * Sets a text field and dispatches a bubbling {@code input} event, as a browser does for every
     * edit; then lets the page's scripts finish.
     */
    private static void typeInto(HtmlPage page, HtmlInput input, String value) {
        input.setAttribute("data-t13-typing", "1");
        String quoted = "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'";
        page.executeJavaScript("(function(){var e=document.querySelector('[data-t13-typing]');e.removeAttribute('data-t13-typing');"
                + "e.value=" + quoted + ";e.dispatchEvent(new Event('input',{bubbles:true}));})();");
        page.getWebClient().waitForBackgroundJavaScript(2_000);
        assertEquals(value, input.getValue(), "fixture: the field holds what was typed");
    }

    /** The lines of the administrator's {@code manage/} that name {@code channel}. */
    private String warning(String channel) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false).login("admin");
        HtmlPage page = wc.goTo("manage/");
        assertEquals(200, page.getWebResponse().getStatusCode(), "fixture: the administrator opens manage/");
        String lines = Arrays.stream(page.asNormalizedText().split("\n")).filter(l -> l.contains(channel))
                .collect(Collectors.joining("\n"));
        assertFalse(lines.isEmpty(), "premise: manage/ warns about " + channel + ": " + excerpt(page.asNormalizedText()));
        return lines;
    }

    /** The instant (whole second within [from, to]) whose {@code Dates#format} rendering the warning shows. */
    private static Instant renderedInstant(String line, long from, long to) {
        List<String> tried = new ArrayList<>();
        for (long s = from / 1000 - 1; s <= to / 1000 + 1; s++) {
            String rendered = DatesProbe.format(Instant.ofEpochSecond(s));
            if (line.contains(rendered)) {
                return Instant.ofEpochSecond(s);
            }
            tried.add(rendered);
        }
        fail("UX-2: the warning must show the failure's time as Dates#format renders it in the plugin clock's zone (one of "
                + tried + "): " + line);
        return null;
    }

    /** The text (subject and body) of the first mail to {@code address} that names {@code id}. */
    private static String awaitMail(String address, String id) throws Exception {
        long deadline = System.currentTimeMillis() + ChannelFixtures.DELIVERY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (Message message : new ArrayList<>(Mailbox.get(address))) {
                Object content = message.getContent();
                String text = message.getSubject() + "\n" + content;
                if (text.contains(id)) {
                    return text;
                }
            }
            Thread.sleep(25); // polling for asynchronous delivery
        }
        fail("no mail for " + id + " reached " + address);
        return null;
    }
}
