package io.jenkins.plugins.aiprovider.provider.azure;

import com.azure.core.credential.TokenRequestContext;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.microsoft.azure.util.AzureBaseCredentials;
import com.microsoft.azure.util.AzureCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Item;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.aiprovider.AiCredentials;
import io.jenkins.plugins.aiprovider.AiProviderDescriptor;
import io.jenkins.plugins.aiprovider.AiProviderException;
import io.jenkins.plugins.aiprovider.Messages;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;

/**
 * Microsoft Entra tokens for Azure OpenAI, issued to a managed identity or service principal of the Azure Credentials
 * plugin. Only loaded when that plugin is installed.
 */
final class AzureEntraToken {

    // The audiences of the Azure SDK's AzureOpenAIAudience.
    private static final String SCOPE = "https://cognitiveservices.azure.com/.default";
    private static final String US_GOVERNMENT_SCOPE = "https://cognitiveservices.azure.us/.default";
    private static final String US_GOVERNMENT = "Azure US Government";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    /** Only domains where Microsoft runs the server. On {@code *.azure-api.net}, for example, anyone can. */
    private static final List<String> AZURE_DOMAINS = List.of(
            ".openai.azure.com",
            ".cognitiveservices.azure.com",
            ".services.ai.azure.com",
            ".openai.azure.us",
            ".cognitiveservices.azure.us",
            ".services.ai.azure.us");

    private AzureEntraToken() {}

    /** The Azure Credentials plugin's credential with that ID, or {@code null} if there is none. */
    @CheckForNull
    static StandardCredentials find(@NonNull String id) {
        return AiCredentials.find(id, AzureBaseCredentials.class);
    }

    /** Secret text credentials and those of the Azure Credentials plugin, to pick from. */
    static ListBoxModel credentialsItems(@CheckForNull Item item, String credentialsId) {
        return AiProviderDescriptor.credentialsItems(
                item, credentialsId, StringCredentials.class, AzureBaseCredentials.class);
    }

    /** Whether a token may be sent there: whoever configures a folder's provider chooses its endpoint. */
    static boolean isAzureEndpoint(@NonNull URI endpoint) {
        String host = endpoint.getHost();
        return "https".equalsIgnoreCase(endpoint.getScheme())
                && host != null
                && AZURE_DOMAINS.stream().anyMatch(host.toLowerCase(Locale.ROOT)::endsWith);
    }

    @NonNull
    static String request(@NonNull StandardCredentials credentials, @NonNull URI endpoint) throws AiProviderException {
        if (!isAzureEndpoint(endpoint)) {
            throw new AiProviderException(Messages.AzureOpenAiProvider_NotAzure(credentials.getId()));
        }
        AzureBaseCredentials identity = (AzureBaseCredentials) credentials;
        boolean usGovernment = US_GOVERNMENT.equalsIgnoreCase(identity.getAzureEnvironmentName());
        TokenRequestContext request = new TokenRequestContext().addScopes(usGovernment ? US_GOVERNMENT_SCOPE : SCOPE);
        try {
            return AzureCredentials.getTokenCredential(identity)
                    .getToken(request)
                    .blockOptional(TIMEOUT)
                    .orElseThrow()
                    .getToken();
        } catch (RuntimeException e) {
            throw new AiProviderException(
                    Messages.AzureOpenAiProvider_NoToken(
                            credentials.getId(), rootCause(e).getMessage()),
                    -1,
                    e);
        }
    }

    /** The Azure SDK only says "see inner exception". */
    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }
}
