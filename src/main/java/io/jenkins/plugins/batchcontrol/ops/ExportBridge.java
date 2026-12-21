package io.jenkins.plugins.batchcontrol.ops;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.net.URI;
import java.util.Map;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: what record export ({@code ops.export}) reuses of D-88's channel delivery, which is
 * package-private: the credential lookups, the credential list and check of a form, and one
 * attempt of {@link WebhookPoster} (docs/DESIGN-RECORD-EXPORT.md section 7, "D-88's poster is
 * reused"). Nothing here logs or returns a URL or a secret beyond what the caller asked for.
 */
@Restricted(NoExternalUse.class)
public final class ExportBridge {

    private ExportBridge() {
    }

    /** A credential or URL problem, with one of D-88's fixed failure kinds as its message (never a value). */
    public static final class Problem extends Exception {
        private static final long serialVersionUID = 1L;

        private final String kind;

        Problem(DeliveryFailure failure) {
            super(failure.getMessage(), null, false, false);
            this.kind = failure.getKind();
        }

        /** The fixed failure kind, without the credential id the message may name. */
        public String getKind() {
            return kind;
        }
    }

    /** What one webhook attempt came to: success, the HTTP status (or -1), a fixed description, and a 429's {@code Retry-After}. */
    public record Answer(boolean success, int status, String description, @CheckForNull Long retryAfterMillis) {
    }

    /** The plain text of a Secret text credential of the system store. */
    public static String secretText(@CheckForNull String credentialsId) throws Problem {
        try {
            return ChannelCredentials.secretText(credentialsId);
        } catch (DeliveryFailure e) {
            throw new Problem(e);
        }
    }

    /** The {@code http} or {@code https} URL held by a Secret text credential of the system store. */
    public static URI webhookUri(@CheckForNull String credentialsId) throws Problem {
        try {
            return ChannelCredentials.webhookUri(credentialsId);
        } catch (DeliveryFailure e) {
            throw new Problem(e);
        }
    }

    /** The credential with this id in the system store, of any type, or {@code null}. */
    @CheckForNull
    public static StandardCredentials find(String id) {
        return ChannelCredentials.find(id);
    }

    /** The fixed failure kind of a URL that cannot be used. */
    public static String unsupportedUrl() {
        return DeliveryFailure.UNSUPPORTED_URL;
    }

    /** The fixed failure kind of a connection that failed. */
    public static String connectionFailed() {
        return DeliveryFailure.CONNECTION_FAILED;
    }

    /** One POST of a record export batch: the Jenkins proxy, no redirects, D-88's timeouts, no retry. */
    public static Answer postOnce(URI uri, byte[] body, Map<String, String> headers, String logContext) {
        WebhookPoster.Single single = WebhookPoster.postOnce(uri, body, headers, logContext);
        return new Answer(single.outcome().success(), single.outcome().status(), single.outcome().description(),
                single.retryAfterMillis());
    }

    /** The Secret text credential list of a form (D-88 UX-6); the caller has checked its permission. */
    public static ListBoxModel secretTextItems(boolean administer, @CheckForNull String current) {
        return NotificationChannel.secretTextItems(administer, current);
    }

    /** The check of a Secret text credential field (D-88 UX-7), after the caller's Overall/Administer test. */
    public static FormValidation credentialValidation(@CheckForNull String credentialsId, String held, String globalWarning) {
        return NotificationChannel.credentialValidation(credentialsId, held, globalWarning);
    }
}
