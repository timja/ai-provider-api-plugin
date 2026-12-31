package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.ExtensionPoint;
import hudson.Util;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import jenkins.model.Jenkins;

/**
 * A kind of data a prompt can hold, such as a build log. A plugin says which kind each request holds
 * ({@link ChatRequest.Builder#dataClass(AiDataClass)}), and an administrator can pick, under Manage Jenkins › AI ›
 * Data sharing, which kinds may go to hosted providers.
 *
 * <p>This plugin registers the generic kinds: {@link BuildLog}, {@link SourceCode}, {@link ToolResult},
 * {@link Configuration} and {@link Other}. Use one of them where it fits; register your own as an {@link Extension}
 * only for data an administrator would want to decide on separately:</p>
 * <pre>{@code
 * @Extension
 * public class TestReport extends AiDataClass {
 *     public String getId() { return "test-report"; }
 *     public String getDisplayName() { return "Test report"; }
 *     public String getDescription() { return "Names, messages and stack traces of failed tests."; }
 * }
 * }</pre>
 *
 * <p>The ID is what the settings store, so it must not change once released.</p>
 */
public abstract class AiDataClass implements ExtensionPoint {

    private static final Logger LOGGER = Logger.getLogger(AiDataClass.class.getName());

    /** IDs that requests named without a registered class, so each is logged once. */
    private static final Set<String> LOGGED_UNKNOWN = ConcurrentHashMap.newKeySet();

    /**
     * @return a stable ID, such as {@code build-log}, that the data sharing settings and Configuration as Code store
     */
    @NonNull
    public abstract String getId();

    /** @return the name shown on the AI page, such as "Build log" */
    @NonNull
    public abstract String getDisplayName();

    /** @return one sentence on what this kind holds, shown under its name on the AI page */
    @NonNull
    public abstract String getDescription();

    /**
     * @return whether this kind of data often holds information a site would not want to leave its infrastructure,
     *     which the AI page points out
     */
    public boolean isSensitive() {
        return false;
    }

    @NonNull
    public static ExtensionList<AiDataClass> all() {
        return ExtensionList.lookup(AiDataClass.class);
    }

    /**
     * @return the registered class with this ID, or {@code null} if there is none or Jenkins is not running
     */
    @CheckForNull
    public static AiDataClass byId(@CheckForNull String id) {
        String wanted = Util.fixEmptyAndTrim(id);
        if (wanted == null || Jenkins.getInstanceOrNull() == null) {
            return null;
        }
        for (AiDataClass c : all()) {
            if (wanted.equals(c.getId())) {
                return c;
            }
        }
        return null;
    }

    /**
     * The class a request names: the registered class with this ID, or {@link Other} if it names none. An ID that
     * no class has counts as {@link Other} too, and is logged once as a warning.
     *
     * @param id the ID the request names, or {@code null}
     * @return the ID of the class the data sharing settings decide on
     */
    @NonNull
    static String resolve(@CheckForNull String id) {
        String wanted = Util.fixEmptyAndTrim(id);
        if (wanted == null || wanted.equals(Other.ID)) {
            return Other.ID;
        }
        if (Jenkins.getInstanceOrNull() == null || byId(wanted) != null) {
            return wanted;
        }
        if (LOGGED_UNKNOWN.add(wanted)) {
            LOGGER.warning(() -> "An AI request names the data class ‘" + wanted
                    + "’, which no plugin registers, so it counts as ‘" + Other.ID
                    + "’. Register it as an AiDataClass extension. This is logged once.");
        }
        return Other.ID;
    }

    /** A build log or part of one. */
    @Extension(ordinal = 500)
    public static final class BuildLog extends AiDataClass {
        public static final String ID = "build-log";

        @NonNull
        public static BuildLog get() {
            return ExtensionList.lookupSingleton(BuildLog.class);
        }

        @NonNull
        @Override
        public String getId() {
            return ID;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AiDataClass_BuildLog();
        }

        @NonNull
        @Override
        public String getDescription() {
            return Messages.AiDataClass_BuildLog_Description();
        }
    }

    /** Source code, or other files from a workspace or repository. */
    @Extension(ordinal = 400)
    public static final class SourceCode extends AiDataClass {
        public static final String ID = "source-code";

        @NonNull
        public static SourceCode get() {
            return ExtensionList.lookupSingleton(SourceCode.class);
        }

        @NonNull
        @Override
        public String getId() {
            return ID;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AiDataClass_SourceCode();
        }

        @NonNull
        @Override
        public String getDescription() {
            return Messages.AiDataClass_SourceCode_Description();
        }

        @Override
        public boolean isSensitive() {
            return true;
        }
    }

    /** What a tool returned to a model, for example through the MCP server. */
    @Extension(ordinal = 300)
    public static final class ToolResult extends AiDataClass {
        public static final String ID = "tool-result";

        @NonNull
        public static ToolResult get() {
            return ExtensionList.lookupSingleton(ToolResult.class);
        }

        @NonNull
        @Override
        public String getId() {
            return ID;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AiDataClass_ToolResult();
        }

        @NonNull
        @Override
        public String getDescription() {
            return Messages.AiDataClass_ToolResult_Description();
        }
    }

    /** Job, pipeline or system configuration. */
    @Extension(ordinal = 200)
    public static final class Configuration extends AiDataClass {
        public static final String ID = "configuration";

        @NonNull
        public static Configuration get() {
            return ExtensionList.lookupSingleton(Configuration.class);
        }

        @NonNull
        @Override
        public String getId() {
            return ID;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AiDataClass_Configuration();
        }

        @NonNull
        @Override
        public String getDescription() {
            return Messages.AiDataClass_Configuration_Description();
        }

        @Override
        public boolean isSensitive() {
            return true;
        }
    }

    /** Anything else, requests that do not say, and requests that name a class no plugin registers. */
    @Extension(ordinal = -1000)
    public static final class Other extends AiDataClass {
        public static final String ID = "other";

        @NonNull
        public static Other get() {
            return ExtensionList.lookupSingleton(Other.class);
        }

        @NonNull
        @Override
        public String getId() {
            return ID;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.AiDataClass_Other();
        }

        @NonNull
        @Override
        public String getDescription() {
            return Messages.AiDataClass_Other_Description();
        }
    }
}
