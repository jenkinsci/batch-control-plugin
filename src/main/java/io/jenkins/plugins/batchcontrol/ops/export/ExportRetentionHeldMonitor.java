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
 * held, or while retention keeps a closed entity for a target although no month is held
 * (SG-D89-11); the message ({@code message.jelly}) names the months, the entities and the targets.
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
        return !getHeld().isEmpty() || !getHeldEntities().isEmpty();
    }

    /**
     * The months older than the retention period that targets hold, oldest first, with the targets'
     * names ({@link RecordExporter#heldMonths()}, which names no other month).
     */
    public Map<YearMonth, List<String>> getHeld() {
        return RecordExporter.get().heldMonths();
    }

    /**
     * Target name to the number of closed entities, incidents included, that retention keeps for it
     * ({@link RecordExporter#heldEntities()}); names a target also while it holds no month.
     */
    public Map<String, Integer> getHeldEntities() {
        return RecordExporter.get().heldEntities();
    }
}
