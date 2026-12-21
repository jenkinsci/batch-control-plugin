package io.jenkins.plugins.batchcontrol.ops.export;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import hudson.security.ACL;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.batchcontrol.ops.ExportBridge;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: the form answers both database kinds share (PostgreSQL and MySQL / MariaDB): the TLS modes,
 * the Username with password credentials, and the checks of the TLS mode and the credential. The
 * descriptors call them after their own {@code Overall/Administer} check, which each method repeats:
 * anyone else gets an empty list, only the current credential id, or an OK check (D-88).
 */
@Restricted(NoExternalUse.class)
final class DatabaseForms {

    /** The warning for a Global credential (security-42 S-42-05, as D-88 A4). */
    static final String GLOBAL_WARNING = "This credential has scope Global, so any job can read the database password"
            + " and write to the copy as this account. Use a credential with scope System.";

    private DatabaseForms() {
    }

    private static boolean administrator() {
        return Jenkins.get().hasPermission(Jenkins.ADMINISTER);
    }

    /** The four TLS modes; an empty list without {@code Overall/Administer}. */
    static ListBoxModel tlsModes() {
        ListBoxModel m = new ListBoxModel();
        if (!administrator()) {
            return m;
        }
        m.add("verify-full (default): encrypted, the certificate and host name are checked", TlsMode.VERIFY_FULL.name());
        m.add("verify-ca: encrypted, the certificate is checked", TlsMode.VERIFY_CA.name());
        m.add("require: encrypted, the certificate is not checked", TlsMode.REQUIRE.name());
        m.add("disable: no TLS (loopback addresses only)", TlsMode.DISABLE.name());
        return m;
    }

    /**
     * The Username with password credentials of the system store, for an Overall/Administer
     * holder; anyone else gets only the current value.
     */
    static ListBoxModel credentials(@CheckForNull String credentialsId) {
        StandardListBoxModel result = new StandardListBoxModel();
        String value = Util.fixEmptyAndTrim(credentialsId);
        if (!administrator()) {
            if (value != null) {
                result.includeCurrentValue(value);
            }
            return result;
        }
        result.includeEmptyValue();
        // ACL.SYSTEM2 is the authentication the credentials are listed as, not a context switch:
        // the caller holds Overall/Administer (checked just above), and the list is the system
        // (root) store's Username with password credentials; only ids and descriptions are read.
        Map<String, StandardUsernamePasswordCredentials> byId = new TreeMap<>();
        for (StandardUsernamePasswordCredentials c : CredentialsProvider.lookupCredentialsInItemGroup(
                StandardUsernamePasswordCredentials.class, Jenkins.get(), ACL.SYSTEM2, Collections.emptyList())) {
            byId.putIfAbsent(c.getId(), c);
        }
        boolean listed = false;
        for (StandardUsernamePasswordCredentials c : byId.values()) {
            String description = Util.fixEmptyAndTrim(c.getDescription());
            result.add(new ListBoxModel.Option(description == null ? c.getId() : c.getId() + " (" + description + ")",
                    c.getId(), c.getId().equals(value)));
            listed |= c.getId().equals(value);
        }
        if (value != null && !listed) {
            result.add(0, new ListBoxModel.Option(value + " (not found)", value, true));
        }
        return result;
    }

    /** {@code disable} only to a loopback address. Read-only (no name is looked up); OK without Overall/Administer. */
    static FormValidation checkTlsMode(@CheckForNull String value, @CheckForNull String host) {
        if (!administrator()) {
            return FormValidation.ok();
        }
        if (TlsMode.DISABLE.name().equals(value) && !ExportTarget.isLoopback(host)) {
            return FormValidation.error("A connection without TLS is accepted only to a loopback address (localhost,"
                    + " 127.0.0.0/8, ::1).");
        }
        return FormValidation.ok();
    }

    /**
     * A Username with password credential of the system store, not of scope Global (security-42
     * S-42-05: any job could read it through {@code withCredentials}). Read-only (only its type and
     * scope are read); OK without Overall/Administer.
     */
    static FormValidation checkCredential(@CheckForNull String value, String globalWarning) {
        if (!administrator()) {
            return FormValidation.ok();
        }
        String id = Util.fixEmptyAndTrim(value);
        if (id == null) {
            return FormValidation.error("Choose a Username with password credential.");
        }
        StandardCredentials found = ExportBridge.find(id);
        if (found == null) {
            return FormValidation.warning("This credential was not found.");
        }
        if (!(found instanceof StandardUsernamePasswordCredentials)) {
            return FormValidation.warning("This credential is not a Username with password credential.");
        }
        return found.getScope() == CredentialsScope.GLOBAL ? FormValidation.warning(globalWarning) : FormValidation.ok();
    }
}
