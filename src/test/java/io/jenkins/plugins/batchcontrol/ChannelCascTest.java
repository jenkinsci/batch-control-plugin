package io.jenkins.plugins.batchcontrol;

import io.jenkins.plugins.batchcontrol.ops.GenericWebhookChannel;
import io.jenkins.plugins.batchcontrol.ops.GoogleChatChannel;
import io.jenkins.plugins.batchcontrol.ops.NotificationEvent;
import io.jenkins.plugins.batchcontrol.ops.SlackChannel;
import io.jenkins.plugins.batchcontrol.ops.TeamsChannel;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.casc.yaml.YamlSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static io.jenkins.plugins.batchcontrol.ChannelFixtures.describe;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.events;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.marker;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.secretText;
import static io.jenkins.plugins.batchcontrol.ChannelFixtures.storedChannels;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 13, first D-88 criterion, and the contract's JCasC line: the four channel types are
 * configured from YAML under {@code unclassified: batchControl: notificationChannels:} with their
 * symbols {@code slack}, {@code teams}, {@code googleChat} and {@code genericWebhook}, read back
 * with every value, and exported again. Matrix row T-13-27 (note 383).
 *
 * <p>Written from docs/SPEC.md item 13 (D-88), docs/DESIGN-CHAT-NOTIFICATIONS.md section 5 and the
 * frozen D-88 contract; no src/main knowledge.
 */
@WithJenkins
public class ChannelCascTest {

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) {
        this.j = rule;
    }

    /**
     * T-13-27: a YAML document with one channel of each type, non-default values where the type
     * has them, configures exactly those four channels in order; the export names the four symbols
     * and their values and never the webhook URL held by the referenced credential.
     */
    @Test
    public void t_13_27_jcascConfiguresAndExportsTheFourChannelTypes() throws Exception {
        String m = marker("casc");
        secretText("casc-slack-hook", "https://hooks.example.com/services/" + m);
        assertTrue(storedChannels().isEmpty(), "premise: no channel before the YAML is applied");

        String yaml = String.join("\n",
                "unclassified:",
                "  batchControl:",
                "    notificationChannels:",
                "      - slack:",
                "          name: \"casc-slack\"",
                "          credentialsId: \"casc-slack-hook\"",
                "          folder: \"payments\"",
                "          events: [REQUEST_CREATED, APPROVED]",
                "          includeReason: true",
                "          mentionGroupId: \"S0614TZR7\"",
                "      - teams:",
                "          name: \"casc-teams\"",
                "          credentialsId: \"casc-teams-hook\"",
                "      - googleChat:",
                "          name: \"casc-chat\"",
                "          credentialsId: \"casc-chat-hook\"",
                "          folder: \"ops/nightly\"",
                "          events: [GRANT_EXPIRING]",
                "      - genericWebhook:",
                "          name: \"casc-generic\"",
                "          credentialsId: \"casc-generic-hook\"",
                "          signingCredentialsId: \"casc-generic-hmac\"",
                "          includeReason: true",
                "");
        ConfigurationAsCode.get().configureWith(YamlSource.of(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))));

        SlackChannel slack = new SlackChannel("casc-slack", "casc-slack-hook");
        slack.setFolder("payments");
        slack.setEvents(events(NotificationEvent.REQUEST_CREATED, NotificationEvent.APPROVED));
        slack.setIncludeReason(true);
        slack.setMentionGroupId("S0614TZR7");
        TeamsChannel teams = new TeamsChannel("casc-teams", "casc-teams-hook");
        GoogleChatChannel chat = new GoogleChatChannel("casc-chat", "casc-chat-hook");
        chat.setFolder("ops/nightly");
        chat.setEvents(events(NotificationEvent.GRANT_EXPIRING));
        GenericWebhookChannel generic = new GenericWebhookChannel("casc-generic", "casc-generic-hook");
        generic.setSigningCredentialsId("casc-generic-hmac");
        generic.setIncludeReason(true);
        assertEquals(List.of(describe(slack), describe(teams), describe(chat), describe(generic)), storedChannels(),
                "the YAML must configure exactly the four channels with every value");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String exported = out.toString(StandardCharsets.UTF_8);
        for (String expected : new String[] {"notificationChannels", "slack:", "teams:", "googleChat:", "genericWebhook:",
                "casc-slack", "casc-teams", "casc-chat", "casc-generic", "casc-generic-hmac", "S0614TZR7", "ops/nightly"}) {
            assertTrue(exported.contains(expected), "the export must carry " + expected + ":\n" + exported);
        }
        assertFalse(exported.contains(m), "the export must never carry the webhook URL in plain text");
    }
}
