# Migrating settings to AI providers

A plugin that had its own model settings, such as a server URL, a model and an API key, moves them onto a provider
under Manage Jenkins › AI once, and from then on stores only the provider's name. This page lists the API such a
migration can rely on. It is kept compatible across releases.

## What is stable

The provider types are in `io.jenkins.plugins.aiprovider.provider.<vendor>`, for example
`io.jenkins.plugins.aiprovider.provider.ollama.OllamaProvider`, and `AiProviderConfiguration` is in
`io.jenkins.plugins.aiprovider.config`.

- **The provider types' constructors and setters**, for building the provider to migrate to:
  - `OllamaProvider(name, baseUrl, model)`, `setCredentialsId`, `setContextLength`, `setKeepAlive`
  - `OpenAiCompatibleProvider(name, baseUrl, model)`, `setCredentialsId`, `setApiType`
  - `AnthropicProvider(name, model, credentialsId)`, `setBaseUrl`
  - `AzureOpenAiProvider(name, endpoint, model, credentialsId)`, `setApiVersion`, `setApiType`
  - `GeminiProvider(name, model, credentialsId)`, `setBaseUrl`
  - `BedrockProvider(name, model, region)`, `setCredentialsId`, `setRoleArn`, `setUrl`
  - on every provider: `setTimeoutSeconds`, `setMaxConcurrentRequests`, `setRequestsPerHour`, `setTokensPerHour`,
    `setEnabled`
- **`AiProviderConfiguration.get().findOrAdd(candidate)`**, to add the provider.
- **`AiProviders.get(name, item)`**, to find the provider a stored name means for a job or folder.
- **`AiProvider.endpoint()`**, the server a provider sends requests to.
- **`OllamaProvider.detect(url)`**, whether a server is Ollama or something else, such as a server with only an
  OpenAI-compatible API.
- **`AiProviders.concurrency(name, item)`**, how many requests the provider sends at once, for a plugin that runs
  requests in parallel.
- **`AiProviderConfiguration.setAllowFolderProviders(true)`**, for a migration that moves folder-level settings
  into providers folders define. Tell the administrator, for example in an administrative monitor.

## Adding the provider

Use `findOrAdd`, not `getProviders()` and `setProviders(…)`:

```java
@Initializer(after = InitMilestone.SYSTEM_CONFIG_ADAPTED)
public static void migrate() {
    MyConfig config = MyConfig.get();
    if (config.providerName != null || config.legacyUrl == null) {
        return;
    }
    OllamaProvider candidate = new OllamaProvider("ollama", config.legacyUrl, config.legacyModel);
    candidate.setTimeoutSeconds(config.legacyTimeout);
    AiProvider p = AiProviderConfiguration.get().findOrAdd(candidate);
    config.providerName = p.getName();
    config.legacyUrl = null;
    config.save();
}
```

`findOrAdd` is synchronized. It returns an existing provider of the same type with the same endpoint, model and
credential (for Bedrock, the same AWS credential and role), whatever its name, and otherwise adds the candidate at
the end and saves. Two plugins migrating the same Ollama server in parallel initializers therefore end up sharing one
provider. If the candidate's name is taken by a different provider, it is added as `name-2`, `name-3` and so on, so
always store `p.getName()`, not the name you asked for.

Reading the list and writing it back with `setProviders` can lose a provider another initializer adds at the same
time, and cannot tell that an equivalent one exists. Keep it for replacing the whole list, such as in tests.

## Ollama or OpenAI-compatible?

A plugin that stored only a URL for a local model can ask the server which it is, whatever its port:

```java
AiProvider candidate = switch (OllamaProvider.detect(url)) {
    case OLLAMA -> new OllamaProvider("ollama", url, model);
    case OTHER -> new OpenAiCompatibleProvider("local-model", url, model);
    // Not reachable now, such as a server that starts after Jenkins: guess from the URL.
    case UNKNOWN -> url.contains(":11434") || url.contains("ollama")
            ? new OllamaProvider("ollama", url, model)
            : new OpenAiCompatibleProvider("local-model", url, model);
};
```

`detect` asks for `/api/version`, then `/api/tags`, which only Ollama answers, with a three-second timeout for each,
through `AiHttp`, so the data sharing settings apply: a server they do not allow is not contacted and gives
`UNKNOWN`. `OTHER` means the server answered but is not Ollama. `UNKNOWN` means it could not be told, because the
server could not be reached, did not answer in time, failed, or may not be contacted. Migrations run at startup, when
a model server on the same machine may not be up yet, so always handle `UNKNOWN` with the guess from the port or host
name rather than failing or waiting. `OllamaProvider` is the better choice for Ollama, as it sets the context length
and keep-alive, which Ollama's OpenAI-compatible API ignores.

## Using the provider

Resolve the stored name where the request is made, so folder settings apply:

```java
ChatResponse r = AiProviders.chat(config.providerName, ChatRequest.builder(prompt)
        .purpose("my-plugin")
        .run(build)
        .build());
```

and, to size a thread pool:

```java
int parallel = AiProviders.concurrency(config.providerName, build.getParent());
```
