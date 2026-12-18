package io.jenkins.plugins.batchcontrol.ops;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.DescriptorExtensionList;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.POST;

/**
 * One chat or webhook channel that receives Batch Control request events (D-88, SPEC item 13): an
 * incoming webhook whose URL is kept in a Secret text credential, an optional folder filter, the
 * subscribed events and whether the request's reason is included. The channel types are
 * {@link SlackChannel}, {@link TeamsChannel}, {@link GoogleChatChannel} and
 * {@link GenericWebhookChannel}; the list of channels is part of the Batch Control global
 * configuration ({@code notificationChannels}, JCasC included) and only {@code Overall/Administer}
 * may change it.
 *
 * <p>A channel holds credential ids only, never a URL or a secret, so neither {@code config.xml},
 * the D-52 change record nor {@link #toString()} can carry one. The credential is resolved when a
 * message is delivered ({@link ChannelNotifier}).
 *
 * <p>Not an extension point (spec review D-88 m-6): the four types above are the only ones, and the
 * methods a type implements are package-private.
 */
@SuppressWarnings("deprecation") // the frozen D-88 contract names AbstractDescribableImpl as the base class
public abstract class NotificationChannel extends AbstractDescribableImpl<NotificationChannel> {

    private static final Logger LOGGER = Logger.getLogger(NotificationChannel.class.getName());

    /** The events a channel subscribes to when none were chosen: every event but GRANT_EXPIRING. */
    static final List<NotificationEvent> DEFAULT_EVENTS = Collections.unmodifiableList(
            new ArrayList<>(EnumSet.complementOf(EnumSet.of(NotificationEvent.GRANT_EXPIRING))));

    private final String name;
    private final String credentialsId;
    private String folder;
    /** {@code null} until set: the {@link #DEFAULT_EVENTS} apply. */
    private List<NotificationEvent> events;
    private boolean includeReason;

    /**
     * @param name          label used in logs, the test result and the failure monitor
     * @param credentialsId id of the Secret text credential holding the webhook URL
     */
    protected NotificationChannel(String name, String credentialsId) {
        this.name = Util.fixEmptyAndTrim(name);
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    /** The channel's label, used in logs, the test result and the failure monitor. */
    public String getName() {
        return name;
    }

    /** The id of the Secret text credential that holds the webhook URL. */
    public String getCredentialsId() {
        return credentialsId;
    }

    /**
     * The folder filter: the full name of a folder (or job) whose requests the channel receives;
     * {@code null} or empty for every request.
     */
    public String getFolder() {
        return folder;
    }

    @DataBoundSetter
    public void setFolder(String folder) {
        this.folder = Util.fixEmptyAndTrim(folder);
    }

    /**
     * The subscribed events, never {@code null}. When never set, every event except
     * {@link NotificationEvent#GRANT_EXPIRING}, which is a personal reminder to one window holder.
     */
    public List<NotificationEvent> getEvents() {
        return events == null ? new ArrayList<>(DEFAULT_EVENTS) : new ArrayList<>(events);
    }

    /**
     * Sets the subscribed events; {@code null} restores the default. Duplicates and {@code null}
     * entries are dropped, and the events are kept in their declaration order, so the same
     * subscription always reads (and is described, D-52) the same way whichever order it was given
     * in; an empty list subscribes to nothing.
     *
     * <p>UX-9: a list whose events are exactly the {@link #DEFAULT_EVENTS} is stored as {@code null},
     * the same as never set, so {@code config.xml} and a JCasC export hold no {@code events} for it
     * and a channel left at the default subscription, whoever saved it, also receives the events a
     * later plugin version adds to the default. {@link #getEvents()} reads the same either way.
     */
    @DataBoundSetter
    public void setEvents(List<NotificationEvent> events) {
        if (events == null) {
            this.events = null;
            return;
        }
        Set<NotificationEvent> unique = EnumSet.noneOf(NotificationEvent.class);
        for (NotificationEvent event : events) {
            if (event != null) {
                unique.add(event);
            }
        }
        this.events = unique.equals(EnumSet.copyOf(DEFAULT_EVENTS)) ? null : new ArrayList<>(unique);
    }

    /** Whether the request's reason and detail lines are put into the message (default false). */
    public boolean isIncludeReason() {
        return includeReason;
    }

    @DataBoundSetter
    public void setIncludeReason(boolean includeReason) {
        this.includeReason = includeReason;
    }

    /** Whether this channel subscribes to {@code event}. */
    @Restricted(NoExternalUse.class)
    public boolean isSubscribed(NotificationEvent event) {
        return events == null ? DEFAULT_EVENTS.contains(event) : events.contains(event);
    }

    /**
     * The folder filter (D-88): with no folder every request matches; otherwise the request's
     * subject (job full name or change request scope) must equal the folder or lie below it. The
     * folder is trimmed and one trailing {@code /} is ignored.
     */
    @Restricted(NoExternalUse.class)
    public boolean matchesFolder(@CheckForNull String subject) {
        String filter = normalizedFolder(folder);
        if (filter == null) {
            return true;
        }
        return subject != null && (subject.equals(filter) || subject.startsWith(filter + "/"));
    }

    @CheckForNull
    static String normalizedFolder(@CheckForNull String folder) {
        String filter = Util.fixEmptyAndTrim(folder);
        if (filter != null && filter.endsWith("/")) {
            filter = Util.fixEmptyAndTrim(filter.substring(0, filter.length() - 1));
        }
        return filter;
    }

    /** The {@code @Symbol} of the channel type ({@code slack}, {@code teams}, ...), for descriptions. */
    abstract String typeSymbol();

    /** The HTTP body of one message, a JSON document built by a JSON library. */
    abstract String body(ChannelMessage message);

    /**
     * Headers beyond {@code Content-Type} and the Jenkins {@code User-Agent}. The generic webhook
     * adds its event, delivery id and signature headers here; the chat platforms add none.
     *
     * @throws DeliveryFailure when a credential the headers need cannot be resolved
     */
    Map<String, String> headers(ChannelMessage message, String body) throws DeliveryFailure {
        return Collections.emptyMap();
    }

    /** The test button's text for a 2xx answer. */
    String testAccepted(int status) {
        return "HTTP " + status + ": the test message was delivered.";
    }

    /**
     * D-52: a description of this channel's settings for the configuration change record: type,
     * name, credential ids, folder, events, includeReason and the type's own settings. It holds
     * credential ids only, never a URL or a secret.
     */
    @Restricted(NoExternalUse.class)
    public String describe() {
        StringBuilder text = new StringBuilder(typeSymbol()).append("(name=").append(name)
                .append(", credentialsId=").append(credentialsId);
        describeExtra(text);
        text.append(", folder=").append(folder == null ? "" : folder)
                .append(", events=").append(getEvents())
                .append(", includeReason=").append(includeReason);
        describeTypeSettings(text);
        return text.append(')').toString();
    }

    /** Further credential ids, right after {@code credentialsId} in {@link #describe()}. */
    void describeExtra(StringBuilder text) {
    }

    /** Settings of the channel type, at the end of {@link #describe()}. */
    void describeTypeSettings(StringBuilder text) {
    }

    /** Names the channel and its settings; never a URL or a secret (it holds none). */
    @Override
    public String toString() {
        return describe();
    }

    /** Every channel type. */
    public static DescriptorExtensionList<NotificationChannel, Descriptor<NotificationChannel>> all() {
        return Jenkins.get().getDescriptorList(NotificationChannel.class);
    }

    /**
     * The common descriptor of the channel types. It binds the {@code events} of the form (the view's
     * checkboxes, see {@link #newInstance(StaplerRequest2, JSONObject)}) and gives the views the event
     * names and the credential list.
     */
    public abstract static class NotificationChannelDescriptor extends Descriptor<NotificationChannel> {

        protected NotificationChannelDescriptor() {
        }

        /**
         * Binds the form. The {@code events} value may be absent (the default subscription applies,
         * as for JCasC), a single event name, or a list of names; blank entries are ignored, so a
         * view can send one empty hidden {@code events} value to mean "the boxes were shown", which
         * makes an all-unchecked set an explicit empty subscription. Unknown names are ignored.
         */
        @Override
        public NotificationChannel newInstance(StaplerRequest2 req, @NonNull JSONObject formData) throws FormException {
            JSONObject form = JSONObject.fromObject(formData);
            boolean hasEvents = form.has("events");
            Object rawEvents = form.remove("events");
            NotificationChannel channel = super.newInstance(req, form);
            if (channel != null && hasEvents) {
                channel.setEvents(parseEvents(rawEvents));
            }
            return channel;
        }

        /** Every event, in order, for the view's checkboxes. */
        @Restricted(NoExternalUse.class)
        public List<NotificationEvent> getAllEvents() {
            return List.of(NotificationEvent.values());
        }

        /** The default subscription, for the view of a new channel. */
        @Restricted(NoExternalUse.class)
        public List<NotificationEvent> getDefaultEvents() {
            return new ArrayList<>(DEFAULT_EVENTS);
        }

        /**
         * The Secret text credentials to choose from for the webhook URL, one method for every channel
         * type (R6; Stapler serves it at {@code /descriptorByName/<type>/fillCredentialsIdItems} of
         * each). UX-6: for an {@code Overall/Administer} holder, every Secret text credential of the
         * system store, each shown as its id, or {@code <id> (<description>)} when it has a
         * description; a stored id that is not among them comes first as {@code <id> (not found)}.
         * Anyone else gets only the current value.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            boolean administer = Jenkins.get().hasPermission(Jenkins.ADMINISTER);
            return secretTextItems(administer, credentialsId);
        }

        /**
         * The webhook URL credential, one method for every channel type (R6). UX-7, in this order:
         * OK without {@code Overall/Administer} or without a value; a warning when no credential has
         * the id, when it is not Secret text, or when it has scope Global, which any job can bind
         * and read (D-88 A4); otherwise OK. Read-only (it changes nothing).
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckCredentialsId(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            return credentialValidation(value, "the webhook URL", GLOBAL_URL_WARNING);
        }
    }

    /**
     * The descriptor of a channel type configured by its webhook credential alone (Teams, Google
     * Chat), whose "Send test message" needs nothing else, so the web method is shared here (R6).
     * Slack and the generic webhook test with a setting of their own and keep their own method.
     */
    @Restricted(NoExternalUse.class)
    public abstract static class WebhookOnlyDescriptor extends NotificationChannelDescriptor {

        protected WebhookOnlyDescriptor() {
        }

        /** A channel of this type for the test button, named {@code test}. */
        abstract NotificationChannel testChannel(String credentialsId);

        /**
         * "Send test message": posts a fixed sample through the chosen credential once and says only
         * {@code HTTP <status>} or a fixed failure kind.
         */
        @Restricted(NoExternalUse.class)
        @RequirePOST
        public FormValidation doTestChannel(@QueryParameter String credentialsId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            return ChannelNotifier.sendTest(testChannel(credentialsId));
        }
    }

    /** The warning of {@code doCheckCredentialsId} for a Global credential (D-88 A4). */
    static final String GLOBAL_URL_WARNING = "This credential has scope Global, so any job can read the webhook URL"
            + " and post to the channel. Use a credential with scope System.";

    /**
     * The check of a channel credential field (UX-7), after the caller's {@code Overall/Administer}
     * test: OK for no value; {@code warning} when no credential of the system store has the id,
     * when it is not a Secret text credential, or when it has scope Global ({@code globalWarning});
     * otherwise OK. Only the type and scope are read, never the value.
     *
     * @param held what the credential holds, for the messages ({@code the webhook URL})
     */
    static FormValidation credentialValidation(@CheckForNull String credentialsId, String held, String globalWarning) {
        String id = Util.fixEmptyAndTrim(credentialsId);
        if (id == null) {
            return FormValidation.ok();
        }
        StandardCredentials credentials = ChannelCredentials.find(id);
        if (credentials == null) {
            return FormValidation.warning("This credential was not found. Choose another one, or add a Secret text"
                    + " credential holding " + held + ".");
        }
        if (!(credentials instanceof StringCredentials)) {
            return FormValidation.warning("This credential is not a Secret text credential. Keep " + held
                    + " in a Secret text credential.");
        }
        return credentials.getScope() == CredentialsScope.GLOBAL
                ? FormValidation.warning(globalWarning)
                : FormValidation.ok();
    }

    /** The event names of a form value: absent, one name or a list; blanks and unknown names dropped. */
    static List<NotificationEvent> parseEvents(@CheckForNull Object raw) {
        List<NotificationEvent> parsed = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        if (raw instanceof JSONArray) {
            values.addAll((JSONArray) raw);
        } else if (raw != null) {
            values.add(raw);
        }
        for (Object value : values) {
            String text = value == null ? null : Util.fixEmptyAndTrim(String.valueOf(value));
            if (text == null) {
                continue;
            }
            try {
                parsed.add(NotificationEvent.valueOf(text.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                LOGGER.log(Level.FINE, "Ignoring the unknown event name ''{0}'' of a channel form", text);
            }
        }
        return parsed;
    }

    /**
     * The credential list of a channel form (D-88, UX-6). An {@code Overall/Administer} holder gets
     * an empty choice and the Secret text credentials of the system store by id, each labelled
     * {@code <id>} or {@code <id> (<description>)}; a {@code current} id that is not among them is
     * the first option, {@code <id> (not found)}, selected. Anyone else gets only the current value,
     * so a read-only view can name it without listing anything. Called by the descriptors'
     * {@code doFill*Items} after their own permission test.
     */
    static ListBoxModel secretTextItems(boolean administer, @CheckForNull String current) {
        StandardListBoxModel result = new StandardListBoxModel();
        String value = Util.fixEmptyAndTrim(current);
        if (!administer) {
            if (value != null) {
                result.includeCurrentValue(value);
            }
            return result;
        }
        result.includeEmptyValue();
        boolean listed = false;
        for (StringCredentials credentials : ChannelCredentials.secretTexts()) {
            String id = credentials.getId();
            String description = Util.fixEmptyAndTrim(credentials.getDescription());
            result.add(new ListBoxModel.Option(description == null ? id : id + " (" + description + ")", id,
                    id.equals(value)));
            listed |= id.equals(value);
        }
        if (value != null && !listed) {
            result.add(0, new ListBoxModel.Option(value + " (not found)", value, true));
        }
        return result;
    }
}
