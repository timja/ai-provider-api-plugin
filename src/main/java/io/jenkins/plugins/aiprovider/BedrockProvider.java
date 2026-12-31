package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;
import hudson.model.Item;
import hudson.util.FormValidation;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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

    private BedrockSigner signer() throws AiProviderException {
        if (getFolder() != null) {
            throw new AiProviderException(Messages.BedrockProvider_NotInFolders());
        }
        if (region == null) {
            throw new AiProviderException(Messages.BedrockProvider_RegionRequired());
        }
        String key = region + "|" + roleArn;
        Object s = signer;
        if (!(s instanceof BedrockSigner b) || !key.equals(signerKey)) {
            BedrockSigner created = new BedrockSigner(region, roleArn);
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
        JSONObject body = new JSONObject()
                .element(
                        "messages",
                        new JSONArray()
                                .element(new JSONObject()
                                        .element("role", "user")
                                        .element("content", text(request.user()))));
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
        return new ChatResponse(
                answer,
                getModel(),
                usage != null && usage.has("inputTokens") ? usage.getInt("inputTokens") : null,
                usage != null && usage.has("outputTokens") ? usage.getInt("outputTokens") : null,
                Duration.between(start, Instant.now()));
    }

    private static JSONArray text(String text) {
        return new JSONArray().element(new JSONObject().element("text", text));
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
                @QueryParameter String guardrailIdentifier,
                @QueryParameter String guardrailVersion,
                @QueryParameter Integer timeoutSeconds) {
            BedrockProvider p = in(new BedrockProvider(name, model, region), item);
            p.setUrl(url);
            p.setRoleArn(roleArn);
            p.setGuardrailIdentifier(guardrailIdentifier);
            p.setGuardrailVersion(guardrailVersion);
            p.setTimeoutSeconds(timeoutSeconds);
            return testConnection(p);
        }
    }
}
