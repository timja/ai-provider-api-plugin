package io.jenkins.plugins.aiprovider.provider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.jenkins.plugins.aiprovider.ChatMessage;
import io.jenkins.plugins.aiprovider.ChatTool;
import java.util.UUID;
import net.sf.json.JSONArray;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/** What the providers share to send tools, tool calls and tool results in their own formats. */
@Restricted(NoExternalUse.class)
public final class ToolJson {

    private ToolJson() {}

    /** The arguments of a call as a JSON object; empty if the model wrote something else. */
    @NonNull
    public static JSONObject object(@CheckForNull String json) {
        if (json == null || json.isBlank()) {
            return new JSONObject();
        }
        try {
            JSONObject o = JSONObject.fromObject(json);
            return o.isNullObject() ? new JSONObject() : o;
        } catch (JSONException | ClassCastException e) {
            return new JSONObject();
        }
    }

    /** The arguments of a call as the server gave them, a JSON object or a string holding one. */
    @NonNull
    public static String arguments(@CheckForNull Object value) {
        if (value instanceof JSONObject o && !o.isNullObject()) {
            return o.toString();
        }
        return value instanceof String s && !s.isBlank() ? s : "{}";
    }

    /** An ID for a call whose server gave none. */
    @NonNull
    public static String newId() {
        return "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    @NonNull
    public static String id(@CheckForNull String given) {
        return given == null || given.isBlank() ? newId() : given;
    }

    /** A tool result's text, which some servers reject when empty. */
    @NonNull
    public static String result(@NonNull ChatMessage m) {
        String text = m.content();
        return text.isEmpty() ? "(no output)" : text;
    }

    /** A tool result's text for servers with no error flag. */
    @NonNull
    public static String resultWithError(@NonNull ChatMessage m) {
        return m.error() ? "Error: " + result(m) : result(m);
    }

    /**
     * Adds a message with content blocks, merged into the one before if it has the same role, for servers that
     * want the roles to alternate.
     */
    public static void append(
            @NonNull JSONArray messages, @NonNull String role, @NonNull String key, @NonNull JSONArray blocks) {
        if (blocks.isEmpty()) {
            return;
        }
        if (!messages.isEmpty()) {
            JSONObject last = messages.getJSONObject(messages.size() - 1);
            if (role.equals(last.optString("role"))) {
                JSONArray merged = last.getJSONArray(key);
                merged.addAll(blocks);
                last.element(key, merged);
                return;
            }
        }
        messages.add(new JSONObject().element("role", role).element(key, blocks));
    }

    /** Tools in the OpenAI Chat Completions format, which Ollama uses too. */
    @NonNull
    public static JSONArray functions(@NonNull java.util.List<ChatTool> tools) {
        JSONArray a = new JSONArray();
        for (ChatTool t : tools) {
            JSONObject f = new JSONObject().element("name", t.name());
            if (!t.description().isEmpty()) {
                f.element("description", t.description());
            }
            f.element("parameters", t.schema());
            a.add(new JSONObject().element("type", "function").element("function", f));
        }
        return a;
    }
}
