package io.jenkins.plugins.batchcontrol.ui;

import java.time.Instant;

/**
 * Test-only access to the one date helper the plugin's screens render through
 * ({@code Dates.format(Instant)}, T-UI-21, T-04-11) for rows outside this package: UX-2 asks the
 * failure warning for "the same rendering as {@code io.jenkins.plugins.batchcontrol.ui.Dates#format}"
 * (T-13-105, note 391). Written from the frozen UX follow-up contract; no src/main knowledge
 * beyond the method the existing {@code ui} tests already call.
 */
public final class DatesProbe {

    private DatesProbe() {
        // utility class
    }

    /** What every other plugin page shows for {@code instant}, in the plugin clock's zone. */
    public static String format(Instant instant) {
        return Dates.format(instant);
    }
}
