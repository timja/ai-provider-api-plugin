# Writing a provider

AI Provider API comes with providers for Anthropic, OpenAI and OpenAI-compatible servers (Chat Completions or
Responses), Azure OpenAI and Microsoft Foundry, Amazon Bedrock, Google Gemini and Ollama. Another plugin can add
its own provider, for example for a company gateway with its own authentication. Administrators then configure it
on the AI page like a built-in one. Every plugin that calls a model can use it, and it gets the same limits, usage
records, data sharing settings, fallbacks and folder settings.

## The parts

A provider is an `AiProvider` with an `AiProviderDescriptor`:

```java
public class AcmeGatewayProvider extends AiProvider {

    private final String url;
    private final String credentialsId;

    @DataBoundConstructor
    public AcmeGatewayProvider(String name, String url, String model, String credentialsId) {
        super(name, model);
        this.url = Util.fixEmptyAndTrim(url);
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    public String getUrl() { return url; }
    public String getCredentialsId() { return credentialsId; }

    /** Whether prompts stay on infrastructure you control. The data sharing settings use it. */
    @Override
    public boolean isLocal() {
        return Endpoints.isPrivate(url);
    }

    /** Where requests go, for the allowed endpoints in the data sharing settings. */
    @Override
    public URI endpoint() {
        return URI.create(url);
    }

    @NonNull
    @Override
    protected ChatResponse sendChat(@NonNull ChatRequest request) throws IOException, InterruptedException {
        String key = AiCredentials.secretText(credentialsId);
        JSONObject body = new JSONObject()
                .element("model", getModel())
                .element("system", request.system())
                .element("prompt", request.user());
        Instant start = Instant.now();
        AiHttp.Response r = AiHttp.exchange(
                "Acme gateway", URI.create(url + "/v1/chat"), Map.of("X-Api-Key", key), body, getTimeout());
        rememberServerLimits(r.headers());
        JSONObject json = r.json();
        return new ChatResponse(
                json.getString("text"),
                json.optString("model", null),
                json.optInt("input_tokens"),
                json.optInt("output_tokens"),
                Duration.between(start, Instant.now()));
    }

    @NonNull
    @Override
    public List<String> listModels() throws IOException, InterruptedException {
        return List.of(); // or ask the server; an empty list skips the model check of Test connection
    }

    @Extension
    @Symbol("acmeGateway")
    public static class DescriptorImpl extends AiProviderDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return "Acme gateway";
        }

        @POST
        public FormValidation doTestConnection(
                @AncestorInPath Item item,
                @QueryParameter String name,
                @QueryParameter String url,
                @QueryParameter String model,
                @QueryParameter String credentialsId,
                @QueryParameter Integer timeoutSeconds) {
            AcmeGatewayProvider p = in(new AcmeGatewayProvider(name, url, model, credentialsId), item);
            p.setTimeoutSeconds(timeoutSeconds);
            return testConnection(p);
        }
    }
}
```

And a `config.jelly` next to it that starts with the shared name field and ends with the shared limits:

```xml
<?jelly escape-by-default='true'?>
<j:jelly xmlns:j="jelly:core" xmlns:st="jelly:stapler" xmlns:f="/lib/form" xmlns:c="/lib/credentials">
  <st:include page="name.jelly" class="io.jenkins.plugins.aiprovider.AiProvider" />
  <f:entry title="${%URL}" field="url"><f:textbox /></f:entry>
  <f:entry title="${%API key}" field="credentialsId"><c:select /></f:entry>
  <f:entry title="${%Model}" field="model"><f:textbox /></f:entry>
  <f:advanced>
    <st:include page="timeout.jelly" class="io.jenkins.plugins.aiprovider.AiProvider" />
    <st:include page="limits.jelly" class="io.jenkins.plugins.aiprovider.AiProvider" />
  </f:advanced>
  <f:validateButton title="${%Test connection}" progress="${%Testing…}" method="testConnection"
                    with="name,url,model,credentialsId,timeoutSeconds" />
</j:jelly>
```

The `@Symbol` is the provider's key in Configuration as Code:

```yaml
ai:
  providers:
    - acmeGateway:
        name: "acme"
        url: "https://gateway.acme.example"
        model: "acme-large"
        credentialsId: "acme-key"
```

## Rules

- **Implement `sendChat`, never override `chat`.** `AiProvider.chat` applies the provider's switch, budgets,
  quotas and concurrency limit, the data sharing settings and masking, records usage, and sets the folder context
  for credentials; then it calls `sendChat`. Plugins call `chat` or `AiProviders.chat`.
- **Look credentials up with `AiCredentials`, never `CredentialsProvider` directly.** `AiCredentials.secretText`,
  `AiCredentials.get` and `AiCredentials.find` resolve the ID where the provider is used: in a folder's providers,
  among the credentials that folder's jobs can use; on the AI page, the credentials of the job or build the request
  is about first, then global ones. The descriptor's `doFillCredentialsIdItems` lists Secret text credentials in the
  same places; call `credentialsItems(item, credentialsId, …types)` from an override to list other types.
- **Send HTTP through `AiHttp`.** It uses the Jenkins proxy, checks the data sharing settings before connecting,
  retries 429, 503 and 529 replies with backoff and `retry-after`, turns refusals into `AiLimitException` (shown as
  skipped, not failed) and other errors into `AiProviderException` with the server's message. `AiHttp.postForm`
  sends OAuth token requests; `AiHttp.exchange` with a content type and a string body sends a body you have signed,
  and `AiHttp.jsonText` gives the exact text sent for a `JSONObject`.
- **Report the server's limits** with `rememberServerLimits(response.headers())`, so the View usage dialog shows
  them.
- **Use `in(provider, item)` in form methods.** It places a provider being edited in the folder whose form it is,
  so that Test connection, the model list and the credentials list look in that folder, and checks Item/Configure
  there instead of Overall/Administer.
- **Say where requests go** with `endpoint()` and `isLocal()`. A provider whose `endpoint()` is `null` cannot be
  used while the data sharing settings list allowed endpoints.
- **A provider that uses the controller's own identity** rather than credentials looked up where it is used, such
  as a cloud role, returns false from `AiProviderDescriptor.isApplicableToFolders()`, and refuses in `sendChat` when
  `getFolder()` is not `null`. Folders then cannot define it.
- **Throw `AiProviderException`** with a message for the user when the server refuses or answers something
  unusable. Never fail a build for an `AiLimitException`.

## Optional dependencies

A provider that needs a library from another plugin, such as a cloud SDK, keeps that library out of the provider
class itself: reference it only from a helper class, mark the dependency `<optional>true</optional>`, and register
the descriptor with `@OptionalExtension(requirePlugins = "…")` from the variant plugin. The Amazon Bedrock provider
does this with the AWS SDK plugin (`BedrockSigner`), and the Azure OpenAI provider with the Azure Credentials plugin
(`AzureEntraToken`, loaded only when that plugin is installed).

## Testing

Point the provider at a local HTTP server that answers fixed JSON, such as `com.sun.net.httpserver.HttpServer`, and
assert on the request it received. `ThirdPartyProviderTest` in this repository is a complete example, including a
folder credential that takes precedence over a global one with the same ID.
