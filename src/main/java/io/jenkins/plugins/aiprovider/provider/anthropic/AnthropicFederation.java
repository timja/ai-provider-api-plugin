package io.jenkins.plugins.aiprovider.provider.anthropic;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;
import hudson.util.FormValidation;
import io.jenkins.plugins.aiprovider.AiHttp;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.Messages;
import io.jenkins.plugins.aiprovider.Secrets;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import net.sf.json.JSONObject;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Workload identity federation: an OIDC identity token from Jenkins is exchanged for a short-lived
 * Anthropic access token, so no API key is stored.
 *
 * @see <a href="https://platform.claude.com/docs/en/manage-claude/workload-identity-federation">Workload Identity Federation</a>
 */
@Restricted(NoExternalUse.class)
public final class AnthropicFederation {

    /** The audience Anthropic expects in identity tokens. */
    public static final String AUDIENCE = "https://api.anthropic.com";

    public static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer";
    /** Exchange again this long before the access token expires. */
    public static final Duration REFRESH_MARGIN = Duration.ofSeconds(120);

    public static final Pattern RULE_ID = Pattern.compile("fdrl_[A-Za-z0-9]+");
    public static final Pattern SERVICE_ACCOUNT_ID = Pattern.compile("svac_[A-Za-z0-9]+");
    public static final Pattern WORKSPACE_ID = Pattern.compile("wrkspc_[A-Za-z0-9]+");
    public static final Pattern ORGANIZATION_ID =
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

    public volatile Clock clock = Clock.systemUTC();

    /**
     * The exchanges by credential: where it is stored, such as {@code global} or a folder's full name, and its
     * {@linkplain AnthropicWorkloadIdentityCredentials#fingerprint() settings}, so that two credentials never share an
     * access token, even with the same ID.
     */
    public static final Map<String, AnthropicFederation> EXCHANGES = new ConcurrentHashMap<>();

    /** Where a credential is stored. */
    public static final String GLOBAL = "global";

    /**
     * Where a credential found in the current {@link Secrets} context is stored, and the API it may be used with.
     *
     * @param where {@link #GLOBAL} for Jenkins' own store, else a folder or other store
     * @param root the API the identity token is exchanged with
     * @param allowOther whether providers on other servers may use the access token
     */
    public record Api(@NonNull String where, @NonNull String root, boolean allowOther) {

        /** Whether the credential is stored in Jenkins' own store, where its API settings are honoured. */
        public boolean atRoot() {
            return GLOBAL.equals(where);
        }
    }

    /**
     * The API a credential may be used with. Its API URL and whether other API URLs are allowed only count for a
     * credential stored in Jenkins' own store, which only administrators can change: anywhere else, such as a
     * folder, it is the Anthropic API alone, so whoever can add credentials there cannot send identity tokens
     * elsewhere.
     */
    public static Api api(AnthropicWorkloadIdentityCredentials c) {
        String fingerprint = c.fingerprint();
        String where = Secrets.storeOf(
                c,
                other ->
                        other instanceof AnthropicWorkloadIdentityCredentials w && fingerprint.equals(w.fingerprint()));
        return GLOBAL.equals(where)
                ? new Api(where, c.apiRoot(), c.isAllowOtherBaseUrls())
                : new Api(where, AnthropicProvider.root(null), false);
    }

    /** The token exchange for a credential found in the current {@link Secrets} context. */
    public static AnthropicFederation of(AnthropicWorkloadIdentityCredentials c) {
        return of(c, api(c));
    }

    /**
     * The token exchange for a credential, shared so its access token is reused across providers and calls.
     *
     * @param api from {@link #api}
     */
    public static AnthropicFederation of(AnthropicWorkloadIdentityCredentials c, Api api) {
        return EXCHANGES.computeIfAbsent(
                api.where() + "\u0000" + c.fingerprint() + "\u0000" + api.root(),
                k -> new AnthropicFederation(
                        c.getIdentityTokenCredentialsId(),
                        c.getFederationRuleId(),
                        c.getOrganizationId(),
                        c.getServiceAccountId(),
                        c.getWorkspaceId(),
                        api.root()));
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
    public String accessToken(@NonNull Duration timeout) throws IOException, InterruptedException {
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

    public static FormValidation check(@CheckForNull String value, Pattern pattern, boolean required, String message) {
        String v = Util.fixEmptyAndTrim(value);
        if (v == null) {
            return required ? FormValidation.error(Messages.AnthropicFederation_Required()) : FormValidation.ok();
        }
        return pattern.matcher(v).matches() ? FormValidation.ok() : FormValidation.error(message);
    }
}
