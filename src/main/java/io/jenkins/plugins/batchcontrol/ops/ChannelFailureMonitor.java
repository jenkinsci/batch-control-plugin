package io.jenkins.plugins.batchcontrol.ops;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.AdministrativeMonitor;
import io.jenkins.plugins.batchcontrol.config.BatchControlGlobalConfiguration;
import io.jenkins.plugins.batchcontrol.store.BatchClock;
import io.jenkins.plugins.batchcontrol.ui.Dates;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * "Batch Control could not deliver to channel <i>name</i> since <i>time</i> (HTTP 404)" (D-88
 * section 8): shown while any configured channel's last {@value #THRESHOLD} deliveries failed, and
 * cleared by that channel's next successful delivery. A delivery is one event to one channel with
 * all its retries; a missing credential, a credential of the wrong type and a refused URL count as
 * failed deliveries too. The message names the channel and the last HTTP status or failure kind,
 * never the URL. The state is in memory only, so a restart clears it.
 */
@Extension
@Restricted(NoExternalUse.class)
public class ChannelFailureMonitor extends AdministrativeMonitor {

    /** The monitor id, also its URL segment under {@code /administrativeMonitor/}. */
    public static final String ID = "batch-control-channel-failures";

    /** Consecutive failed deliveries after which a channel is shown (and gets one attempt each). */
    static final int THRESHOLD = 3;

    /** The failure streak of each channel, by name; absent after a success. */
    private final Map<String, Streak> streaks = new ConcurrentHashMap<>();

    public ChannelFailureMonitor() {
        super(ID);
    }

    /** The registered instance, or {@code null} while Jenkins is not running. */
    @CheckForNull
    static ChannelFailureMonitor get() {
        if (Jenkins.getInstanceOrNull() == null) {
            return null;
        }
        return ExtensionList.lookup(AdministrativeMonitor.class).get(ChannelFailureMonitor.class);
    }

    @Override
    public String getDisplayName() {
        return "Batch Control chat and webhook delivery";
    }

    /** Shown while a configured channel's last {@value #THRESHOLD} deliveries failed. */
    @Override
    public boolean isActivated() {
        return !getFailingChannels().isEmpty();
    }

    /** A successful delivery: the channel's streak ends and it leaves the monitor. */
    void recordSuccess(String channelName) {
        streaks.remove(channelName);
    }

    /** D-88 A5, R2: the channel was removed, renamed or given other settings, so its streak is forgotten. */
    void forget(String channelName) {
        streaks.remove(channelName);
    }

    /**
     * A failed delivery.
     *
     * @param what the last HTTP status ({@code HTTP 404}) or failure kind; never a URL
     */
    void recordFailure(String channelName, String what) {
        Instant now = BatchClock.now();
        streaks.merge(channelName, new Streak(1, now, what),
                (old, ignored) -> new Streak(old.count() + 1, old.since(), what));
    }

    /** Whether the channel's last {@value #THRESHOLD} deliveries failed (it then gets one attempt each). */
    boolean isFailing(String channelName) {
        Streak streak = streaks.get(channelName);
        return streak != null && streak.count() >= THRESHOLD;
    }

    /**
     * The configured channels whose last {@value #THRESHOLD} deliveries failed, by name. A channel
     * removed from the configuration is not shown.
     */
    public List<FailingChannel> getFailingChannels() {
        Set<String> configured = new LinkedHashSet<>();
        for (NotificationChannel channel : BatchControlGlobalConfiguration.get().getNotificationChannels()) {
            if (channel.getName() != null) {
                configured.add(channel.getName());
            }
        }
        List<FailingChannel> failing = new ArrayList<>();
        for (Map.Entry<String, Streak> entry : streaks.entrySet()) {
            Streak streak = entry.getValue();
            if (streak.count() >= THRESHOLD && configured.contains(entry.getKey())) {
                failing.add(new FailingChannel(entry.getKey(), streak));
            }
        }
        failing.sort(Comparator.comparing(FailingChannel::getName));
        return failing;
    }

    private record Streak(int count, Instant since, String last) {
    }

    /** One channel on the monitor, for its view. */
    public static final class FailingChannel {

        private final String name;
        private final Streak streak;

        FailingChannel(String name, Streak streak) {
            this.name = name;
            this.streak = streak;
        }

        /** The channel's name (configured by an administrator; plain text, escape when rendering). */
        public String getName() {
            return name;
        }

        /** When the current streak of failed deliveries began. */
        public Date getSince() {
            return Date.from(streak.since());
        }

        /**
         * {@link #getSince()} as {@code yyyy-MM-dd HH:mm:ss z} in the plugin clock's zone, read on
         * each call (UX-2): the rendering of every other time on the plugin's pages
         * ({@link Dates#format}).
         */
        public String getSinceText() {
            return Dates.format(streak.since());
        }

        /** The last HTTP status ({@code HTTP 404}) or failure kind ({@code connection failed}). */
        public String getLastFailure() {
            return streak.last();
        }

        /** How many deliveries in a row failed. */
        public int getFailedDeliveries() {
            return streak.count();
        }

        /** The plain-text sentence of the monitor for this channel. */
        public String getMessage() {
            return "Batch Control could not deliver to channel '" + name + "' since " + getSinceText() + " ("
                    + streak.last() + ").";
        }
    }
}
