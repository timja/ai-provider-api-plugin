package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A model's reply.
 *
 * @param text the generated text
 * @param model the model that answered, as reported by the server
 * @param inputTokens tokens in the prompt, if the server reported them
 * @param outputTokens tokens generated, if the server reported them
 * @param duration how long the request took
 * @param provider the name of the provider that answered; set by {@link AiProvider#chat}
 * @param label the {@linkplain AiProvider#getLabel() label} of the provider that answered, such as
 *     {@code Ollama · qwen2.5:7b}; set by {@link AiProvider#chat}
 * @param fallbacks the providers {@link AiProviders#chat} tried first and why they did not answer, in order;
 *     empty if the first provider answered
 */
public record ChatResponse(
        @NonNull String text,
        @CheckForNull String model,
        @CheckForNull Integer inputTokens,
        @CheckForNull Integer outputTokens,
        @NonNull Duration duration,
        @CheckForNull String provider,
        @CheckForNull String label,
        @NonNull List<Fallback> fallbacks) {

    public ChatResponse {
        fallbacks = fallbacks == null ? List.of() : List.copyOf(fallbacks);
    }

    /** A reply that does not say which provider answered yet, as providers build it. */
    public ChatResponse(
            @NonNull String text,
            @CheckForNull String model,
            @CheckForNull Integer inputTokens,
            @CheckForNull Integer outputTokens,
            @NonNull Duration duration) {
        this(text, model, inputTokens, outputTokens, duration, null, null, List.of());
    }

    /**
     * A provider that was tried before the one that answered.
     *
     * @param provider the provider's name
     * @param reason why it did not answer, short, such as {@code monthly budget reached until 1 Feb 2027}
     */
    public record Fallback(
            @NonNull String provider, @NonNull String reason) {

        @Override
        public String toString() {
            return provider + ": " + reason;
        }
    }

    /**
     * @return whether another provider answered because the first one could not
     */
    public boolean fellBack() {
        return !fallbacks.isEmpty();
    }

    /**
     * @return which model answered, for showing next to the reply, such as {@code Ollama · qwen2.5:1.5b}, followed by
     *     the providers skipped and why, such as {@code (claude: monthly budget reached until 1 Feb 2027)}
     */
    @NonNull
    public String answeredBy() {
        String who = label != null ? label : provider != null ? provider : model != null ? model : "";
        if (fallbacks.isEmpty()) {
            return who;
        }
        return who + " (" + fallbacks.stream().map(Fallback::toString).collect(Collectors.joining("; ")) + ")";
    }

    /**
     * This reply, saying that the provider answered it. The label of a provider a folder defines starts with its name,
     * such as {@code team-a/local (Ollama · qwen2.5:1.5b)}, so it is not taken for one on the AI page.
     */
    ChatResponse from(AiProvider p) {
        String label = p.getFolder() != null ? p.getQualifiedName() + " (" + p.label(false) + ")" : p.label(false);
        return new ChatResponse(
                text, model, inputTokens, outputTokens, duration, p.getQualifiedName(), label, fallbacks);
    }

    /** This reply, saying which providers were tried before. */
    ChatResponse withFallbacks(List<Fallback> tried) {
        return new ChatResponse(text, model, inputTokens, outputTokens, duration, provider, label, tried);
    }
}
