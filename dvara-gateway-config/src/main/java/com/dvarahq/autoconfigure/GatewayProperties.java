/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.autoconfigure;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
@ConfigurationProperties("dvara.llm-gateway")
public class GatewayProperties {

    private Providers providers = new Providers();
    private List<RouteDefinition> routes = new ArrayList<>();
    private Resilience resilience = new Resilience();
    private RateLimitConfig rateLimit = new RateLimitConfig();
    private ImageFetchConfig imageFetch = new ImageFetchConfig();
    private ResponseLimitsConfig responseLimits = new ResponseLimitsConfig();
    private UpstreamHttpConfig upstreamHttp = new UpstreamHttpConfig();
    private SearchConfig search = new SearchConfig();
    /** Per-model context windows that override the window a provider declares for all its models. */
    private List<ModelLimit> modelLimits = new ArrayList<>();
    // Encryption (dvara.encryption.*) and region (dvara.region.*) live in their own
    // @ConfigurationProperties classes, GatewayEncryptionProperties and GatewayRegionProperties,
    // so their prefixes stay outside the LLM-gateway-only dvara.llm-gateway namespace.

    @Data
    public static class Providers {
        private ProviderConfig openai       = new ProviderConfig();
        private ProviderConfig anthropic    = new ProviderConfig();
        private ProviderConfig gemini       = new ProviderConfig();
        private ProviderConfig azureOpenai  = new ProviderConfig();
        private ProviderConfig azureAi      = new ProviderConfig();
        private ProviderConfig mistral      = new ProviderConfig();
        private ProviderConfig cohere       = new ProviderConfig();
        private ProviderConfig groq         = new ProviderConfig();
        // OpenAI-compatible providers. Each carries its own credential and base URL and is
        // registered when its API key is non-blank at startup. See ProviderAutoConfiguration.
        private ProviderConfig qwen         = new ProviderConfig();
        private ProviderConfig deepseek     = new ProviderConfig();
        private ProviderConfig moonshot     = new ProviderConfig();
        private ProviderConfig chatglm      = new ProviderConfig();
        private ProviderConfig grok         = new ProviderConfig();
        private ProviderConfig vllm         = new ProviderConfig();
        private ProviderConfig nvidiaNim    = new ProviderConfig();
        private ProviderConfig together     = new ProviderConfig();
        private ProviderConfig fireworks    = new ProviderConfig();
        private ProviderConfig openrouter   = new ProviderConfig();
        private ProviderConfig deepinfra    = new ProviderConfig();
        private ProviderConfig cerebras     = new ProviderConfig();
        private ProviderConfig sambanova    = new ProviderConfig();
        private ProviderConfig perplexity   = new ProviderConfig();
        private ProviderConfig elevenlabs   = new ProviderConfig();
        private ProviderConfig deepgram     = new ProviderConfig();
        /** Web search only: serves {@code /v1/search}. */
        private ProviderConfig tavily       = new ProviderConfig();
        private ProviderConfig voyage       = new ProviderConfig();
        private ProviderConfig jina         = new ProviderConfig();
        private ProviderConfig nomic        = new ProviderConfig();
        /** Decision models only: TypeSafe's System One API, or a host that serves it, such as OpenJev. */
        private ProviderConfig typesafe     = new ProviderConfig();
        /**
         * Decision models only: Cloudflare Workers AI's Clef. The base URL names the account,
         * {@code https://api.cloudflare.com/client/v4/accounts/<account id>/ai}, and is needed to register.
         */
        private ProviderConfig cloudflare   = new ProviderConfig();
        private ErnieConfig    ernie        = new ErnieConfig();
        private OllamaConfig   ollama       = new OllamaConfig();
        private BedrockConfig  bedrock      = new BedrockConfig();
        private DatabricksConfig databricks = new DatabricksConfig();
        private SageMakerConfig sagemaker   = new SageMakerConfig();
        private VertexAiConfig vertexAi     = new VertexAiConfig();
        /**
         * {@code dvara.llm-gateway.providers.vertex-anthropic}: Anthropic's models on Vertex AI, with the same settings
         * as {@link #vertexAi}; its credential's secret is {@code provider.vertex-anthropic.credentials}.
         */
        private VertexAiConfig vertexAnthropic = new VertexAiConfig();
        private MockConfig     mock         = new MockConfig();
        /**
         * Named instances of an OpenAI-compatible provider, by instance name: several hosts of one type, each with its
         * own base URL, key and models. The instance name is what routes, health, circuit breaking, rate limits and
         * the usage record call the provider.
         */
        private java.util.Map<String, InstanceConfig> instances = new java.util.LinkedHashMap<>();
    }

    /** {@code dvara.llm-gateway.providers.instances.<name>}: one named instance of an OpenAI-compatible provider. */
    @Data
    public static class InstanceConfig {
        /** The adapter the instance runs on. Only {@code openai-compatible} is accepted. */
        private String type = "openai-compatible";
        /** The host's API root, for example {@code http://vllm.internal:8000/v1}. Required. */
        private String baseUrl;
        /** The key sent as {@code Authorization: Bearer}. Read as the secret {@code provider.<name>.api-key}. */
        private String apiKey;
        /**
         * The models this instance serves, as callers name them. A trailing {@code *} matches every model with that
         * prefix. Required: an instance claims only the models listed here.
         */
        private java.util.List<String> models = new java.util.ArrayList<>();
        /**
         * Top-level request fields this host refuses, removed from every request the instance sends, for example
         * {@code [parallel_tool_calls]}. {@code messages}, {@code model} and {@code stream} cannot be dropped.
         */
        private java.util.List<String> dropFields = new java.util.ArrayList<>();
    }

    /**
     * {@code dvara.llm-gateway.model-limits[n]}: one model's context window. The context-window check
     * uses it in place of the window the provider declares for every model it serves.
     */
    @Data
    public static class ModelLimit {
        /** The model as the caller sends it. A trailing {@code *} matches every model with that prefix. */
        private String model;
        /** The provider this applies to ({@code openai}, {@code anthropic}, ...); empty means any provider. */
        private String provider;
        /** The model's context window in tokens; 0 leaves the window to other sources. */
        private int contextTokens;
        /** The most tokens the model can produce in one answer; 0 leaves it to other sources. */
        private int outputTokens;
    }

    @Data
    public static class ProviderConfig {
        /**
         * Registers the provider with no api-key in configuration, so its key can live only in a secret store.
         * A provider whose api-key has text is registered either way.
         */
        private boolean enabled;
        private String apiKey;
        private String baseUrl;
        /** Azure OpenAI only: the {@code api-version} sent with a Responses API call; none when blank. */
        private String responsesApiVersion;
        /**
         * Azure OpenAI and Azure AI Foundry only: how the gateway signs in, {@code api-key} (the default) or {@code entra}, Microsoft Entra
         * ID, which sends a short-lived Bearer token and stores no key. With {@code entra} set, the provider is
         * registered without an api-key.
         */
        private String auth;
        /** Azure OpenAI and Azure AI Foundry only: the Entra ID sign-in, used when {@link #auth} is {@code entra}. */
        private EntraConfig entra = new EntraConfig();
        /**
         * Anthropic only: the {@code anthropic-version} the provider calls Anthropic with when it sends its own
         * translation of a request, {@code 2026-10-21} (the default) or {@code 2023-06-01}. A Messages API caller's
         * own body is always sent with the caller's own version.
         *
         * <p>Azure AI Foundry: the {@code api-version} sent with each chat and embeddings call,
         * {@code 2024-05-01-preview} when blank.
         */
        private String apiVersion;
        /**
         * Anthropic only: mark the stable start of every body the gateway builds (system prompt and tools) with
         * {@code cache_control}, so Anthropic caches it. Off by default: a cache write costs more than a plain read,
         * so it pays off only when the same prefix comes back within the cache's lifetime. A caller's own Messages
         * API body is never changed.
         */
        private boolean promptCacheMarker;
    }

    /**
     * The Entra ID sign-in for Azure OpenAI and Azure AI Foundry. Blank values fall back to the standard Azure environment variables:
     * {@code AZURE_CLIENT_ID}, {@code AZURE_TENANT_ID}, {@code AZURE_FEDERATED_TOKEN_FILE} and
     * {@code AZURE_AUTHORITY_HOST}.
     */
    @Data
    public static class EntraConfig {
        /**
         * {@code managed-identity} (the default), {@code workload-identity} or {@code client-secret}. A client secret
         * is read from the secret store under {@code provider.<type>.client-secret}: {@code azure-openai} or
         * {@code azure-ai}, which by default answers with {@link #clientSecret}.
         */
        private String mode;
        /** The identity's client id; for a managed identity, set only to pick a user-assigned one. */
        private String clientId;
        /** The Entra ID tenant, for workload-identity and client-secret. */
        private String tenantId;
        /**
         * The app registration's client secret, for client-secret mode: plain or {@code ENC(...)}, like a provider
         * key, and never logged.
         */
        private String clientSecret;
    }

    /**
     * {@code dvara.llm-gateway.image-fetch}: fetching an https image URL for Gemini and Bedrock, which take
     * image bytes only (#55). Off by default: turning it on lets callers make the gateway fetch URLs, a
     * deliberate egress decision. Private, loopback, link-local and metadata addresses are always refused.
     */
    @Data
    public static class ImageFetchConfig {
        private boolean enabled = false;
        /** Largest image fetched; Bedrock's own limit is 3.75 MB. */
        private long maxBytes = 5L * 1024 * 1024;
        /** For the whole fetch, redirects included. */
        private java.time.Duration timeout = java.time.Duration.ofSeconds(5);
        private List<String> contentTypes = new ArrayList<>(List.of("image/png", "image/jpeg", "image/gif", "image/webp"));
    }

    /**
     * {@code dvara.llm-gateway.response-limits}: how many bytes of a provider's response the gateway
     * reads before refusing it with {@code PROVIDER_RESPONSE_TOO_LARGE}. The limits on a request do
     * nothing about a provider that answers with a pathological body, which would otherwise be read
     * and parsed whole. Zero or less turns a limit off.
     */
    @Data
    public static class ResponseLimitsConfig {
        /**
         * A whole response body, such as a chat completion or an embeddings result. A long chat
         * answer is well under a megabyte; the default leaves room for large embedding batches.
         */
        private long maxBodyBytes = 64L * 1024 * 1024;
        /**
         * A streamed response or a file download (a batch's results), counted from its first byte to
         * its last. Streaming wraps every token in its own event, so the same answer is several times
         * larger streamed than whole.
         */
        private long maxStreamBytes = 128L * 1024 * 1024;
    }

    /**
     * {@code dvara.llm-gateway.upstream-http}: the HTTP client every provider is called through. Each
     * setting left empty falls back to {@code spring.http.clients.*}, then to the default named here.
     */
    @Data
    public static class UpstreamHttpConfig {
        /** {@code HTTP_1_1} or {@code HTTP_2}. Empty: HTTP/2 where the provider offers it, else HTTP/1.1. */
        private java.net.http.HttpClient.Version version;
        /** Time to open a connection to a provider. Default 10 s. */
        private java.time.Duration connectTimeout;
        /**
         * Longest wait for the response to start. Default none: a slow model can take minutes before its
         * first byte, and a streamed answer is not cut off once it has started.
         */
        private java.time.Duration readTimeout;
    }

    /**
     * {@code dvara.llm-gateway.search}: the domains every {@code /v1/search} call is held to, whatever the caller
     * asks. A domain covers its subdomains. A call's own {@code exclude_domains} adds to the list here; its
     * {@code include_domains} can only narrow the list here, never widen it.
     */
    @Data
    public static class SearchConfig {
        /** Only results from these domains, or any domain when empty. */
        private List<String> includeDomains = new ArrayList<>();
        /** Never results from these domains. */
        private List<String> excludeDomains = new ArrayList<>();
    }

    @Data
    public static class OllamaConfig {
        private boolean enabled = false;
        private String  baseUrl = "http://localhost:11434";
        /**
         * Each workspace's own Ollama (#30, DVARA Cloud): an {@code ollama/…} call goes to the endpoint the
         * calling workspace registered, never to {@code base-url}. A workspace with none is refused.
         */
        private boolean perWorkspace = false;
        /**
         * Send {@code response_format} {@code json_schema} to Ollama and declare structured outputs. Ollama
         * follows a schema from 0.5; turn this off for an older one.
         */
        private boolean structuredOutputs = true;
    }

    /**
     * {@code dvara.llm-gateway.providers.databricks}: models served by a Databricks workspace's serving endpoints,
     * asked for as {@code databricks/<endpoint>}.
     */
    @Data
    public static class DatabricksConfig {
        /** Registers the provider with no token in configuration: for OAuth, or a token kept only in a secret store. */
        private boolean enabled;
        /** A personal access token, sent as {@code Authorization: Bearer}. */
        private String apiKey;
        /** The workspace URL, for example {@code https://adb-123.4.azuredatabricks.net}. Required. */
        private String baseUrl;
        /** {@code token} (the default), a personal access token, or {@code oauth}, a service principal's OAuth sign-in. */
        private String auth;
        /** OAuth only: the service principal's client id. */
        private String clientId;
        /** OAuth only: the service principal's secret, read as the secret {@code provider.databricks.client-secret}. */
        private String clientSecret;
    }

    /**
     * {@code dvara.llm-gateway.providers.sagemaker}: models deployed to Amazon SageMaker AI endpoints whose container
     * speaks OpenAI's chat API, asked for as {@code sagemaker/<endpoint>}.
     */
    @Data
    public static class SageMakerConfig {
        private boolean enabled = false;
        private String  accessKey;
        private String  secretKey;
        private String  region  = "us-east-1";
    }

    @Data
    public static class ErnieConfig {
        /** Registers the provider with no api-key in configuration, so its key can live only in a secret store. */
        private boolean enabled;
        /** Qianfan's API Key, sent as {@code Authorization: Bearer}; read in the {@code api-key} mode. */
        private String apiKey;
        /** Blank: {@code https://qianfan.baidubce.com/v2}, or {@code https://aip.baidubce.com} in the access-token mode. */
        private String baseUrl;
        /**
         * {@code api-key} (the default): Qianfan's OpenAI-compatible API. {@code access-token}: the older ERNIE API,
         * signed in with an access token fetched from {@link #clientId} and {@link #clientSecret}.
         */
        private String auth;
        /** Optional: the Qianfan application id, sent as the {@code appid} header in the api-key mode. */
        private String appId;
        /** The application's API key (client id), for the access-token mode. */
        private String clientId;
        /** The application's secret key, for the access-token mode; read as {@code provider.ernie.client-secret}. */
        private String clientSecret;
    }

    @Data
    public static class BedrockConfig {
        private boolean enabled   = false;
        private String  accessKey;
        private String  secretKey;
        private String  region    = "us-east-1";
        /**
         * Add a {@code cachePoint} after the stable start of every Converse body (system prompt, or tools), so
         * Bedrock caches it. Off by default, for the same reason as Anthropic's. A Messages API request with its own
         * {@code cache_control} markers, to a Claude model that caches, gets a {@code cachePoint} at each of them
         * instead.
         */
        private boolean promptCacheMarker;
    }

    /**
     * {@code dvara.llm-gateway.providers.vertex-ai}: Gemini on Google Cloud's Vertex AI, called with an OAuth2 token
     * from a Google credential rather than an API key.
     */
    @Data
    public static class VertexAiConfig {
        private boolean enabled = false;
        /** The Google Cloud project id or number. Required when enabled. */
        private String  project;
        /** A region such as {@code us-central1} or {@code europe-west4}, or {@code global}. */
        private String  location = "global";
        /**
         * A Google credential's JSON content (a service account key, or gcloud's application default credentials).
         * Read through the secret provider as {@code provider.vertex-ai.credentials}, so it may be {@code ENC:} and a
         * workspace may bring its own. Blank: {@code credentials-file}, then application default credentials.
         */
        private String  credentials;
        /** A Google credential file. Blank: application default credentials. */
        private String  credentialsFile;
        /** An endpoint in place of the location's own, such as a Private Service Connect address. */
        private String  baseUrl;
        /** Google's OAuth2 token endpoint. Blank: {@code https://oauth2.googleapis.com/token}. */
        private String  tokenUrl;
    }

    @Data
    public static class MockConfig {
        private boolean enabled = false;
        private String response = "This is a mock response";
        private int latencyMs = 100;
        private int streamTokenDelayMs = 20;
        private double errorRate = 0.0;
        /**
         * Prompt tokens the mock reports for each image (#56): a scripted vision call is otherwise billed
         * as its text alone. Default 765, gpt-4o's charge for a 1024x1024 image at high detail;
         * {@code imageTokensLow} for {@code detail: low}.
         */
        private int imageTokens = 765;
        private int imageTokensLow = 85;
        /**
         * Wiremock-style conditional matchers evaluated in declaration order.
         * First matcher whose {@code when} Groovy predicate returns {@code true} wins.
         * If no matcher matches, falls through to {@link #response}.
         */
        private List<MockMatcher> matchers = new ArrayList<>();
        /**
         * Directory containing {@code *.groovy} scenario files. Each file defines
         * a named scenario with {@code name}, {@code when}, and {@code respond}
         * closures. Scenarios are loaded in filename order and take precedence
         * over {@link #matchers}. The directory is watched for changes and
         * scenarios are hot-reloaded without a restart. Leave blank to disable.
         */
        private String scenariosDir;


        /**
         * Fraction of {@code MOCK_MATCHER_FIRED} audit events to emit when
         * the metered telemetry is active. Valid range: {@code 0.0} to
         * {@code 1.0}. {@code 1.0} (default) writes an audit event on every
         * matcher fire; {@code 0.1} writes roughly 10%; {@code 0.0} disables
         * the audit event entirely (Prometheus counters are always
         * incremented regardless of this value).
         *
         * <p>Set below 1.0 in high-throughput load tests where per-request
         * mock audit writes become a bottleneck. For the mock provider's
         * intended use — CI, smoke tests, per-scenario integration tests —
         * unsampled emission is fine.
         */
        private double auditSampleRate = 1.0;
    }

    /**
     * A conditional mock response matcher. The {@code when} field is a Groovy
     * predicate evaluated against a {@code request} binding (the incoming
     * {@code ChatRequest}). The {@code response} field is a static string
     * or a Groovy script prefixed with {@code groovy:}.
     */
    @Data
    public static class MockMatcher {
        /** Human-readable label used in logs and match telemetry. */
        private String name;
        /** Groovy predicate evaluated against the {@code request} binding. Must return a boolean. */
        private String when;
        /** Static text or a {@code groovy:}-prefixed script. */
        private String response;
    }

    @Data
    public static class RouteDefinition {
        private String id;
        private String modelPattern;
        private String strategy = "model-prefix";
        private List<WeightedProvider> providers = new ArrayList<>();
        private String pinnedModelVersion;
        private int costTolerancePct = 0;
        private long latencySlaMs = 0;
        private java.util.Map<String, String> modelTiers;

        /**
         * Canary A/B test configuration for this route. Activated when
         * {@link #strategy} is {@code canary}. Without this block, a
         * {@code canary} strategy has no baseline / candidate split
         * defined and falls back to the first provider in the pool —
         * see {@code RoutingAutoConfiguration.toRouteConfig} for the
         * binding into {@link com.dvarahq.core.routing.RouteConfig}.
         */
        private CanaryConfigDefinition canaryConfig;

        /**
         * Shadow traffic configuration for this route. This build does not dispatch shadow
         * traffic, so a route that sets this block is refused at startup; see
         * {@code RoutingAutoConfiguration.toRouteConfig}.
         */
        private ShadowConfigDefinition shadowConfig;

        /** The route's ordered fallback chain (#7): provider and, for another model family, model. */
        private List<FallbackTargetDefinition> fallbacks = new ArrayList<>();
    }

    @Data
    public static class FallbackTargetDefinition {
        private String provider;
        /** The model to ask this provider for; unset sends the request's own model. */
        private String model;
    }

    @Data
    public static class WeightedProvider {
        private String provider;
        private int weight = 1;
        private String region;
    }

    /**
     * YAML binding for a canary split. Mirrors {@link com.dvarahq.core.routing.CanaryConfig}; a
     * separate class so the properties binder gets a plain mutable bean rather than core's
     * builder-based type.
     */
    @Data
    public static class CanaryConfigDefinition {
        private String baselineProvider;
        private String candidateProvider;
        /** Percentage of in-scope traffic sent to the candidate, 0–100. */
        private int splitPct;
        /**
         * Optional workspace ID. When set, only requests whose
         * API-key-resolved workspace matches this value enter the split;
         * every other workspace lands on the baseline.
         */
        private String workspaceScope;
        private String testName;
    }

    /**
     * YAML binding for shadow traffic. Mirrors
     * {@link com.dvarahq.core.routing.ShadowConfig}.
     */
    @Data
    public static class ShadowConfigDefinition {
        private String shadowProvider;
        /** Percentage of traffic duplicated to the shadow provider, 0–100. */
        private int samplePct;
        private String workspaceScope;
        private String testName;
    }

    @Data
    public static class Resilience {
        private boolean enabled = true;
        private RetryConfig retry = new RetryConfig();
        private CircuitBreakerConfig circuitBreaker = new CircuitBreakerConfig();
        private TimeoutConfig timeout = new TimeoutConfig();
        private FallbackConfig fallback = new FallbackConfig();
        private Map<String, ProviderResilienceOverride> providers = new HashMap<>();
    }

    @Data
    public static class RetryConfig {
        private int maxAttempts = 3;
        private long initialBackoffMs = 500;
        private double backoffMultiplier = 2.0;
        private long maxBackoffMs = 10000;
    }

    @Data
    public static class CircuitBreakerConfig {
        private float failureRateThreshold = 50;
        private int slidingWindowSize = 10;
        private int minimumNumberOfCalls = 5;
        private long waitDurationInOpenStateMs = 30000;
        private int permittedCallsInHalfOpen = 3;
    }

    /**
     * {@code chatTimeoutMs} bounds the whole non-streaming call. {@code streamingTimeoutMs} bounds
     * the stream: the SSE response's lifetime in the streaming controllers (the global value, since
     * the emitter is created before a provider is chosen) and the resilience time limiter around
     * opening the stream (the global value or a provider's override). There is no separate idle
     * bound: a stall inside a stream ends when this lifetime does, and a read parked on the provider
     * returns only when the provider does.
     */
    @Data
    public static class TimeoutConfig {
        private long chatTimeoutMs = 30000;
        private long streamingTimeoutMs = 120000;
    }

    @Data
    public static class FallbackConfig {
        /** Off: no request fails over, on a route's chain or otherwise. */
        private boolean enabled = true;
        /** Most fallback targets one request tries after its primary fails (#7 REQ-CPF-07). */
        private int maxAttempts = 3;
        /**
         * How long after the primary's first attempt a fallback may still start (#7 REQ-CPF-07): retry
         * times fallback must not run a request indefinitely. Targets left when it passes are not tried.
         */
        private java.time.Duration deadline = java.time.Duration.ofSeconds(60);
    }

    /**
     * A per-provider narrowing of the global resilience settings, field by field.
     *
     * <p>Every field is boxed and unset by default: the global classes carry primitives with
     * defaults, so there "not set" and "set to the default" cannot be told apart. Null here means
     * "no opinion, use the global", the same rule the typed workspace settings follow, so naming
     * one field leaves the others at what the operator configured globally.</p>
     */
    @Data
    public static class ProviderResilienceOverride {
        private RetryOverride retry;
        private CircuitBreakerOverride circuitBreaker;
        private TimeoutOverride timeout;
    }

    /** Null fields inherit {@link Resilience#getRetry()}. */
    @Data
    public static class RetryOverride {
        private Integer maxAttempts;
        private Long initialBackoffMs;
        private Double backoffMultiplier;
        private Long maxBackoffMs;
    }

    /** Null fields inherit {@link Resilience#getCircuitBreaker()}. */
    @Data
    public static class CircuitBreakerOverride {
        private Float failureRateThreshold;
        private Integer slidingWindowSize;
        private Integer minimumNumberOfCalls;
        private Long waitDurationInOpenStateMs;
        private Integer permittedCallsInHalfOpen;
    }

    /** Null fields inherit {@link Resilience#getTimeout()}. */
    @Data
    public static class TimeoutOverride {
        private Long chatTimeoutMs;
        private Long streamingTimeoutMs;
    }

    @Data
    public static class RateLimitConfig {
        private boolean enabled = false;

        /**
         * Per-API-key rate limits — both request count and token budget, per 60 seconds, against
         * the API key from the {@code Authorization: Bearer} header. How the 60 seconds are counted
         * is the limiter's: a token bucket in this process. A limiter that counts a sliding window
         * admits at most this many in any trailing 60 seconds and has no separate burst allowance.
         */
        private PerKeyRateLimitConfig perKey = new PerKeyRateLimitConfig();
    }

    /**
     * Per-API-key rate limits. The same API key bucket holds both the
     * request-count window and the token-budget window — there is no
     * separate "global" cap.
     */
    @Data
    public static class PerKeyRateLimitConfig {
        /**
         * Maximum requests per API key per 60 seconds. Default: 100.
         *
         * <p>A value of 100 allows up to 100 requests per API key in any
         * 60-second span — roughly 1.67 requests per second on average.</p>
         */
        private int requestsPerMinute = 100;

        /**
         * Maximum tokens per API key per 60 seconds. Default: 100000.
         *
         * <p>Both the estimated input tokens (charged at admission) and the
         * provider's reported {@code usage.total_tokens} (charged after the
         * response) count against this budget.</p>
         */
        private int tokensPerMinute = 100_000;
    }

}