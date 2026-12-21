package io.jenkins.plugins.batchcontrol.ops.export;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.batchcontrol.ops.ExportBridge;
import java.net.URI;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.POST;

/**
 * D-89: a webhook record export target (docs/DESIGN-RECORD-EXPORT.md section 8): signed JSON POSTs
 * through D-88's poster. The URL is a Secret text credential and must be {@code https}, or
 * {@code http} to a loopback address; the signing secret, a Secret text credential, is required.
 */
@Restricted(NoExternalUse.class)
public class WebhookExportTarget extends ExportTarget {

    private final String credentialsId;
    private final String signingCredentialsId;

    @DataBoundConstructor
    public WebhookExportTarget(String name, String credentialsId, String signingCredentialsId) {
        super(name);
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
        this.signingCredentialsId = Util.fixEmptyAndTrim(signingCredentialsId);
    }

    /** The Secret text credential holding the URL. */
    public String getCredentialsId() {
        return credentialsId;
    }

    /** The Secret text credential holding the signing secret. */
    public String getSigningCredentialsId() {
        return signingCredentialsId;
    }

    @Override
    public String typeSymbol() {
        return "webhook";
    }

    @Override
    @CheckForNull
    protected String typeProblem() {
        String which = "Record export target '" + getName() + "'";
        if (credentialsId == null) {
            return which + " needs a Secret text credential holding the webhook URL.";
        }
        if (signingCredentialsId == null) {
            return which + " needs a signing secret (a Secret text credential), so the receiver can tell that a request"
                    + " came from this Jenkins.";
        }
        if (!urlAllowed(credentialsId)) {
            return which + ": the webhook URL must use https (http only to a loopback address).";
        }
        return null;
    }

    @Override
    protected String typeProblemField() {
        if (credentialsId == null) {
            return "credentialsId";
        }
        if (signingCredentialsId == null) {
            return "signingCredentialsId";
        }
        return "credentialsId";
    }

    /**
     * Whether the URL the credential holds may be used: {@code https}, or {@code http} to a
     * loopback address. A credential that cannot be found or read is not refused here (the target
     * then shows the failure when it delivers); the value is never put into a message.
     */
    static boolean urlAllowed(String credentialsId) {
        StandardCredentials found = ExportBridge.find(credentialsId);
        if (!(found instanceof StringCredentials)) {
            return true;
        }
        URI uri;
        try {
            uri = ExportBridge.webhookUri(credentialsId);
        } catch (ExportBridge.Problem e) {
            return !ExportBridge.unsupportedUrl().equals(e.getKind());
        }
        return WebhookWriter.allowed(uri);
    }

    @Override
    protected void describeTypeSettings(StringBuilder text) {
        text.append(", credentialsId=").append(credentialsId).append(", signingCredentialsId=").append(signingCredentialsId);
    }

    @Override
    protected void typeSettings(Map<String, Object> settings) {
        settings.put("credentialsId", credentialsId);
        settings.put("signingCredentialsId", signingCredentialsId);
    }

    /** Last in the "Add target" menu (design section 8; see {@link ExportTarget#availableDescriptors()}). */
    @Extension(ordinal = 100)
    @Symbol("webhook")
    public static class DescriptorImpl extends ExportTargetDescriptor {

        static final String URL_HELD = "the webhook URL";
        static final String SECRET_HELD = "the signing secret";
        static final String GLOBAL_WARNING = "This credential has scope Global, so any job can read it. Use a credential"
                + " with scope System.";

        @NonNull
        @Override
        public String getDisplayName() {
            return "Webhook";
        }

        /*
         * The form methods below follow D-88's channel descriptors: POST only, and nothing useful
         * for anyone without Overall/Administer (only the current credential id, an OK check).
         */

        /**
         * The Secret text credentials of the system store for the webhook URL (D-88 UX-6), for an
         * {@code Overall/Administer} holder; anyone else gets only the current value.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            return ExportBridge.secretTextItems(Jenkins.get().hasPermission(Jenkins.ADMINISTER), credentialsId);
        }

        /** As {@link #doFillCredentialsIdItems} for the signing secret. */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillSigningCredentialsIdItems(@QueryParameter String signingCredentialsId) {
            return ExportBridge.secretTextItems(Jenkins.get().hasPermission(Jenkins.ADMINISTER), signingCredentialsId);
        }

        /**
         * The webhook URL credential: required, a URL that may be used, and D-88's UX-7 check
         * (found, Secret text, not scope Global). Read-only; OK without {@code Overall/Administer}.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckCredentialsId(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            String id = Util.fixEmptyAndTrim(value);
            if (id == null) {
                return FormValidation.error("Choose the Secret text credential holding the webhook URL.");
            }
            if (!urlAllowed(id)) {
                return FormValidation.error("The webhook URL must use https (http only to a loopback address).");
            }
            return ExportBridge.credentialValidation(id, URL_HELD, GLOBAL_WARNING);
        }

        /**
         * The signing secret credential: required, and D-88's UX-7 check. Read-only; OK without
         * {@code Overall/Administer}.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckSigningCredentialsId(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            String id = Util.fixEmptyAndTrim(value);
            if (id == null) {
                return FormValidation.error("A signing secret is required, so the receiver can tell that a request came"
                        + " from this Jenkins.");
            }
            return ExportBridge.credentialValidation(id, SECRET_HELD, GLOBAL_WARNING);
        }

        /**
         * Send test batch (contract section 3): signs and posts a batch with no events and
         * {@code X-Batch-Control-Event: export-test}; shows only the HTTP status or a fixed failure
         * kind, as D-88's test button does. Saves nothing.
         */
        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doSendTestBatch(@QueryParameter String credentialsId,
                                              @QueryParameter String signingCredentialsId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            if (Util.fixEmptyAndTrim(signingCredentialsId) == null) {
                return FormValidation.error("Could not send the test batch: a signing secret is required.");
            }
            WebhookWriter.Sent sent = WebhookWriter.post("test", credentialsId, signingCredentialsId, List.of(), "export-test");
            if (sent.ok()) {
                return FormValidation.ok(sent.description() + ": the receiver accepted the test batch.");
            }
            String failure = sent.description();
            if (failure != null && failure.startsWith("HTTP ")) {
                return FormValidation.error(failure + ": the test batch was not accepted.");
            }
            return FormValidation.error("Could not send the test batch: " + failure + ".");
        }
    }
}
