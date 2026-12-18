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

import com.dvarahq.core.provider.LlmProvider;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.ProviderTypes;
import com.dvarahq.providers.anthropic.AnthropicProvider;
import com.dvarahq.providers.azureai.AzureAiProvider;
import com.dvarahq.providers.azureopenai.AzureOpenAiProvider;
import com.dvarahq.providers.bedrock.BedrockProvider;
import com.dvarahq.providers.cerebras.CerebrasProvider;
import com.dvarahq.providers.chatglm.ChatGlmProvider;
import com.dvarahq.providers.cohere.CohereProvider;
import com.dvarahq.providers.deepinfra.DeepInfraProvider;
import com.dvarahq.providers.deepseek.DeepSeekProvider;
import com.dvarahq.providers.fireworks.FireworksProvider;
import com.dvarahq.providers.gemini.GeminiProvider;
import com.dvarahq.providers.grok.GrokProvider;
import com.dvarahq.providers.groq.GroqProvider;
import com.dvarahq.providers.mistral.MistralProvider;
import com.dvarahq.providers.ernie.ErnieProvider;
import com.dvarahq.providers.cloudflare.CloudflareProvider;
import com.dvarahq.providers.typesafe.TypeSafeProvider;
import com.dvarahq.providers.moonshot.MoonshotProvider;
import com.dvarahq.providers.nvidianim.NvidiaNimProvider;
import com.dvarahq.providers.ollama.OllamaProvider;
import com.dvarahq.providers.openai.OpenAiProvider;
import com.dvarahq.providers.openrouter.OpenRouterProvider;
import com.dvarahq.providers.perplexity.PerplexityProvider;
import com.dvarahq.providers.elevenlabs.ElevenLabsProvider;
import com.dvarahq.providers.deepgram.DeepgramProvider;
import com.dvarahq.providers.tavily.TavilyProvider;
import com.dvarahq.providers.voyage.VoyageProvider;
import com.dvarahq.providers.jina.JinaProvider;
import com.dvarahq.providers.nomic.NomicProvider;
import com.dvarahq.providers.qwen.QwenProvider;
import com.dvarahq.providers.sambanova.SambaNovaProvider;
import com.dvarahq.providers.together.TogetherProvider;
import com.dvarahq.providers.vertexai.VertexAiProvider;
import com.dvarahq.providers.vertexai.VertexAnthropicProvider;
import com.dvarahq.providers.vllm.VllmProvider;
import com.dvarahq.providers.databricks.DatabricksProvider;
import com.dvarahq.providers.sagemaker.SageMakerProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * Builds a built-in provider while the gateway runs, wired exactly as the beans built at startup: the response size
 * limits, the TLS settings and the upstream quota tracking. A module that manages providers at runtime uses it with a
 * {@link com.dvarahq.core.provider.ProviderRegistry} of its own.
 *
 * <p>The key is never given here. Each call looks it up as {@code provider.<type>.api-key}, so the instance reads
 * the same credentials as a provider configured at startup.
 */
public class ProviderFactory {

    /** The types this factory builds: the built-in adapters, without the test provider ({@link ProviderTypes#ALL}). */
    public static final List<String> TYPES = ProviderTypes.ALL;

    /**
     * What to build. {@code baseUrl} is read by every type but Bedrock, which reads {@code region}; a blank one means
     * the type's usual endpoint. Vertex AI reads both, {@code region} as its location, and {@code project}; a blank
     * one of either means the configured value. Its credential is found per call, as for a provider configured at
     * startup. {@code apiVersion} is Azure OpenAI's Responses API version, or Azure AI Foundry's api-version, or blank.
     */
    public record Spec(String type, String baseUrl, String region, String apiVersion, String project) {

        /** A spec with no project, which only Vertex AI reads. */
        public Spec(String type, String baseUrl, String region, String apiVersion) {
            this(type, baseUrl, region, apiVersion, null);
        }
    }

    private final ProviderAutoConfiguration wiring;
    private final GatewayProperties props;
    private final ObjectProvider<SecretProvider> secrets;
    private final ObjectProvider<RestClient.Builder> builders;
    /** Where an Anthropic provider keeps batch input files; empty when none is registered. */
    private final ObjectProvider<com.dvarahq.core.batch.BatchInputFileStore> batchInputFiles;

    ProviderFactory(ProviderAutoConfiguration wiring, GatewayProperties props, ObjectProvider<SecretProvider> secrets,
                    ObjectProvider<RestClient.Builder> builders,
                    ObjectProvider<com.dvarahq.core.batch.BatchInputFileStore> batchInputFiles) {
        this.wiring = wiring;
        this.props = props;
        this.secrets = secrets;
        this.builders = builders;
        this.batchInputFiles = batchInputFiles;
    }

    /**
     * A new provider for this spec.
     *
     * @throws IllegalArgumentException for an unknown type, Azure OpenAI or Azure AI Foundry with no base URL, or
     *                                  Vertex AI with no
     *                                  project or a location that is not one
     */
    public LlmProvider create(Spec spec) {
        String type = spec.type() == null ? "" : spec.type().trim().toLowerCase(java.util.Locale.ROOT);
        String url = blank(spec.baseUrl()) ? null : spec.baseUrl().trim();
        RestClient.Builder base = builders.getIfAvailable(RestClient::builder);
        return switch (type) {
            case "openai" -> new OpenAiProvider(secret(), or(url, ProviderAutoConfiguration.OPENAI_BASE_URL),
                    keyed(type, base));
            case "anthropic" -> {
                AnthropicProvider anthropic = new AnthropicProvider(secret(), url, keyed(type, base),
                        props.getProviders().getAnthropic().getApiVersion());
                anthropic.setPromptCacheMarker(props.getProviders().getAnthropic().isPromptCacheMarker());
                anthropic.setBatchInputFileStore(batchInputFiles.getIfAvailable());
                yield anthropic;
            }
            case "gemini" -> {
                GeminiProvider gemini = new GeminiProvider(secret(), or(url, ProviderAutoConfiguration.GEMINI_BASE_URL),
                        keyed(type, base));
                gemini.setImageFetcher(ProviderAutoConfiguration.imageFetcher(props));
                yield gemini;
            }
            case "azure-openai" -> {
                if (url == null) {
                    throw new IllegalArgumentException("Azure OpenAI needs a base URL.");
                }
                yield new AzureOpenAiProvider(secret(), url, keyed(type, base))
                        .responsesApiVersion(blank(spec.apiVersion()) ? null : spec.apiVersion().trim());
            }
            case "azure-ai" -> {
                if (url == null) {
                    throw new IllegalArgumentException("Azure AI Foundry needs a base URL.");
                }
                GatewayProperties.ProviderConfig cfg = props.getProviders().getAzureAi();
                if (!blank(spec.apiVersion())) {
                    GatewayProperties.ProviderConfig copy = new GatewayProperties.ProviderConfig();
                    copy.setAuth(cfg.getAuth());
                    copy.setEntra(cfg.getEntra());
                    copy.setApiVersion(spec.apiVersion().trim());
                    cfg = copy;
                }
                yield ProviderAutoConfiguration.azureAi(cfg, url, secret(), keyed(type, base));
            }
            case "mistral" -> new MistralProvider(secret(), or(url, ProviderAutoConfiguration.MISTRAL_BASE_URL),
                    keyed(type, base));
            case "cohere" -> new CohereProvider(secret(), or(url, ProviderAutoConfiguration.COHERE_BASE_URL),
                    keyed(type, base));
            case "groq" -> new GroqProvider(secret(), or(url, ProviderAutoConfiguration.GROQ_BASE_URL),
                    keyed(type, base));
            case "qwen" -> new QwenProvider(secret(), or(url, ProviderAutoConfiguration.QWEN_BASE_URL),
                    keyed(type, base));
            case "deepseek" -> new DeepSeekProvider(secret(), or(url, ProviderAutoConfiguration.DEEPSEEK_BASE_URL),
                    keyed(type, base));
            case "moonshot" -> new MoonshotProvider(secret(), or(url, ProviderAutoConfiguration.MOONSHOT_BASE_URL),
                    keyed(type, base));
            case "chatglm" -> new ChatGlmProvider(secret(), or(url, ProviderAutoConfiguration.CHATGLM_BASE_URL),
                    keyed(type, base));
            case "grok" -> new GrokProvider(secret(), or(url, ProviderAutoConfiguration.GROK_BASE_URL),
                    keyed(type, base));
            case "vllm" -> {
                if (url == null) {
                    throw new IllegalArgumentException("vLLM needs a base URL.");
                }
                yield new VllmProvider(secret(), url, keyed(type, base));
            }
            case "databricks" -> {
                if (url == null) {
                    throw new IllegalArgumentException("Databricks needs the workspace URL as its base URL.");
                }
                yield new DatabricksProvider(secret(), url, keyed(type, base));
            }
            case "nvidia-nim" -> new NvidiaNimProvider(secret(), or(url, ProviderAutoConfiguration.NVIDIA_NIM_BASE_URL),
                    keyed(type, base));
            case "together" -> new TogetherProvider(secret(), or(url, ProviderAutoConfiguration.TOGETHER_BASE_URL),
                    keyed(type, base));
            case "fireworks" -> new FireworksProvider(secret(), or(url, ProviderAutoConfiguration.FIREWORKS_BASE_URL),
                    keyed(type, base));
            case "openrouter" -> new OpenRouterProvider(secret(), or(url, ProviderAutoConfiguration.OPENROUTER_BASE_URL),
                    keyed(type, base));
            case "deepinfra" -> new DeepInfraProvider(secret(), or(url, ProviderAutoConfiguration.DEEPINFRA_BASE_URL),
                    keyed(type, base));
            case "cerebras" -> new CerebrasProvider(secret(), or(url, ProviderAutoConfiguration.CEREBRAS_BASE_URL),
                    keyed(type, base));
            case "sambanova" -> new SambaNovaProvider(secret(), or(url, ProviderAutoConfiguration.SAMBANOVA_BASE_URL),
                    keyed(type, base));
            case "perplexity" -> new PerplexityProvider(secret(), or(url, ProviderAutoConfiguration.PERPLEXITY_BASE_URL),
                    keyed(type, base));
            case "elevenlabs" -> new ElevenLabsProvider(secret(), or(url, ProviderAutoConfiguration.ELEVENLABS_BASE_URL),
                    keyed(type, base));
            case "deepgram" -> new DeepgramProvider(secret(), or(url, ProviderAutoConfiguration.DEEPGRAM_BASE_URL),
                    keyed(type, base));
            case "tavily" -> new TavilyProvider(secret(), or(url, ProviderAutoConfiguration.TAVILY_BASE_URL),
                    keyed(type, base));
            case "voyage" -> new VoyageProvider(secret(), or(url, ProviderAutoConfiguration.VOYAGE_BASE_URL),
                    keyed(type, base));
            case "jina" -> new JinaProvider(secret(), or(url, ProviderAutoConfiguration.JINA_BASE_URL),
                    keyed(type, base));
            case "nomic" -> new NomicProvider(secret(), or(url, ProviderAutoConfiguration.NOMIC_BASE_URL),
                    keyed(type, base));
            case "typesafe" -> new TypeSafeProvider(secret(), or(url, ProviderAutoConfiguration.TYPESAFE_BASE_URL),
                    keyed(type, base));
            case "cloudflare" -> {
                if (url == null || url.isBlank()) {
                    throw new IllegalArgumentException("cloudflare needs a base_url that names the account: "
                            + "https://api.cloudflare.com/client/v4/accounts/<account id>/ai");
                }
                yield new CloudflareProvider(secret(), url, keyed(type, base));
            }
            case "ernie" -> new ErnieProvider(secret(), or(url, ErnieProvider.V2_BASE_URL),
                    props.getProviders().getErnie().getAppId(), keyed(type, base));
            case "ollama" -> {
                OllamaProvider ollama = new OllamaProvider(or(url, props.getProviders().getOllama().getBaseUrl()),
                        wiring.tlsOnly(type, base));
                ollama.setImageFetcher(ProviderAutoConfiguration.imageFetcher(props));
                ollama.setStructuredOutputs(props.getProviders().getOllama().isStructuredOutputs());
                yield ollama;
            }
            case "bedrock" -> {
                String region = blank(spec.region()) ? props.getProviders().getBedrock().getRegion() : spec.region().trim();
                BedrockProvider bedrock = new BedrockProvider(secret(), region, wiring.tlsOnly(type, base));
                bedrock.setImageFetcher(ProviderAutoConfiguration.imageFetcher(props));
                bedrock.setPromptCacheMarker(props.getProviders().getBedrock().isPromptCacheMarker());
                yield bedrock;
            }
            case "sagemaker" -> new SageMakerProvider(secret(),
                    blank(spec.region()) ? props.getProviders().getSagemaker().getRegion() : spec.region().trim(),
                    wiring.tlsOnly(type, base));
            case "vertex-ai" -> {
                GatewayProperties.VertexAiConfig cfg = props.getProviders().getVertexAi();
                String project = blank(spec.project()) ? cfg.getProject() : spec.project().trim();
                if (blank(project)) {
                    throw new IllegalArgumentException("Vertex AI needs a Google Cloud project.");
                }
                String location = blank(spec.region()) ? cfg.getLocation() : spec.region().trim();
                VertexAiProvider vertex = new VertexAiProvider(secret(), new VertexAiProvider.Settings(project,
                        location, or(url, cfg.getBaseUrl()), cfg.getCredentialsFile(), cfg.getTokenUrl()),
                        wiring.tlsOnly(type, base));
                vertex.setImageFetcher(ProviderAutoConfiguration.imageFetcher(props));
                yield vertex;
            }
            case "vertex-anthropic" -> {
                GatewayProperties.VertexAiConfig cfg = props.getProviders().getVertexAnthropic();
                String project = blank(spec.project()) ? cfg.getProject() : spec.project().trim();
                if (blank(project)) {
                    throw new IllegalArgumentException("Anthropic on Vertex AI needs a Google Cloud project.");
                }
                String location = blank(spec.region()) ? cfg.getLocation() : spec.region().trim();
                yield new VertexAnthropicProvider(secret(), new VertexAiProvider.Settings(project, location,
                        or(url, cfg.getBaseUrl()), cfg.getCredentialsFile(), cfg.getTokenUrl()),
                        wiring.tlsOnly(type, base));
            }
            default -> throw new IllegalArgumentException("Unknown provider type '" + spec.type() + "'. Known: "
                    + String.join(", ", TYPES) + ".");
        };
    }

    private RestClient.Builder keyed(String type, RestClient.Builder base) {
        return wiring.clientFor(type, base, secret());
    }

    private SecretProvider secret() {
        SecretProvider secret = secrets.getIfAvailable();
        if (secret == null) {
            throw new IllegalStateException("No secret provider: a provider that takes a key cannot be built.");
        }
        return secret;
    }

    private static String or(String value, String fallback) {
        return value != null ? value : fallback;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
