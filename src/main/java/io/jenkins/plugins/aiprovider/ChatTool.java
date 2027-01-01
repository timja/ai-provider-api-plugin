package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Map;
import java.util.regex.Pattern;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * A tool the model may call, offered with {@link ChatRequest.Builder#tool}. The model does not run it: it asks for
 * it in {@link ChatResponse#toolCalls()}, and the caller runs it and sends the result back.
 *
 * @param name what the model calls it by: letters, digits, {@code _} and {@code -}, at most 64, which every
 *     provider accepts
 * @param description what the tool does and when to use it, for the model
 * @param inputSchema the JSON schema of its arguments, a JSON object with {@code "type": "object"}
 */
public record ChatTool(
        @NonNull String name,
        @NonNull String description,
        @NonNull String inputSchema) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** The schema of a tool without arguments. */
    public static final String NO_ARGUMENTS = "{\"type\":\"object\",\"properties\":{}}";

    /**
     * @throws IllegalArgumentException if the name is not one every provider accepts, or the schema is not a JSON
     *     object
     */
    public ChatTool {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "A tool name must be 1 to 64 letters, digits, '_' or '-', not '" + name + "'");
        }
        description = description == null ? "" : description;
        inputSchema = inputSchema == null || inputSchema.isBlank() ? NO_ARGUMENTS : inputSchema;
        try {
            if (JSONObject.fromObject(inputSchema).isNullObject()) {
                throw new IllegalArgumentException("The schema of the tool " + name + " is not a JSON object");
            }
        } catch (JSONException e) {
            throw new IllegalArgumentException("The schema of the tool " + name + " is not a JSON object", e);
        }
    }

    /**
     * @param inputSchema the JSON schema of the arguments as maps and lists, such as an MCP tool's, or {@code null}
     *     for none
     */
    @NonNull
    public static ChatTool of(
            @NonNull String name, @NonNull String description, @CheckForNull Map<String, ?> inputSchema) {
        return new ChatTool(
                name,
                description,
                inputSchema == null
                        ? NO_ARGUMENTS
                        : JSONObject.fromObject(inputSchema).toString());
    }

    /** The schema as the providers send it. */
    @NonNull
    @Restricted(NoExternalUse.class)
    public JSONObject schema() {
        return JSONObject.fromObject(inputSchema);
    }
}
