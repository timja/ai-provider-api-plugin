package io.jenkins.plugins.aiprovider;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;
import hudson.util.FormValidation;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import net.sf.json.JSONObject;

/**
 * Workload identity federation: an OIDC identity token from Jenkins is exchanged for a short-lived
 * Anthropic access token, so no API key is stored.
 *
 * @see <a href="https://platform.claude.com/docs/en/manage-claude/workload-identity-federation">Workload Identity Federation</a>
 */
final class AnthropicFederation {

    /** The audience Anthropic expects in identity tokens. */
    public static final String AUDIENCE = "https://api.anthropic.com";

    static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer";
    /** Exchange again this long before the access token expires. */
    static final Duration REFRESH_MARGIN = Duration.ofSeconds(120);

    static final Pattern RULE_ID = Pattern.compile("fdrl_[A-Za-z0-9]+");
    static final Pattern SERVICE_ACCOUNT_ID = Pattern.compile("svac_[A-Za-z0-9]+");
    static final Pattern WORKSPACE_ID = Pattern.compile("wrkspc_[A-Za-z0-9]+");
    static final Pattern ORGANIZATION_ID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final String identityTokenCredentialsId;
    private final String federationRuleId;
    private final String organizationId;
    private final String serviceAccountId;
    private final String workspaceId;
    /** The API the identity token is exchanged with: the credential's, never a provider's. */
    private final String root;

    private record Cached(String token, Instant refreshAt) {}

    private volatile Cached cached;

    volatile Clock clock = Clock.systemUTC();

    /**
     * The exchanges by credential: where it is stored, such as {@code global} or a folder's full name, and its
     * {@linkplain AnthropicWorkloadIdentityCredentials#fingerprint() settings}, so that two credentials never share an
     * access token, even with the same ID.
     */
    static final Map<String, AnthropicFederation> EXCHANGES = new ConcurrentHashMap<>();

    /**
     * The token exchange for a credential found in the current {@link Secrets} context, shared so its access token
     * is reused across providers and calls.
     */
    static AnthropicFederation of(AnthropicWorkloadIdentityCredentials c) {
        String fingerprint = c.fingerprint();
        String where = Secrets.storeOf(
                c,
                other -> other instanceof AnthropicWorkloadIdentityCredentials w
                        && fingerprint.equals(w.fingerprint()));
        return EXCHANGES.computeIfAbsent(
                where + "\u0000" + fingerprint,
                k -> new AnthropicFederation(
                        c.getIdentityTokenCredentialsId(),
                        c.getFederationRuleId(),
                        c.getOrganizationId(),
                        c.getServiceAccountId(),
                        c.getWorkspaceId(),
                        c.apiRoot()));
    }

    AnthropicFederation(
            String identityTokenCredentialsId,
            String federationRuleId,
            String organizationId,
            String serviceAccountId,
            String workspaceId,
            String root) {
        this.identityTokenCredentialsId = identityTokenCredentialsId;
        this.federationRuleId = federationRuleId;
        this.organizationId = organizationId;
        this.serviceAccountId = serviceAccountId;
        this.workspaceId = workspaceId;
        this.root = root;
    }

    /** A valid access token, exchanging a fresh identity token when the cached one is close to expiry. */
    @NonNull
    String accessToken(@NonNull Duration timeout) throws IOException, InterruptedException {
        Instant now = clock.instant();
        Cached c = cached;
        if (c != null && now.isBefore(c.refreshAt())) {
            return c.token();
        }
        if (identityTokenCredentialsId == null || federationRuleId == null || organizationId == null) {
            throw new AiProviderException(Messages.AnthropicFederation_Incomplete());
        }
        // Each lookup mints a new identity token, so no token is presented twice.
        String jwt = Secrets.apiKey(identityTokenCredentialsId);
        JSONObject body = new JSONObject()
                .element("grant_type", GRANT_TYPE)
                .element("assertion", jwt)
                .element("federation_rule_id", federationRuleId)
                .element("organization_id", organizationId);
        if (serviceAccountId != null) {
            body.element("service_account_id", serviceAccountId);
        }
        if (workspaceId != null) {
            body.element("workspace_id", workspaceId);
        }
        JSONObject r;
        try {
            r = AiHttp.post(URI.create(root + "/v1/oauth/token"), Map.of(), body, timeout);
        } catch (AiProviderException e) {
            if (e.getStatus() == 401) {
                throw new AiProviderException(Messages.AnthropicFederation_Denied(), 401, e);
            }
            throw e;
        }
        String token = r.optString("access_token", "");
        if (token.isEmpty()) {
            throw new AiProviderException(Messages.AnthropicFederation_NoToken());
        }
        cached = new Cached(token, now.plusSeconds(r.optLong("expires_in", 60)).minus(REFRESH_MARGIN));
        return token;
    }

    static FormValidation check(@CheckForNull String value, Pattern pattern, boolean required, String message) {
        String v = Util.fixEmptyAndTrim(value);
        if (v == null) {
            return required ? FormValidation.error(Messages.AnthropicFederation_Required()) : FormValidation.ok();
        }
        return pattern.matcher(v).matches() ? FormValidation.ok() : FormValidation.error(message);
    }
}
