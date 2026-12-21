package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.DescriptorExtensionList;
import hudson.ExtensionPoint;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;

/**
 * D-89: a record export target (docs/DESIGN-RECORD-EXPORT.md section 8): a PostgreSQL database
 * ({@link DatabaseExportTarget}) or a webhook ({@link WebhookExportTarget}). It holds names and
 * credential ids only, never a password, URL or secret. Only {@code Overall/Administer} adds,
 * changes or removes one.
 *
 * <p>The start point is applied once, by the save that adds the target (section 9); a later save of
 * the same name keeps the start point it was created with.
 */
@Restricted(NoExternalUse.class)
public abstract class ExportTarget extends AbstractDescribableImpl<ExportTarget> implements ExtensionPoint {

    private static final Logger LOGGER = Logger.getLogger(ExportTarget.class.getName());

    /** The longest name (contract section 2). */
    public static final int MAX_NAME_LENGTH = 64;

    private static final Pattern MONTH = Pattern.compile("[0-9]{4}-[0-9]{2}");

    /**
     * The name rule (design section 8, contract section 2, security-42 S-42-03): 1 to 64 ASCII
     * letters, digits, {@code .}, {@code -} or {@code _}, not starting with {@code .}. With
     * {@link #DEVICE_NAME} and case-insensitive uniqueness, a name is a safe file name on every
     * platform, so it can name the cursor file.
     */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0," + (MAX_NAME_LENGTH - 1) + "}");

    /** A Windows device name, in any case, before the first {@code .} of a name (CON, PRN, AUX, NUL, COM1-9, LPT1-9). */
    private static final Pattern DEVICE_NAME = Pattern.compile("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])");

    private final String name;
    private List<ExportCategory> categories = new ArrayList<>(EnumSet.allOf(ExportCategory.class));
    private boolean includeDiffs;
    private StartPoint startPoint = StartPoint.ALL_RETAINED;
    @CheckForNull
    private String startMonth;
    private boolean enabled = true;

    protected ExportTarget(String name) {
        this.name = name;
    }

    /** The name, which also names the cursor file. */
    public String getName() {
        return name;
    }

    /** The selected categories, in their natural order; never {@code null}. */
    public List<ExportCategory> getCategories() {
        return categories == null ? new ArrayList<>(EnumSet.allOf(ExportCategory.class)) : new ArrayList<>(categories);
    }

    @DataBoundSetter
    public void setCategories(@CheckForNull List<ExportCategory> categories) {
        EnumSet<ExportCategory> set = EnumSet.noneOf(ExportCategory.class);
        if (categories != null) {
            for (ExportCategory c : categories) {
                if (c != null) {
                    set.add(c);
                }
            }
        }
        this.categories = new ArrayList<>(set);
    }

    /** Whether {@code category} is selected. */
    public boolean selects(ExportCategory category) {
        return getCategories().contains(category);
    }

    /** Diffs and incident console tails (off by default). */
    public boolean isIncludeDiffs() {
        return includeDiffs;
    }

    @DataBoundSetter
    public void setIncludeDiffs(boolean includeDiffs) {
        this.includeDiffs = includeDiffs;
    }

    public StartPoint getStartPoint() {
        return startPoint == null ? StartPoint.ALL_RETAINED : startPoint;
    }

    @DataBoundSetter
    public void setStartPoint(@CheckForNull StartPoint startPoint) {
        this.startPoint = startPoint == null ? StartPoint.ALL_RETAINED : startPoint;
    }

    /** {@code YYYY-MM}, used with {@link StartPoint#FROM_MONTH} only. */
    @CheckForNull
    public String getStartMonth() {
        return startMonth;
    }

    @DataBoundSetter
    public void setStartMonth(@CheckForNull String startMonth) {
        this.startMonth = Util.fixEmptyAndTrim(startMonth);
    }

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** The JCasC symbol of the kind: {@code database} or {@code webhook}. */
    public abstract String typeSymbol();

    /**
     * Copies the start point of the target this one keeps (a later save of the same name): the
     * start point is fixed once the target exists (design section 9).
     */
    public void keepStartPointOf(ExportTarget existing) {
        this.startPoint = existing.getStartPoint();
        this.startMonth = existing.getStartMonth();
    }

    /** The start month as a month, or {@code null}. */
    @CheckForNull
    public YearMonth startYearMonth() {
        return parseMonth(startMonth);
    }

    /** {@code YYYY-MM} as a month, or {@code null} when it is not one. */
    @CheckForNull
    public static YearMonth parseMonth(@CheckForNull String text) {
        if (text == null || !MONTH.matcher(text.trim()).matches()) {
            return null;
        }
        try {
            return YearMonth.parse(text.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ validation (criterion 2)

    /**
     * Why this target cannot be stored, or {@code null}. The message names the field and never a
     * credential's value.
     */
    @CheckForNull
    public String problem() {
        String nameProblem = nameProblem(name);
        if (nameProblem != null) {
            return nameProblem;
        }
        if (getCategories().isEmpty()) {
            return "Record export target '" + name + "': select at least one category.";
        }
        if (getStartPoint() == StartPoint.FROM_MONTH && startYearMonth() == null) {
            return "Record export target '" + name + "': the start month must be a month written YYYY-MM, for example 2026-01.";
        }
        return typeProblem();
    }

    /** The problem of the kind's own fields, or {@code null}. */
    @CheckForNull
    protected abstract String typeProblem();

    /** The field of {@link #problem()}'s message, for the form (D-53). */
    public String problemField() {
        if (nameProblem(name) != null) {
            return "name";
        }
        if (getCategories().isEmpty()) {
            return "categories";
        }
        if (getStartPoint() == StartPoint.FROM_MONTH && startYearMonth() == null) {
            return "startMonth";
        }
        return typeProblemField();
    }

    protected abstract String typeProblemField();

    /**
     * Why {@code name} cannot name a target, or {@code null} (security-42 S-42-03): required, 1 to
     * 64 letters, digits, {@code .}, {@code -} or {@code _}, not starting with {@code .}, and not a
     * Windows device name with or without an extension. Uniqueness without case is checked on the
     * whole list.
     */
    @CheckForNull
    public static String nameProblem(@CheckForNull String name) {
        if (name == null || name.isEmpty()) {
            return "A record export target needs a name.";
        }
        if (name.length() > MAX_NAME_LENGTH) {
            return "A record export target name has at most " + MAX_NAME_LENGTH + " characters.";
        }
        if (!NAME.matcher(name).matches()) {
            return "A record export target name uses letters, digits, '.', '-' and '_' only, without spaces, and does not"
                    + " start with '.'.";
        }
        int dot = name.indexOf('.');
        if (DEVICE_NAME.matcher(dot < 0 ? name : name.substring(0, dot)).matches()) {
            return "A record export target name cannot be a Windows device name (CON, PRN, AUX, NUL, COM1 to COM9, LPT1 to"
                    + " LPT9), with or without an extension.";
        }
        return null;
    }

    /** Whether {@code host} is a loopback address written as such: {@code localhost}, {@code 127.0.0.0/8} or {@code ::1}. */
    public static boolean isLoopback(@CheckForNull String host) {
        if (host == null) {
            return false;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if (h.equals("localhost")) {
            return true;
        }
        if (h.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
            String[] parts = h.split("\\.");
            for (String p : parts) {
                if (Integer.parseInt(p) > 255) {
                    return false;
                }
            }
            return Integer.parseInt(parts[0]) == 127;
        }
        if (h.indexOf(':') >= 0 && h.matches("[0-9a-f:]+")) {
            // An IPv6 literal: parsed without any name lookup.
            try {
                return java.net.InetAddress.getByName(h).isLoopbackAddress();
            } catch (java.net.UnknownHostException e) {
                return false;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ describing (D-52)

    /**
     * The target's settings, for a writer to notice that they changed: settings and credential
     * ids, never a password, URL or secret. Never recorded: a {@code CONFIG_CHANGE} names field
     * names only ({@link #describeChanges}, security-42 S-42-04).
     */
    public String describe() {
        StringBuilder text = new StringBuilder(typeSymbol()).append("(name=").append(name);
        describeTypeSettings(text);
        text.append(", categories=").append(getCategories())
                .append(", includeDiffs=").append(includeDiffs)
                .append(", startPoint=").append(getStartPoint());
        if (getStartPoint() == StartPoint.FROM_MONTH) {
            text.append(", startMonth=").append(startMonth);
        }
        text.append(", enabled=").append(enabled);
        return text.append(')').toString();
    }

    protected abstract void describeTypeSettings(StringBuilder text);

    /**
     * Every setting a save can change, by its field name, in form order: the kind's own fields
     * ({@link #typeSettings}) and the common ones. Compared by {@link #describeChanges}; the values
     * are never recorded.
     */
    private Map<String, Object> settings() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", typeSymbol());
        typeSettings(m);
        m.put("categories", getCategories());
        m.put("includeDiffs", includeDiffs);
        m.put("startPoint", getStartPoint());
        m.put("startMonth", getStartPoint() == StartPoint.FROM_MONTH ? startMonth : null);
        m.put("enabled", enabled);
        return m;
    }

    /** Puts the kind's own fields, by field name, into {@code settings}. */
    protected abstract void typeSettings(Map<String, Object> settings);

    /**
     * D-52, design section 8 "Recording ... with field names only" (security-42 S-42-04, option
     * (a)): what a save changed in the target list, for its {@code CONFIG_CHANGE} record, or
     * {@code ""} when no target changed. An added target is named with its kind and start point
     * (design section 9), a removed one with its kind, and a changed one with the names of the
     * fields that changed. No value of a field is ever written: no host, port, database, schema,
     * TLS mode, credential id, URL or secret. A target is matched by name; a rename is a removal
     * and an addition.
     */
    public static String describeChanges(List<ExportTarget> before, List<ExportTarget> after) {
        Map<String, ExportTarget> old = new LinkedHashMap<>();
        for (ExportTarget t : before) {
            old.putIfAbsent(t.getName(), t);
        }
        Set<String> kept = new HashSet<>();
        List<String> entries = new ArrayList<>();
        for (ExportTarget t : after) {
            ExportTarget previous = old.get(t.getName());
            if (previous == null) {
                String start = t.getStartPoint().name();
                if (t.getStartPoint() == StartPoint.FROM_MONTH && t.startYearMonth() != null) {
                    start += " " + t.startYearMonth();
                }
                entries.add("added " + t.typeSymbol() + " target " + t.getName() + " (start point " + start + ")");
                continue;
            }
            kept.add(t.getName());
            Map<String, Object> was = previous.settings();
            Map<String, Object> now = t.settings();
            List<String> fields = new ArrayList<>();
            for (Map.Entry<String, Object> field : now.entrySet()) {
                if (!Objects.equals(was.get(field.getKey()), field.getValue())) {
                    fields.add(field.getKey());
                }
            }
            for (Map.Entry<String, Object> field : was.entrySet()) {
                if (!now.containsKey(field.getKey()) && field.getValue() != null) {
                    fields.add(field.getKey()); // a field of the other kind (the kind changed)
                }
            }
            if (!fields.isEmpty()) {
                entries.add("changed " + t.typeSymbol() + " target " + t.getName() + ": " + String.join(", ", fields));
            }
        }
        for (ExportTarget t : old.values()) {
            if (!kept.contains(t.getName())) {
                entries.add("removed " + t.typeSymbol() + " target " + t.getName());
            }
        }
        return String.join("; ", entries);
    }

    @Override
    public String toString() {
        return describe();
    }

    protected Object readResolve() {
        if (categories == null) {
            categories = new ArrayList<>(EnumSet.allOf(ExportCategory.class));
        }
        if (startPoint == null) {
            startPoint = StartPoint.ALL_RETAINED;
        }
        return this;
    }

    // ------------------------------------------------------------------ kinds

    /** Every kind, for binding (also the database kind without its driver plugin, so a stored one loads). */
    public static DescriptorExtensionList<ExportTarget, Descriptor<ExportTarget>> all() {
        return Jenkins.get().getDescriptorList(ExportTarget.class);
    }

    /** The kinds the "Add target" menu offers: the database kind only while the PostgreSQL API plugin is installed. */
    public static List<Descriptor<ExportTarget>> availableDescriptors() {
        List<Descriptor<ExportTarget>> out = new ArrayList<>();
        for (Descriptor<ExportTarget> d : all()) {
            if (!(d instanceof ExportTargetDescriptor) || ((ExportTargetDescriptor) d).isAvailable()) {
                out.add(d);
            }
        }
        return out;
    }

    /** The common descriptor: the category checkboxes, the start point list and the common field checks. */
    public abstract static class ExportTargetDescriptor extends Descriptor<ExportTarget> {

        protected ExportTargetDescriptor() {
        }

        /** Whether this kind can deliver here (the database kind needs the PostgreSQL API plugin). */
        public boolean isAvailable() {
            return true;
        }

        /** The categories in their order, for the view's checkboxes. */
        public List<ExportCategory> getAllCategories() {
            return Arrays.asList(ExportCategory.values());
        }

        /**
         * Binds the {@code categories} of the form: absent (the default, all four), one name, a list
         * of names or an object of name to checked; blanks and unknown names are dropped.
         */
        @Override
        public ExportTarget newInstance(@CheckForNull StaplerRequest2 req, JSONObject formData) throws FormException {
            JSONObject form = formData == null ? new JSONObject() : JSONObject.fromObject(formData.toString());
            if (form.has("categories")) {
                form.put("categories", JSONArray.fromObject(parseCategories(form.get("categories"))));
            }
            return super.newInstance(req, form);
        }

        static List<String> parseCategories(@CheckForNull Object raw) {
            List<String> out = new ArrayList<>();
            List<Object> values = new ArrayList<>();
            if (raw instanceof JSONArray) {
                values.addAll((JSONArray) raw);
            } else if (raw instanceof JSONObject) {
                JSONObject o = (JSONObject) raw;
                for (Object entry : o.entrySet()) {
                    Map.Entry<?, ?> e = (Map.Entry<?, ?>) entry;
                    if (Boolean.TRUE.equals(e.getValue()) || "true".equals(String.valueOf(e.getValue()))) {
                        values.add(e.getKey());
                    }
                }
            } else if (raw != null && !(raw instanceof net.sf.json.JSONNull)) {
                values.add(raw);
            }
            for (Object v : values) {
                String text = v == null ? null : Util.fixEmptyAndTrim(String.valueOf(v));
                if (text == null) {
                    continue;
                }
                try {
                    String c = ExportCategory.valueOf(text.toUpperCase(Locale.ROOT)).name();
                    if (!out.contains(c)) {
                        out.add(c);
                    }
                } catch (IllegalArgumentException e) {
                    LOGGER.log(Level.FINE, "Ignoring the unknown category ''{0}'' of a record export form", text);
                }
            }
            return out;
        }

        /*
         * The form methods below follow D-88's channel descriptors: POST only, and nothing useful
         * for anyone without Overall/Administer (an empty list, an OK check). Only an administrator
         * sees a target's editable block (each kind's config.jelly with bc:exportTargetCommon), so
         * no view of anyone else calls them.
         */

        /** The start points, for an {@code Overall/Administer} holder; anyone else gets an empty list. */
        @Restricted(NoExternalUse.class)
        @POST
        public ListBoxModel doFillStartPointItems() {
            ListBoxModel m = new ListBoxModel();
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return m;
            }
            m.add("Everything retained", StartPoint.ALL_RETAINED.name());
            m.add("From a month", StartPoint.FROM_MONTH.name());
            m.add("From now", StartPoint.NOW.name());
            return m;
        }

        /** The target name (contract section 2). Read-only; OK without {@code Overall/Administer}. */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckName(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            String problem = nameProblem(value);
            return problem == null ? FormValidation.ok() : FormValidation.error(problem);
        }

        /** The start month, with {@link StartPoint#FROM_MONTH} only. Read-only; OK without {@code Overall/Administer}. */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckStartMonth(@QueryParameter String value, @QueryParameter String startPoint) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            if (!StartPoint.FROM_MONTH.name().equals(startPoint)) {
                return FormValidation.ok();
            }
            return parseMonth(value) == null
                    ? FormValidation.error("Enter the month as YYYY-MM, for example 2026-01.")
                    : FormValidation.ok();
        }
    }
}
