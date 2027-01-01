# AI Provider API

Configure AI model providers once, under **Manage Jenkins › AI**, and let every plugin that calls a model use them.
Plugins ask for a reply through this plugin instead of each keeping its own URLs, API keys and limits, so an
administrator decides in one place which models Jenkins may use, what may be sent to them, and how much.

Plugins that use it include [Explain Error](https://plugins.jenkins.io/explain-error/) and the
[MCP Server](https://plugins.jenkins.io/mcp-server/).

## Provider types

| Type | Configuration as Code key | Authentication |
| --- | --- | --- |
| Anthropic | `anthropic` | Secret text API key, or Anthropic workload identity federation |
| OpenAI and OpenAI-compatible servers (Chat Completions or Responses), such as vLLM, LM Studio, OpenRouter | `openAi` | Secret text API key, optional |
| Azure OpenAI and Microsoft Foundry | `azureOpenAi` | API key, or a managed identity or service principal from the Azure Credentials plugin |
| Amazon Bedrock | `bedrock` | The controller's AWS identity, optionally assuming a role; AI page only |
| Google Gemini | `gemini` | Secret text API key |
| Ollama | `ollama` | None, or a Secret text key for a proxy in front of it |

Other plugins can add provider types; see [Writing a provider](docs/writing-a-provider.md).

Each provider has a name, which plugins and Configuration as Code use to refer to it, a model, and optional
settings: a timeout, a switch to turn it off without losing its settings, and limits.

**Test connection** checks that the server can be reached, offers the model, and answers a one-line request. When
it fails it shows the HTTP status and a short message; what the server sent is only logged, at FINE.

### Anthropic workload identity federation

An **Anthropic workload identity federation** credential exchanges a short-lived OpenID Connect identity token from
Jenkins (from the [OpenID Connect Provider](https://plugins.jenkins.io/oidc-provider/) plugin) for an Anthropic access
token, so no API key is stored. Register the issuer and a federation rule on the Workload identity page of the Claude
Console.

The identity token is only sent to the credential's own API URL, `https://api.anthropic.com` unless the credential
sets another. A provider using the credential must have its API URL on that same server, unless the credential
allows other API URLs; then those servers receive the access token, never the identity token.

In a Pipeline, `withCredentials([anthropicWorkloadIdentity('claude-wif')])` gives the build the environment
variables that the Anthropic SDKs and Claude Code read, with an identity token minted for that build.

## The order of providers

The providers on the AI page are tried top to bottom. A request that names no provider goes to the first one that
is turned on; if it can't answer, the next one is tried, and so on. A provider can't answer when it is turned off,
over a budget or quota, still rate limiting after retries, busy, not allowed by the data sharing settings,
unreachable, or failing with a server error. A request the provider rejects, such as with bad credentials, is not
passed on: another provider would not fix it.

A plugin set to use a particular provider uses only that one, unless **Fall back when a provider a plugin picked
can't answer** is on. The page warns when a provider on your own infrastructure is followed by a hosted one, as a
fallback then sends prompts outside your infrastructure.

## Limits and usage

Per provider, under **Advanced**:

- requests sent at once (default 1 for a model on your own infrastructure, 4 otherwise);
- requests and tokens per hour, over a sliding window;
- requests, tokens and estimated cost per day and per month, with prices per million input and output tokens.

A request over a limit is refused before it is sent, and the next provider is tried. Plugins report it as skipped;
it never fails a build. Replies of 429, 503 and 529 are retried with backoff and the server's `retry-after`.

**View usage** on the AI page shows requests, tokens and estimated cost per provider for the day, the week and the
month, and the rate limits the servers reported. The button is in the page's app bar, and the dialog it opens links to
the same tables on a page of their own, at `/manage/ai/usage`. Users with Overall/Manage or Overall/System Read can
see them.

## Data sharing

The **Data sharing** section of the AI page decides what may be sent, and where:

- **Allowed endpoints**: if any are listed, providers may only connect to those hosts or URLs. This is checked
  before every HTTP request, model lists, Test connection and token exchanges included.
- **Hosted providers allowed**: when off, only providers on your own infrastructure may be used, and every host they
  connect to must resolve to this machine or a private network.
- **Kinds of data for hosted providers**: if any are picked, a request to a hosted provider must be one of them,
  such as build logs.
- **Mask secrets in prompts**: when on, common token shapes and what other plugins' filters find are replaced
  before a prompt is sent.

A provider counts as on your own infrastructure when its URL is `localhost`, a name under `.localhost`, `.local` or
`.internal`, a loopback address, or an address in a private IPv4 range or the IPv6 unique local range. Link-local
addresses, `0.0.0.0` and `::`, and host names without dots do not count. Providers never connect to link-local
addresses, such as the cloud metadata address `169.254.169.254`.

A request these settings refuse is not sent, and the next provider is tried.

## The AI/Use permission

Under **Access**, **Require the AI/Use permission** makes a model answer about a job or folder only for users with
AI/Use on it. Only administrators have it until it is granted, per folder if the authorization strategy allows
that. Builds that run as the system are not checked.

## Folders

On a folder's Configure page, the **AI** section can:

- turn AI off for the folder and everything in it;
- set a preferred provider, tried first for requests about the folder's jobs;
- limit which providers the folder's jobs can use;
- decide whether a provider a plugin picked falls back;
- define providers only that folder and what is in it can use, with credentials from the folder.

Folders can only define providers if **Allow folders to define their own providers** is on in the Model providers
section of the AI page. It is off by default: anyone who can configure a folder could otherwise have Jenkins send the
folder's jobs' data to any server. While it is off, providers that folders already define are kept but not used.
When Jenkins first starts with this setting and a folder already defines a provider, it is turned on, and that is
logged.

A folder's provider goes by its name with the folder in front, such as `team-a/local`. A request about a folder's
jobs tries the folder's preferred provider, then the providers of the folder and its parents, nearest first, then
those of the AI page. Folders can only narrow what the AI page allows: the data sharing settings, limits and the
AI/Use permission apply in folders too.

## Configuration as Code

```yaml
ai:
  models:
    fallbackForChosenProviders: false
    allowFolderProviders: false
    providers:
      - anthropic:
          name: "claude"
          model: "claude-sonnet-5-6"
          credentialsId: "claude-wif"
          tokensPerMonth: 5000000
          inputPricePerMillion: 3
          outputPricePerMillion: 15
          costPerMonth: 50
      - ollama:
          name: "local"
          baseUrl: "http://ollama.internal:11434"
          model: "qwen2.5:7b"
          maxConcurrentRequests: 1
          requestsPerHour: 200
  dataSharing:
    allowedEndpoints:
      - "https://api.anthropic.com"
      - "ollama.internal:11434"
    hostedProvidersAllowed: true
    hostedDataClasses:
      - "build-log"
    maskSecrets: true
  access:
    requireUsePermission: true
credentials:
  system:
    domainCredentials:
      - credentials:
          - anthropicWorkloadIdentity:
              id: "claude-wif"
              scope: GLOBAL
              identityTokenCredentialsId: "anthropic-oidc"
              federationRuleId: "fdrl_…"
              organizationId: "…"
```

A folder's settings go under its `properties`:

```yaml
properties:
  - ai:
      preferredProvider: "team-a/local"
      allowedProviders: ["claude"]
      providers:
        - openAi:
            name: "local"
            baseUrl: "http://vllm.internal:8000/v1"
            model: "qwen2.5:7b"
            credentialsId: "team-a-key"
```

## For plugin authors

The API is in these packages:

| Package | What is in it |
| --- | --- |
| `io.jenkins.plugins.aiprovider` | `AiProvider`, `AiProviderDescriptor`, `AiProviders`, `ChatRequest`, `ChatResponse`, `ChatMessage`, `ChatTool`, `ToolCall`, `ModelInfo`, the exceptions, `AiDataClass`, `AiPermissions`, `AiCredentials`, `AiHttp`, `AiUsageListener`, `AiUsageRecord` |
| `io.jenkins.plugins.aiprovider.config` | `AiProviderConfiguration`, the providers on the AI page, and `AiAccess` |
| `io.jenkins.plugins.aiprovider.folder` | `AiFolderProperty`, the providers and settings of a folder |
| `io.jenkins.plugins.aiprovider.limits` | `AiUsage`, the usage totals the budgets count |
| `io.jenkins.plugins.aiprovider.policy` | `AiDataPolicy`, the data sharing settings, `AiPromptFilter` and `Endpoints` |
| `io.jenkins.plugins.aiprovider.provider.anthropic` | `AnthropicProvider`, `AnthropicWorkloadIdentityCredentials` and its binding |
| `io.jenkins.plugins.aiprovider.provider.openai` | `OpenAiCompatibleProvider` |
| `io.jenkins.plugins.aiprovider.provider.azure` | `AzureOpenAiProvider` |
| `io.jenkins.plugins.aiprovider.provider.bedrock` | `BedrockProvider` |
| `io.jenkins.plugins.aiprovider.provider.gemini` | `GeminiProvider` |
| `io.jenkins.plugins.aiprovider.provider.ollama` | `OllamaProvider` |

A plugin that calls a model needs only the first package.

Store a provider name, or nothing for the default, offer `AiProviders.fillItems(current, item)` in your form, and
call the model with:

```java
ChatResponse r = AiProviders.chat(providerName, ChatRequest.builder(prompt)
        .system(instructions)
        .purpose("my-plugin")
        .run(build)
        .build());
```

`AiProviders.chat` applies the order, the folders' settings, limits, data sharing settings and the AI/Use permission,
and records usage. Treat an `AiLimitException` as skipped and never fail a build for it. Set `purpose` to your
plugin's ID and `run` or `item` to what the request is about, so the folder settings apply and administrators can
see who uses the model.

### Tools and conversations

Offer tools and send the conversation back with each call:

```java
AiProvider provider = AiProviders.require(providerName, item);
if (!provider.supportsTools()) {
    // Fall back to asking for a JSON reply that names the tool.
}
ChatRequest.Builder conversation = ChatRequest.builder(question)
        .system(instructions)
        .tool(new ChatTool("getBuildLog", "The console log of a build.", schemaJson))
        .purpose("my-plugin")
        .item(item);
ChatResponse r = AiProviders.chat(providerName, conversation.build());
while (r.hasToolCalls()) {
    conversation.message(ChatMessage.assistant(r));
    for (ToolCall call : r.toolCalls()) {
        conversation.message(ChatMessage.toolResult(call, run(call.name(), call.arguments()))
                .withDataClass(AiDataClass.BuildLog.get()));
    }
    r = AiProviders.chat(providerName, conversation.build());
}
```

Cap the number of rounds, as a small model can keep calling tools. Limits, usage, data sharing settings, masking
and fallbacks apply to every round. Give a tool result the data class of what it holds, such as a build log, so the
data sharing settings decide on that; it is `tool-result` otherwise. Leave `json(true)` off with tools.

To send a user's own API key instead of the provider's credential, use `ChatRequest.Builder.apiKeyOverride(secret)`.
It goes only to the provider named, or the default one, never to a fallback, and is not logged or recorded. The usage
on the AI page marks such requests as "own key". They are held to the provider's request quotas, request budgets and
concurrency limit, but their tokens and spend are not the provider's, so the token and spending budgets neither
count them nor block them.

To move your plugin's own model settings onto a provider, see [Migrating settings](docs/migrating-settings.md).
To add a provider type, see [Writing a provider](docs/writing-a-provider.md).
