package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.Objects;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * One message of a conversation, for {@link ChatRequest#messages()}.
 *
 * @param role who it is from
 * @param text what it says: the user's message, the model's answer, or a tool's result. {@code null} only for a
 *     model's message that is nothing but tool calls.
 * @param toolCalls the tools a model's message asked to call; empty for other messages
 * @param toolCallId the {@linkplain ToolCall#id() call} a tool result answers, or {@code null}
 * @param toolName the name of the tool a tool result is from, or {@code null}
 * @param error whether a tool result is an error, such as a tool that failed or was not allowed
 * @param dataClass the {@linkplain AiDataClass#getId() ID} of the kind of data the message holds, such as
 *     {@link AiDataClass.BuildLog#ID} for a tool result that is a build log, or {@code null}: a tool result then
 *     counts as {@link AiDataClass.ToolResult}, and other messages as the request's
 *     {@linkplain ChatRequest#dataClass() data class}. The data sharing settings check every kind a request holds.
 */
public record ChatMessage(
        @NonNull Role role,
        @CheckForNull String text,
        @NonNull List<ToolCall> toolCalls,
        @CheckForNull String toolCallId,
        @CheckForNull String toolName,
        boolean error,
        @CheckForNull String dataClass) {

    /** Who a message is from. */
    public enum Role {
        USER,
        ASSISTANT,
        /** A tool's result, sent back to the model. */
        TOOL
    }

    public ChatMessage {
        Objects.requireNonNull(role, "role");
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        switch (role) {
            case USER -> Objects.requireNonNull(text, "text");
            case ASSISTANT -> {
                if (text == null && toolCalls.isEmpty()) {
                    throw new IllegalArgumentException("A model's message needs text or tool calls");
                }
            }
            case TOOL -> {
                Objects.requireNonNull(text, "text");
                Objects.requireNonNull(toolCallId, "toolCallId");
                Objects.requireNonNull(toolName, "toolName");
            }
        }
    }

    @NonNull
    public static ChatMessage user(@NonNull String text) {
        return new ChatMessage(Role.USER, text, List.of(), null, null, false, null);
    }

    /** An earlier answer of the model. */
    @NonNull
    public static ChatMessage assistant(@NonNull String text) {
        return new ChatMessage(Role.ASSISTANT, text, List.of(), null, null, false, null);
    }

    /** The model's reply, with the tool calls it asked for, to send back before their results. */
    @NonNull
    public static ChatMessage assistant(@NonNull ChatResponse response) {
        String text = response.text().isEmpty() && response.hasToolCalls() ? null : response.text();
        return new ChatMessage(Role.ASSISTANT, text, response.toolCalls(), null, null, false, null);
    }

    /** An earlier reply of the model with the tool calls it asked for, as a caller kept them. */
    @NonNull
    public static ChatMessage assistant(@CheckForNull String text, @NonNull List<ToolCall> toolCalls) {
        return new ChatMessage(Role.ASSISTANT, text, toolCalls, null, null, false, null);
    }

    /**
     * A tool's result, for a caller that keeps the call's ID and tool name rather than the {@link ToolCall}.
     *
     * @param error whether the call failed or was not allowed
     */
    @NonNull
    public static ChatMessage toolResult(
            @NonNull String toolCallId, @NonNull String toolName, @NonNull String result, boolean error) {
        return new ChatMessage(Role.TOOL, result, List.of(), toolCallId, toolName, error, null);
    }

    /** What a tool returned. */
    @NonNull
    public static ChatMessage toolResult(@NonNull ToolCall call, @NonNull String result) {
        return new ChatMessage(Role.TOOL, result, List.of(), call.id(), call.name(), false, null);
    }

    /** Why a tool call failed or was not made, for the model. */
    @NonNull
    public static ChatMessage toolError(@NonNull ToolCall call, @NonNull String message) {
        return new ChatMessage(Role.TOOL, message, List.of(), call.id(), call.name(), true, null);
    }

    /** This message, holding data of the kind given, such as {@link AiDataClass.BuildLog#get()}. */
    @NonNull
    public ChatMessage withDataClass(@CheckForNull AiDataClass dataClass) {
        return withDataClass(dataClass == null ? null : dataClass.getId());
    }

    /** This message, holding data of the kind with the {@linkplain AiDataClass#getId() ID} given. */
    @NonNull
    public ChatMessage withDataClass(@CheckForNull String dataClass) {
        return new ChatMessage(role, text, toolCalls, toolCallId, toolName, error, dataClass);
    }

    /** The text, or {@code ""} for a model's message that is only tool calls. */
    @NonNull
    @Restricted(NoExternalUse.class)
    public String content() {
        return text != null ? text : "";
    }

    /** This message with other text, as the data sharing settings mask it. */
    @Restricted(NoExternalUse.class)
    public ChatMessage withText(@CheckForNull String text) {
        return new ChatMessage(role, text, toolCalls, toolCallId, toolName, error, dataClass);
    }
}
