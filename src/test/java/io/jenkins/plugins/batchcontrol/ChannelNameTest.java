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
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.formClient;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.inputWithValue;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.install;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.settingsForm;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.storedChannels;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract amendment A1 (spec-review-d88 B-1, security-41 S-41-03): executors and the failure
 * monitor are keyed by the channel name, so a name is trimmed and a blank name or two channels
 * with the same trimmed name (case-sensitive) are refused, through the API, the configuration
 * form and JCasC. Without this a healthy channel clears a failing namesake from the monitor and
 * SPEC item 13 criterion 5 is not met. Matrix rows T-13-83 .. T-13-85 (note 384).
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/reports/spec-review-d88.md B-1 and the
 * frozen D-88 contract with its amendments; no src/main knowledge.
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
            Page answer = j.submit(form);
            assertEquals(400, answer.getWebResponse().getStatusCode(), "the save with the name '" + bad + "' must answer 400");
            assertEquals(before, storedChannels(), "the refused save with the name '" + bad + "' must leave the list unchanged");
        }

        JenkinsRule.WebClient wc = formClient(j, "admin");
        HtmlForm form = settingsForm(j, wc, CONFIG_PAGE);
        inputWithValue(form, "name", "ops-b").setValue("ops-c");
        Page ok = j.submit(form);
        assertTrue(ok.getWebResponse().getStatusCode() < 400, "guard: a distinct name is saved, got " + ok.getWebResponse().getStatusCode());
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
