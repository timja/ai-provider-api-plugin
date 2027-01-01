package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Objects;

/**
 * A tool the model asked to call, from {@link ChatResponse#toolCalls()}. Run it, then send the result back with
 * {@link ChatMessage#toolResult(ToolCall, String)} after {@link ChatMessage#assistant(ChatResponse)}.
 *
 * @param id the ID the result must quote; the provider's own, or one made up for providers that give none
 * @param name the {@linkplain ChatTool#name() tool's name}
 * @param arguments the arguments as a JSON object, as the model wrote them; {@code {}} if it gave none. A small
 *     model can write arguments that do not match the tool's schema, or are not JSON at all, so check them.
 * @param signature data the provider needs back with the call, such as Gemini's thought signature, or
 *     {@code null}. Pass the call back unchanged and it is kept.
 */
public record ToolCall(
        @NonNull String id,
        @NonNull String name,
        @NonNull String arguments,
        @CheckForNull String signature) {

    public ToolCall {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        arguments = arguments == null || arguments.isBlank() ? "{}" : arguments;
    }

    public ToolCall(@NonNull String id, @NonNull String name, @CheckForNull String arguments) {
        this(id, name, arguments == null || arguments.isBlank() ? "{}" : arguments, null);
    }
}
