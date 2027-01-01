package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * A request offered tools to a provider or model that cannot call them. {@link AiProviders#chat} moves on to the
 * next provider, as another might; check {@link AiProvider#supportsTools()} to choose another approach up front.
 */
public class AiToolsNotSupportedException extends AiProviderUnavailableException {

    public AiToolsNotSupportedException(@NonNull String message) {
        super(message, -1, null);
    }
}
