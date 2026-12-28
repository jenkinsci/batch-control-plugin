package io.jenkins.plugins.batchcontrol;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.cloudbees.hudson.plugins.folder.properties.FolderCredentialsProvider.FolderCredentialsProperty;
import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SecretBytes;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.domains.DomainCredentials;
import com.cloudbees.plugins.credentials.impl.CertificateCredentialsImpl;
import hudson.BulkChange;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.model.ChangeRecord;
import io.jenkins.plugins.batchcontrol.model.ChangeType;
import io.jenkins.plugins.batchcontrol.security.BatchControlPermissions;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.store.FileStore;
import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jenkins.model.Jenkins;
import jenkins.security.ExtendedReadRedaction;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.plaincredentials.impl.FileCredentialsImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SPEC item 9 ("CONFIGURE 변경에 unified diff가 저장된다(비밀값은 마스킹)") and section 6 (secret
 * values never appear in Batch Control's files, screens, records or CSV; every textual form shows
 * {@code ********}), for the values that Jenkins core's {@code jenkins.security.ExtendedReadRedaction}
 * extensions redact from an item's {@code config.xml}. Matrix rows T-09-95 and T-09-96 (note 391).
 *
 * <p>The credentials plugin registers a redaction for {@code SecretBytes} ciphertext (the text
 * {@code {<base64>}} of an element). A folder that stores folder-scoped credentials keeps that
 * ciphertext in its own {@code config.xml}: a {@code CertificateCredentialsImpl} with an
 * {@code UploadedKeyStoreSource} under {@code <uploadedKeystoreBytes>}, a {@code FileCredentialsImpl}
 * under {@code <secretBytes>}. Core shows that file only to {@code Item/ExtendedRead} holders, and
 * then with every registered redaction applied. The ciphertext decrypts on the same controller, so
 * a change record shows it as {@code ********}, like every other secret value (ARCHITECTURE 5,
 * "Secret masking": in every textual form, diffs included, a secret is {@code ********}).
 *
 * <p>The surfaces read: the store's read API ({@code FileStore#listChangeRecords} and
 * {@code ChangeRecord#getDiff}), every file under {@code batch-control/changes/} (ARCHITECTURE 5:
 * {@code changes/YYYY-MM.jsonl} and {@code changes/diff/<id>.patch}), the change records screen
 * {@code batch-control/changes/} (the only Batch Control screen that renders the diff text: the
 * diff sits in a {@code <details>} control), and, as pins, the history change list
 * {@code batch-control/history/?kind=changes} and {@code changes.csv}, which list the record but
 * carry no diff.
 *
 * <p>Users: {@code admin} (Overall/Administer) saves the folder; {@code viewer} holds only
 * Overall/Read and BatchControl/ViewHistory (no Item permission, so neither Item/Configure nor
 * Item/ExtendedRead on the folder) and reads the change records, as SPEC 12 lets any ViewHistory
 * holder do.
 *
 * <p>The keystores are built in the test with {@link KeyStore} (PKCS12); no binary fixture.
 *
 * <p>Written from docs/SPEC.md items 9 and 12 and section 6, docs/ARCHITECTURE.md section 5, core's
 * {@code ExtendedReadRedaction} API and the credentials plugin's public API only (no src/main
 * knowledge).
 */
@WithJenkins
public class ChangeRecordRedactionTest {

    private static final String MASK = "********";
    private static final String KEYSTORE_PASSWORD = "ks-pass-Rd91";
    private static final String KEYSTORE = "uploadedKeystoreBytes";
    private static final String SECRET_FILE = "secretBytes";

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, BatchControlPermissions.VIEW_HISTORY).everywhere().to("viewer"));
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setChangeControlEnabled(true);
        cfg.setApprovers(List.of("a1"));
        cfg.save();
    }

    /**
     * T-09-95: one save of the folder {@code cert-f} by the administrator changes its description
     * and adds folder-scoped credentials (a certificate from an uploaded PKCS12 keystore and a
     * secret file). The one CONFIGURE record that carries the description change still shows the
     * old and new description and the certificate's id, and shows the {@code <uploadedKeystoreBytes>}
     * ciphertext as {@code ********}: not in the recorded diff, not in any file under
     * {@code batch-control/changes/}, not in the viewer's change records screen (which shows
     * {@code <uploadedKeystoreBytes>********</uploadedKeystoreBytes>}), the history change list or
     * {@code changes.csv}. Control: the secret file's {@code <secretBytes>} is already
     * {@code ********}. Premises: both ciphertexts are in the folder's {@code config.xml} on disk,
     * they are {@code SecretBytes} of this controller, the registered {@code ExtendedReadRedaction}s
     * replace them with {@code ********}, and core refuses the viewer the folder's
     * {@code config.xml}.
     */
    @Test
    @Tag("core")
    public void t_09_95_newConfigureDiffRedactsExtendedReadRedactionValues() throws Exception {
        Folder folder = j.jenkins.createProject(Folder.class, "cert-f");
        asAdmin(() -> folder.setDescription("cert-desc-before-Rd95"));
        asAdmin(() -> {
            try (BulkChange bc = new BulkChange(folder)) {
                folder.setDescription("cert-desc-after-Rd95");
                folder.addProperty(credentialsProperty("cert-id-Rd95", "file-id-Rd95"));
                bc.commit();
            }
        });

        String configXml = configXmlOnDisk(folder);
        String keystoreCipher = elementText(configXml, KEYSTORE);
        String fileCipher = elementText(configXml, SECRET_FILE);
        assertRedactedByCore(configXml, keystoreCipher, KEYSTORE);
        assertRedactedByCore(configXml, fileCipher, SECRET_FILE);
        assertViewerCannotReadConfigXml(folder);

        ChangeRecord record = onlyConfigureRecordWith("cert-f", "cert-desc-after-Rd95");
        String diff = record.getDiff();
        assertTrue(diff.contains("cert-desc-before-Rd95") && diff.contains("cert-desc-after-Rd95"),
                "guard: the diff must still show the description change (old and new):\n" + diff);
        assertTrue(diff.contains("<id>cert-id-Rd95</id>") && diff.contains("<" + KEYSTORE + ">"),
                "guard: the diff must carry the added certificate and its <" + KEYSTORE + "> line, or it cannot show whether"
                        + " the value is masked:\n" + diff);
        assertFalse(diff.contains(body(fileCipher)), "control: the <" + SECRET_FILE + "> ciphertext is masked in the diff:\n" + diff);
        assertTrue(diff.contains(masked(SECRET_FILE)), "control: the diff shows " + masked(SECRET_FILE) + ":\n" + diff);

        HtmlPage page = changesScreen("viewer");
        assertEquals(200, page.getWebResponse().getStatusCode(), "fixture: the viewer (ViewHistory) must open the change records");
        String shown = diffShownFor(page, "cert-desc-after-Rd95");
        assertTrue(shown.contains("cert-desc-before-Rd95") && shown.contains("<id>cert-id-Rd95</id>")
                && shown.contains("<" + KEYSTORE + ">"), "guard: the screen must show the record's diff with the certificate:\n" + shown);
        assertTrue(shown.contains(masked(SECRET_FILE)) && !shown.contains(body(fileCipher)),
                "control: the screen shows the secret file's value as " + MASK + ":\n" + shown);
        String source = page.getWebResponse().getContentAsString();

        String history = viewerText("batch-control/history/?kind=changes");
        assertTrue(history.contains("cert-f") && history.contains("CONFIGURE"), "guard: the history change list must list the"
                + " folder's CONFIGURE record");
        String csv = changesCsv();
        assertTrue(csv.contains(record.getId()), "guard: changes.csv must export the record " + record.getId() + ":\n" + csv);

        assertAll("the <" + KEYSTORE + "> SecretBytes ciphertext that ExtendedReadRedaction redacts must be " + MASK
                        + " wherever the CONFIGURE diff goes",
                () -> assertFalse(diff.contains(body(keystoreCipher)), "the recorded CONFIGURE diff must not carry the <" + KEYSTORE
                        + "> ciphertext:\n" + diff),
                () -> assertTrue(diff.contains(masked(KEYSTORE)), "the recorded CONFIGURE diff must show " + masked(KEYSTORE)),
                () -> assertNoChangeFileContains(keystoreCipher),
                () -> assertFalse(source.contains(body(keystoreCipher)), "the change records screen must not send the <" + KEYSTORE
                        + "> ciphertext to the viewer"),
                () -> assertTrue(shown.contains(masked(KEYSTORE)), "the change records screen must show " + masked(KEYSTORE)
                        + ":\n" + shown),
                () -> assertFalse(history.contains(body(keystoreCipher)), "the history change list must not carry the ciphertext"),
                () -> assertFalse(csv.contains(body(keystoreCipher)), "changes.csv must not carry the ciphertext"));
    }

    /**
     * T-09-96: a CONFIGURE record stored before redaction applied, whose stored diff already holds
     * {@code SecretBytes} ciphertext of this controller under {@code <uploadedKeystoreBytes>} (an
     * older keystore on a removed line, the current one on an added line), is shown on the
     * viewer's change records screen with both values as {@code ********}, while the planted
     * non-secret line next to them and the description change are still shown; the page source
     * holds neither ciphertext; the history change list and {@code changes.csv} carry neither. The
     * record is a real CONFIGURE record of the folder {@code legacy-f} (its credentials were added
     * while recording was off, so its diff is the description change only), whose stored diff file
     * {@code changes/diff/<id>.patch} (ARCHITECTURE 5) is then given the three lines a replaced
     * certificate would have produced. The stored file itself is not asserted afterwards.
     */
    @Test
    public void t_09_96_storedConfigureDiffIsRedactedWhenShown() throws Exception {
        BatchControlGlobalConfiguration cfg = BatchControlGlobalConfiguration.get();
        cfg.setChangeControlEnabled(false);
        cfg.save();
        assertFalse(cfg.isRunControlEnabled() || cfg.isChangeControlEnabled(), "fixture: recording is off while the credentials are added");

        Folder folder = j.jenkins.createProject(Folder.class, "legacy-f");
        asAdmin(() -> {
            folder.setDescription("legacy-desc-before-Rd96");
            folder.addProperty(credentialsProperty("legacy-cert-Rd96", null));
        });
        String configXml = configXmlOnDisk(folder);
        String keystoreCipher = elementText(configXml, KEYSTORE);
        assertRedactedByCore(configXml, keystoreCipher, KEYSTORE);
        String olderCipher = SecretBytes.fromRawBytes(pkcs12()).toString();
        assertRedactedByCore("<" + KEYSTORE + ">" + olderCipher + "</" + KEYSTORE + ">", olderCipher, KEYSTORE);
        assertNotEquals(body(keystoreCipher), body(olderCipher), "fixture: the two ciphertexts must differ");
        assertViewerCannotReadConfigXml(folder);

        cfg.setChangeControlEnabled(true);
        cfg.save();
        asAdmin(() -> folder.setDescription("legacy-desc-after-Rd96"));

        ChangeRecord record = onlyConfigureRecordWith("legacy-f", "legacy-desc-after-Rd96");
        Path patch = StoreDataFixtures.storeDir().resolve("changes").resolve("diff").resolve(record.getId() + ".patch");
        assertTrue(Files.isRegularFile(patch), "fixture: the record's diff must be stored at " + patch + " (ARCHITECTURE 5)");
        assertNoChangeFileContains(keystoreCipher, olderCipher);

        String stored = Files.readString(patch, StandardCharsets.UTF_8);
        Files.writeString(patch, plant(stored, "legacy-desc-after-Rd96", List.of(
                "-            <" + KEYSTORE + ">" + olderCipher + "</" + KEYSTORE + ">",
                "+          <id>legacy-cert-Rd96-planted</id>",
                "+            <" + KEYSTORE + ">" + keystoreCipher + "</" + KEYSTORE + ">")), StandardCharsets.UTF_8);
        String planted = Files.readString(patch, StandardCharsets.UTF_8);
        assertTrue(planted.contains(body(keystoreCipher)) && planted.contains(body(olderCipher)),
                "fixture: the stored diff must now hold both ciphertexts, as a record written before redaction applied does:\n" + planted);
        String reread = onlyConfigureRecordWith("legacy-f", "legacy-desc-after-Rd96").getDiff();
        assertTrue(reread.contains("legacy-cert-Rd96-planted"), "fixture: the store must read the planted diff:\n" + reread);

        HtmlPage page = changesScreen("viewer");
        assertEquals(200, page.getWebResponse().getStatusCode(), "fixture: the viewer (ViewHistory) must open the change records");
        String shown = diffShownFor(page, "legacy-desc-after-Rd96");
        assertTrue(shown.contains("legacy-cert-Rd96-planted"), "guard: the screen must show the stored diff as it is on disk (the"
                + " planted non-secret line), or it cannot show whether the ciphertext is masked:\n" + shown);
        assertTrue(shown.contains("legacy-desc-before-Rd96"), "guard: the screen must still show the description change:\n" + shown);
        String source = page.getWebResponse().getContentAsString();

        String history = viewerText("batch-control/history/?kind=changes");
        assertTrue(history.contains("legacy-f") && history.contains("CONFIGURE"), "guard: the history change list must list the"
                + " folder's CONFIGURE record");
        String csv = changesCsv();
        assertTrue(csv.contains(record.getId()), "guard: changes.csv must export the record " + record.getId() + ":\n" + csv);

        assertAll("a stored CONFIGURE diff must be shown with the SecretBytes ciphertext as " + MASK,
                () -> assertFalse(reread.contains(body(keystoreCipher)), "the diff read through the store API must not carry the"
                        + " stored ciphertext of the added line:\n" + reread),
                () -> assertFalse(reread.contains(body(olderCipher)), "the diff read through the store API must not carry the"
                        + " stored ciphertext of the removed line:\n" + reread),
                () -> assertEquals(2, occurrences(reread, masked(KEYSTORE)), "the diff read through the store API must show both"
                        + " stored values as " + masked(KEYSTORE) + ":\n" + reread),
                () -> assertFalse(source.contains(body(keystoreCipher)), "the change records screen must not send the stored"
                        + " ciphertext of the added line to the viewer"),
                () -> assertFalse(source.contains(body(olderCipher)), "the change records screen must not send the stored"
                        + " ciphertext of the removed line to the viewer"),
                () -> assertEquals(2, occurrences(shown, masked(KEYSTORE)), "the change records screen must show both stored"
                        + " values as " + masked(KEYSTORE) + ":\n" + shown),
                () -> assertFalse(history.contains(body(keystoreCipher)) || history.contains(body(olderCipher)),
                        "the history change list must not carry the stored ciphertext"),
                () -> assertFalse(csv.contains(body(keystoreCipher)) || csv.contains(body(olderCipher)),
                        "changes.csv must not carry the stored ciphertext"));
    }

    // ---------------------------------------------------------------- helpers

    private interface Action {
        void run() throws Exception;
    }

    private static void asAdmin(Action action) throws Exception {
        try (ACLContext ignored = ACL.as(User.getById("admin", true))) {
            action.run();
        }
    }

    /** Folder-scoped credentials: a certificate from an uploaded PKCS12 keystore, and optionally a secret file. */
    private static FolderCredentialsProperty credentialsProperty(String certId, String fileId) throws Exception {
        List<Credentials> credentials = new ArrayList<>();
        credentials.add(new CertificateCredentialsImpl(CredentialsScope.GLOBAL, certId, "uploaded keystore", KEYSTORE_PASSWORD,
                new CertificateCredentialsImpl.UploadedKeyStoreSource(SecretBytes.fromRawBytes(pkcs12()))));
        if (fileId != null) {
            credentials.add(new FileCredentialsImpl(CredentialsScope.GLOBAL, fileId, "secret file", "secret.txt",
                    SecretBytes.fromRawBytes("file-content-Rd9x".getBytes(StandardCharsets.UTF_8))));
        }
        return new FolderCredentialsProperty(new DomainCredentials[] {new DomainCredentials(Domain.global(), credentials)});
    }

    /** An empty PKCS12 keystore, built in memory. */
    private static byte[] pkcs12() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, KEYSTORE_PASSWORD.toCharArray());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        keyStore.store(out, KEYSTORE_PASSWORD.toCharArray());
        return out.toByteArray();
    }

    private static String configXmlOnDisk(Folder folder) throws Exception {
        Path file = folder.getConfigFile().getFile().toPath();
        assertTrue(Files.isRegularFile(file), "fixture: the folder's config.xml must be on disk at " + file);
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    /** The text of the one element {@code name} in {@code xml}. */
    private static String elementText(String xml, String name) {
        Matcher m = Pattern.compile("<" + name + ">([^<]*)</" + name + ">").matcher(xml);
        assertTrue(m.find(), "fixture: the folder's config.xml must hold <" + name + ">:\n" + xml);
        String text = m.group(1);
        assertFalse(m.find(), "fixture: exactly one <" + name + "> in the folder's config.xml");
        return text;
    }

    /** The ciphertext without its braces: what would be seen whatever happened to the braces. */
    private static String body(String cipher) {
        return cipher.substring(1, cipher.length() - 1);
    }

    private static String masked(String element) {
        return "<" + element + ">" + MASK + "</" + element + ">";
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
            count++;
        }
        return count;
    }

    /**
     * Premise: {@code cipher} is {@code SecretBytes} ciphertext of this controller, and the
     * registered {@code ExtendedReadRedaction}s remove it from {@code xml} and show
     * {@code ********} in its place.
     */
    private static void assertRedactedByCore(String xml, String cipher, String element) {
        assertTrue(SecretBytes.isSecretBytes(cipher), "fixture: <" + element + "> must hold SecretBytes ciphertext of this controller: "
                + cipher);
        assertTrue(body(cipher).length() >= 16, "fixture: the ciphertext must be long enough to be told apart: " + cipher);
        assertFalse(ExtendedReadRedaction.all().isEmpty(), "fixture: an ExtendedReadRedaction must be registered (credentials plugin)");
        String redacted = ExtendedReadRedaction.applyAll(xml);
        assertFalse(redacted.contains(body(cipher)), "fixture: the registered ExtendedReadRedactions must redact <" + element + ">");
        assertTrue(redacted.contains(masked(element)), "fixture: the redaction must show " + masked(element));
    }

    /** Premise: the viewer holds neither Item/Configure nor Item/ExtendedRead, and core refuses them the config.xml. */
    private void assertViewerCannotReadConfigXml(Folder folder) throws Exception {
        try (ACLContext ignored = ACL.as(User.getById("viewer", true))) {
            assertFalse(folder.hasPermission(Item.CONFIGURE), "fixture: the viewer must not hold Item/Configure on " + folder.getFullName());
            assertFalse(folder.hasPermission(Item.EXTENDED_READ), "fixture: the viewer must not hold Item/ExtendedRead on "
                    + folder.getFullName());
        }
        WebResponse config = ApproverFormFixtures.get(j, "viewer", folder.getUrl() + "config.xml");
        assertTrue(config.getStatusCode() >= 400, "fixture: core must refuse the viewer the folder's config.xml, but answered "
                + config.getStatusCode());
    }

    /** The one CONFIGURE record of {@code target} this month whose diff carries {@code marker}. */
    private static ChangeRecord onlyConfigureRecordWith(String target, String marker) throws Exception {
        List<ChangeRecord> mine = FileStore.get().listChangeRecords(YearMonth.now(BatchClock.clock())).stream()
                .filter(r -> r.getType() == ChangeType.CONFIGURE && target.equals(r.getTarget()))
                .filter(r -> r.getDiff() != null && r.getDiff().contains(marker))
                .collect(Collectors.toList());
        assertEquals(1, mine.size(), "fixture: exactly one CONFIGURE record of " + target + " must carry " + marker + ", but "
                + mine.size() + " did");
        return mine.get(0);
    }

    /** No file under {@code $JENKINS_HOME/batch-control/changes/} (records and diffs) holds any of the ciphertexts. */
    private static void assertNoChangeFileContains(String... ciphers) throws Exception {
        Path changes = StoreDataFixtures.storeDir().resolve("changes");
        assertTrue(Files.isDirectory(changes), "fixture: change records are stored under " + changes);
        List<Path> files;
        try (Stream<Path> walk = Files.walk(changes)) {
            files = walk.filter(Files::isRegularFile).collect(Collectors.toList());
        }
        assertFalse(files.isEmpty(), "fixture: the change records must have been written under " + changes);
        for (Path file : files) {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            for (String cipher : ciphers) {
                assertFalse(content.contains(body(cipher)), "no stored change file may hold the SecretBytes ciphertext, but " + file
                        + " does");
            }
        }
    }

    private HtmlPage changesScreen(String userId) throws Exception {
        return (HtmlPage) ApproverFormFixtures.client(j, userId)
                .getPage(new WebRequest(new URL(j.getURL(), "batch-control/changes/"), HttpMethod.GET));
    }

    /** The text of the one diff disclosure control on the change records screen that carries {@code marker}. */
    private static String diffShownFor(HtmlPage page, String marker) {
        List<DomElement> matching = page.getByXPath("//details").stream()
                .map(DomElement.class::cast)
                .filter(control -> control.getTextContent().contains(marker))
                .collect(Collectors.toList());
        assertEquals(1, matching.size(), "guard: exactly one diff on the change records screen must carry " + marker + ", but "
                + matching.size() + " did");
        DomElement body = matching.get(0).getElementsByTagName("pre").stream().findFirst().orElse(null);
        assertNotNull(body, "guard: the diff control must hold the diff text");
        return body.getTextContent();
    }

    private String viewerText(String path) throws Exception {
        WebResponse response = ApproverFormFixtures.get(j, "viewer", path);
        assertEquals(200, response.getStatusCode(), "fixture: the viewer (ViewHistory) must open " + path);
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private String changesCsv() throws Exception {
        return viewerText("batch-control/history/changes.csv");
    }

    /**
     * Inserts {@code lines} after the added line that carries {@code anchor} and widens that
     * hunk's header by the removed and added lines among them, so the stored diff stays a
     * well-formed unified diff.
     */
    private static String plant(String stored, String anchor, List<String> lines) {
        String eol = stored.contains("\r\n") ? "\r\n" : "\n";
        List<String> out = new ArrayList<>(List.of(stored.split("\r?\n", -1)));
        int at = -1;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).startsWith("+") && !out.get(i).startsWith("+++") && out.get(i).contains(anchor)) {
                at = i;
                break;
            }
        }
        assertTrue(at >= 0, "fixture: the stored diff must add a line carrying " + anchor + ":\n" + stored);
        Pattern header = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@(.*)$");
        int h = at;
        Matcher m = null;
        while (h >= 0) {
            m = header.matcher(out.get(h));
            if (m.matches()) {
                break;
            }
            h--;
        }
        assertTrue(h >= 0 && m != null && m.matches(), "fixture: the added line must sit in a hunk with a unified-diff header:\n" + stored);
        int removed = (int) lines.stream().filter(l -> l.startsWith("-")).count();
        int added = (int) lines.stream().filter(l -> l.startsWith("+")).count();
        int oldCount = (m.group(2) == null ? 1 : Integer.parseInt(m.group(2))) + removed;
        int newCount = (m.group(4) == null ? 1 : Integer.parseInt(m.group(4))) + added;
        out.set(h, "@@ -" + m.group(1) + "," + oldCount + " +" + m.group(3) + "," + newCount + " @@" + m.group(5));
        out.addAll(at + 1, lines);
        return String.join(eol, out);
    }
}
