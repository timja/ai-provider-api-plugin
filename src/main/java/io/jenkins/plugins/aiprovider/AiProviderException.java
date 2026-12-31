package io.jenkins.plugins.aiprovider;

import java.io.IOException;

/**
 * A request to a model provider failed. The message is written for the person configuring or using the provider.
 */
public class AiProviderException extends IOException {

    private final int status;

    /** The message without what the server said, or {@code null} if the message has none of it. */
    private String summary;

    public AiProviderException(String message) {
        this(message, -1, null);
    }

    public AiProviderException(String message, int status, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    /**
     * @return the HTTP status the provider returned, or -1 if the request didn't get a response
     */
    public int getStatus() {
        return status;
    }

    /** Sets the message without what the server said, which the provider forms show. */
    AiProviderException withSummary(String summary) {
        this.summary = summary;
        return this;
    }

    /**
     * @return the message without anything the server sent, for forms such as Test connection, which anyone who can
     *     configure a provider can point at any server
     */
    String getFormMessage() {
        return summary != null ? summary : getMessage();
    }
}
