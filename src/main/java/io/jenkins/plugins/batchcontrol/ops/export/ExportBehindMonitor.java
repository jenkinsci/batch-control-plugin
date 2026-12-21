package io.jenkins.plugins.batchcontrol.ops.export;

import hudson.Extension;
import hudson.model.AdministrativeMonitor;
import io.jenkins.plugins.batchcontrol.Messages;
import java.util.List;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: Manage Jenkins warns, naming the target (docs/DESIGN-RECORD-EXPORT.md section 7
 * "Warning" as amended), when:
 * <ul>
 * <li>three batches in a row have failed;</li>
 * <li>the batch now being retried has been failing for longer than the limit (one hour by
 * default), counted from its first failed attempt ({@link ExportStatus#getFailingFor()}). That
 * length is kept in memory, so a restart of Jenkins counts again; it is not the age of a record,
 * so a backfill that does not fail is never behind (SG-D89-10);</li>
 * <li>a newer table version stopped the target, at once ({@link ExportStatus#isStopped()},
 * SG-D89-06).</li>
 * </ul>
 * A paused target and a target not saved yet are never behind. The message ({@code message.jelly})
 * names each target with its status.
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

    /**
     * The targets that are behind, each with its status: failures in a row, the last failure, how
     * long the batch now being retried has been failing, and whether it is stopped.
     */
    public List<ExportStatus> getTargets() {
        return RecordExporter.get().behind();
    }
}
