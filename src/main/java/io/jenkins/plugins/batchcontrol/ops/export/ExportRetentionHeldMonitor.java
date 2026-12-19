package io.jenkins.plugins.batchcontrol.ops.export;

import hudson.Extension;
import hudson.model.AdministrativeMonitor;
import io.jenkins.plugins.batchcontrol.Messages;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * D-89: Manage Jenkins says which target keeps which month from retention
 * (docs/DESIGN-RECORD-EXPORT.md section 10). Active while a month that retention would delete is
 * held; the message ({@code message.jelly}) names the months and the targets.
 */
@Extension
@Restricted(NoExternalUse.class)
public class ExportRetentionHeldMonitor extends AdministrativeMonitor {

    @Override
    public String getDisplayName() {
        return Messages.ExportRetentionHeldMonitor_DisplayName();
    }

    @Override
    public boolean isActivated() {
        return !getHeld().isEmpty();
    }

    /** The months older than the retention period that targets hold, oldest first, with the targets' names. */
    public Map<YearMonth, List<String>> getHeld() {
        Map<YearMonth, List<String>> held = RecordExporter.get().heldMonths();
        YearMonth oldestKept = RecordExporter.currentMonth().minusMonths(RecordExporter.retentionMonths());
        held.keySet().removeIf(m -> !m.isBefore(oldestKept));
        return held;
    }
}
