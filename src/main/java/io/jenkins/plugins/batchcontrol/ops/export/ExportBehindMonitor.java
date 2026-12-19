package io.jenkins.plugins.batchcontrol.ops.export;

import hudson.Extension;
import hudson.model.AdministrativeMonitor;
import io.jenkins.plugins.batchcontrol.Messages;
import java.util.List;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: Manage Jenkins warns, naming the target, when three batches in a row have failed or the
 * oldest unsent event is older than the limit (one hour by default; docs/DESIGN-RECORD-EXPORT.md
 * section 7). The message ({@code message.jelly}) names each target with its status.
 */
@Extension
@Restricted(NoExternalUse.class)
public class ExportBehindMonitor extends AdministrativeMonitor {

    @Override
    public String getDisplayName() {
        return Messages.ExportBehindMonitor_DisplayName();
    }

    @Override
    public boolean isActivated() {
        return !getTargets().isEmpty();
    }

    /** The targets that are behind, each with its status (failures in a row, last failure, age of the oldest unsent event). */
    public List<ExportStatus> getTargets() {
        return RecordExporter.get().behind();
    }
}
