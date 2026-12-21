package io.jenkins.plugins.batchcontrol.ops.export;

import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: where a new record export target starts (docs/DESIGN-RECORD-EXPORT.md section 9). Applied
 * once, by the save that adds the target; it cannot be changed afterwards.
 */
@Restricted(NoExternalUse.class)
public enum StartPoint {
    /** Everything still retained (the default). */
    ALL_RETAINED,
    /** From the beginning of a month ({@code startMonth}), or of the oldest retained month if that is later. */
    FROM_MONTH,
    /** From the current end of every file. */
    NOW
}
