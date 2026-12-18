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

import com.dvarahq.autoconfigure.tls.ProviderTlsCustomizer;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.anthropic.AnthropicProvider;
import com.dvarahq.providers.azureai.AzureAiProvider;
import com.dvarahq.providers.azureopenai.AzureOpenAiProvider;
import com.dvarahq.providers.bedrock.BedrockProvider;
import com.dvarahq.providers.cerebras.CerebrasProvider;
import com.dvarahq.providers.chatglm.ChatGlmProvider;
import com.dvarahq.providers.cohere.CohereProvider;
import com.dvarahq.providers.databricks.DatabricksOAuthTokens;
import com.dvarahq.providers.databricks.DatabricksProvider;
import com.dvarahq.providers.deepinfra.DeepInfraProvider;
import com.dvarahq.providers.deepseek.DeepSeekProvider;
import com.dvarahq.providers.fireworks.FireworksProvider;
import com.dvarahq.providers.gemini.GeminiProvider;
import com.dvarahq.providers.grok.GrokProvider;
import com.dvarahq.providers.groq.GroqProvider;
import com.dvarahq.providers.mistral.MistralProvider;
import com.dvarahq.providers.ernie.ErnieAccessTokens;
import com.dvarahq.providers.ernie.ErnieProvider;
import com.dvarahq.providers.moonshot.MoonshotProvider;
import com.dvarahq.providers.nvidianim.NvidiaNimProvider;
import com.dvarahq.providers.openrouter.OpenRouterProvider;
import com.dvarahq.providers.perplexity.PerplexityProvider;
import com.dvarahq.providers.elevenlabs.ElevenLabsProvider;
import com.dvarahq.providers.deepgram.DeepgramProvider;
import com.dvarahq.providers.voyage.VoyageProvider;
import com.dvarahq.providers.jina.JinaProvider;
import com.dvarahq.providers.nomic.NomicProvider;
import com.dvarahq.providers.qwen.QwenProvider;
import com.dvarahq.providers.tavily.TavilyProvider;
import com.dvarahq.providers.typesafe.TypeSafeProvider;
import com.dvarahq.providers.cloudflare.CloudflareProvider;
import com.dvarahq.providers.mock.CompiledMatcher;
import com.dvarahq.providers.mock.MatcherEvaluator;
import com.dvarahq.providers.mock.MockMatcherTelemetry;
import com.dvarahq.providers.mock.MockProvider;
import com.dvarahq.providers.mock.MockScenarioLoader;
import com.dvarahq.providers.mock.MockScenarioWatcher;
import com.dvarahq.providers.ollama.OllamaProvider;
import com.dvarahq.providers.compatible.OpenAiCompatibleInstanceProvider;
import com.dvarahq.providers.openai.OpenAiProvider;
import com.dvarahq.providers.sagemaker.SageMakerProvider;
import com.dvarahq.providers.sambanova.SambaNovaProvider;
import com.dvarahq.providers.together.TogetherProvider;
import com.dvarahq.providers.vertexai.VertexAiProvider;
import com.dvarahq.providers.vertexai.VertexAnthropicProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.ObjectProvider;
import com.dvarahq.core.resilience.ProviderRateLimitTracker;
import com.dvarahq.providers.support.ProviderRateLimitInterceptor;
import com.dvarahq.providers.vllm.VllmProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.JdkClientHttpRequestFactoryBuilder;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

@AutoConfiguration
@EnableConfigurationProperties(GatewayProperties.class)
public class ProviderAutoConfiguration implements org.springframework.context.EnvironmentAware {

    private static final Logger log = LoggerFactory.getLogger(ProviderAutoConfiguration.class);

    /** Spring profile names that suppress the "Mock enabled on non-dev profile" warning. */
    private static final Set<String> DEV_PROFILES = Set.of("dev", "test", "ci", "local", "default");

    static final String OPENAI_BASE_URL = "https://api.openai.com/v1";
    static final String GEMINI_BASE_URL = "https://generativelanguage.googleapis.com";
    static final String MISTRAL_BASE_URL = "https://api.mistral.ai/v1";
    static final String COHERE_BASE_URL = "https://api.cohere.com/v2";
    static final String GROQ_BASE_URL = "https://api.groq.com/openai/v1";
    static final String QWEN_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    static final String DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1";
    static final String MOONSHOT_BASE_URL = "https://api.moonshot.cn/v1";
    static final String CHATGLM_BASE_URL = "https://open.bigmodel.cn/api/paas/v4";
    static final String GROK_BASE_URL = "https://api.x.ai/v1";
    static final String PERPLEXITY_BASE_URL = "https://api.perplexity.ai";
    static final String ELEVENLABS_BASE_URL = "https://api.elevenlabs.io/v1";
    static final String DEEPGRAM_BASE_URL = "https://api.deepgram.com";
    static final String TAVILY_BASE_URL = "https://api.tavily.com";
    static final String TYPESAFE_BASE_URL = "https://api.typesafe.ai";
    static final String VOYAGE_BASE_URL = "https://api.voyageai.com/v1";
    static final String JINA_BASE_URL = "https://api.jina.ai/v1";
    static final String NOMIC_BASE_URL = "https://api-atlas.nomic.ai/v1";
    static final String SAMBANOVA_BASE_URL = "https://api.sambanova.ai/v1";
    static final String CEREBRAS_BASE_URL = "https://api.cerebras.ai/v1";
    static final String DEEPINFRA_BASE_URL = "https://api.deepinfra.com/v1/openai";
    static final String OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1";
    static final String FIREWORKS_BASE_URL = "https://api.fireworks.ai/inference/v1";
    static final String TOGETHER_BASE_URL = "https://api.together.xyz/v1";
    static final String NVIDIA_NIM_BASE_URL = "https://integrate.api.nvidia.com/v1";

    /**
     * Per-credential upstream rate-limit tracker, applied to each secret-based provider's RestClient
     * as an outer interceptor by {@link #clientFor}.
     *
     * <p>Null when nothing tracks upstream quota, and then <b>no interceptor is installed at all</b>
     * rather than one that consults an always-allow tracker on every upstream call.
     */
    private final ProviderRateLimitTracker rateLimitTracker;
    /** Null when no module customises provider TLS. The builder is then used as it arrives. */
    private final ProviderTlsCustomizer tlsCustomizer;
    private final com.dvarahq.core.audit.AuditWriter rateLimitAuditWriter; // nullable — best-effort shed audit
    /** Read when a provider's client is built, for the response size limits and the upstream client settings. */
    private final ObjectProvider<GatewayProperties> properties;
    /** The application's {@code spring.http.clients.*} settings; the upstream client starts from them. */
    private final ObjectProvider<HttpClientSettings> httpClientSettings;
    /** One upstream client for every provider, built on first use. Its connection pool is shared. */
    private volatile ClientHttpRequestFactory upstreamRequestFactory;
    /**
     * The executor the JDK client runs its work on: virtual threads when the application runs on them.
     * Spring Boot gives its own JDK client the same; a client built here would otherwise fall back to
     * the JDK's cached pool of platform threads, which grew to hundreds of threads under load.
     */
    private java.util.concurrent.Executor upstreamExecutor;

    @Override
    public void setEnvironment(Environment environment) {
        this.upstreamExecutor = org.springframework.boot.thread.Threading.VIRTUAL.isActive(environment)
                ? new org.springframework.core.task.VirtualThreadTaskExecutor("httpclient-")
                : null;
    }

    public ProviderAutoConfiguration(ObjectProvider<ProviderRateLimitTracker> rateLimitTracker,
                                     ObjectProvider<ProviderTlsCustomizer> tlsCustomizer,
                                     ObjectProvider<com.dvarahq.core.audit.AuditWriter> auditWriter,
                                     ObjectProvider<GatewayProperties> properties,
                                     ObjectProvider<HttpClientSettings> httpClientSettings) {
        // Resolved once. Absent means no interceptor and no customiser at all, rather than an
        // always-allow tracker or an identity customiser consulted on every call.
        this.rateLimitTracker = rateLimitTracker.getIfAvailable();
        this.tlsCustomizer = tlsCustomizer.getIfAvailable();
        this.rateLimitAuditWriter = auditWriter.getIfAvailable();
        this.properties = properties;
        this.httpClientSettings = httpClientSettings;
    }

    /**
     * The HTTP client every provider calls through: the JDK client, chosen here rather than left to
     * whichever client library happens to be on the classpath. Left to the classpath, a build that
     * carried Apache HttpComponents got its default pool of 5 connections per host, so calls to one
     * provider queued behind each other well before the CPU was busy. The JDK client keeps idle
     * connections to each host it calls and opens another whenever all are busy.
     */
    ClientHttpRequestFactory upstreamRequestFactory() {
        ClientHttpRequestFactory factory = upstreamRequestFactory;
        if (factory == null) {
            synchronized (this) {
                factory = upstreamRequestFactory;
                if (factory == null) {
                    GatewayProperties props = properties.getIfAvailable(GatewayProperties::new);
                    factory = upstreamRequestFactory(props.getUpstreamHttp(), httpClientSettings.getIfAvailable(),
                            upstreamExecutor);
                    upstreamRequestFactory = factory;
                }
            }
        }
        return factory;
    }

    static final java.time.Duration DEFAULT_UPSTREAM_CONNECT_TIMEOUT = java.time.Duration.ofSeconds(10);

    /**
     * A setting under {@code dvara.llm-gateway.upstream-http} wins; else {@code spring.http.clients.*};
     * else a 10 s connect timeout and no read timeout, since a slow model can take minutes to answer.
     */
    static ClientHttpRequestFactory upstreamRequestFactory(GatewayProperties.UpstreamHttpConfig config,
                                                           HttpClientSettings applicationSettings) {
        return upstreamRequestFactory(config, applicationSettings, null);
    }

    /** As above, with the executor the client runs its work on; {@code null} keeps the JDK's default. */
    static ClientHttpRequestFactory upstreamRequestFactory(GatewayProperties.UpstreamHttpConfig config,
                                                           HttpClientSettings applicationSettings,
                                                           java.util.concurrent.Executor executor) {
        HttpClientSettings settings = applicationSettings != null ? applicationSettings : HttpClientSettings.defaults();
        java.time.Duration connect = firstNonNull(config.getConnectTimeout(), settings.connectTimeout(),
                DEFAULT_UPSTREAM_CONNECT_TIMEOUT);
        java.time.Duration read = firstNonNull(config.getReadTimeout(), settings.readTimeout(), null);
        JdkClientHttpRequestFactoryBuilder builder = ClientHttpRequestFactoryBuilder.jdk();
        if (executor != null) {
            builder = builder.withExecutor(executor);
        }
        java.net.http.HttpClient.Version version = config.getVersion();
        if (version != null) {
            builder = builder.withHttpClientCustomizer(client -> client.version(version));
        }
        return builder.build(settings.withTimeouts(connect, read));
    }

    private static java.time.Duration firstNonNull(java.time.Duration first, java.time.Duration second,
                                                   java.time.Duration fallback) {
        return first != null ? first : second != null ? second : fallback;
    }

    /**
     * Puts the provider on the shared upstream client and bounds the bytes read from its responses.
     * Every provider client is built through {@link #clientFor} or {@link #tlsOnly}, so this is the one
     * place both are applied. A TLS customiser that needs a client of its own replaces it afterwards.
     */
    private RestClient.Builder sizeLimited(String provider, RestClient.Builder builder) {
        builder.requestFactory(upstreamRequestFactory());
        GatewayProperties props = properties.getIfAvailable(GatewayProperties::new);
        GatewayProperties.ResponseLimitsConfig limits = props.getResponseLimits();
        if (limits.getMaxBodyBytes() <= 0 && limits.getMaxStreamBytes() <= 0) {
            return builder;
        }
        return builder.requestInterceptor(new com.dvarahq.providers.support.ResponseSizeLimitInterceptor(
                provider, limits.getMaxBodyBytes(), limits.getMaxStreamBytes()));
    }

    /**
     * TLS only, with no upstream quota tracking: Ollama, which has no credential, Vertex AI, whose credential is a
     * Google one rather than an API key, and Bedrock. Bedrock's
     * quota is per AWS key and region, but its credential is a key pair signed per request rather than one
     * {@code provider.<name>.api-key}, so the tracker, which keys on that single secret, is not applied.
     */
    RestClient.Builder tlsOnly(String provider, RestClient.Builder restClientBuilder) {
        RestClient.Builder builder = sizeLimited(provider, restClientBuilder.clone());
        return tlsCustomizer == null ? builder : tlsCustomizer.customize(provider, builder);
    }

    /**
     * Wraps a provider's RestClient builder with the upstream rate-limit interceptor, keyed by
     * the provider's own credential ({@code provider.<name>.api-key}). The interceptor is <b>outer</b>
     * (added before the provider's own {@code CredentialInterceptor}), so it checks before the call and
     * observes the response headers.
     */
    RestClient.Builder clientFor(String provider, RestClient.Builder restClientBuilder,
                                         SecretProvider secretProvider) {
        RestClient.Builder builder = sizeLimited(provider, restClientBuilder.clone());
        if (tlsCustomizer != null) {
            builder = tlsCustomizer.customize(provider, builder);
        }
        if (rateLimitTracker == null) {
            // No tracker, so no interceptor. An interceptor that consults an always-allow tracker
            // still runs on every upstream call and still decides nothing.
            return builder;
        }
        return builder.requestInterceptor(new ProviderRateLimitInterceptor(
                secretProvider, "provider." + provider + ".api-key", provider, rateLimitTracker,
                rateLimitAuditWriter));
    }

    /**
     * The providers registered at startup, read once on first use. A module that adds, replaces or removes providers
     * while the gateway runs registers its own {@link com.dvarahq.core.provider.ProviderRegistry} instead.
     */
    @Bean
    @ConditionalOnMissingBean(com.dvarahq.core.provider.ProviderRegistry.class)
    public com.dvarahq.core.provider.ProviderRegistry providerRegistry(
            ObjectProvider<com.dvarahq.core.provider.LlmProvider> providers) {
        return com.dvarahq.core.provider.ProviderRegistry.lazily(() -> providers.orderedStream().toList());
    }

    /** Builds a provider at runtime, wired as the startup beans are: response limits, TLS and quota tracking. */
    @Bean
    @ConditionalOnMissingBean(ProviderFactory.class)
    public ProviderFactory providerFactory(GatewayProperties props, ObjectProvider<SecretProvider> secretProvider,
                                           ObjectProvider<RestClient.Builder> restClientBuilder,
                                           ObjectProvider<com.dvarahq.core.batch.BatchInputFileStore> batchInputFiles) {
        return new ProviderFactory(this, props, secretProvider, restClientBuilder, batchInputFiles);
    }

    /**
     * The model context windows written in {@code dvara.llm-gateway.model-limits}. Always registered,
     * and answers nothing until an entry is written. It is one source among possibly several: the
     * context-window check asks every {@link com.dvarahq.core.provider.ModelContextLimits} bean in
     * order, and this one comes first so that configuration wins.
     */
    @Bean
    public com.dvarahq.autoconfigure.guardrail.ConfiguredModelContextLimits configuredModelContextLimits(
            GatewayProperties props) {
        return new com.dvarahq.autoconfigure.guardrail.ConfiguredModelContextLimits(props.getModelLimits());
    }

    /**
     * A provider that takes an API key registers when its {@code enabled} switch is on, or when its api-key
     * property has text. The switch lets a provider be on while its key lives only in a secret store: the key is
     * read on each call, never from this condition. A provider with neither gives the caller a clear 400
     * "no provider" error rather than a 502 from upstream. The same rule holds for every key-based provider below.
     */
    /**
     * The named instances of OpenAI-compatible hosts ({@code dvara.llm-gateway.providers.instances}), one provider bean
     * each. Static, because it registers bean definitions before this configuration is created.
     */
    @Bean
    static ProviderInstanceRegistrar providerInstanceRegistrar(Environment environment) {
        return new ProviderInstanceRegistrar(environment);
    }

    /** One named instance, on the same client as every other provider. Called by {@link ProviderInstanceRegistrar}. */
    OpenAiCompatibleInstanceProvider instanceProvider(String name, GatewayProperties.InstanceConfig config,
                                                      SecretProvider secretProvider,
                                                      RestClient.Builder restClientBuilder) {
        RestClient.Builder builder = clientFor(name, restClientBuilder, secretProvider);
        return new OpenAiCompatibleInstanceProvider(name, config.getModels(), config.getDropFields(), secretProvider,
                ProviderInstanceRegistrar.baseUrl(config), builder);
    }

    @Bean
    @ConditionalOnMissingBean(OpenAiProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.openai.api-key:}') "
            + "or '${dvara.llm-gateway.providers.openai.enabled:false}' == 'true'")
    public OpenAiProvider openAiProvider(GatewayProperties props, SecretProvider secretProvider,
                                         RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getOpenai();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : OPENAI_BASE_URL;
        RestClient.Builder builder = clientFor("openai", restClientBuilder, secretProvider);
        return new OpenAiProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(AnthropicProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.anthropic.api-key:}') "
            + "or '${dvara.llm-gateway.providers.anthropic.enabled:false}' == 'true'")
    public AnthropicProvider anthropicProvider(GatewayProperties props, SecretProvider secretProvider,
                                               RestClient.Builder restClientBuilder,
                                               ObjectProvider<com.dvarahq.core.batch.BatchInputFileStore> batchInputFiles) {
        RestClient.Builder builder = clientFor("anthropic", restClientBuilder, secretProvider);
        AnthropicProvider provider = new AnthropicProvider(secretProvider,
                props.getProviders().getAnthropic().getBaseUrl(), builder,
                props.getProviders().getAnthropic().getApiVersion());
        provider.setPromptCacheMarker(props.getProviders().getAnthropic().isPromptCacheMarker());
        // Anthropic takes no file upload for batches, so the input file waits here until its batch is created.
        provider.setBatchInputFileStore(batchInputFiles.getIfAvailable());
        return provider;
    }

    @Bean
    @ConditionalOnMissingBean(OllamaProvider.class)
    @ConditionalOnExpression("'${dvara.llm-gateway.providers.ollama.enabled:false}' == 'true' "
            + "or '${dvara.llm-gateway.providers.ollama.per-workspace:false}' == 'true'")
    public OllamaProvider ollamaProvider(GatewayProperties props,
                                          RestClient.Builder restClientBuilder,
                                          org.springframework.beans.factory.ObjectProvider<com.dvarahq.providers.ollama.OllamaEndpointResolver> endpoints) {
        RestClient.Builder builder = tlsOnly("ollama", restClientBuilder);
        OllamaProvider provider = new OllamaProvider(props.getProviders().getOllama().getBaseUrl(), builder);
        provider.setImageFetcher(imageFetcher(props));
        provider.setStructuredOutputs(props.getProviders().getOllama().isStructuredOutputs());
        if (props.getProviders().getOllama().isPerWorkspace()) {
            // #30 A6: each workspace's own endpoint. A client that follows no redirect, and not the platform
            // TLS settings, which are for the platform's providers, not a tenant's endpoint.
            java.net.http.HttpClient.Builder httpBuilder = java.net.http.HttpClient.newBuilder()
                    .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                    .connectTimeout(java.time.Duration.ofSeconds(10));
            if (upstreamExecutor != null) {
                httpBuilder.executor(upstreamExecutor);
            }
            java.net.http.HttpClient http = httpBuilder.build();
            provider.usePerWorkspaceEndpoints(endpoints.getIfAvailable(), sizeLimited("ollama", restClientBuilder.clone())
                    .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory(http))
                    .build());
        }
        return provider;
    }

    @Bean
    @ConditionalOnMissingBean(GeminiProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.gemini.api-key:}') "
            + "or '${dvara.llm-gateway.providers.gemini.enabled:false}' == 'true'")
    public GeminiProvider geminiProvider(GatewayProperties props, SecretProvider secretProvider,
                                         RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getGemini();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : GEMINI_BASE_URL;
        RestClient.Builder builder = clientFor("gemini", restClientBuilder, secretProvider);
        GeminiProvider provider = new GeminiProvider(secretProvider, baseUrl, builder);
        provider.setImageFetcher(imageFetcher(props));
        return provider;
    }

    @Bean
    @ConditionalOnMissingBean(BedrockProvider.class)
    @ConditionalOnProperty(name = "dvara.llm-gateway.providers.bedrock.enabled", havingValue = "true")
    public BedrockProvider bedrockProvider(GatewayProperties props, SecretProvider secretProvider,
                                           RestClient.Builder restClientBuilder) {
        GatewayProperties.BedrockConfig cfg = props.getProviders().getBedrock();
        RestClient.Builder builder = tlsOnly("bedrock", restClientBuilder);
        BedrockProvider provider = new BedrockProvider(secretProvider, cfg.getRegion(), builder);
        provider.setImageFetcher(imageFetcher(props));
        provider.setPromptCacheMarker(cfg.isPromptCacheMarker());
        return provider;
    }

    @Bean
    @ConditionalOnMissingBean(SageMakerProvider.class)
    @ConditionalOnProperty(name = "dvara.llm-gateway.providers.sagemaker.enabled", havingValue = "true")
    public SageMakerProvider sageMakerProvider(GatewayProperties props, SecretProvider secretProvider,
                                               RestClient.Builder restClientBuilder) {
        // Signed per request with a key pair, like Bedrock, so TLS only: the quota tracker keys on one api-key.
        return new SageMakerProvider(secretProvider, props.getProviders().getSagemaker().getRegion(),
                tlsOnly("sagemaker", restClientBuilder));
    }

    /**
     * Gemini on Vertex AI. Registers on {@code enabled}: its credential is a Google one, found per call (see
     * {@link VertexAiProvider}), not an API key. Like Bedrock it is TLS only, with no upstream quota tracking keyed
     * on an API key. A project is required, and its absence stops startup rather than leave the provider out quietly.
     */
    @Bean
    @ConditionalOnMissingBean(VertexAiProvider.class)
    @ConditionalOnProperty(name = "dvara.llm-gateway.providers.vertex-ai.enabled", havingValue = "true")
    public VertexAiProvider vertexAiProvider(GatewayProperties props, SecretProvider secretProvider,
                                             RestClient.Builder restClientBuilder) {
        GatewayProperties.VertexAiConfig cfg = props.getProviders().getVertexAi();
        if (cfg.getProject() == null || cfg.getProject().isBlank()) {
            throw new IllegalStateException("Vertex AI is enabled but has no project: set VERTEX_AI_PROJECT "
                    + "(dvara.llm-gateway.providers.vertex-ai.project)");
        }
        VertexAiProvider provider = new VertexAiProvider(secretProvider, new VertexAiProvider.Settings(cfg.getProject(),
                cfg.getLocation(), cfg.getBaseUrl(), cfg.getCredentialsFile(), cfg.getTokenUrl()),
                tlsOnly(VertexAiProvider.NAME, restClientBuilder));
        provider.setImageFetcher(imageFetcher(props));
        return provider;
    }

    /**
     * Anthropic's models on Vertex AI. Registers on {@code enabled}, as Vertex AI does: the credential is a Google one,
     * found per call (see {@link VertexAnthropicProvider}). TLS only, and a missing project stops startup.
     */
    @Bean
    @ConditionalOnMissingBean(VertexAnthropicProvider.class)
    @ConditionalOnProperty(name = "dvara.llm-gateway.providers.vertex-anthropic.enabled", havingValue = "true")
    public VertexAnthropicProvider vertexAnthropicProvider(GatewayProperties props, SecretProvider secretProvider,
                                                           RestClient.Builder restClientBuilder) {
        GatewayProperties.VertexAiConfig cfg = props.getProviders().getVertexAnthropic();
        if (cfg.getProject() == null || cfg.getProject().isBlank()) {
            throw new IllegalStateException("Anthropic on Vertex AI is enabled but has no project: set "
                    + "VERTEX_ANTHROPIC_PROJECT (dvara.llm-gateway.providers.vertex-anthropic.project)");
        }
        return new VertexAnthropicProvider(secretProvider, new VertexAiProvider.Settings(cfg.getProject(),
                cfg.getLocation(), cfg.getBaseUrl(), cfg.getCredentialsFile(), cfg.getTokenUrl()),
                tlsOnly(VertexAnthropicProvider.NAME, restClientBuilder));
    }

    /** The image-URL fetcher for providers that take bytes only (#55); the disabled one unless turned on. */
    static com.dvarahq.providers.support.ImageFetcher imageFetcher(GatewayProperties props) {
        GatewayProperties.ImageFetchConfig cfg = props.getImageFetch();
        if (!cfg.isEnabled()) {
            return com.dvarahq.providers.support.ImageFetcher.DISABLED;
        }
        return new com.dvarahq.providers.support.ImageFetcher(true, cfg.getMaxBytes(), cfg.getTimeout(),
                java.util.Set.copyOf(cfg.getContentTypes()));
    }

    @Bean
    @ConditionalOnMissingBean(AzureOpenAiProvider.class)
    @ConditionalOnExpression("(T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.azure-openai.api-key:}') "
            + "or '${dvara.llm-gateway.providers.azure-openai.enabled:false}' == 'true' "
            + "or '${dvara.llm-gateway.providers.azure-openai.auth:}' == 'entra') "
            + "and T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.azure-openai.base-url:}')")
    public AzureOpenAiProvider azureOpenAiProvider(GatewayProperties props, SecretProvider secretProvider,
                                                    RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getAzureOpenai();
        RestClient.Builder builder = clientFor("azure-openai", restClientBuilder, secretProvider);
        if ("entra".equalsIgnoreCase(cfg.getAuth() == null ? "" : cfg.getAuth().trim())) {
            GatewayProperties.EntraConfig entra = cfg.getEntra();
            com.dvarahq.providers.azureopenai.EntraIdTokens.Settings settings =
                    com.dvarahq.providers.azureopenai.EntraIdTokens.Settings.of(
                            com.dvarahq.providers.azureopenai.EntraIdTokens.Mode.parse(entra.getMode()),
                            entra.getClientId(), entra.getTenantId(), System::getenv);
            // The token client is a copy taken before the base URL is set, so it carries the same TLS and proxy.
            com.dvarahq.providers.azureopenai.EntraIdTokens tokens = new com.dvarahq.providers.azureopenai.EntraIdTokens(
                    builder.clone().build(), settings,
                    () -> secretProvider.getSecret("provider.azure-openai.client-secret").orElse(null));
            return new AzureOpenAiProvider(tokens, cfg.getBaseUrl(), builder)
                    .responsesApiVersion(cfg.getResponsesApiVersion());
        }
        return new AzureOpenAiProvider(secretProvider, cfg.getBaseUrl(), builder)
                .responsesApiVersion(cfg.getResponsesApiVersion());
    }

    @Bean
    @ConditionalOnMissingBean(AzureAiProvider.class)
    @ConditionalOnExpression("(T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.azure-ai.api-key:}') "
            + "or '${dvara.llm-gateway.providers.azure-ai.enabled:false}' == 'true' "
            + "or '${dvara.llm-gateway.providers.azure-ai.auth:}' == 'entra') "
            + "and T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.azure-ai.base-url:}')")
    public AzureAiProvider azureAiProvider(GatewayProperties props, SecretProvider secretProvider,
                                           RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getAzureAi();
        RestClient.Builder builder = clientFor(AzureAiProvider.TYPE, restClientBuilder, secretProvider);
        return azureAi(cfg, cfg.getBaseUrl(), secretProvider, builder);
    }

    /**
     * An Azure AI Foundry provider for {@code cfg}, signed in with Entra ID when {@code auth} is {@code entra} and with
     * the api-key otherwise. The token client is a copy of {@code builder} taken before the base URL is set, so it
     * carries the same TLS and proxy.
     */
    static AzureAiProvider azureAi(GatewayProperties.ProviderConfig cfg, String baseUrl, SecretProvider secretProvider,
                                   RestClient.Builder builder) {
        if ("entra".equalsIgnoreCase(cfg.getAuth() == null ? "" : cfg.getAuth().trim())) {
            GatewayProperties.EntraConfig entra = cfg.getEntra();
            com.dvarahq.providers.azureopenai.EntraIdTokens.Settings settings =
                    com.dvarahq.providers.azureopenai.EntraIdTokens.Settings.of(
                            com.dvarahq.providers.azureopenai.EntraIdTokens.Mode.parse(entra.getMode()),
                            entra.getClientId(), entra.getTenantId(), System::getenv);
            com.dvarahq.providers.azureopenai.EntraIdTokens tokens = new com.dvarahq.providers.azureopenai.EntraIdTokens(
                    builder.clone().build(), settings,
                    () -> secretProvider.getSecret("provider.azure-ai.client-secret").orElse(null));
            return new AzureAiProvider(tokens, baseUrl, cfg.getApiVersion(), builder);
        }
        return new AzureAiProvider(secretProvider, baseUrl, cfg.getApiVersion(), builder);
    }

    @Bean
    @ConditionalOnMissingBean(MistralProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.mistral.api-key:}') "
            + "or '${dvara.llm-gateway.providers.mistral.enabled:false}' == 'true'")
    public MistralProvider mistralProvider(GatewayProperties props, SecretProvider secretProvider,
                                           RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getMistral();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : MISTRAL_BASE_URL;
        RestClient.Builder builder = clientFor("mistral", restClientBuilder, secretProvider);
        return new MistralProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(CohereProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.cohere.api-key:}') "
            + "or '${dvara.llm-gateway.providers.cohere.enabled:false}' == 'true'")
    public CohereProvider cohereProvider(GatewayProperties props, SecretProvider secretProvider,
                                         RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getCohere();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : COHERE_BASE_URL;
        RestClient.Builder builder = clientFor("cohere", restClientBuilder, secretProvider);
        return new CohereProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(GroqProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.groq.api-key:}') "
            + "or '${dvara.llm-gateway.providers.groq.enabled:false}' == 'true'")
    public GroqProvider groqProvider(GatewayProperties props, SecretProvider secretProvider,
                                     RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getGroq();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : GROQ_BASE_URL;
        RestClient.Builder builder = clientFor("groq", restClientBuilder, secretProvider);
        return new GroqProvider(secretProvider, baseUrl, builder);
    }

    // -------------------------------------------------------------------------
    // First-class OpenAI-compatible providers. Each follows the
    // exact same pattern as GroqProvider above — lazy-registered when the
    // corresponding api-key property is non-blank, default base URL pointing
    // at the canonical upstream endpoint.
    // -------------------------------------------------------------------------

    @Bean
    @ConditionalOnMissingBean(QwenProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.qwen.api-key:}') "
            + "or '${dvara.llm-gateway.providers.qwen.enabled:false}' == 'true'")
    public QwenProvider qwenProvider(GatewayProperties props, SecretProvider secretProvider,
                                     RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getQwen();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : QWEN_BASE_URL;
        RestClient.Builder builder = clientFor("qwen", restClientBuilder, secretProvider);
        return new QwenProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(DeepSeekProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.deepseek.api-key:}') "
            + "or '${dvara.llm-gateway.providers.deepseek.enabled:false}' == 'true'")
    public DeepSeekProvider deepSeekProvider(GatewayProperties props, SecretProvider secretProvider,
                                              RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getDeepseek();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : DEEPSEEK_BASE_URL;
        RestClient.Builder builder = clientFor("deepseek", restClientBuilder, secretProvider);
        return new DeepSeekProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(MoonshotProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.moonshot.api-key:}') "
            + "or '${dvara.llm-gateway.providers.moonshot.enabled:false}' == 'true'")
    public MoonshotProvider moonshotProvider(GatewayProperties props, SecretProvider secretProvider,
                                              RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getMoonshot();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : MOONSHOT_BASE_URL;
        RestClient.Builder builder = clientFor("moonshot", restClientBuilder, secretProvider);
        return new MoonshotProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(ChatGlmProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.chatglm.api-key:}') "
            + "or '${dvara.llm-gateway.providers.chatglm.enabled:false}' == 'true'")
    public ChatGlmProvider chatGlmProvider(GatewayProperties props, SecretProvider secretProvider,
                                            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getChatglm();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : CHATGLM_BASE_URL;
        RestClient.Builder builder = clientFor("chatglm", restClientBuilder, secretProvider);
        return new ChatGlmProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(GrokProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.grok.api-key:}') "
            + "or '${dvara.llm-gateway.providers.grok.enabled:false}' == 'true'")
    public GrokProvider grokProvider(GatewayProperties props, SecretProvider secretProvider,
                                      RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getGrok();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : GROK_BASE_URL;
        RestClient.Builder builder = clientFor("grok", restClientBuilder, secretProvider);
        return new GrokProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(DatabricksProvider.class)
    @ConditionalOnExpression("(T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.databricks.api-key:}') "
            + "or '${dvara.llm-gateway.providers.databricks.enabled:false}' == 'true' "
            + "or '${dvara.llm-gateway.providers.databricks.auth:}' == 'oauth') "
            + "and T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.databricks.base-url:}')")
    public DatabricksProvider databricksProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.DatabricksConfig cfg = props.getProviders().getDatabricks();
        if ("oauth".equalsIgnoreCase(cfg.getAuth() == null ? "" : cfg.getAuth().trim())) {
            RestClient.Builder builder = tlsOnly("databricks", restClientBuilder);
            // The token client is a copy taken before the base URL is set, so it carries the same TLS and proxy.
            DatabricksOAuthTokens tokens = new DatabricksOAuthTokens(builder.clone().build(), cfg.getBaseUrl(),
                    cfg.getClientId(),
                    workspaceId -> secretProvider.getSecret("provider.databricks.client-secret", workspaceId).orElse(null));
            return new DatabricksProvider(tokens, cfg.getBaseUrl(), builder);
        }
        return new DatabricksProvider(secretProvider, cfg.getBaseUrl(), clientFor("databricks", restClientBuilder, secretProvider));
    }

    @Bean
    @ConditionalOnMissingBean(VllmProvider.class)
    @ConditionalOnExpression("(T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.vllm.api-key:}') "
            + "or '${dvara.llm-gateway.providers.vllm.enabled:false}' == 'true') "
            + "and T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.vllm.base-url:}')")
    public VllmProvider vllmProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getVllm();
        String baseUrl = cfg.getBaseUrl();
        RestClient.Builder builder = clientFor("vllm", restClientBuilder, secretProvider);
        return new VllmProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(NvidiaNimProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.nvidia-nim.api-key:}') "
            + "or '${dvara.llm-gateway.providers.nvidia-nim.enabled:false}' == 'true'")
    public NvidiaNimProvider nvidiaNimProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getNvidiaNim();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : NVIDIA_NIM_BASE_URL;
        RestClient.Builder builder = clientFor("nvidia-nim", restClientBuilder, secretProvider);
        return new NvidiaNimProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(TogetherProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.together.api-key:}') "
            + "or '${dvara.llm-gateway.providers.together.enabled:false}' == 'true'")
    public TogetherProvider togetherProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getTogether();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : TOGETHER_BASE_URL;
        RestClient.Builder builder = clientFor("together", restClientBuilder, secretProvider);
        return new TogetherProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(FireworksProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.fireworks.api-key:}') "
            + "or '${dvara.llm-gateway.providers.fireworks.enabled:false}' == 'true'")
    public FireworksProvider fireworksProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getFireworks();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : FIREWORKS_BASE_URL;
        RestClient.Builder builder = clientFor("fireworks", restClientBuilder, secretProvider);
        return new FireworksProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(OpenRouterProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.openrouter.api-key:}') "
            + "or '${dvara.llm-gateway.providers.openrouter.enabled:false}' == 'true'")
    public OpenRouterProvider openRouterProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getOpenrouter();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : OPENROUTER_BASE_URL;
        RestClient.Builder builder = clientFor("openrouter", restClientBuilder, secretProvider);
        return new OpenRouterProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(DeepInfraProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.deepinfra.api-key:}') "
            + "or '${dvara.llm-gateway.providers.deepinfra.enabled:false}' == 'true'")
    public DeepInfraProvider deepInfraProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getDeepinfra();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : DEEPINFRA_BASE_URL;
        RestClient.Builder builder = clientFor("deepinfra", restClientBuilder, secretProvider);
        return new DeepInfraProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(CerebrasProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.cerebras.api-key:}') "
            + "or '${dvara.llm-gateway.providers.cerebras.enabled:false}' == 'true'")
    public CerebrasProvider cerebrasProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getCerebras();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : CEREBRAS_BASE_URL;
        RestClient.Builder builder = clientFor("cerebras", restClientBuilder, secretProvider);
        return new CerebrasProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(SambaNovaProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.sambanova.api-key:}') "
            + "or '${dvara.llm-gateway.providers.sambanova.enabled:false}' == 'true'")
    public SambaNovaProvider sambaNovaProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getSambanova();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : SAMBANOVA_BASE_URL;
        RestClient.Builder builder = clientFor("sambanova", restClientBuilder, secretProvider);
        return new SambaNovaProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(PerplexityProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.perplexity.api-key:}') "
            + "or '${dvara.llm-gateway.providers.perplexity.enabled:false}' == 'true'")
    public PerplexityProvider perplexityProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getPerplexity();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : PERPLEXITY_BASE_URL;
        RestClient.Builder builder = clientFor("perplexity", restClientBuilder, secretProvider);
        return new PerplexityProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(ElevenLabsProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.elevenlabs.api-key:}') "
            + "or '${dvara.llm-gateway.providers.elevenlabs.enabled:false}' == 'true'")
    public ElevenLabsProvider elevenLabsProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getElevenlabs();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : ELEVENLABS_BASE_URL;
        RestClient.Builder builder = clientFor("elevenlabs", restClientBuilder, secretProvider);
        return new ElevenLabsProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(DeepgramProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.deepgram.api-key:}') "
            + "or '${dvara.llm-gateway.providers.deepgram.enabled:false}' == 'true'")
    public DeepgramProvider deepgramProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getDeepgram();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : DEEPGRAM_BASE_URL;
        RestClient.Builder builder = clientFor("deepgram", restClientBuilder, secretProvider);
        return new DeepgramProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(TavilyProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.tavily.api-key:}') "
            + "or '${dvara.llm-gateway.providers.tavily.enabled:false}' == 'true'")
    public TavilyProvider tavilyProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getTavily();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : TAVILY_BASE_URL;
        RestClient.Builder builder = clientFor("tavily", restClientBuilder, secretProvider);
        return new TavilyProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(VoyageProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.voyage.api-key:}') "
            + "or '${dvara.llm-gateway.providers.voyage.enabled:false}' == 'true'")
    public VoyageProvider voyageProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getVoyage();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : VOYAGE_BASE_URL;
        RestClient.Builder builder = clientFor("voyage", restClientBuilder, secretProvider);
        return new VoyageProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(JinaProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.jina.api-key:}') "
            + "or '${dvara.llm-gateway.providers.jina.enabled:false}' == 'true'")
    public JinaProvider jinaProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getJina();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : JINA_BASE_URL;
        RestClient.Builder builder = clientFor("jina", restClientBuilder, secretProvider);
        return new JinaProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(NomicProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.nomic.api-key:}') "
            + "or '${dvara.llm-gateway.providers.nomic.enabled:false}' == 'true'")
    public NomicProvider nomicProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getNomic();
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : NOMIC_BASE_URL;
        RestClient.Builder builder = clientFor("nomic", restClientBuilder, secretProvider);
        return new NomicProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(TypeSafeProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.typesafe.api-key:}') "
            + "or '${dvara.llm-gateway.providers.typesafe.enabled:false}' == 'true'")
    public TypeSafeProvider typeSafeProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getTypesafe();
        String baseUrl = cfg.getBaseUrl() != null && !cfg.getBaseUrl().isBlank() ? cfg.getBaseUrl() : TYPESAFE_BASE_URL;
        RestClient.Builder builder = clientFor("typesafe", restClientBuilder, secretProvider);
        return new TypeSafeProvider(secretProvider, baseUrl, builder);
    }

    @Bean
    @ConditionalOnMissingBean(CloudflareProvider.class)
    @ConditionalOnExpression("(T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.cloudflare.api-key:}') "
            + "or '${dvara.llm-gateway.providers.cloudflare.enabled:false}' == 'true') "
            + "and T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.cloudflare.base-url:}')")
    public CloudflareProvider cloudflareProvider(GatewayProperties props, SecretProvider secretProvider,
            RestClient.Builder restClientBuilder) {
        GatewayProperties.ProviderConfig cfg = props.getProviders().getCloudflare();
        RestClient.Builder builder = clientFor("cloudflare", restClientBuilder, secretProvider);
        return new CloudflareProvider(secretProvider, cfg.getBaseUrl(), builder);
    }

    @Bean
    @ConditionalOnMissingBean(ErnieProvider.class)
    @ConditionalOnExpression("T(org.springframework.util.StringUtils).hasText('${dvara.llm-gateway.providers.ernie.api-key:}') "
            + "or '${dvara.llm-gateway.providers.ernie.enabled:false}' == 'true' "
            + "or '${dvara.llm-gateway.providers.ernie.auth:}' == 'access-token'")
    public ErnieProvider ernieProvider(GatewayProperties props, SecretProvider secretProvider,
                                       RestClient.Builder restClientBuilder) {
        GatewayProperties.ErnieConfig cfg = props.getProviders().getErnie();
        RestClient.Builder builder = clientFor("ernie", restClientBuilder, secretProvider);
        if (ErnieProvider.Auth.parse(cfg.getAuth()) == ErnieProvider.Auth.ACCESS_TOKEN) {
            String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : ErnieProvider.V1_BASE_URL;
            // The token client is a copy taken before the base URL is set, so it carries the same TLS and proxy.
            ErnieAccessTokens tokens = new ErnieAccessTokens(builder.clone().baseUrl(baseUrl).build(), cfg.getClientId(),
                    () -> secretProvider.getSecret("provider.ernie.client-secret").orElse(null));
            return new ErnieProvider(tokens, baseUrl, builder);
        }
        String baseUrl = cfg.getBaseUrl() != null ? cfg.getBaseUrl() : ErnieProvider.V2_BASE_URL;
        return new ErnieProvider(secretProvider, baseUrl, cfg.getAppId(), builder);
    }

    @Bean
    @ConditionalOnMissingBean(MockProvider.class)
    @ConditionalOnProperty(name = "dvara.llm-gateway.providers.mock.enabled", havingValue = "true")
    public MockProvider mockProvider(GatewayProperties props, Environment environment,
                                     ObjectProvider<MockMatcherTelemetry> telemetryProvider) {
        warnIfMockEnabledOnProd(environment);
        GatewayProperties.MockConfig cfg = props.getProviders().getMock();

        // Precompile YAML matchers, so bad config fails at startup. File-backed scenarios are
        // loaded by mockScenarioWatcher, whose lifecycle Spring manages through its destroy method.
        List<GatewayProperties.MockMatcher> matcherConfigs = cfg.getMatchers();
        List<CompiledMatcher> compiled = new ArrayList<>(matcherConfigs.size());
        for (int i = 0; i < matcherConfigs.size(); i++) {
            compiled.add(compileMatcher(matcherConfigs.get(i), i));
        }

        MockProvider provider = new MockProvider(cfg.getResponse(), compiled,
                cfg.getLatencyMs(), cfg.getStreamTokenDelayMs(), cfg.getErrorRate());
        provider.setImageTokens(cfg.getImageTokens(), cfg.getImageTokensLow());

        // Wire telemetry if a bean exists; otherwise the provider keeps its no-op default.
        MockMatcherTelemetry telemetry = telemetryProvider.getIfAvailable();
        if (telemetry != null) {
            provider.setTelemetry(telemetry);
        }

        return provider;
    }

    /**
     * Registers the mock scenario watcher as a Spring-managed bean with {@code close} as its destroy
     * method, so the {@link java.nio.file.WatchService} handle and its daemon thread are released
     * when the context shuts down. A JVM shutdown hook would accumulate across repeated
     * test-context bootstraps.
     *
     * <p>The watcher is started before the initial {@code loadAll()}, so a file created between the
     * two cannot be missed. A file present at startup may be loaded twice, once by each, and the two
     * loads produce the same matcher list.
     *
     * <p>Returns {@code null} when the scenarios directory is blank, missing or not a directory.
     * Spring treats a null bean as a placeholder, calls no destroy method, and the gateway continues
     * with YAML matchers only.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "dvara.llm-gateway.providers.mock.enabled", havingValue = "true")
    public MockScenarioWatcher mockScenarioWatcher(GatewayProperties props, MockProvider provider,
                                                    ObjectProvider<MockMatcherTelemetry> telemetryProvider) {
        Path scenariosDir = resolveScenariosDir(props.getProviders().getMock().getScenariosDir());
        if (scenariosDir == null) {
            return null;
        }
        MockScenarioWatcher watcher = new MockScenarioWatcher(scenariosDir, provider::replaceFileScenarios);
        MockMatcherTelemetry telemetry = telemetryProvider.getIfAvailable();
        if (telemetry != null) {
            watcher.setTelemetry(telemetry);
        }
        watcher.start();
        // Pick up files present at startup. A file created between watcher.start() and this
        // loadAll() is seen by both; a duplicate reload yields the same list.
        provider.replaceFileScenarios(MockScenarioLoader.loadAll(scenariosDir));
        return watcher;
    }

    /**
     * Resolves the configured {@code scenarios-dir} to an absolute path,
     * logging and returning {@code null} if the path is blank, missing,
     * or not a directory. This is intentionally forgiving: an absent or
     * typo'd directory should not abort gateway startup — it just means
     * no file scenarios, and the gateway continues with YAML matchers and
     * the default response.
     */
    static Path resolveScenariosDir(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path resolved = Paths.get(configured).toAbsolutePath();
        if (!java.nio.file.Files.isDirectory(resolved)) {
            log.warn("Mock scenarios directory '{}' does not exist or is not a directory — no file scenarios loaded",
                    resolved);
            return null;
        }
        log.info("Mock scenarios directory resolved to {}", resolved);
        return resolved;
    }

    /**
     * Precompiles a single configured matcher. Throws early with a clear error
     * message if either the predicate or required fields are missing, so the
     * gateway refuses to start with a broken matcher configuration rather than
     * failing lazily at request time.
     *
     * @param config the matcher configuration from {@code application.yml}
     * @param index  zero-based position in the {@code matchers} list, used
     *               as the default name when {@code config.name} is blank —
     *               stable across JVM restarts so log grep-ability is preserved
     */
    static CompiledMatcher compileMatcher(GatewayProperties.MockMatcher config, int index) {
        if (config.getWhen() == null || config.getWhen().isBlank()) {
            throw new IllegalArgumentException(
                    "Mock matcher at index " + index + " (name='" + config.getName()
                            + "') is missing the 'when' Groovy predicate");
        }
        if (config.getResponse() == null) {
            throw new IllegalArgumentException(
                    "Mock matcher at index " + index + " (name='" + config.getName()
                            + "') is missing the 'response' field");
        }
        String name = config.getName() != null && !config.getName().isBlank()
                ? config.getName()
                : "matcher-" + index;
        return new CompiledMatcher(name, new MatcherEvaluator(config.getWhen()), config.getResponse());
    }

    /**
     * Emits a WARN log when the Mock provider is activated on a Spring profile
     * that is not on the dev allow-list. Bundling Groovy means anyone who
     * flips {@code dvara.llm-gateway.providers.mock.enabled=true} in production can
     * execute arbitrary code inside the gateway JVM — this warning makes
     * accidental prod activation visible in log aggregation.
     *
     * <p>Suppresses the warning only when <b>every</b> active profile is on
     * the dev allow-list. Mixing a dev profile with a non-dev one (e.g.
     * {@code spring.profiles.active=dev,prod}) still triggers the warning —
     * the presence of a non-dev profile dominates.
     */
    static void warnIfMockEnabledOnProd(Environment environment) {
        String[] activeProfiles = environment.getActiveProfiles();
        boolean looksLikeDev = activeProfiles.length == 0
                || Arrays.stream(activeProfiles).map(String::toLowerCase).allMatch(DEV_PROFILES::contains);
        if (!looksLikeDev) {
            log.warn("Mock provider is enabled on profile(s) {}. Scripted mock responses allow arbitrary code "
                            + "execution in the gateway JVM. Disable dvara.llm-gateway.providers.mock.enabled for production.",
                    Arrays.toString(activeProfiles));
        }
    }
}