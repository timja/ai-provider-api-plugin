package io.jenkins.plugins.aiprovider.provider.bedrock;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;
import hudson.model.Item;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiProvider;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.ChatMessage;
import io.jenkins.plugins.aiprovider.ChatRequest;
import io.jenkins.plugins.aiprovider.ChatResponse;
import io.jenkins.plugins.aiprovider.ChatTool;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.ToolCall;
import io.jenkins.plugins.aiprovider.policy.Endpoints;
import io.jenkins.plugins.aiprovider.provider.ToolJson;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.variant.OptionalExtension;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * A model in Amazon Bedrock, through the Converse API, signed with the controller's AWS identity: the default
 * credentials chain (environment, profile, web identity such as EKS service accounts, ECS or EC2 instance role), or
 * a role assumed with it. Needs the AWS SDK plugin ({@code aws-java-sdk2-core}).
 *
 * <p>As the identity is the controller's, only an administrator can define the provider, under Manage Jenkins › AI;
 * folders cannot.</p>
 */
public class BedrockProvider extends AiProvider {

    static final String AWS_SDK_PLUGIN = "aws-java-sdk2-core";
    static final int DEFAULT_MAX_TOKENS = 4096;
    private static final String ROLE_ARN = "arn:aws[a-zA-Z-]*:iam::\\d{12}:role/.+";
    private static final String GUARDRAIL_ID =
            "[a-z0-9]+|arn:aws(-[^:]+)?:bedrock:[a-z0-9-]{1,20}:\\d{12}:guardrail/[a-z0-9]+";
    private static final String GUARDRAIL_VERSION = "[1-9]\\d{0,7}|DRAFT";

    private final String region;
    private String url;
    private String roleArn;
    private String credentialsId;
    private String guardrailIdentifier;
    private String guardrailVersion;

    private transient volatile Object signer;
    private transient volatile String signerKey;

    /**
     * @param model a model ID or inference profile, such as {@code eu.anthropic.claude-sonnet-4-6}
     * @param region the AWS region, such as {@code eu-west-1}
     */
    @DataBoundConstructor
    public BedrockProvider(String name, String model, String region) {
        super(name, model);
        this.region = Util.fixEmptyAndTrim(region);
    }

    public String getRegion() {
        return region;
    }

    /** The Bedrock Runtime endpoint, such as a VPC endpoint; the region's if not set. */
    public String getUrl() {
        return url;
    }

    @DataBoundSetter
    public void setUrl(String url) {
        this.url = Util.fixEmptyAndTrim(url);
    }

    /** An IAM role to assume with the controller's identity, or {@code null} to use that identity itself. */
    public String getRoleArn() {
        return roleArn;
    }

    @DataBoundSetter
    public void setRoleArn(String roleArn) {
        this.roleArn = Util.fixEmptyAndTrim(roleArn);
    }

    /**
     * An AWS credential of the AWS Credentials plugin to sign with, or to assume {@link #getRoleArn()} with;
     * {@code null} for the controller's identity from the default credentials chain.
     */
    @Override
    public String getCredentialsId() {
        return credentialsId;
    }

    /** The AWS identity: the credential, or the controller's, and the role assumed with it. */
    @Override
    protected String identityKey() {
        return credentialsId + "|" + roleArn;
    }

    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    public String getGuardrailIdentifier() {
        return guardrailIdentifier;
    }

    @DataBoundSetter
    public void setGuardrailIdentifier(String guardrailIdentifier) {
        this.guardrailIdentifier = Util.fixEmptyAndTrim(guardrailIdentifier);
    }

    public String getGuardrailVersion() {
        return guardrailVersion;
    }

    @DataBoundSetter
    public void setGuardrailVersion(String guardrailVersion) {
        this.guardrailVersion = Util.fixEmptyAndTrim(guardrailVersion);
    }

    String root() {
        if (url != null) {
            String u = Endpoints.stripTrailingSlashes(url);
            return u.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*") ? u : "https://" + u;
        }
        if (region == null) {
            throw new IllegalArgumentException(Messages.BedrockProvider_RegionRequired());
        }
        return "https://bedrock-runtime." + region + ".amazonaws.com";
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    @Override
    public URI endpoint() {
        return url == null && region == null ? null : URI.create(root());
    }

    /**
     * The AWS credential to use, an {@code AwsCredentialsProvider}, or {@code null} for the controller's identity.
     * Typed as {@link Object} so that this class loads without the AWS Credentials plugin.
     */
    @CheckForNull
    private Object identity() throws AiProviderException {
        if (credentialsId == null) {
            return null;
        }
        Jenkins j = Jenkins.getInstanceOrNull();
        if (j == null || j.getPlugin(BedrockAwsCredentials.PLUGIN) == null) {
            throw new AiProviderException(Messages.BedrockProvider_AwsCredentialsNotInstalled(credentialsId));
        }
        return BedrockAwsCredentials.find(credentialsId);
    }

    private BedrockSigner signer() throws AiProviderException {
        if (getFolder() != null) {
            throw new AiProviderException(Messages.BedrockProvider_NotInFolders());
        }
        if (region == null) {
            throw new AiProviderException(Messages.BedrockProvider_RegionRequired());
        }
        Object identity = identity();
        // The credential object changes when an administrator edits it.
        String key = region + "|" + roleArn + "|" + credentialsId + "|" + System.identityHashCode(identity);
        Object s = signer;
        if (!(s instanceof BedrockSigner b) || !key.equals(signerKey)) {
            BedrockSigner created = new BedrockSigner(region, roleArn, identity);
            signer = created;
            signerKey = key;
            return created;
        }
        return b;
    }

    @NonNull
    @Override
    protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
        if ((guardrailIdentifier == null) != (guardrailVersion == null)) {
            // Dropping half a guardrail would send unguarded requests.
            throw new AiProviderException(Messages.BedrockProvider_IncompleteGuardrail());
        }
        JSONObject body = new JSONObject().element("messages", messages(request));
        if (!request.tools().isEmpty()) {
            JSONArray tools = new JSONArray();
            for (ChatTool t : request.tools()) {
                JSONObject spec = new JSONObject().element("name", t.name());
                if (!t.description().isEmpty()) {
                    spec.element("description", t.description());
                }
                spec.element("inputSchema", new JSONObject().element("json", t.schema()));
                tools.add(new JSONObject().element("toolSpec", spec));
            }
            body.element("toolConfig", new JSONObject().element("tools", tools));
        }
        if (request.system() != null) {
            body.element("system", text(request.system()));
        }
        Integer maxTokens = request.maxOutputTokens();
        JSONObject inference =
                new JSONObject().element("maxTokens", maxTokens != null ? maxTokens : DEFAULT_MAX_TOKENS);
        if (request.temperature() != null) {
            inference.element("temperature", request.temperature());
        }
        body.element("inferenceConfig", inference);
        if (guardrailIdentifier != null) {
            body.element(
                    "guardrailConfig",
                    new JSONObject()
                            .element("guardrailIdentifier", guardrailIdentifier)
                            .element("guardrailVersion", guardrailVersion)
                            .element("trace", "enabled"));
        }
        URI uri = URI.create(root() + "/model/" + URLEncoder.encode(getModel(), StandardCharsets.UTF_8) + "/converse");
        String text = AiHttp.jsonText(body);
        Map<String, String> headers = signer().sign(uri, "bedrock", text);
        Instant start = Instant.now();
        JSONObject r = AiHttp.exchange("Amazon Bedrock", uri, headers, "application/json", text, getTimeout())
                .json();
        String answer = answer(r);
        if ("guardrail_intervened".equals(r.optString("stopReason")) && blocked(r)) {
            throw new AiProviderException(
                    answer.isBlank()
                            ? Messages.BedrockProvider_Blocked()
                            : Messages.BedrockProvider_BlockedSaid(answer.strip()));
        }
        JSONObject usage = r.optJSONObject("usage");
        List<ToolCall> calls = toolCalls(r);
        ChatResponse.StopReason stop = switch (r.optString("stopReason", "")) {
            case "end_turn" -> ChatResponse.StopReason.END_TURN;
            case "tool_use" -> ChatResponse.StopReason.TOOL_USE;
            case "max_tokens", "model_context_window_exceeded" -> ChatResponse.StopReason.MAX_TOKENS;
            case "", "null" -> null;
            default -> ChatResponse.StopReason.OTHER;
        };
        return new ChatResponse(
                answer,
                getModel(),
                usage != null && usage.has("inputTokens") ? usage.getInt("inputTokens") : null,
                usage != null && usage.has("outputTokens") ? usage.getInt("outputTokens") : null,
                Duration.between(start, Instant.now()),
                calls,
                stop);
    }

    @Override
    public boolean supportsConversations() {
        return true;
    }

    /** The Converse API can; some models cannot, and Bedrock rejects tools for those. */
    @Override
    public boolean supportsTools() {
        return true;
    }

    /**
     * The conversation as Converse messages: the model's tool calls as {@code toolUse} blocks, and tool results as
     * {@code toolResult} blocks of a user message.
     */
    static JSONArray messages(ChatRequest request) {
        JSONArray messages = new JSONArray();
        for (ChatMessage m : request.messages()) {
            JSONArray blocks = new JSONArray();
            switch (m.role()) {
                case USER -> blocks = text(m.content());
                case ASSISTANT -> {
                    if (!m.content().isEmpty()) {
                        blocks = text(m.content());
                    }
                    for (ToolCall c : m.toolCalls()) {
                        blocks.add(new JSONObject()
                                .element(
                                        "toolUse",
                                        new JSONObject()
                                                .element("toolUseId", c.id())
                                                .element("name", c.name())
                                                .element("input", ToolJson.object(c.arguments()))));
                    }
                }
                case TOOL -> {
                    JSONObject result = new JSONObject()
                            .element("toolUseId", m.toolCallId())
                            .element("content", text(ToolJson.result(m)));
                    if (m.error()) {
                        result.element("status", "error");
                    }
                    blocks.add(new JSONObject().element("toolResult", result));
                }
            }
            ToolJson.append(messages, m.role() == ChatMessage.Role.ASSISTANT ? "assistant" : "user", "content", blocks);
        }
        return messages;
    }

    private static List<ToolCall> toolCalls(JSONObject r) {
        List<ToolCall> calls = new ArrayList<>();
        JSONObject output = r.optJSONObject("output");
        JSONObject message = output != null ? output.optJSONObject("message") : null;
        JSONArray content = message != null ? message.optJSONArray("content") : null;
        if (content != null) {
            for (Object o : content) {
                if (o instanceof JSONObject block && block.optJSONObject("toolUse") != null) {
                    JSONObject use = block.getJSONObject("toolUse");
                    calls.add(new ToolCall(
                            ToolJson.id(use.optString("toolUseId", null)),
                            use.optString("name", ""),
                            ToolJson.arguments(use.opt("input"))));
                }
            }
        }
        return calls;
    }

    private static JSONArray text(String text) {
        JSONArray a = new JSONArray();
        a.add(new JSONObject().element("text", text));
        return a;
    }

    private static String answer(JSONObject r) {
        JSONObject output = r.optJSONObject("output");
        JSONObject message = output != null ? output.optJSONObject("message") : null;
        JSONArray content = message != null ? message.optJSONArray("content") : null;
        StringBuilder text = new StringBuilder();
        if (content != null) {
            for (Object o : content) {
                if (o instanceof JSONObject block && block.has("text")) {
                    text.append(block.optString("text", ""));
                }
            }
        }
        return text.toString();
    }

    /**
     * Whether the guardrail replaced the answer. A guardrail that only masked sensitive values left a usable one;
     * any other intervention, or one the trace does not explain, did not.
     */
    static boolean blocked(JSONObject r) {
        String trace = String.valueOf(r.opt("trace"));
        return trace.contains("\"BLOCKED\"") || !trace.contains("\"ANONYMIZED\"");
    }

    /** Bedrock lists models on another API; Test connection checks the configured one by calling it. */
    @NonNull
    @Override
    public List<String> listModels() {
        return List.of();
    }

    @NonNull
    @Override
    public List<String> suggestedModels() {
        return List.of("eu.anthropic.claude-sonnet-4-6", "us.anthropic.claude-sonnet-4-6", "amazon.nova-pro-v1:0");
    }

    @OptionalExtension(requirePlugins = AWS_SDK_PLUGIN)
    @Symbol("bedrock")
    public static class DescriptorImpl extends AiProviderDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.BedrockProvider_DisplayName();
        }

        @Override
        public boolean isApplicableToFolders() {
            return false;
        }

        /** AWS credentials, if the AWS Credentials plugin is installed; only administrators see them. */
        @POST
        @Override
        public ListBoxModel doFillCredentialsIdItems(@AncestorInPath Item item, @QueryParameter String credentialsId) {
            Jenkins j = Jenkins.get();
            if (j.getPlugin(BedrockAwsCredentials.PLUGIN) == null) {
                ListBoxModel m = new ListBoxModel();
                m.add(Messages.BedrockProvider_DefaultIdentity(), "");
                return m;
            }
            ListBoxModel m = BedrockAwsCredentials.items(item, credentialsId);
            if (!m.isEmpty() && m.get(0).value.isEmpty()) {
                m.get(0).name = Messages.BedrockProvider_DefaultIdentity();
            }
            return m;
        }

        @POST
        public FormValidation doCheckRegion(@QueryParameter String value, @QueryParameter String url) {
            return Util.fixEmptyAndTrim(value) == null
                    ? FormValidation.error(Messages.BedrockProvider_RegionRequired())
                    : FormValidation.ok();
        }

        @POST
        public FormValidation doCheckRoleArn(@QueryParameter String value) {
            String v = Util.fixEmptyAndTrim(value);
            return v == null || v.matches(ROLE_ARN)
                    ? FormValidation.ok()
                    : FormValidation.error(Messages.BedrockProvider_BadRoleArn());
        }

        @POST
        public FormValidation doCheckGuardrailIdentifier(
                @QueryParameter String value, @QueryParameter String guardrailVersion) {
            return checkGuardrail(value, guardrailVersion, GUARDRAIL_ID, Messages.BedrockProvider_BadGuardrailId());
        }

        @POST
        public FormValidation doCheckGuardrailVersion(
                @QueryParameter String value, @QueryParameter String guardrailIdentifier) {
            return checkGuardrail(
                    value, guardrailIdentifier, GUARDRAIL_VERSION, Messages.BedrockProvider_BadGuardrailVersion());
        }

        private static FormValidation checkGuardrail(
                @CheckForNull String value, @CheckForNull String other, String pattern, String bad) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return Util.fixEmptyAndTrim(other) == null
                        ? FormValidation.ok()
                        : FormValidation.error(Messages.BedrockProvider_IncompleteGuardrail());
            }
            return v.matches(pattern) ? FormValidation.ok() : FormValidation.error(bad);
        }

        @POST
        public FormValidation doTestConnection(
                @AncestorInPath Item item,
                @QueryParameter String name,
                @QueryParameter String model,
                @QueryParameter String region,
                @QueryParameter String url,
                @QueryParameter String roleArn,
                @QueryParameter String credentialsId,
                @QueryParameter String guardrailIdentifier,
                @QueryParameter String guardrailVersion,
                @QueryParameter Integer timeoutSeconds) {
            BedrockProvider p = in(new BedrockProvider(name, model, region), item);
            p.setUrl(url);
            p.setRoleArn(roleArn);
            p.setCredentialsId(credentialsId);
            p.setGuardrailIdentifier(guardrailIdentifier);
            p.setGuardrailVersion(guardrailVersion);
            p.setTimeoutSeconds(timeoutSeconds);
            return testConnection(p);
        }
    }
}
