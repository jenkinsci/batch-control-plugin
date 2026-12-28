package io.jenkins.plugins.batchcontrol.ops.export;

import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: what a record export target selects (docs/DESIGN-RECORD-EXPORT.md section 6,
 * {@code category}): run records, change records, request changes (run, grant and activation
 * requests) and the other entities (grants, activation states, incidents).
 */
@Restricted(NoExternalUse.class)
public enum ExportCategory {
    RUN,
    CHANGE,
    REQUEST,
    ENTITY
}
