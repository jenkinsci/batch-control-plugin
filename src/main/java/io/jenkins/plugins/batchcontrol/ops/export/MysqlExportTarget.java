package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.Map;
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
 * D-89b: a MySQL / MariaDB record export target (docs/DESIGN-RECORD-EXPORT.md section 11a). The
 * plugin builds the JDBC URL from host, port and database itself; there is no free-form URL and no
 * extra driver property. MySQL has no schemas, so the database holds the tables, and it is a
 * validated identifier. A connection without TLS is accepted only to a loopback address. The
 * credential is a Username with password credential.
 *
 * <p>The driver comes from the optional MariaDB API plugin and is reached only through
 * {@link MariadbConnector}, by name. This class, its descriptor and JCasC never reference a driver
 * type, so a stored target of this kind loads (and shows "not delivered") without that plugin; the
 * "Add target" menu offers the kind only while it is installed.
 */
@Restricted(NoExternalUse.class)
public class MysqlExportTarget extends ExportTarget {

    public static final int DEFAULT_PORT = 3306;

    private final String host;
    private int port = DEFAULT_PORT;
    private final String database;
    private TlsMode tlsMode = TlsMode.VERIFY_FULL;
    private final String credentialsId;

    @DataBoundConstructor
    public MysqlExportTarget(String name, String host, String database, String credentialsId) {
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
        return "mysql";
    }

    /** Whether the MariaDB API plugin, which carries the driver, is installed. */
    public static boolean isDriverAvailable() {
        return MariadbConnector.pluginInstalled();
    }

    @Override
    @CheckForNull
    protected String typeProblem() {
        String which = "Record export target '" + getName() + "'";
        if (host == null) {
            return which + " needs a host.";
        }
        if (!MariadbConnector.validHost(host)) {
            return which + ": the host must be a host name or an IP address.";
        }
        if (port < 1 || port > 65535) {
            return which + ": the port must be between 1 and 65535.";
        }
        if (database == null) {
            return which + " needs a database.";
        }
        if (!MariadbConnector.validDatabase(database)) {
            return which + ": the database must be an identifier: a letter or _ followed by up to 63 letters, digits or _.";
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
        if (host == null || !MariadbConnector.validHost(host)) {
            return "host";
        }
        if (port < 1 || port > 65535) {
            return "port";
        }
        if (database == null || !MariadbConnector.validDatabase(database)) {
            return "database";
        }
        if (getTlsMode() == TlsMode.DISABLE && !isLoopback(host)) {
            return "tlsMode";
        }
        return "credentialsId";
    }

    @Override
    protected void describeTypeSettings(StringBuilder text) {
        text.append(", host=").append(host).append(", port=").append(port).append(", database=").append(database)
                .append(", tlsMode=").append(getTlsMode()).append(", credentialsId=").append(credentialsId);
    }

    @Override
    protected void typeSettings(Map<String, Object> settings) {
        settings.put("host", host);
        settings.put("port", port);
        settings.put("database", database);
        settings.put("tlsMode", getTlsMode());
        settings.put("credentialsId", credentialsId);
    }

    @Override
    protected Object readResolve() {
        super.readResolve();
        if (tlsMode == null) {
            tlsMode = TlsMode.VERIFY_FULL;
        }
        return this;
    }

    /** Second in the "Add target" menu (design section 8; see {@link ExportTarget#availableDescriptors()}). */
    @Extension(ordinal = 200)
    @Symbol("mysql")
    public static class DescriptorImpl extends ExportTargetDescriptor {

        /**
         * The warning of {@link #doCheckTlsMode} for {@code verify-ca} or {@code require} to a host
         * that is not a loopback address (design section 11a "Passwords").
         */
        static final String CACHING_SHA2_WARNING = "An account that uses caching_sha2_password, MySQL's default, cannot"
                + " log in with verify-ca or require to a host that is not a loopback address: that method can send the"
                + " password itself, and these modes do not check that the certificate belongs to this host. Choose"
                + " verify-full, or give the account mysql_native_password, client_ed25519 or parsec.";

        @NonNull
        @Override
        public String getDisplayName() {
            return "Database (MySQL / MariaDB)";
        }

        /** Whether the MariaDB API plugin is installed; the driver's version is checked when a target connects. */
        @Override
        public boolean isAvailable() {
            return isDriverAvailable();
        }

        /*
         * The form methods below follow D-88's channel descriptors and the PostgreSQL kind: POST
         * only, and nothing useful for anyone without Overall/Administer (an empty list, an OK check,
         * only the current credential id). Only an administrator sees a target's editable block.
         */

        /** The TLS modes, for an {@code Overall/Administer} holder; anyone else gets an empty list. */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillTlsModeItems() {
            return DatabaseForms.tlsModes();
        }

        /**
         * The Username with password credentials of the system store, for an Overall/Administer
         * holder; anyone else gets only the current value.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            return DatabaseForms.credentials(credentialsId);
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
            return MariadbConnector.validHost(h) ? FormValidation.ok() : FormValidation.error("Enter a host name or an IP address.");
        }

        /** The database: required, an identifier. Read-only; OK without {@code Overall/Administer}. */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckDatabase(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            String d = Util.fixEmptyAndTrim(value);
            if (d == null) {
                return FormValidation.error("Enter the database that holds the tables.");
            }
            return MariadbConnector.validDatabase(d) ? FormValidation.ok()
                    : FormValidation.error("An identifier: a letter or _ followed by up to 63 letters, digits or _.");
        }

        /**
         * The TLS mode: {@code disable} only to a loopback address, as for PostgreSQL (an error).
         * {@code verify-ca} or {@code require} to any other host is a warning: an account that uses
         * {@code caching_sha2_password}, MySQL's default, cannot log in then, since this plugin
         * allows that method only with {@code verify-full} or to a loopback address (design section
         * 11a "Passwords"; {@code MariadbConnector.allowsCachingSha2}). Read-only (no name is looked
         * up); OK without {@code Overall/Administer}.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckTlsMode(@QueryParameter String value, @QueryParameter String host) {
            FormValidation shared = DatabaseForms.checkTlsMode(value, host);
            if (shared.kind != FormValidation.Kind.OK || !Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return shared;
            }
            TlsMode mode = tlsModeOf(value);
            if ((mode == TlsMode.VERIFY_CA || mode == TlsMode.REQUIRE) && !MariadbConnector.allowsCachingSha2(mode, host)) {
                return FormValidation.warning(CACHING_SHA2_WARNING);
            }
            return shared;
        }

        /** The TLS mode named by a form value, or {@code null} for a blank or unknown one. */
        @CheckForNull
        private static TlsMode tlsModeOf(@CheckForNull String value) {
            String v = Util.fixEmptyAndTrim(value);
            for (TlsMode m : TlsMode.values()) {
                if (m.name().equals(v)) {
                    return m;
                }
            }
            return null;
        }

        /**
         * The credential: a Username with password credential of the system store, not of scope
         * Global (security-42 S-42-05). Read-only (only its type and scope are read); OK without
         * {@code Overall/Administer}.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckCredentialsId(@QueryParameter String value) {
            return DatabaseForms.checkCredential(value, DatabaseForms.GLOBAL_WARNING);
        }

        /**
         * Test connection (design sections 8 and 11a): connects with the values of the block, saved
         * or not, and reports the TLS mode, the table version (or "none yet" and whether the account
         * may create the tables), each right the account lacks of those the writer uses, and the
         * rights it should not have. Writes nothing; never shows the password
         * ({@link MysqlDialect#test}).
         */
        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doTestConnection(@QueryParameter String host, @QueryParameter String port,
                                               @QueryParameter String database, @QueryParameter String tlsMode,
                                               @QueryParameter String credentialsId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            MysqlExportTarget probe = new MysqlExportTarget("test", host, database, credentialsId);
            try {
                String p = Util.fixEmptyAndTrim(port);
                probe.setPort(p == null ? DEFAULT_PORT : Integer.parseInt(p));
                probe.setTlsMode(Util.fixEmptyAndTrim(tlsMode) == null ? TlsMode.VERIFY_FULL : TlsMode.valueOf(tlsMode.trim()));
            } catch (IllegalArgumentException e) {
                return FormValidation.error("The port or the TLS mode is not valid.");
            }
            String problem = probe.typeProblem();
            if (problem != null) {
                return FormValidation.error(problem);
            }
            if (!isDriverAvailable()) {
                return FormValidation.error("Not delivered: " + MariadbConnector.NO_DRIVER + ".");
            }
            return MysqlDialect.test(probe.getHost(), probe.getPort(), probe.getDatabase(), probe.getTlsMode(),
                    probe.getCredentialsId());
        }
    }
}
