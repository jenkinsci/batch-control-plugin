package io.jenkins.plugins.batchcontrol.ops;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import hudson.security.ACL;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Resolves a channel's credentials when a message is delivered (D-88): by id, in the system (root)
 * context, as Secret text only. A failure names the credential id and never the value. Also lists
 * and looks up those credentials for the channel forms (UX-6, UX-7).
 */
@Restricted(NoExternalUse.class)
final class ChannelCredentials {

    private ChannelCredentials() {
    }

    /**
     * The plain text of the Secret text credential {@code credentialsId}.
     *
     * @throws DeliveryFailure {@link DeliveryFailure#CREDENTIAL_NOT_FOUND} when no credential has the
     *                         id (or none is set), {@link DeliveryFailure#NOT_SECRET_TEXT} when it is
     *                         of another type, {@link DeliveryFailure#EMPTY_CREDENTIAL} when its
     *                         value is empty or blank (D-88 A9)
     */
    static String secretText(@CheckForNull String credentialsId) throws DeliveryFailure {
        String id = Util.fixEmptyAndTrim(credentialsId);
        if (id == null) {
            throw new DeliveryFailure(DeliveryFailure.CREDENTIAL_NOT_FOUND);
        }
        StandardCredentials credentials = find(id);
        if (credentials == null) {
            throw new DeliveryFailure(DeliveryFailure.CREDENTIAL_NOT_FOUND, id);
        }
        if (!(credentials instanceof StringCredentials)) {
            throw new DeliveryFailure(DeliveryFailure.NOT_SECRET_TEXT, id);
        }
        String value = ((StringCredentials) credentials).getSecret().getPlainText();
        if (value == null || value.trim().isEmpty()) {
            throw new DeliveryFailure(DeliveryFailure.EMPTY_CREDENTIAL, id);
        }
        return value;
    }

    /**
     * The credential with this id in the system (root) context, of any type, or {@code null}. Also
     * the form check of a credential field (UX-7), which reads only its type and scope.
     */
    @CheckForNull
    static StandardCredentials find(String id) {
        Jenkins jenkins = Jenkins.get();
        // ACL.SYSTEM2, with its reason: delivery runs on a background thread with no user, and the
        // test button's and the form check's callers already passed the Overall/Administer check
        // before this lookup. The channel was configured by an Overall/Administer holder (a
        // Manage-only save cannot change the list, D-88), who may use any system credential; the
        // lookup is by that configured id only, in the root context (the system store), and the
        // value is used only as the delivery target or signing key, never shown, logged or recorded.
        return CredentialsMatchers.firstOrNull(
                CredentialsProvider.lookupCredentialsInItemGroup(StandardCredentials.class, jenkins, ACL.SYSTEM2,
                        Collections.emptyList()),
                CredentialsMatchers.withId(id));
    }

    /**
     * The Secret text credentials of the system (root) context, one per id, sorted by id, for the
     * credential list of a channel form (UX-6). The caller reads only ids and descriptions.
     */
    static List<StringCredentials> secretTexts() {
        // ACL.SYSTEM2 is the authentication the credentials are listed as, not a context switch:
        // the caller holds Overall/Administer (checked just before this call), and the list is the
        // system (root) store's Secret text credentials, which only an administrator may pick.
        Map<String, StringCredentials> byId = new TreeMap<>();
        for (StringCredentials credentials : CredentialsProvider.lookupCredentialsInItemGroup(StringCredentials.class,
                Jenkins.get(), ACL.SYSTEM2, Collections.emptyList())) {
            byId.putIfAbsent(credentials.getId(), credentials);
        }
        return new ArrayList<>(byId.values());
    }

    /**
     * The webhook URL held by the credential, accepted only as an absolute {@code http} or
     * {@code https} URL with a host (D-88 section 8). Anything else is
     * {@link DeliveryFailure#UNSUPPORTED_URL}; the text is never put into the failure.
     */
    static URI webhookUri(@CheckForNull String credentialsId) throws DeliveryFailure {
        String text = secretText(credentialsId).trim();
        URI uri;
        try {
            uri = new URI(text);
        } catch (URISyntaxException e) {
            // The exception's message quotes the URL, so it is dropped.
            throw new DeliveryFailure(DeliveryFailure.UNSUPPORTED_URL, Util.fixEmptyAndTrim(credentialsId));
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null || uri.isOpaque()) {
            throw new DeliveryFailure(DeliveryFailure.UNSUPPORTED_URL, Util.fixEmptyAndTrim(credentialsId));
        }
        return uri;
    }
}
