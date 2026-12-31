package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Item;
import hudson.model.Run;

/**
 * A single-turn request to a model: an optional system prompt and one user message, plus who is asking,
 * for the usage shown on the AI page.
 *
 * @param system instructions for the model, or {@code null}
 * @param user the user message
 * @param maxOutputTokens the most tokens the model may generate, or {@code null} for the provider default
 * @param temperature sampling temperature, or {@code null} for the provider default
 * @param json whether the reply must be a JSON object, where the provider supports enforcing it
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
 */
public record ChatRequest(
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

    /** A request without a job or folder of its own. */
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

    /** A request without a data class. */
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

    /** A request without caller details. */
    public ChatRequest(
            @CheckForNull String system,
            @NonNull String user,
            @CheckForNull Integer maxOutputTokens,
            @CheckForNull Double temperature,
            boolean json) {
        this(system, user, maxOutputTokens, temperature, json, null, null, null, null, null);
    }

    /**
     * @return the ID of the {@link AiDataClass} the data sharing settings decide on: {@link #dataClass()} if a plugin
     *     registers that class, else {@link AiDataClass.Other#ID}
     */
    @NonNull
    public String effectiveDataClass() {
        return AiDataClass.resolve(dataClass);
    }

    /** This request with other prompt text, as the data sharing settings mask it. */
    ChatRequest withText(@CheckForNull String system, @NonNull String user) {
        return new ChatRequest(
                system, user, maxOutputTokens, temperature, json, purpose, userId, runId, dataClass, item);
    }

    public static Builder builder(@NonNull String user) {
        return new Builder(user);
    }

    public static final class Builder {
        private final String user;
        private String system;
        private Integer maxOutputTokens;
        private Double temperature;
        private boolean json;
        private String purpose;
        private String userId;
        private String runId;
        private String dataClass;
        private String item;

        private Builder(String user) {
            this.user = user;
        }

        public Builder system(String system) {
            this.system = system;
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
         * The job or folder the request is about, whose folders' AI settings apply. Not needed with {@link #run},
         * whose job is used.
         */
        public Builder item(Item item) {
            this.item = item == null ? null : item.getFullName();
            return this;
        }

        public ChatRequest build() {
            return new ChatRequest(
                    system, user, maxOutputTokens, temperature, json, purpose, userId, runId, dataClass, item);
        }
    }
}
