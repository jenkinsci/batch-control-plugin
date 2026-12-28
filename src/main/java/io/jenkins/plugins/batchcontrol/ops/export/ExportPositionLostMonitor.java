package io.jenkins.plugins.batchcontrol.ops.export;

import hudson.Extension;
import hudson.model.AdministrativeMonitor;
import io.jenkins.plugins.batchcontrol.Messages;
import java.util.ArrayList;
import java.util.List;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: Manage Jenkins warns, naming the target and the month it sends from again, while a target
 * that lost its position (its cursor was missing, unreadable or no longer matched its files)
 * catches up (docs/DESIGN-RECORD-EXPORT.md section 9).
 */
@Extension
@Restricted(NoExternalUse.class)
public class ExportPositionLostMonitor extends AdministrativeMonitor {

    @Override
    public String getDisplayName() {
        return Messages.ExportPositionLostMonitor_DisplayName();
    }

    @Override
    public boolean isActivated() {
        return !getTargets().isEmpty();
    }

    /** The targets that lost their position; {@link ExportStatus#getPositionLostFrom()} is the month. */
    public List<ExportStatus> getTargets() {
        List<ExportStatus> out = new ArrayList<>();
        for (ExportStatus s : RecordExporter.get().statuses()) {
            if (s.getPositionLostFrom() != null) {
                out.add(s);
            }
        }
        return out;
    }
}
