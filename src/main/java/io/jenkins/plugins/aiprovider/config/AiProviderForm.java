package io.jenkins.plugins.aiprovider.config;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.jenkins.plugins.aiprovider.Messages;
import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONArray;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Helpers for the forms of the AI page and of folders: the check boxes of a folder's allowed providers and of the
 * data classes, and the order providers are tried in. The stored settings are lists of names.
 */
@Restricted(NoExternalUse.class)
public final class AiProviderForm {

    private AiProviderForm() {}

    /** One check box of a folder's allowed providers. */
    public static final class Allowed {
        private final String value;
        private final String label;
        private final boolean checked;
        private final boolean disabled;

        @CheckForNull
        private final String note;

        private final boolean missing;
        private final boolean refused;

        public Allowed(
                String value,
                String label,
                boolean checked,
                boolean disabled,
                @CheckForNull String note,
                boolean missing) {
            this(value, label, checked, disabled, note, missing, false);
        }

        public Allowed(
                String value,
                String label,
                boolean checked,
                boolean disabled,
                @CheckForNull String note,
                boolean missing,
                boolean refused) {
            this.refused = refused;
            this.value = value;
            this.label = label;
            this.checked = checked;
            this.disabled = disabled;
            this.note = note;
            this.missing = missing;
        }

        /** The name stored when the box is checked. */
        public String getValue() {
            return value;
        }

        public String getLabel() {
            return label;
        }

        public boolean isChecked() {
            return checked;
        }

        /** Whether the box cannot be changed; it is then not submitted. */
        public boolean isDisabled() {
            return disabled;
        }

        @CheckForNull
        public String getNote() {
            return note;
        }

        /** Whether no provider has this name, so the note is a warning. */
        public boolean isMissing() {
            return missing;
        }

        /** Whether a parent folder does not allow this provider, so checking it allows nothing. */
        public boolean isRefused() {
            return refused;
        }
    }

    /** The names submitted by a list of check boxes, or text with one name per line. */
    @NonNull
    public static List<String> names(@CheckForNull Object submitted) {
        List<String> out = new ArrayList<>();
        collect(submitted, out);
        return AiProviderConfiguration.parseNames(String.join("\n", out));
    }

    private static void collect(@CheckForNull Object submitted, List<String> out) {
        if (submitted instanceof JSONArray a) {
            for (Object o : a) {
                collect(o, out);
            }
        } else if (submitted instanceof String s) {
            out.add(s);
        }
    }

    /** Names in order, such as {@code claude → local}, or "none". */
    @NonNull
    public static String chain(@NonNull List<String> names) {
        return names.isEmpty() ? Messages.AiProviderForm_None() : String.join(" → ", names);
    }
}
