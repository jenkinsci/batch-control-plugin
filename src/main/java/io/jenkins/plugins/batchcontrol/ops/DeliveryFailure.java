package io.jenkins.plugins.batchcontrol.ops;

import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * A channel delivery that failed before or instead of an HTTP answer (D-88). Its message is one of
 * the fixed failure kinds below, optionally followed by a credential id; it never holds a URL, a
 * secret, an exception message or a response body, so it may be logged and shown to an
 * administrator as it is.
 */
@Restricted(NoExternalUse.class)
final class DeliveryFailure extends Exception {

    private static final long serialVersionUID = 1L;

    static final String CONNECTION_FAILED = "connection failed";
    static final String TIMED_OUT = "timed out";
    static final String CREDENTIAL_NOT_FOUND = "credential not found";
    static final String NOT_SECRET_TEXT = "not a Secret text credential";
    /** D-88 A9: a Secret text whose value is empty (webhook URL or signing secret). */
    static final String EMPTY_CREDENTIAL = "empty credential";
    static final String UNSUPPORTED_URL = "unsupported URL";

    /** One of the fixed kinds above. */
    private final String kind;

    /** The credential id concerned, or {@code null}; an id, never the value. */
    private final String credentialsId;

    DeliveryFailure(String kind) {
        this(kind, null);
    }

    DeliveryFailure(String kind, String credentialsId) {
        super(credentialsId == null ? kind : kind + " (credential id '" + credentialsId + "')", null, false, false);
        this.kind = kind;
        this.credentialsId = credentialsId;
    }

    /** The fixed failure kind, for the failure monitor and the test button. */
    String getKind() {
        return kind;
    }

    String getCredentialsId() {
        return credentialsId;
    }
}
