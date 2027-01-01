package io.jenkins.plugins.aiprovider.policy;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.ExtensionList;
import hudson.ExtensionPoint;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.ChatRequest;

/**
 * Masks secrets or other data in a prompt before {@link AiProvider#chat} sends it.
 *
 * <p>Filters run only when an administrator turns on <em>Mask secrets in prompts</em> under
 * Manage Jenkins › AI › Data sharing. They run in {@linkplain hudson.Extension#ordinal() ordinal} order, highest
 * first, on the system prompt and the text of each message, tool results included, separately, each on what the
 * filter before it returned, for
 * every provider. The built-in filter masks the shapes of common tokens.</p>
 *
 * <p>If a filter throws, the request is not sent.</p>
 */
public abstract class AiPromptFilter implements ExtensionPoint {

    /**
     * @param text the system prompt or a message, as the filters before this one left it
     * @param context the request, the provider it is going to, and a counter for what was masked
     * @return the text to send, with whatever this filter masks replaced. Call {@link Context#masked(int)} with the
     *     number of replacements, for the usage records.
     */
    @NonNull
    public abstract String filter(@NonNull String text, @NonNull Context context);

    public static ExtensionList<AiPromptFilter> all() {
        return ExtensionList.lookup(AiPromptFilter.class);
    }

    /** What a filter knows about the request it is filtering. */
    public static final class Context {

        private final ChatRequest request;
        private final AiProvider provider;
        private int masked;

        Context(@NonNull ChatRequest request, @NonNull AiProvider provider) {
            this.request = request;
            this.provider = provider;
        }

        /**
         * @return the request as the caller made it, before any filter ran
         */
        @NonNull
        public ChatRequest getRequest() {
            return request;
        }

        @NonNull
        public AiProvider getProvider() {
            return provider;
        }

        /** Counts replacements a filter made. */
        public void masked(int count) {
            if (count > 0) {
                masked += count;
            }
        }

        /**
         * @return how many replacements the filters have counted so far
         */
        public int getMasked() {
            return masked;
        }
    }
}
