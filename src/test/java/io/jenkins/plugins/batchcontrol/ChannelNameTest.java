package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationChannel;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.casc.yaml.YamlSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import jenkins.model.Jenkins;
import org.htmlunit.Page;
import org.htmlunit.html.HtmlForm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ChannelFixtures.CONFIG_PAGE;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.assertAnswered;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.assertSaved;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.formClient;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.inputWithValue;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.settingsForm;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.storedChannels;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.submitSettings;
import static io.jenkins.plugins.batchcontrol.RenameRefusalFixtures.visible;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract amendment A1 (spec-review-d88 B-1, security-41 S-41-03): executors and the failure
 * monitor are keyed by the channel name, so a name is trimmed and a blank name or two channels
 * with the same trimmed name (case-sensitive) are refused, through the API, the configuration
 * form and JCasC. Without this a healthy channel clears a failing namesake from the monitor and
 * SPEC item 13 criterion 5 is not met. Matrix rows T-13-83 .. T-13-85 (note 398).
 *
 * <p>The D-88 UX follow-up UX-3 (a) makes the refusal name both positions (1-based, page order)
 * and the name, on the setter and on the form (T-13-106, T-13-107); code-review fix R4 gives the
 * setter, and so JCasC, the form's other checks: a credentials id and a valid Slack
 * {@code mentionGroupId} (T-13-123, T-13-124). Note 400.
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/reports/spec-review-d88.md B-1, the
 * frozen D-88 contract with its amendments and the frozen UX follow-up contract (UX-3, R4); no
 * src/main knowledge.
 */
@WithJenkins
public class ChannelNameTest {

    private JenkinsRule j;
    private BatchControlGlobalConfiguration cfg;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy().grant(Jenkins.ADMINISTER).everywhere().to("admin"));
        cfg = BatchControlGlobalConfiguration.get();
        cfg.setApprovers(Arrays.asList("admin"));
        cfg.save();
        secretText("hook-a", "http://127.0.0.1:9/hooks/a");
        secretText("hook-b", "http://127.0.0.1:9/hooks/b");
        install(new SlackChannel("ops-a", "hook-a"), new GenericWebhookChannel("ops-b", "hook-b"));
    }

    /**
     * T-13-83: {@code setNotificationChannels} throws {@code IllegalArgumentException} for two
     * channels named {@code dup-ops} (the message names it), for {@code dup-ops} and
     * {@code " dup-ops "} (names are trimmed), and for a blank name; each leaves the stored list
     * unchanged. Guards: {@code Dup-ops} and {@code dup-ops} (case differs) are accepted, and a
     * stored name is trimmed.
     */
    @Test
    public void t_13_83_setterRefusesDuplicateAndBlankNames() throws Exception {
        List<String> before = storedChannels();
        IllegalArgumentException dup = assertThrows(IllegalArgumentException.class,
                () -> cfg.setNotificationChannels(list(new SlackChannel("dup-ops", "hook-a"), new TeamsChannel("dup-ops", "hook-b"))),
                "two channels with the same name must be refused");
        assertTrue(dup.getMessage() != null && dup.getMessage().contains("dup-ops"), "the message names the duplicated name: "
                + dup.getMessage());
        assertEquals(before, storedChannels(), "a refused list leaves the stored list unchanged (duplicate)");

        assertThrows(IllegalArgumentException.class,
                () -> cfg.setNotificationChannels(list(new SlackChannel("dup-ops", "hook-a"), new TeamsChannel(" dup-ops ", "hook-b"))),
                "names are compared after trimming");
        assertEquals(before, storedChannels(), "a refused list leaves the stored list unchanged (trimmed duplicate)");

        for (String blank : new String[] {"", "   "}) {
            assertThrows(IllegalArgumentException.class,
                    () -> cfg.setNotificationChannels(list(new SlackChannel(blank, "hook-a"))), "a blank name '" + blank + "' must be refused");
            assertEquals(before, storedChannels(), "a refused list leaves the stored list unchanged (blank '" + blank + "')");
        }

        cfg.setNotificationChannels(list(new SlackChannel("Dup-ops", "hook-a"), new TeamsChannel(" dup-ops ", "hook-b")));
        List<String> names = new ArrayList<>();
        for (NotificationChannel c : cfg.getNotificationChannels()) {
            names.add(c.getName());
        }
        assertEquals(List.of("Dup-ops", "dup-ops"), names, "guard: names that differ in case are distinct, and a name is stored trimmed");
    }

    /**
     * T-13-84: an administrator's save of the Batch Control page that renames the second channel
     * to the first one's name, to that name with spaces around it, or to a blank name answers
     * HTTP 400 and leaves the stored list unchanged. Guard: renaming it to a new name is saved.
     */
    @Test
    public void t_13_84_formSaveRefusesDuplicateAndBlankNames() throws Exception {
        List<String> before = storedChannels();
        for (String bad : new String[] {"ops-a", " ops-a ", "", "   "}) {
            JenkinsRule.WebClient wc = formClient(j, "admin");
            HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
            inputWithValue(form, "name", "ops-b").setValue(bad);
            Page answer = submitSettings(j, form);
            assertAnswered(400, answer, "the save with the name '" + bad + "' must answer 400");
            assertEquals(before, storedChannels(), "the refused save with the name '" + bad + "' must leave the list unchanged");
        }

        JenkinsRule.WebClient wc = formClient(j, "admin");
        HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
        inputWithValue(form, "name", "ops-b").setValue("ops-c");
        Page ok = submitSettings(j, form);
        assertSaved(ok, "guard: a distinct name is saved");
        assertTrue(storedChannels().get(1).contains("|name=ops-c|"), "guard: the page binds the name field: " + storedChannels());
    }

    /**
     * T-13-85: a JCasC document with two channels named {@code casc-dup} fails with an error that
     * names it, and the stored list is unchanged. Guard: the same document with distinct names is
     * applied.
     */
    @Test
    public void t_13_85_jcascRefusesDuplicateNames() throws Exception {
        List<String> before = storedChannels();
        Exception failure = assertThrows(Exception.class, () -> apply(yaml("casc-dup", "casc-dup")),
                "a JCasC document with two channels of one name must fail");
        assertTrue(chainNames(failure, "casc-dup"), "the JCasC error must name the duplicated name: " + failure);
        assertEquals(before, storedChannels(), "a failed JCasC import leaves the list unchanged");

        apply(yaml("casc-one", "casc-two"));
        List<String> names = new ArrayList<>();
        for (NotificationChannel c : cfg.getNotificationChannels()) {
            names.add(c.getName());
        }
        assertEquals(List.of("casc-one", "casc-two"), names, "guard: distinct names are applied");
    }

    // ================================================================== UX-3 (a): both positions are named

    /** UX-3 (a): the frozen refusal text. */
    static String duplicateText(int first, int second, String name) {
        return "Chat and webhook notifications: channels " + first + " and " + second + " are both named '" + name
                + "'. Each channel needs a name of its own.";
    }

    /**
     * T-13-106 (UX-3 (a)): {@code setNotificationChannels} with five channels named ops-x,
     * dup-ops, ops-z, dup-ops, dup-ops throws an {@code IllegalArgumentException} whose message is
     * exactly "Chat and webhook notifications: channels 2 and 4 are both named 'dup-ops'. Each
     * channel needs a name of its own." (the earlier one and the first later one); with
     * {@code " ops-q "}, ops-r and {@code ops-q} it is "channels 1 and 3 ... 'ops-q'" (trimmed).
     * Each leaves the stored list unchanged. Guard: a blank name is still refused with the
     * blank-name text (it does not speak of two channels).
     */
    @Test
    public void t_13_106_setterRefusalNamesBothPositions() throws Exception {
        List<String> before = storedChannels();
        IllegalArgumentException dup = assertThrows(IllegalArgumentException.class, () -> cfg.setNotificationChannels(list(
                new SlackChannel("ops-x", "hook-a"), new TeamsChannel("dup-ops", "hook-b"), new GenericWebhookChannel("ops-z", "hook-a"),
                new SlackChannel("dup-ops", "hook-a"), new GenericWebhookChannel("dup-ops", "hook-b"))), "a duplicate name is refused");
        assertEquals(duplicateText(2, 4, "dup-ops"), dup.getMessage(), "UX-3 (a): the refusal names the earlier channel and the first"
                + " later one with the name");
        assertEquals(before, storedChannels(), "a refused list leaves the stored list unchanged");

        IllegalArgumentException trimmed = assertThrows(IllegalArgumentException.class, () -> cfg.setNotificationChannels(list(
                new SlackChannel(" ops-q ", "hook-a"), new TeamsChannel("ops-r", "hook-b"), new GenericWebhookChannel("ops-q", "hook-a"))),
                "a duplicate after trimming is refused");
        assertEquals(duplicateText(1, 3, "ops-q"), trimmed.getMessage(), "UX-3 (a): positions 1 and 3, the trimmed name");
        assertEquals(before, storedChannels(), "a refused list leaves the stored list unchanged (trimmed)");

        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
                () -> cfg.setNotificationChannels(list(new SlackChannel("ops-x", "hook-a"), new TeamsChannel("  ", "hook-b"))),
                "guard: a blank name is still refused");
        assertFalse(String.valueOf(blank.getMessage()).contains("both named"), "guard: the blank-name text is not the duplicate"
                + " text: " + blank.getMessage());
        assertEquals(before, storedChannels(), "a refused list leaves the stored list unchanged (blank)");
    }

    /**
     * T-13-107 (UX-3 (a)): with ops-a .. ops-d stored, the administrator's save of the Batch
     * Control page that renames the fourth to {@code ops-b} answers HTTP 400 and shows "Chat and
     * webhook notifications: channels 2 and 4 are both named 'ops-b'. Each channel needs a name of
     * its own."; renaming the third to {@code " ops-a "} shows "channels 1 and 3 ... 'ops-a'".
     * The stored list is unchanged. Guard: renaming the fourth to ops-e is saved.
     */
    @Test
    public void t_13_107_formRefusalNamesBothPositions() throws Exception {
        install(new SlackChannel("ops-a", "hook-a"), new GenericWebhookChannel("ops-b", "hook-b"), new TeamsChannel("ops-c", "hook-a"),
                new GenericWebhookChannel("ops-d", "hook-b"));
        List<String> before = storedChannels();
        String[][] cases = {{"ops-d", "ops-b", "2", "4", "ops-b"}, {"ops-c", " ops-a ", "1", "3", "ops-a"}};
        for (String[] c : cases) {
            JenkinsRule.WebClient wc = formClient(j, "admin");
            HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
            inputWithValue(form, "name", c[0]).setValue(c[1]);
            Page answer = submitSettings(j, form);
            assertAnswered(400, answer, "renaming " + c[0] + " to '" + c[1] + "' must answer 400");
            String text = visible(answer.getWebResponse().getContentAsString());
            String expected = duplicateText(Integer.parseInt(c[2]), Integer.parseInt(c[3]), c[4]);
            assertTrue(text.contains(expected), "UX-3 (a): the refused save shows '" + expected + "': "
                    + ApproverFormFixtures.excerpt(text));
            assertEquals(before, storedChannels(), "the refused save leaves the list unchanged (" + c[1] + ")");
        }

        JenkinsRule.WebClient wc = formClient(j, "admin");
        HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
        inputWithValue(form, "name", "ops-d").setValue("ops-e");
        Page ok = submitSettings(j, form);
        assertSaved(ok, "guard: a distinct name is saved");
        assertTrue(storedChannels().get(3).contains("|name=ops-e|"), "guard: the page binds the name field: " + storedChannels());
    }

    // ================================================================== R4: the setter checks what the form checks

    /** {@code value} as a word of its own (so "here" is not found inside "there" or "where"). */
    private static boolean namesWord(String text, String value) {
        return text != null && java.util.regex.Pattern.compile("(?<![A-Za-z0-9])" + java.util.regex.Pattern.quote(value)
                + "(?![A-Za-z0-9])").matcher(text).find();
    }

    /**
     * T-13-123 (R4): {@code setNotificationChannels} throws an {@code IllegalArgumentException} for
     * a channel without a credentials id (null, empty or blank) at position 2, whose message names
     * the position, the channel ({@code no-cred}) and the word "credential", and for a Slack
     * channel whose {@code mentionGroupId} is {@code here} (kept by its setter, no longer dropped),
     * whose message names the channel and the value. The stored list is unchanged each time.
     * Guard: the same channels with a credentials id and the group id {@code S0614TZR7} are
     * accepted and the group id is kept.
     */
    @Test
    public void t_13_123_setterRefusesAMissingCredentialAndABadGroupId() throws Exception {
        List<String> before = storedChannels();
        for (String missing : new String[] {null, "", "   "}) {
            TeamsChannel noCred = new TeamsChannel("no-cred", missing);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> cfg.setNotificationChannels(list(new SlackChannel("ok-1", "hook-a"), noCred)),
                    "R4: a channel without a credentials id ('" + missing + "') must be refused");
            String message = String.valueOf(e.getMessage());
            assertTrue(message.toLowerCase(java.util.Locale.ROOT).contains("credential"), "R4: the message says credential: " + message);
            assertTrue(message.contains("no-cred"), "R4: the message names the channel: " + message);
            assertTrue(namesWord(message, "2"), "R4: the message names the channel's position (2): " + message);
            assertEquals(before, storedChannels(), "a refused list leaves the stored list unchanged (credentials id '" + missing + "')");
        }

        SlackChannel mention = new SlackChannel("slack-mention", "hook-a");
        mention.setMentionGroupId("here");
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class, () -> cfg.setNotificationChannels(list(mention)),
                "R4: a mentionGroupId that is not a user group id must be refused");
        assertTrue(String.valueOf(bad.getMessage()).contains("slack-mention"), "R4: the message names the channel: " + bad.getMessage());
        assertTrue(namesWord(bad.getMessage(), "here"), "R4: the message names the value 'here': " + bad.getMessage());
        assertEquals(before, storedChannels(), "a refused list leaves the stored list unchanged (mentionGroupId)");

        SlackChannel valid = new SlackChannel("slack-mention", "hook-a");
        valid.setMentionGroupId("S0614TZR7");
        cfg.setNotificationChannels(list(new SlackChannel("ok-1", "hook-a"), new TeamsChannel("no-cred", "hook-b"), valid));
        assertEquals(3, cfg.getNotificationChannels().size(), "guard: the valid list is accepted");
        assertEquals("S0614TZR7", ((SlackChannel) cfg.getNotificationChannels().get(2)).getMentionGroupId(), "guard: the group id is kept");
    }

    /**
     * T-13-124 (R4): a JCasC document with a Teams channel without {@code credentialsId} fails with
     * an error whose cause chain says "credential"; one with a Slack {@code mentionGroupId: here}
     * fails with an error whose cause chain names {@code here}. The stored list is unchanged after
     * each. Guard: the same document with a credentials id and {@code S0614TZR7} imports.
     */
    @Test
    public void t_13_124_jcascRefusesAMissingCredentialAndABadGroupId() throws Exception {
        List<String> before = storedChannels();
        String noCred = String.join("\n",
                "unclassified:",
                "  batchControl:",
                "    notificationChannels:",
                "      - teams:",
                "          name: \"casc-nocred\"",
                "");
        Exception missing = assertThrows(Exception.class, () -> apply(noCred), "R4: a channel without credentialsId must not import");
        assertTrue(chainMatches(missing, m -> m.toLowerCase(java.util.Locale.ROOT).contains("credential")),
                "R4: the JCasC error says credential: " + missing);
        assertEquals(before, storedChannels(), "a failed import leaves the list unchanged (credentialsId)");

        Exception here = assertThrows(Exception.class, () -> apply(mentionYaml("here")), "R4: mentionGroupId: here must not import");
        assertTrue(chainMatches(here, m -> namesWord(m, "here")), "R4: the JCasC error names the value 'here': " + here);
        assertEquals(before, storedChannels(), "a failed import leaves the list unchanged (mentionGroupId)");

        apply(mentionYaml("S0614TZR7"));
        assertEquals(1, cfg.getNotificationChannels().size(), "guard: the valid document imports");
        assertEquals("S0614TZR7", ((SlackChannel) cfg.getNotificationChannels().get(0)).getMentionGroupId(), "guard: with its group id");
    }

    private static String mentionYaml(String groupId) {
        return String.join("\n",
                "unclassified:",
                "  batchControl:",
                "    notificationChannels:",
                "      - slack:",
                "          name: \"casc-mention\"",
                "          credentialsId: \"hook-a\"",
                "          mentionGroupId: \"" + groupId + "\"",
                "");
    }

    private static boolean chainMatches(Throwable t, java.util.function.Predicate<String> test) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c.getMessage() != null && test.test(c.getMessage())) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- helpers

    private static List<NotificationChannel> list(NotificationChannel... channels) {
        return new ArrayList<>(Arrays.asList(channels));
    }

    private static String yaml(String first, String second) {
        return String.join("\n",
                "unclassified:",
                "  batchControl:",
                "    notificationChannels:",
                "      - slack:",
                "          name: \"" + first + "\"",
                "          credentialsId: \"hook-a\"",
                "      - genericWebhook:",
                "          name: \"" + second + "\"",
                "          credentialsId: \"hook-b\"",
                "");
    }

    private static void apply(String yaml) throws Exception {
        ConfigurationAsCode.get().configureWith(YamlSource.of(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))));
    }

    private static boolean chainNames(Throwable t, String name) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (String.valueOf(c.getMessage()).contains(name)) {
                return true;
            }
        }
        return false;
    }
}
