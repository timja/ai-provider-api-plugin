package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Objects;

/**
 * A model a provider offers.
 *
 * @param id what requests name the model by, and what is stored in the configuration
 * @param displayName a friendlier name, such as {@code Claude Opus 5.6}, or {@code null} if the server has none
 * @param contextWindow the most input tokens the model accepts, or {@code null} if unknown
 */
public record ModelInfo(
        @NonNull String id,
        @CheckForNull String displayName,
        @CheckForNull Integer contextWindow) {

    public ModelInfo {
        Objects.requireNonNull(id, "id");
    }

    /** A model known only by its ID. */
    public static ModelInfo of(@NonNull String id) {
        return new ModelInfo(id, null, null);
    }
}
