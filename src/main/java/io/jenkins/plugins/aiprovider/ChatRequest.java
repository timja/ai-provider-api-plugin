package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Item;
import hudson.model.Run;
import hudson.util.Secret;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * A request to a model: an optional system prompt and the conversation so far, the tools the model may call, plus
 * who is asking, for the usage shown on the AI page.
 *
 * <p>Most requests are one user message, made with {@link #builder(String)}. For a conversation, or a tool loop, add
 * the messages in order with {@link Builder#message}: the model's replies with
 * {@link ChatMessage#assistant(ChatResponse)} and tool results with {@link ChatMessage#toolResult}.</p>
 *
 * @param system instructions for the model, or {@code null}
 * @param messages the conversation, oldest first; at least one, usually ending with a user message or tool results
 * @param maxOutputTokens the most tokens the model may generate, or {@code null} for the provider default
 * @param temperature sampling temperature, or {@code null} for the provider default
 * @param json whether the reply must be a JSON object, where the provider supports enforcing it. Leave it off with
 *     tools: some servers then never call them.
 * @param purpose what the request is for, usually the calling plugin's ID such as {@code explain-error},
 *     or {@code null}
 * @param userId the Jenkins user the request is made for, or {@code null} for whoever is authenticated when
 *     {@link AiProvider#chat} is called
 * @param runId the {@linkplain Run#getExternalizableId() externalizable ID} of the build the request is about,
 *     or {@code null}
 * @param dataClass the {@linkplain AiDataClass#getId() ID} of the kind of data the prompt holds, such as
 *     {@link AiDataClass.BuildLog#ID}, or {@code null} for {@link AiDataClass.Other}. The data sharing settings on
 *     the AI page can limit which kinds go to hosted providers.
 * @param item the {@linkplain Item#getFullName() full name} of the job or folder the request is about, or
 *     {@code null} for the job of {@code runId}, if any. Its folders' AI settings apply: their default and fallback
 *     providers, providers they define, and whether AI is turned off there.
 * @param tools the tools the model may call; empty for none
 * @param dataClasses the IDs of other kinds of data the prompt holds, besides {@code dataClass}
 * @param apiKeyOverride an API key to send instead of the provider's own, such as the user's, or {@code null}
 */
public record ChatRequest(
        @CheckForNull String system,
        @NonNull List<ChatMessage> messages,
        @CheckForNull Integer maxOutputTokens,
        @CheckForNull Double temperature,
        boolean json,
        @CheckForNull String purpose,
        @CheckForNull String userId,
        @CheckForNull String runId,
        @CheckForNull String dataClass,
        @CheckForNull String item,
        @NonNull List<ChatTool> tools,
        @NonNull Set<String> dataClasses,
        @CheckForNull ApiKeyOverride apiKeyOverride) {

    /**
     * An API key a request carries, such as one a user brings, to send instead of the provider's credential. It is
     * only sent to the provider the request names or its default, never to a fallback, and never logged or recorded.
     * Its {@link #toString()} does not show it.
     */
    public static final class ApiKeyOverride {
        private final Secret secret;

        private ApiKeyOverride(@NonNull Secret secret) {
            this.secret = secret;
        }

        @NonNull
        Secret secret() {
            return secret;
        }

        @Override
        public String toString() {
            return "ApiKeyOverride[****]";
        }
    }

    /** A request carrying everything but an API key override. */
    public ChatRequest(
            @CheckForNull String system,
            @NonNull List<ChatMessage> messages,
            @CheckForNull Integer maxOutputTokens,
            @CheckForNull Double temperature,
            boolean json,
            @CheckForNull String purpose,
            @CheckForNull String userId,
            @CheckForNull String runId,
            @CheckForNull String dataClass,
            @CheckForNull String item,
            @NonNull List<ChatTool> tools,
            @NonNull Set<String> dataClasses) {
        this(
                system,
                messages,
                maxOutputTokens,
                temperature,
                json,
                purpose,
                userId,
                runId,
                dataClass,
                item,
                tools,
                dataClasses,
                null);
    }

    public ChatRequest {
        messages = messages == null ? List.of() : List.copyOf(messages);
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("A request needs at least one message");
        }
        tools = tools == null ? List.of() : List.copyOf(tools);
        Set<String> names = new HashSet<>();
        for (ChatTool t : tools) {
            if (!names.add(t.name())) {
                throw new IllegalArgumentException("Two tools are named " + t.name());
            }
        }
        dataClasses = dataClasses == null ? Set.of() : Set.copyOf(dataClasses);
    }

    /** A request with one user message. */
    public ChatRequest(
            @CheckForNull String system,
            @NonNull String user,
            @CheckForNull Integer maxOutputTokens,
            @CheckForNull Double temperature,
            boolean json,
            @CheckForNull String purpose,
            @CheckForNull String userId,
            @CheckForNull String runId,
            @CheckForNull String dataClass,
            @CheckForNull String item) {
        this(
                system,
                List.of(ChatMessage.user(user)),
                maxOutputTokens,
                temperature,
                json,
                purpose,
                userId,
                runId,
                dataClass,
                item,
                List.of(),
                Set.of());
    }

    /** A request with one user message, without a job or folder of its own. */
    public ChatRequest(
            @CheckForNull String system,
            @NonNull String user,
            @CheckForNull Integer maxOutputTokens,
            @CheckForNull Double temperature,
            boolean json,
            @CheckForNull String purpose,
            @CheckForNull String userId,
            @CheckForNull String runId,
            @CheckForNull String dataClass) {
        this(system, user, maxOutputTokens, temperature, json, purpose, userId, runId, dataClass, null);
    }

    /** A request with one user message, without a data class. */
    public ChatRequest(
            @CheckForNull String system,
            @NonNull String user,
            @CheckForNull Integer maxOutputTokens,
            @CheckForNull Double temperature,
            boolean json,
            @CheckForNull String purpose,
            @CheckForNull String userId,
            @CheckForNull String runId) {
        this(system, user, maxOutputTokens, temperature, json, purpose, userId, runId, null, null);
    }

    /** A request with one user message, without caller details. */
    public ChatRequest(
            @CheckForNull String system,
            @NonNull String user,
            @CheckForNull Integer maxOutputTokens,
            @CheckForNull Double temperature,
            boolean json) {
        this(system, user, maxOutputTokens, temperature, json, null, null, null, null, null);
    }

    /**
     * @return the text of the last user message, or {@code ""} if there is none. A provider that sends the whole
     *     conversation reads {@link #messages()}.
     */
    @NonNull
    public String user() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (m.role() == ChatMessage.Role.USER) {
                return m.content();
            }
        }
        return "";
    }

    /**
     * @return whether the request is more than one user message, such as a conversation or tool results
     */
    public boolean isConversation() {
        return messages.size() > 1 || messages.get(0).role() != ChatMessage.Role.USER;
    }

    /**
     * @return the ID of the {@link AiDataClass} of {@link #dataClass()}: that class if a plugin registers it, else
     *     {@link AiDataClass.Other#ID}. {@link #effectiveDataClasses()} has every kind the request holds.
     */
    @NonNull
    public String effectiveDataClass() {
        return AiDataClass.resolve(dataClass);
    }

    /**
     * @return the IDs of every kind of data the request holds, which the data sharing settings check: its
     *     {@linkplain #dataClass() data class}, its {@linkplain #dataClasses() other ones}, and those of its
     *     messages, where a tool result without one counts as {@link AiDataClass.ToolResult}. Only
     *     {@link AiDataClass.Other#ID} if none is given. Each ID no plugin registers counts as
     *     {@link AiDataClass.Other#ID}.
     */
    @NonNull
    public Set<String> effectiveDataClasses() {
        Set<String> all = new LinkedHashSet<>();
        if (dataClass != null) {
            all.add(AiDataClass.resolve(dataClass));
        }
        for (String c : dataClasses) {
            all.add(AiDataClass.resolve(c));
        }
        for (ChatMessage m : messages) {
            if (m.dataClass() != null) {
                all.add(AiDataClass.resolve(m.dataClass()));
            } else if (m.role() == ChatMessage.Role.TOOL) {
                all.add(AiDataClass.ToolResult.ID);
            }
        }
        if (all.isEmpty()) {
            all.add(AiDataClass.Other.ID);
        }
        return all;
    }

    /** This request with other prompt text, as the data sharing settings mask it. */
    @Restricted(NoExternalUse.class)
    public ChatRequest withMessages(@CheckForNull String system, @NonNull List<ChatMessage> messages) {
        return new ChatRequest(
                system,
                messages,
                maxOutputTokens,
                temperature,
                json,
                purpose,
                userId,
                runId,
                dataClass,
                item,
                tools,
                dataClasses,
                apiKeyOverride);
    }

    /**
     * This request as one user message holding the conversation, for a provider that takes only one
     * ({@link AiProvider#supportsConversations()}).
     */
    @Restricted(NoExternalUse.class)
    public ChatRequest flattened() {
        if (!isConversation()) {
            return this;
        }
        StringBuilder s = new StringBuilder();
        for (ChatMessage m : messages) {
            if (!s.isEmpty()) {
                s.append("\n\n");
            }
            switch (m.role()) {
                case USER -> s.append("User: ").append(m.text());
                case ASSISTANT -> {
                    s.append("Assistant: ");
                    if (m.text() != null) {
                        s.append(m.text());
                    }
                    for (ToolCall c : m.toolCalls()) {
                        s.append("\n[called ")
                                .append(c.name())
                                .append(' ')
                                .append(c.arguments())
                                .append(']');
                    }
                }
                case TOOL ->
                    s.append("Result of ")
                            .append(m.toolName())
                            .append(m.error() ? " (error): " : ": ")
                            .append(m.text());
            }
        }
        return withMessages(system, List.of(ChatMessage.user(s.toString())));
    }

    /** A request with one user message, the usual kind. */
    public static Builder builder(@NonNull String user) {
        return new Builder().message(ChatMessage.user(user));
    }

    /** A request whose messages are added with {@link Builder#message}. */
    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final List<ChatMessage> messages = new ArrayList<>();
        private final List<ChatTool> tools = new ArrayList<>();
        private final Set<String> dataClasses = new LinkedHashSet<>();
        private String system;
        private Integer maxOutputTokens;
        private Double temperature;
        private boolean json;
        private String purpose;
        private String userId;
        private String runId;
        private String dataClass;
        private String item;
        private Secret apiKeyOverride;

        private Builder() {}

        public Builder system(String system) {
            this.system = system;
            return this;
        }

        /** Adds a message after those added so far. */
        public Builder message(@NonNull ChatMessage message) {
            messages.add(message);
            return this;
        }

        /** Adds messages after those added so far. */
        public Builder messages(@NonNull Collection<ChatMessage> messages) {
            this.messages.addAll(messages);
            return this;
        }

        /** Offers a tool the model may call. Check {@link AiProvider#supportsTools()} first. */
        public Builder tool(@NonNull ChatTool tool) {
            tools.add(tool);
            return this;
        }

        /** Offers tools the model may call. */
        public Builder tools(@NonNull Collection<ChatTool> tools) {
            this.tools.addAll(tools);
            return this;
        }

        public Builder maxOutputTokens(Integer maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
            return this;
        }

        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder json(boolean json) {
            this.json = json;
            return this;
        }

        /**
         * @param purpose what the request is for, shown in the usage on the AI page; usually the calling plugin's
         *     ID, such as {@code explain-error}
         */
        public Builder purpose(String purpose) {
            this.purpose = purpose;
            return this;
        }

        /**
         * @param userId the Jenkins user the request is made for. If not set, the user authenticated when
         *     {@link AiProvider#chat} is called.
         */
        public Builder userId(String userId) {
            this.userId = userId;
            return this;
        }

        /** The build the request is about. */
        public Builder run(Run<?, ?> run) {
            this.runId = run == null ? null : run.getExternalizableId();
            return this;
        }

        /**
         * @param runId the {@linkplain Run#getExternalizableId() externalizable ID} of the build the request is about
         */
        public Builder runId(String runId) {
            this.runId = runId;
            return this;
        }

        /**
         * @param dataClass what kind of data the prompt holds, such as {@link AiDataClass.BuildLog#get()}, or
         *     {@code null} for {@link AiDataClass.Other}
         */
        public Builder dataClass(AiDataClass dataClass) {
            this.dataClass = dataClass == null ? null : dataClass.getId();
            return this;
        }

        /**
         * @param id the {@linkplain AiDataClass#getId() ID} of the kind of data the prompt holds. An ID that no
         *     plugin registers counts as {@link AiDataClass.Other}, with a warning in the log.
         */
        public Builder dataClass(String id) {
            this.dataClass = id;
            return this;
        }

        /**
         * Another kind of data the prompt holds, besides {@link #dataClass}, such as a build log in a prompt about
         * code. Every kind must be allowed for the request to go to a hosted provider.
         */
        public Builder addDataClass(@NonNull AiDataClass dataClass) {
            dataClasses.add(dataClass.getId());
            return this;
        }

        /** Another kind of data the prompt holds, by {@linkplain AiDataClass#getId() ID}. */
        public Builder addDataClass(@NonNull String id) {
            dataClasses.add(id);
            return this;
        }

        /**
         * The job or folder the request is about, whose folders' AI settings apply. Not needed with {@link #run},
         * whose job is used.
         */
        public Builder item(Item item) {
            this.item = item == null ? null : item.getFullName();
            return this;
        }

        /**
         * An API key to send instead of the provider's credential, for users who bring their own. It goes only to the
         * provider the request names, or the default one: {@link AiProviders#chat} does not fall back to others,
         * since the key is for that provider's account. The provider must
         * {@linkplain AiProvider#supportsApiKeyOverride() take one}. The key is not logged or recorded in the usage.
         * The usage marks the request as made with its own key; the provider's request quotas, request budgets and
         * concurrency limit apply to it, its token and spending budgets do not, and its tokens do not count towards
         * them.
         *
         * @param apiKey the key, or {@code null} for the provider's own credential
         */
        public Builder apiKeyOverride(@CheckForNull Secret apiKey) {
            this.apiKeyOverride = apiKey == null || apiKey.getPlainText().isEmpty() ? null : apiKey;
            return this;
        }

        /**
         * @throws IllegalArgumentException if there is no message, or two tools have the same name
         */
        public ChatRequest build() {
            return new ChatRequest(
                    system,
                    messages,
                    maxOutputTokens,
                    temperature,
                    json,
                    purpose,
                    userId,
                    runId,
                    dataClass,
                    item,
                    tools,
                    dataClasses,
                    apiKeyOverride == null ? null : new ApiKeyOverride(apiKeyOverride));
        }
    }
}
