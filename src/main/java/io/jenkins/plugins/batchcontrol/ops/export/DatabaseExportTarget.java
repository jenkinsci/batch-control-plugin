package io.jenkins.plugins.batchcontrol.ops.export;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.security.ACL;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.batchcontrol.ops.ExportBridge;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.POST;

/**
 * D-89: a PostgreSQL record export target (docs/DESIGN-RECORD-EXPORT.md section 8). The plugin
 * builds the JDBC URL from host, port and database itself; there is no free-form URL and no extra
 * driver property. The schema is a lower-case identifier. A connection without TLS is accepted only
 * to a loopback address. The credential is a Username with password credential.
 *
 * <p>The driver comes from the optional PostgreSQL API plugin. This class, its descriptor and JCasC
 * never reference driver types, so a stored database target loads (and shows "not delivered")
 * without that plugin; the "Add target" menu offers the kind only while it is installed.
 */
@Restricted(NoExternalUse.class)
public class DatabaseExportTarget extends ExportTarget {

    /** The schema identifier (contract section 2). */
    static final Pattern SCHEMA = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]{0,252})|\\[?[0-9A-Fa-f:.]+]?");

    public static final int DEFAULT_PORT = 5432;
    public static final String DEFAULT_SCHEMA = "batch_control";

    private final String host;
    private int port = DEFAULT_PORT;
    private final String database;
    private String schema = DEFAULT_SCHEMA;
    private TlsMode tlsMode = TlsMode.VERIFY_FULL;
    private final String credentialsId;

    @DataBoundConstructor
    public DatabaseExportTarget(String name, String host, String database, String credentialsId) {
        super(name);
        this.host = Util.fixEmptyAndTrim(host);
        this.database = Util.fixEmptyAndTrim(database);
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    @DataBoundSetter
    public void setPort(int port) {
        this.port = port;
    }

    public String getDatabase() {
        return database;
    }

    public String getSchema() {
        return schema == null ? DEFAULT_SCHEMA : schema;
    }

    @DataBoundSetter
    public void setSchema(@CheckForNull String schema) {
        String s = Util.fixEmptyAndTrim(schema);
        this.schema = s == null ? DEFAULT_SCHEMA : s;
    }

    public TlsMode getTlsMode() {
        return tlsMode == null ? TlsMode.VERIFY_FULL : tlsMode;
    }

    @DataBoundSetter
    public void setTlsMode(@CheckForNull TlsMode tlsMode) {
        this.tlsMode = tlsMode == null ? TlsMode.VERIFY_FULL : tlsMode;
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    @Override
    public String typeSymbol() {
        return "database";
    }

    /** Whether the PostgreSQL API plugin, which carries the driver, is installed. */
    public static boolean isDriverAvailable() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        return jenkins != null && jenkins.getPlugin("postgresql-api") != null;
    }

    @Override
    @CheckForNull
    protected String typeProblem() {
        String which = "Record export target '" + getName() + "'";
        if (host == null) {
            return which + " needs a host.";
        }
        if (!HOST.matcher(host).matches()) {
            return which + ": the host must be a host name or an IP address.";
        }
        if (port < 1 || port > 65535) {
            return which + ": the port must be between 1 and 65535.";
        }
        if (database == null) {
            return which + " needs a database.";
        }
        if (!SCHEMA.matcher(getSchema()).matches()) {
            return which + ": the schema must be a lower-case identifier: a letter or _ followed by up to 62 lower-case"
                    + " letters, digits or _.";
        }
        if (getTlsMode() == TlsMode.DISABLE && !isLoopback(host)) {
            return which + ": a connection without TLS is accepted only to a loopback address (localhost, 127.0.0.0/8,"
                    + " ::1). Choose verify-full, verify-ca or require.";
        }
        if (credentialsId == null) {
            return which + " needs a Username with password credential.";
        }
        return null;
    }

    @Override
    protected String typeProblemField() {
        if (host == null || !HOST.matcher(host).matches()) {
            return "host";
        }
        if (port < 1 || port > 65535) {
            return "port";
        }
        if (database == null) {
            return "database";
        }
        if (!SCHEMA.matcher(getSchema()).matches()) {
            return "schema";
        }
        if (getTlsMode() == TlsMode.DISABLE && !isLoopback(host)) {
            return "tlsMode";
        }
        return "credentialsId";
    }

    @Override
    protected void describeTypeSettings(StringBuilder text) {
        text.append(", host=").append(host).append(", port=").append(port).append(", database=").append(database)
                .append(", schema=").append(getSchema()).append(", tlsMode=").append(getTlsMode())
                .append(", credentialsId=").append(credentialsId);
    }

    @Override
    protected void typeSettings(Map<String, Object> settings) {
        settings.put("host", host);
        settings.put("port", port);
        settings.put("database", database);
        settings.put("schema", getSchema());
        settings.put("tlsMode", getTlsMode());
        settings.put("credentialsId", credentialsId);
    }

    @Override
    protected Object readResolve() {
        super.readResolve();
        if (schema == null) {
            schema = DEFAULT_SCHEMA;
        }
        if (tlsMode == null) {
            tlsMode = TlsMode.VERIFY_FULL;
        }
        return this;
    }

    @Extension
    @Symbol("database")
    public static class DescriptorImpl extends ExportTargetDescriptor {

        /** The warning of {@link #doCheckCredentialsId} for a Global credential (security-42 S-42-05, as D-88 A4). */
        static final String GLOBAL_WARNING = "This credential has scope Global, so any job can read the database password"
                + " and write to the copy as this role. Use a credential with scope System.";

        @NonNull
        @Override
        public String getDisplayName() {
            return "Database (PostgreSQL)";
        }

        @Override
        public boolean isAvailable() {
            return isDriverAvailable();
        }

        /*
         * The form methods below follow D-88's channel descriptors: POST only, and nothing useful
         * for anyone without Overall/Administer (an empty list, an OK check, only the current
         * credential id). Only an administrator sees a target's editable block (config.jelly).
         */

        /** The TLS modes, for an {@code Overall/Administer} holder; anyone else gets an empty list. */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillTlsModeItems() {
            ListBoxModel m = new ListBoxModel();
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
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
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            StandardListBoxModel result = new StandardListBoxModel();
            String value = Util.fixEmptyAndTrim(credentialsId);
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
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

        /** The host: required, a host name or an IP address. Read-only; OK without {@code Overall/Administer}. */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckHost(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            String h = Util.fixEmptyAndTrim(value);
            if (h == null) {
                return FormValidation.error("Enter the database host.");
            }
            return HOST.matcher(h).matches() ? FormValidation.ok() : FormValidation.error("Enter a host name or an IP address.");
        }

        /** The schema: a lower-case identifier. Read-only; OK without {@code Overall/Administer}. */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckSchema(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            String s = Util.fixEmptyAndTrim(value);
            if (s == null || SCHEMA.matcher(s).matches()) {
                return FormValidation.ok();
            }
            return FormValidation.error("A lower-case identifier: a letter or _ followed by up to 62 lower-case letters,"
                    + " digits or _.");
        }

        /**
         * The TLS mode: {@code disable} only to a loopback address. Read-only (no name is looked up);
         * OK without {@code Overall/Administer}.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckTlsMode(@QueryParameter String value, @QueryParameter String host) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            if (TlsMode.DISABLE.name().equals(value) && !isLoopback(host)) {
                return FormValidation.error("A connection without TLS is accepted only to a loopback address (localhost,"
                        + " 127.0.0.0/8, ::1).");
            }
            return FormValidation.ok();
        }

        /**
         * The credential: a Username with password credential of the system store, not of scope
         * Global (security-42 S-42-05: any job could read it through {@code withCredentials}).
         * Read-only (only its type and scope are read); OK without {@code Overall/Administer}.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckCredentialsId(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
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
            return found.getScope() == CredentialsScope.GLOBAL ? FormValidation.warning(GLOBAL_WARNING) : FormValidation.ok();
        }

        /**
         * Test connection (contract section 3; design sections 8 and 11 "Privileges"): connects with
         * the values of the block, saved or not, and reports the TLS mode, the table version (or
         * "none yet" and whether the role may create the tables), each right the role lacks of those
         * the writer uses (USAGE on the schema, SELECT on every {@code bc_*} table, INSERT on every
         * {@code bc_*} table except {@code bc_schema_version}, UPDATE on the current tables), and the
         * rights it should not have (DELETE or TRUNCATE on any table, UPDATE on {@code bc_event} or a
         * history table). Writes nothing; never shows the password ({@link PostgresDialect#test}).
         */
        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doTestConnection(@QueryParameter String host, @QueryParameter String port,
                                               @QueryParameter String database, @QueryParameter String schema,
                                               @QueryParameter String tlsMode, @QueryParameter String credentialsId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            DatabaseExportTarget probe = new DatabaseExportTarget("test", host, database, credentialsId);
            try {
                String p = Util.fixEmptyAndTrim(port);
                probe.setPort(p == null ? DEFAULT_PORT : Integer.parseInt(p));
                probe.setTlsMode(Util.fixEmptyAndTrim(tlsMode) == null ? TlsMode.VERIFY_FULL : TlsMode.valueOf(tlsMode.trim()));
            } catch (IllegalArgumentException e) {
                return FormValidation.error("The port or the TLS mode is not valid.");
            }
            probe.setSchema(schema);
            String problem = probe.typeProblem();
            if (problem != null) {
                return FormValidation.error(problem);
            }
            if (!isDriverAvailable()) {
                return FormValidation.error("Not delivered: " + PostgresDialect.NO_DRIVER + ".");
            }
            return PostgresDialect.test(probe.getHost(), probe.getPort(), probe.getDatabase(), probe.getSchema(),
                    probe.getTlsMode(), probe.getCredentialsId());
        }
    }
}
