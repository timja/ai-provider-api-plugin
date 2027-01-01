# Writing a provider

AI Provider API comes with providers for Anthropic, OpenAI and OpenAI-compatible servers (Chat Completions or
Responses), Azure OpenAI and Microsoft Foundry, Amazon Bedrock, Google Gemini and Ollama. Another plugin can add
its own provider, for example for a company gateway with its own authentication. Administrators then configure it
on the AI page like a built-in one. Every plugin that calls a model can use it, and it gets the same limits, usage
records, data sharing settings, fallbacks and folder settings.

## The parts

A provider is an `AiProvider` with an `AiProviderDescriptor`, both in `io.jenkins.plugins.aiprovider`, as are
`AiHttp`, `AiCredentials` and the request and response types. `Endpoints` is in `io.jenkins.plugins.aiprovider.policy`.
The built-in providers, in `io.jenkins.plugins.aiprovider.provider.<vendor>`, are examples:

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
  models:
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
  skipped, not failed) and other errors into `AiProviderException` with the status and the server's error message.
  The rest of a reply is only logged, at FINE, and Test connection shows the status alone. It refuses link-local and
  unspecified addresses, such as cloud metadata services. `AiHttp.postForm`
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

## Conversations and tool calling

A `ChatRequest` holds the system prompt and `messages()`, the conversation in order: `USER` messages, `ASSISTANT`
messages with their `toolCalls()`, and `TOOL` results that quote a call's `toolCallId()` and `toolName()`, with
`error()` set for a failed call. `tools()` lists the `ChatTool`s the model may call: a name, a description and a
JSON schema as text (`ChatTool.schema()` parses it). `user()` is the last user message, for a provider that only
sends one.

A provider that sends the whole conversation overrides `supportsConversations()` to return true. One that does
not gets a request whose single user message holds the conversation as text, so it keeps working.

A provider that can call tools overrides `supportsTools()` to return true, sends `tools()` in its server's format,
and maps the server's reply onto `ChatResponse`:

```java
return new ChatResponse(text, model, inputTokens, outputTokens, duration, toolCalls, stopReason);
```

with a `ToolCall(id, name, argumentsJson)` for each call the model asked for, and `StopReason.TOOL_USE` when it is
waiting for them (`END_TURN`, `MAX_TOKENS` and `OTHER` otherwise). If the server gives no call IDs, make them up,
and send them back with the results. Data the server needs back with a call, such as Gemini's thought signature, goes
in `ToolCall.signature()`.
A request with tools sent to a provider that returns false is refused with an `AiToolsNotSupportedException`,
and `AiProviders.chat` moves on to the next provider. Throw that exception too when the server says the model cannot
call tools.

How the built-in providers map it:

| Provider | Tools | Calls | Results |
|---|---|---|---|
| Anthropic | `tools` with `input_schema` | `tool_use` blocks | `tool_result` blocks in a user message, `is_error` |
| OpenAI Chat Completions, Azure OpenAI | `tools` of type `function` | `message.tool_calls`, arguments as a string | `tool` messages with `tool_call_id` |
| OpenAI Responses | `tools` of type `function`, `strict: false` | `function_call` items | `function_call_output` items |
| Ollama (`/api/chat`) | `tools` of type `function` | `message.tool_calls`, arguments as an object; IDs made up | `tool` messages with `tool_name` |
| Gemini | `functionDeclarations` with `parametersJsonSchema` | `functionCall` parts with `thoughtSignature` | `functionResponse` parts in a user turn |
| Amazon Bedrock | `toolConfig` with `toolSpec` | `toolUse` blocks | `toolResult` blocks in a user message, `status: error` |

Servers that want the roles to alternate (Anthropic, Bedrock, Gemini) get consecutive tool results and user text
merged into one user message. A tool error goes as the server's error flag where it has one, otherwise as the
result text with `Error: ` in front.

Masking runs on the text of every message, tool results included. The data sharing settings check every data class a
request holds (`effectiveDataClasses()`), tool results counting as `tool-result` unless the caller gave them
another class with `ChatMessage.withDataClass`.

### API keys a request brings

A request can carry a user's own API key (`ChatRequest.Builder.apiKeyOverride`). A provider that authenticates with
an API key overrides `supportsApiKeyOverride()` to return true, and in `sendChat` sends `AiCredentials.apiKeyOverride()`
instead of its credential when that is not `null`. Never log it. Other providers refuse such a request.

## Optional dependencies

A provider that needs a library from another plugin, such as a cloud SDK, keeps that library out of the provider
class itself: reference it only from a helper class, mark the dependency `<optional>true</optional>`, and register
the descriptor with `@OptionalExtension(requirePlugins = "…")` from the variant plugin. The Amazon Bedrock provider
does this with the AWS SDK plugin (`BedrockSigner`) and the AWS Credentials plugin (`BedrockAwsCredentials`), and the
Azure OpenAI provider with the Azure Credentials plugin (`AzureEntraToken`). A helper that only some requests need,
such as one for a credential type, is loaded only after checking `Jenkins.get().getPlugin(…)`.

## Stable API for migrations

See [Migrating settings](migrating-settings.md) for what a plugin that moves its own model settings onto providers
can rely on.

## Testing

Point the provider at a local HTTP server that answers fixed JSON, such as `com.sun.net.httpserver.HttpServer`, and
assert on the request it received. `ThirdPartyProviderTest` in this repository is a complete example, including a
folder credential that takes precedence over a global one with the same ID.
