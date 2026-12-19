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
package com.dvarahq.server.service;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.provider.LlmProvider;
import com.dvarahq.core.provider.ProviderOperation;
import com.dvarahq.core.provider.RoutingStrategy;
import com.dvarahq.core.resilience.FallbackResolver;
import com.dvarahq.core.resilience.ProviderHealthRegistry;
import com.dvarahq.core.cost.CostEstimator;
import com.dvarahq.core.routing.CanaryConfig;
import com.dvarahq.core.routing.CanaryMetricsCollector;
import com.dvarahq.core.routing.LatencyTracker;
import com.dvarahq.core.routing.RequestContext;
import com.dvarahq.core.routing.RouteConfig;
import com.dvarahq.core.routing.ShadowDispatcher;
import com.dvarahq.server.metrics.GatewayMetrics;
import com.dvarahq.server.web.TraceIdFilter;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.dvarahq.providers.support.CredentialInterceptor;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Selects the appropriate {@link LlmProvider} for a given request and delegates the call.
 * Uses a {@link RoutingStrategy} for provider selection (round-robin, weighted, or
 * model-prefix). Falls back to simple first-match if no routing strategy is configured.
 *
 * <p>When a primary provider fails with a retriable error (PROVIDER_ERROR or
 * PROVIDER_CIRCUIT_OPEN), the dispatcher iterates through fallback providers
 * (skipping unhealthy ones) before giving up.</p>
 *
 * <p>Capability-aware filtering is applied before routing and during failover:
 * providers that cannot handle the requested {@code response_format} are excluded
 * from the candidate pool. This is a correctness constraint, not an optimisation.</p>
 */
@Service
public class ProviderDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ProviderDispatcher.class);

    // OTel GenAI semantic-convention `gen_ai.provider.name` values, keyed on the lower-cased
    // DVARA provider name. Providers with an enumerated semconv value are mapped; the
    // OpenAI-compatible long-tail (qwen/moonshot/chatglm/ollama/mock, …) falls back to
    // the lower-cased brand slug.
    private static final Map<String, String> GEN_AI_PROVIDER_NAME = Map.ofEntries(
            Map.entry("openai", "openai"),
            Map.entry("anthropic", "anthropic"),
            Map.entry("bedrock", "aws.bedrock"),
            Map.entry("azure-openai", "azure.ai.openai"),
            Map.entry("azure-ai", "azure.ai.inference"),
            Map.entry("gemini", "gcp.gemini"),
            Map.entry("vertex-ai", "gcp.vertex_ai"),
            Map.entry("vertex-anthropic", "gcp.vertex_ai"),
            Map.entry("cohere", "cohere"),
            Map.entry("mistral", "mistral_ai"),
            Map.entry("deepseek", "deepseek"),
            Map.entry("groq", "groq"),
            Map.entry("grok", "x_ai"));

    // The convention deprecated `gen_ai.system` for `gen_ai.provider.name`, and renamed two
    // values on the way. `gen_ai.system` is still sent, with its old values, so dashboards
    // built on it keep working; these are the two that differ.
    private static final Map<String, String> GEN_AI_SYSTEM_OLD_VALUES = Map.of(
            "azure-openai", "az.ai.openai",
            "azure-ai", "az.ai.inference",
            "grok", "xai");

    /** Asked on every use, so providers added or removed at runtime are seen at once. */
    private final com.dvarahq.core.provider.ProviderRegistry registry;
    private final RoutingStrategy routingStrategy;
    private final ProviderHealthRegistry healthRegistry;
    private final FallbackResolver fallbackResolver;
    private final GatewayMetrics metrics;
    private final ObservationRegistry observationRegistry;
    /** Null when nothing records latency. Recording into a sink that discards is not recording. */
    private final LatencyTracker latencyTracker;
    private final CanaryMetricsCollector canaryMetricsCollector;
    /** Null when nothing here can price a call; a canary comparison then records $0. */
    private final CostEstimator costEstimator;
    /** Null when no module dispatches shadow traffic. A configured shadow then says so at startup. */
    private final ShadowDispatcher shadowDispatcher;

    // OTel GenAI semantic-convention attributes (gen_ai.*) are emitted on the provider
    // spans in addition to the existing provider/model/token attributes. Default on;
    // an operator can suppress them (e.g. cardinality concerns) without losing the
    // legacy attributes. Field default true so direct (non-Spring) construction in
    // tests defaults to enabled.
    @Value("${management.tracing.genai-semconv.enabled:true}")
    private boolean genaiSemconvEnabled = true;

    /** The providers given, fixed: for tests and callers outside Spring. */
    public ProviderDispatcher(List<LlmProvider> providers,
                              RoutingStrategy routingStrategy,
                              ProviderHealthRegistry healthRegistry,
                              FallbackResolver fallbackResolver,
                              GatewayMetrics metrics,
                              ObservationRegistry observationRegistry,
                              @org.springframework.lang.Nullable LatencyTracker latencyTracker,
                              CanaryMetricsCollector canaryMetricsCollector,
                              org.springframework.beans.factory.ObjectProvider<CostEstimator> costEstimator,
                              @org.springframework.lang.Nullable ShadowDispatcher shadowDispatcher) {
        this(com.dvarahq.core.provider.ProviderRegistry.of(providers), routingStrategy, healthRegistry,
                fallbackResolver, metrics, observationRegistry, latencyTracker,
                canaryMetricsCollector, costEstimator, shadowDispatcher);
    }

    /**
     * The registry when one is registered; otherwise the provider beans, read once on first use. ObjectProviders, so
     * a context with no provider configured still starts.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ProviderDispatcher(org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.provider.ProviderRegistry> registry,
                              org.springframework.beans.factory.ObjectProvider<LlmProvider> providers,
                              RoutingStrategy routingStrategy,
                              ProviderHealthRegistry healthRegistry,
                              FallbackResolver fallbackResolver,
                              GatewayMetrics metrics,
                              ObservationRegistry observationRegistry,
                              @org.springframework.lang.Nullable LatencyTracker latencyTracker,
                              CanaryMetricsCollector canaryMetricsCollector,
                              org.springframework.beans.factory.ObjectProvider<CostEstimator> costEstimator,
                              @org.springframework.lang.Nullable ShadowDispatcher shadowDispatcher) {
        this(ProviderRegistries.of(registry, providers), routingStrategy, healthRegistry,
                fallbackResolver, metrics, observationRegistry, latencyTracker,
                canaryMetricsCollector, costEstimator, shadowDispatcher);
    }

    public ProviderDispatcher(com.dvarahq.core.provider.ProviderRegistry registry,
                              RoutingStrategy routingStrategy,
                              ProviderHealthRegistry healthRegistry,
                              FallbackResolver fallbackResolver,
                              GatewayMetrics metrics,
                              ObservationRegistry observationRegistry,
                              @org.springframework.lang.Nullable LatencyTracker latencyTracker,
                              CanaryMetricsCollector canaryMetricsCollector,
                              org.springframework.beans.factory.ObjectProvider<CostEstimator> costEstimator,
                              @org.springframework.lang.Nullable ShadowDispatcher shadowDispatcher) {
        this.registry = registry;
        this.routingStrategy = routingStrategy;
        this.healthRegistry = healthRegistry;
        this.fallbackResolver = fallbackResolver;
        this.metrics = metrics;
        this.observationRegistry = observationRegistry;
        this.latencyTracker = latencyTracker;
        this.canaryMetricsCollector = canaryMetricsCollector;
        this.costEstimator = costEstimator.getIfAvailable();
        this.shadowDispatcher = shadowDispatcher;
    }

    public ChatResponse chat(ChatRequest request) {
        RequestContext routingCtx = RequestContext.builder().build();
        Selection selection = selectChat(request, routingCtx);
        LlmProvider primary = selection.provider();
        final ChatRequest req = applyResolvedModel(request, routingCtx);
        Refusal refusal = primaryRefusal(req, selection);
        checkAnthropicOnly(req, selection);
        checkResponsesApiOnly(req, selection);
        checkGeminiCache(req, selection);
        recordIntelligentRoutingMetric(routingCtx);
        setProviderAttribute(primary.name());
        setServedModelAttribute(req.getModel());
        Observation obs = Observation.createNotStarted("gateway.provider.chat", observationRegistry)
                .lowCardinalityKeyValue("provider", primary.name())
                .lowCardinalityKeyValue("model", req.getModel());
        addGenAiRequestAttrs(obs, primary.name(), req.getModel(), "chat", req.getMaxTokens(), req.getTemperature());
        addSessionId(obs);
        obs.start();
        try {
            ChatResponse response;
            long startNanos = System.nanoTime();
            ProviderCall<ChatResponse> fallbackCall = (p, r) -> {
                long fbStart = System.nanoTime();
                ChatResponse fbResponse = p.chat(ProviderShapes.forProvider(p, r));
                nameServingProvider(obs, p.name());
                long fbLatencyMs = (System.nanoTime() - fbStart) / 1_000_000;
                if (latencyTracker != null) {
                    latencyTracker.record(p.name(), r.getModel(), fbLatencyMs);
                }
                return fbResponse;
            };
            try {
                if (selection.unavailable() != null) {
                    // The route's provider is paused: nothing is sent to it, and the route's chain takes the call.
                    throw selection.unavailable();
                }
                if (refusal != null) {
                    throw refusal.error();
                }
                response = primary.chat(ProviderShapes.forProvider(primary, req));
                long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
                if (latencyTracker != null) {
                    latencyTracker.record(primary.name(), req.getModel(), latencyMs);
                }
                recordCanaryMetrics(primary.name(), req, response, latencyMs, false, routingCtx);
            } catch (GatewayException e) {
                if (refusal != null && e == refusal.error()) {
                    response = afterRefusal(refusal, req, primary, routingCtx, startNanos, fallbackCall);
                } else if (e == selection.unavailable()) {
                    response = attemptFallback(req, primary, e, routingCtx, startNanos, fallbackCall);
                } else if (isFallbackEligible(e)) {
                    long errorLatencyMs = (System.nanoTime() - startNanos) / 1_000_000;
                    recordCanaryMetrics(primary.name(), req, null, errorLatencyMs, true, routingCtx);
                    response = attemptFallback(req, primary, e, routingCtx, startNanos, fallbackCall);
                } else {
                    long errorLatencyMs = (System.nanoTime() - startNanos) / 1_000_000;
                    recordCanaryMetrics(primary.name(), req, null, errorLatencyMs, true, routingCtx);
                    throw e;
                }
            }
            if (response.getUsage() != null) {
                obs.highCardinalityKeyValue("input_tokens", String.valueOf(response.getUsage().getPromptTokens()));
                obs.highCardinalityKeyValue("output_tokens", String.valueOf(response.getUsage().getCompletionTokens()));
            }
            addGenAiResponseAttrs(obs, response);

            // Shadow dispatch (async, never blocks primary response)
            dispatchShadowIfConfigured(req, response, startNanos, routingCtx);

            return response;
        } catch (Exception e) {
            obs.error(e);
            throw e;
        } finally {
            obs.stop();
        }
    }

    public Iterator<SseChunk> streamChat(ChatRequest request) {
        RequestContext routingCtx = RequestContext.builder().build();
        Selection selection = selectChat(request, routingCtx);
        LlmProvider primary = selection.provider();
        final ChatRequest req = applyResolvedModel(request, routingCtx);
        Refusal refusal = primaryRefusal(req, selection);
        checkAnthropicOnly(req, selection);
        checkResponsesApiOnly(req, selection);
        checkGeminiCache(req, selection);
        recordIntelligentRoutingMetric(routingCtx);
        setProviderAttribute(primary.name());
        setServedModelAttribute(req.getModel());
        Observation obs = Observation.createNotStarted("gateway.provider.stream", observationRegistry)
                .lowCardinalityKeyValue("provider", primary.name())
                .lowCardinalityKeyValue("model", req.getModel());
        addGenAiRequestAttrs(obs, primary.name(), req.getModel(), "chat", req.getMaxTokens(), req.getTemperature());
        addSessionId(obs);
        long startNanos = System.nanoTime();
        ProviderCall<Iterator<SseChunk>> fallbackCall = (p, r) -> {
            Iterator<SseChunk> stream = p.streamChat(ProviderShapes.forProvider(p, r));
            nameServingProvider(obs, p.name());
            return stream;
        };
        return obs.observe(() -> {
            if (refusal != null) {
                // Nothing is opened on the refused target; the route's chain may take the call.
                return afterRefusal(refusal, req, primary, routingCtx, startNanos, fallbackCall);
            }
            if (selection.unavailable() != null) {
                // The route's provider is paused: nothing is opened on it, and the route's chain takes the call.
                return attemptFallback(req, primary, selection.unavailable(), routingCtx, startNanos, fallbackCall);
            }
            try {
                Iterator<SseChunk> stream = primary.streamChat(ProviderShapes.forProvider(primary, req));
                return countedForCanary(stream, primary.name(), req, routingCtx, startNanos);
            } catch (GatewayException e) {
                // A stream that fails to open is counted as an error, as a failed chat call is.
                recordCanaryMetrics(primary.name(), req, null, (System.nanoTime() - startNanos) / 1_000_000,
                        true, routingCtx);
                // Only while opening the stream (#7 REQ-CPF-08): once an iterator is returned, a failure
                // reading it is the caller's, and no second provider starts.
                if (isFallbackEligible(e)) {
                    return attemptFallback(req, primary, e, routingCtx, startNanos, fallbackCall);
                }
                throw e;
            }
        });
    }

    /**
     * The request's input tokens as the provider routing picks would count them, with no model called:
     * empty when that provider cannot count, or is paused, and the caller estimates instead. Routed exactly
     * as a call would be, so the count is the one the call would be charged.
     */
    public java.util.OptionalInt countInputTokens(ChatRequest request) {
        RequestContext routingCtx = RequestContext.builder().build();
        Selection selection = selectChat(request, routingCtx);
        ChatRequest req = applyResolvedModel(request, routingCtx);
        Refusal refusal = primaryRefusal(req, selection);
        if (refusal != null) {
            // A count calls no model and does not fail over: the refusal is the answer.
            refusal.report(req, selection.provider().name());
            throw refusal.error();
        }
        checkAnthropicOnly(req, selection);
        checkResponsesApiOnly(req, selection);
        checkGeminiCache(req, selection);
        setProviderAttribute(selection.provider().name());
        setServedModelAttribute(req.getModel());
        if (selection.unavailable() != null) {
            return java.util.OptionalInt.empty();
        }
        return selection.provider().countInputTokens(ProviderShapes.forProvider(selection.provider(), req));
    }

    /**
     * A request only an Anthropic provider can serve is refused on any other, naming the provider: extended
     * thinking changes the answer, so serving it without would serve a different request. What only tunes how
     * Anthropic serves the call — a field the gateway does not model, a block type it does not read,
     * {@code cache_control}, the beta header — is left out for another provider, logged and counted. A provider
     * that marks its own prompt cache takes the caller's {@code cache_control} markers instead. A paused
     * primary is left to its route's chain, which skips a provider that cannot take the request.
     */
    /**
     * A request with something only a provider with OpenAI's Responses API can serve (a tool type the gateway
     * cannot translate) is refused on any other, naming what and the provider. A paused primary is left to its
     * route's chain, which skips a provider that cannot take the request.
     */
    private void checkResponsesApiOnly(ChatRequest request, Selection selection) {
        if (selection.unavailable() != null || selection.provider().takesResponsesApi()
                || request.getResponsesApiOnly() == null || request.getResponsesApiOnly().isEmpty()) {
            return;
        }
        throw new GatewayException("UNSUPPORTED_CAPABILITY", "This request routes to provider "
                + selection.provider().name() + ", which has no Responses API to send it to as it came, and it "
                + "carries what the gateway cannot translate: " + String.join("; ", request.getResponsesApiOnly())
                + ". Route the model to OpenAI or Azure OpenAI, or send the request without it.");
    }

    /**
     * A request that names a Gemini context cache is refused on a provider that does not serve Gemini's caches,
     * naming the provider: the cache holds part of the request, at Google, so any other provider would answer
     * without it. A paused primary is left to its route's chain, which skips such a provider.
     */
    private void checkGeminiCache(ChatRequest request, Selection selection) {
        if (selection.unavailable() != null || !request.namesGeminiCache()
                || selection.provider().servesGeminiCachedContent()) {
            return;
        }
        throw new GatewayException("UNSUPPORTED_CAPABILITY", "This request routes to provider "
                + selection.provider().name() + ", which does not serve Gemini's context caches, and it names "
                + "one (cachedContent). Route the model to Gemini's API, or send the request without the cache.");
    }

    /** Where a Gemini context cache is created: the provider routing picks for its model, and the model it is sent. */
    public record GeminiCacheTarget(LlmProvider provider, String model) {}

    /**
     * The provider and model a Gemini context cache for {@code request}'s model is created on, routed exactly as a
     * call to that model would be, so a later call that names the cache reaches the same provider. There is no
     * fallback: a cache lives with the provider, and the credential, that created it.
     *
     * @throws GatewayException {@code UNSUPPORTED_CAPABILITY} when routing picks a provider that does not serve
     *                          Gemini's context caches; the routing refusal when the provider is paused
     */
    public GeminiCacheTarget geminiCacheTarget(ChatRequest request) {
        RequestContext routingCtx = RequestContext.builder().build();
        Selection selection = selectChat(request, routingCtx);
        ChatRequest req = applyResolvedModel(request, routingCtx);
        if (selection.unavailable() != null) {
            throw selection.unavailable();
        }
        Refusal refusal = primaryRefusal(req, selection);
        if (refusal != null) {
            refusal.report(req, selection.provider().name());
            throw refusal.error();
        }
        LlmProvider provider = selection.provider();
        if (!provider.servesGeminiCachedContent()) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "Model " + request.getModel() + " routes to "
                    + "provider " + provider.name() + ", which does not serve Gemini's context caches. Context "
                    + "caches are served on Gemini's API (Google AI) only, not on Vertex AI or another provider.");
        }
        setProviderAttribute(provider.name());
        setServedModelAttribute(req.getModel());
        return new GeminiCacheTarget(provider, req.getModel());
    }

    /**
     * The provider a Gemini context cache was created on, by name.
     *
     * @throws GatewayException {@code NO_PROVIDER} when that provider is no longer configured
     */
    public LlmProvider geminiCacheProvider(String name) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> p.name().equals(name) && p.servesGeminiCachedContent())
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "The provider that holds this context cache is no longer configured: " + name));
        setProviderAttribute(provider.name());
        return provider;
    }

    private void checkAnthropicOnly(ChatRequest request, Selection selection) {
        if (selection.unavailable() != null || selection.provider().speaksAnthropicMessages()) {
            return;
        }
        List<String> anthropicOnly = request.anthropicOnly();
        if (!anthropicOnly.isEmpty()) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "This request routes to provider "
                    + selection.provider().name() + ", which cannot be given what only an Anthropic provider "
                    + "serves: " + String.join("; ", anthropicOnly) + ". Route the model to Anthropic, or send "
                    + "the request without " + (anthropicOnly.size() == 1 ? "it." : "them."));
        }
        if (request.getAnthropic() == null) {
            return;
        }
        List<String> ignored = new java.util.ArrayList<>(request.getAnthropic().ignoredByOthers());
        // A provider with its own prompt cache marker puts one where the caller marked; each marker past the
        // model's limit is left out and counted.
        int markers = request.cacheMarkers().size();
        int placed = markers == 0 ? 0 : selection.provider().takesCacheMarkers(request);
        if (placed > 0) {
            ignored.remove("cache_control");
            for (int i = placed; i < markers; i++) {
                metrics.recordAnthropicFieldDropped("cache_control");
            }
        }
        ignored.forEach(metrics::recordAnthropicFieldDropped);
        if (log.isDebugEnabled() && (!ignored.isEmpty() || request.getAnthropic().beta() != null)) {
            log.debug("Provider [{}] does not speak the Anthropic Messages API; left out for it: {}, beta {}",
                    selection.provider().name(), ignored, request.getAnthropic().beta());
        }
    }

    /**
     * Resolves a batch-capable provider for the Batch API surface. A batch's file
     * upload, submit, poll, and results all must hit the <em>same</em> provider (the file id is
     * provider-scoped), so the surface resolves the provider once (optionally by an explicit
     * {@code providerHint} = provider name) and reuses it across the lifecycle, persisting the
     * resolved name on the batch job.
     *
     * @throws GatewayException {@code NO_CAPABLE_PROVIDER} if no registered provider advertises
     *                          {@code capabilities().supportsBatch()}, or the hint names one that
     *                          isn't batch-capable.
     */
    public LlmProvider selectBatchProvider(String providerHint) {
        List<LlmProvider> capable = registry.current().stream()
                .filter(p -> p.capabilities().supportsBatch())
                .toList();
        if (capable.isEmpty()) {
            throw new GatewayException("NO_CAPABLE_PROVIDER",
                    "No registered provider supports the Batch API. Configure an OpenAI, Azure OpenAI, Anthropic "
                            + "or Gemini provider (dvara.llm-gateway.providers.openai.api-key, for example).");
        }
        if (providerHint != null && !providerHint.isBlank()) {
            return capable.stream()
                    .filter(p -> p.name().equalsIgnoreCase(providerHint.trim()))
                    .findFirst()
                    .orElseThrow(() -> new GatewayException("NO_CAPABLE_PROVIDER",
                            "Provider '" + providerHint + "' is not a registered batch-capable provider."));
        }
        return capable.get(0);
    }

    public EmbeddingResponse embed(EmbeddingRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> ProviderOperation.EMBEDDINGS.servedBy(p, request.getModel()))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for embedding model: " + request.getModel()
                        + ". Configure dvara.llm-gateway.providers.openai.api-key to enable OpenAI embeddings."));
        Observation obs = Observation.createNotStarted("gateway.provider.embed", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.EMBEDDINGS.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());   // the embed path never stamped its provider
            try {
                return provider.embed(request);
            } catch (GatewayException e) {
                if (isFallbackEligible(e)) {
                    // For embeddings, find other embedding-capable providers
                    List<LlmProvider> fallbacks = registry.current().stream()
                            .filter(p -> ProviderOperation.EMBEDDINGS.servedBy(p, request.getModel()))
                            .filter(p -> !p.name().equals(provider.name()))
                            .filter(p -> healthRegistry.isAvailable(p.name()))
                            .filter(p -> embeddingAllowed(request, p.name()))
                            .toList();
                    for (LlmProvider fallback : fallbacks) {
                        try {
                            log.info("Embedding fallback from [{}] to [{}]", provider.name(), fallback.name());
                            // The same two moves as attemptFallback: the row's provider follows the
                            // fallback, and the failed primary's credential does not.
                            setProviderAttribute(fallback.name());
                            clearCredentialFingerprint();
                            EmbeddingResponse served = fallback.embed(request);
                            nameServingProvider(obs, fallback.name());
                            return served;
                        } catch (GatewayException fe) {
                            log.warn("Embedding fallback provider [{}] also failed: {}", fallback.name(), fe.getMessage());
                        }
                    }
                }
                throw e;
            }
        });
    }

    /**
     * Sends a moderation call to the first provider that serves its model. There is no fallback: a moderation
     * verdict comes from one provider's classifier, and another provider's verdict for the same input is a
     * different answer, not a retry of the same one.
     */
    public com.dvarahq.core.model.ModerationResponse moderate(com.dvarahq.core.model.ModerationRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> ProviderOperation.MODERATION.servedBy(p, request.getModel()))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for moderation model: " + request.getModel()
                        + ". Configure dvara.llm-gateway.providers.openai.api-key to enable OpenAI moderations."));
        Observation obs = Observation.createNotStarted("gateway.provider.moderate", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.MODERATION.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            return provider.moderate(request);
        });
    }

    /**
     * Starts a video job on the first provider that serves its model. There is no fallback: another provider's
     * model makes a different video at a different price, which is not a retry of the same call.
     */
    public com.dvarahq.core.model.VideoJob createVideo(com.dvarahq.core.model.VideoRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> ProviderOperation.VIDEO_GENERATION.servedBy(p, request.getModel()))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for video model: " + request.getModel()
                        + ". Configure dvara.llm-gateway.providers.openai.api-key to enable OpenAI videos."));
        Observation obs = Observation.createNotStarted("gateway.provider.videos", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.VIDEO_GENERATION.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            setServedModelAttribute(request.getModel());
            return provider.createVideo(request);
        });
    }

    /**
     * Sends an image generation to the first provider that serves its model. There is no fallback: another
     * provider's model draws a different picture at a different price, which is not a retry of the same call.
     */
    public com.dvarahq.core.model.ImageResponse generateImages(com.dvarahq.core.model.ImageRequest request) {
        LlmProvider provider = imageProvider(request.getModel(), ProviderOperation.IMAGE_GENERATION, "image generation");
        return observeImages(provider, request.getModel(), ProviderOperation.IMAGE_GENERATION,
                () -> provider.generateImages(request));
    }

    /** Sends an image edit to the first provider that serves its model, with no fallback, as a generation. */
    public com.dvarahq.core.model.ImageResponse editImages(com.dvarahq.core.model.ImageRequest request) {
        LlmProvider provider = imageProvider(request.getModel(), ProviderOperation.IMAGE_EDIT, "image edit");
        return observeImages(provider, request.getModel(), ProviderOperation.IMAGE_EDIT,
                () -> provider.editImages(request));
    }

    /** Sends an image variation to the first provider that serves its model, with no fallback. */
    public com.dvarahq.core.model.ImageResponse createImageVariations(com.dvarahq.core.model.ImageRequest request) {
        LlmProvider provider = imageProvider(request.getModel(), ProviderOperation.IMAGE_VARIATION, "image variation");
        return observeImages(provider, request.getModel(), ProviderOperation.IMAGE_VARIATION,
                () -> provider.createImageVariations(request));
    }

    private com.dvarahq.core.model.ImageResponse observeImages(LlmProvider provider, String model,
            ProviderOperation operation,
            java.util.function.Supplier<com.dvarahq.core.model.ImageResponse> call) {
        Observation obs = Observation.createNotStarted("gateway.provider.images", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", model);
        addGenAiRequestAttrs(obs, provider.name(), model, operation.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            return call.get();
        });
    }

    private LlmProvider imageProvider(String model, ProviderOperation operation, String what) {
        return registry.current().stream()
                .filter(p -> operation.servedBy(p, model))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for " + what + " model: " + model
                        + ". Configure dvara.llm-gateway.providers.openai.api-key to enable OpenAI images."));
    }

    /**
     * Sends a rerank call to the first provider that serves its model. There is no fallback: scores from two
     * providers' models are not on the same scale, so another provider's answer is a different ranking, not a
     * retry of the same one.
     */
    public com.dvarahq.core.model.RerankResponse rerank(com.dvarahq.core.model.RerankRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> ProviderOperation.RERANK.servedBy(p, request.getModel()))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for rerank model: " + request.getModel()
                        + ". Configure a provider that reranks, such as Cohere or Bedrock."));
        Observation obs = Observation.createNotStarted("gateway.provider.rerank", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.RERANK.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            return provider.rerank(request);
        });
    }

    /**
     * Opens a speech call on the first provider that serves its model. There is no fallback: another provider's
     * model speaks in a different voice at a different price, which is not a retry of the same call.
     */
    public com.dvarahq.core.model.SpeechResponse speech(com.dvarahq.core.model.SpeechRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> ProviderOperation.SPEECH.servedBy(p, request.getModel()))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for speech model: " + request.getModel()
                        + ". Configure dvara.llm-gateway.providers.openai.api-key to enable OpenAI speech."));
        Observation obs = Observation.createNotStarted("gateway.provider.speech", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.SPEECH.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            return provider.speech(request);
        });
    }

    /**
     * Sends a transcription to the first provider that serves its model. There is no fallback: another provider's
     * model hears the audio differently, at a different price, which is not a retry of the same call.
     */
    public com.dvarahq.core.model.TranscriptionResponse transcribe(com.dvarahq.core.model.TranscriptionRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> ProviderOperation.TRANSCRIPTION.servedBy(p, request.getModel()))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for transcription model: " + request.getModel()
                        + ". Configure dvara.llm-gateway.providers.openai.api-key to enable OpenAI transcription."));
        Observation obs = Observation.createNotStarted("gateway.provider.transcribe", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.TRANSCRIPTION.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            return provider.transcribe(request);
        });
    }

    /**
     * Reads a document on the first provider that serves its model. There is no fallback: another provider's model
     * reads the document differently, at a different price, which is not a retry of the same call.
     */
    public com.dvarahq.core.model.OcrResponse ocr(com.dvarahq.core.model.OcrRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> ProviderOperation.OCR.servedBy(p, request.getModel()))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for OCR model: " + request.getModel()
                        + ". Configure dvara.llm-gateway.providers.mistral.api-key to enable Mistral OCR."));
        Observation obs = Observation.createNotStarted("gateway.provider.ocr", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.OCR.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            return provider.ocr(request);
        });
    }

    /**
     * Sends a decision call to the first provider that serves its model. When that provider fails in a way another
     * may not, the call goes to the next healthy provider that serves the same model, as an embedding does: the same
     * model on another host gives the same kind of answer, billed the same way, in input tokens.
     */
    public com.dvarahq.core.model.DecisionResponse decide(com.dvarahq.core.model.DecisionRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> servesDecisionIn(p, request))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for decision model: " + request.getModel()
                        + " in " + shapeOf(request).displayName() + "'s shape"
                        + ". Configure dvara.llm-gateway.providers.typesafe.api-key, .perplexity.api-key, "
                        + ".cloudflare.api-key or .openai.api-key, or enable Ollama, to enable decision models."));
        Observation obs = Observation.createNotStarted("gateway.provider.decide", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.DECISIONS.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            try {
                return provider.decide(request);
            } catch (GatewayException e) {
                if (isFallbackEligible(e)) {
                    List<LlmProvider> fallbacks = registry.current().stream()
                            .filter(p -> servesDecisionIn(p, request))
                            .filter(p -> !p.name().equals(provider.name()))
                            .filter(p -> healthRegistry.isAvailable(p.name()))
                            .toList();
                    for (LlmProvider fallback : fallbacks) {
                        try {
                            log.info("Decision fallback from [{}] to [{}]", provider.name(), fallback.name());
                            setProviderAttribute(fallback.name());
                            clearCredentialFingerprint();
                            com.dvarahq.core.model.DecisionResponse served = fallback.decide(request);
                            nameServingProvider(obs, fallback.name());
                            return served;
                        } catch (GatewayException fe) {
                            log.warn("Decision fallback provider [{}] also failed: {}", fallback.name(), fe.getMessage());
                        }
                    }
                }
                throw e;
            }
        });
    }

    /** Whether {@code p} serves the request's decision model in the shape the request is written in. */
    private static boolean servesDecisionIn(LlmProvider p, com.dvarahq.core.model.DecisionRequest request) {
        return ProviderOperation.DECISIONS.servedBy(p, request.getModel())
                && spokenShape(p, request.getModel()) == shapeOf(request);
    }

    /** The shape {@code p} takes for {@code model}; System One's when it names none. */
    private static com.dvarahq.core.model.DecisionShape spokenShape(LlmProvider p, String model) {
        com.dvarahq.core.model.DecisionShape shape = p.decisionShape(model);
        return shape == null ? com.dvarahq.core.model.DecisionShape.SYSTEM_ONE : shape;
    }

    private static com.dvarahq.core.model.DecisionShape shapeOf(com.dvarahq.core.model.DecisionRequest request) {
        return request.getShape() == null ? com.dvarahq.core.model.DecisionShape.SYSTEM_ONE : request.getShape();
    }

    /**
     * The shapes of body the configured providers that serve the decision model {@code model} take; empty when none
     * serves it.
     */
    public java.util.Set<com.dvarahq.core.model.DecisionShape> decisionShapes(String model) {
        java.util.Set<com.dvarahq.core.model.DecisionShape> shapes =
                java.util.EnumSet.noneOf(com.dvarahq.core.model.DecisionShape.class);
        if (model != null) {
            registry.current().stream()
                    .filter(p -> ProviderOperation.DECISIONS.servedBy(p, model))
                    .forEach(p -> shapes.add(spokenShape(p, model)));
        }
        return shapes;
    }

    /** Whether some configured provider answers questions with the decision model {@code model}. */
    public boolean servesDecisions(String model) {
        return model != null
                && registry.current().stream().anyMatch(p -> ProviderOperation.DECISIONS.servedBy(p, model));
    }

    /** Whether some configured provider reads documents with {@code model}. */
    public boolean servesOcr(String model) {
        return model != null && registry.current().stream().anyMatch(p -> ProviderOperation.OCR.servedBy(p, model));
    }

    /**
     * Runs a web search on the first provider that serves its model. There is no fallback: another provider's search
     * returns other results at another price, which is not a retry of the same call.
     */
    public com.dvarahq.core.model.SearchResponse search(com.dvarahq.core.model.SearchRequest request) {
        LlmProvider provider = registry.current().stream()
                .filter(p -> ProviderOperation.SEARCH.servedBy(p, request.getModel()))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "No provider configured for search model: " + request.getModel()
                        + ". Configure dvara.llm-gateway.providers.tavily.api-key or "
                        + "dvara.llm-gateway.providers.perplexity.api-key to enable web search."));
        Observation obs = Observation.createNotStarted("gateway.provider.search", observationRegistry)
                .lowCardinalityKeyValue("provider", provider.name())
                .lowCardinalityKeyValue("model", request.getModel());
        addGenAiRequestAttrs(obs, provider.name(), request.getModel(),
                ProviderOperation.SEARCH.operationName(), null, null);
        return obs.observe(() -> {
            setProviderAttribute(provider.name());
            return provider.search(request);
        });
    }

    /**
     * The provider named {@code name}, for a call on a video job it already holds. A provider that has since been
     * removed is not found, and the job can no longer be reached.
     */
    public LlmProvider videoProvider(String name) {
        return registry.current().stream()
                .filter(p -> p.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new GatewayException("NO_PROVIDER",
                        "The provider that holds this video job is no longer configured: " + name));
    }

    /** Stamps the provider and model a video job call went to, for its usage row and access log. */
    public void stampVideoCall(String provider, String model) {
        setProviderAttribute(provider);
        setServedModelAttribute(model);
    }

    /** Whether every guard lets an embeddings request fall back to {@code provider}. */
    private boolean embeddingAllowed(EmbeddingRequest request, String provider) {
        for (com.dvarahq.core.resilience.FallbackTargetGuard guard : fallbackGuards) {
            String reason = guard.refuseEmbedding(request, provider);
            if (reason != null) {
                log.info("Embedding fallback provider [{}] refused: {}", provider, reason);
                return false;
            }
        }
        return true;
    }

    public List<LlmProvider> allProviders() {
        return registry.current();
    }

    private ChatRequest applyResolvedModel(ChatRequest request, RequestContext ctx) {
        String model = ctx.getResolvedModel();
        if (model == null) return request;
        // toBuilder() rather than a hand-rolled copy, so every field (topP, tools, toolChoice...) carries over.
        return request.toBuilder().model(model).build();
    }

    /**
     * The provider a request goes to. {@code unavailable} is set when the route's own choice is paused (its
     * circuit breaker is open, or it is unhealthy) and the route has a fallback chain: the call then goes
     * straight to that chain, and {@code unavailable} is what the caller is told if no target serves it,
     * the same answer a route without a chain gives.
     */
    private record Selection(LlmProvider provider, GatewayException unavailable) {}

    private Selection selectChat(ChatRequest request, RequestContext ctx) {
        List<LlmProvider> capable = capabilityFilter(registry.current(), request);
        if (capable.isEmpty() && hasResponseFormatRequirement(request)) {
            String formatType = responseFormatTypeName(request.getResponseFormat());
            List<String> providerNames = registry.current().stream().map(LlmProvider::name).toList();
            throw new GatewayException("NO_CAPABLE_PROVIDER",
                    "No provider supports response_format: " + formatType
                    + ". Providers on route: " + providerNames
                    + ". Capable providers: []");
        }
        if (capable.isEmpty() && hasToolsRequirement(request)) {
            // tools were requested but no provider on the route supports
            // function calling. Reject explicitly rather than drop the tools.
            List<String> providerNames = registry.current().stream().map(LlmProvider::name).toList();
            throw new GatewayException("NO_CAPABLE_PROVIDER",
                    "No provider supports " + toolsRequirementName(request) + ". Providers on route: "
                    + providerNames + ". Capable providers: []");
        }

        // Filter out unhealthy providers (circuit breakers open) before the routing strategy
        // selects, so a strategy that does not check health itself cannot pick one and pay an
        // extra failed round-trip before attemptFallback recovers.
        List<LlmProvider> healthy = capable.stream()
                .filter(p -> healthRegistry.isAvailable(p.name()))
                .toList();
        LlmProvider selected;
        if (healthy.isEmpty() && !capable.isEmpty()) {
            // Every capable provider is paused by its circuit breaker. That is a temporary outage, so it
            // is answered as one: 503, which a client retries. Handing the list to the strategy gave a
            // 400 saying no provider was configured, which a client does not retry and which was untrue.
            throw new GatewayException("PROVIDER_CIRCUIT_OPEN",
                    "No provider for this request is available right now: "
                    + capable.stream().map(LlmProvider::name).toList()
                    + " paused after too many recent failures. Retry shortly; each is tried again after a"
                    + " short cooldown.");
        }
        GatewayException unavailable = null;
        try {
            selected = routeExplainingAbsence(request, healthy, capable, ctx);
        } catch (GatewayException e) {
            // Leaving paused providers out of the pool is an optimisation, not a verdict: when it leaves a
            // matched route with nothing to pick, the route's chain still gets the call, as it would had the
            // paused provider been called and answered PROVIDER_CIRCUIT_OPEN.
            selected = pausedRouteChoice(request, healthy, capable, ctx);
            if (selected == null) {
                throw e;
            }
            unavailable = e;
        }

        // Expose the matched route id so post-dispatch filters can scope on
        // it (e.g. registered output schemas with routeId). Mirrors the
        // setProviderAttribute / setCanaryVariantAttribute pattern.
        if (ctx.getMatchedRoute() != null) {
            setRouteIdAttribute(ctx.getMatchedRoute().getId());
        }
        return new Selection(selected, unavailable);
    }

    /**
     * The provider a matched route with a fallback chain would have picked had paused providers been left in
     * its pool, when that pick is a paused one; otherwise null.
     */
    private LlmProvider pausedRouteChoice(ChatRequest request, List<LlmProvider> healthy,
                                          List<LlmProvider> capable, RequestContext ctx) {
        RouteConfig route = ctx.getMatchedRoute();
        if (!fallbackOn() || route == null || route.getFallbacks() == null || route.getFallbacks().isEmpty()
                || healthy.size() == capable.size()) {
            return null;
        }
        try {
            LlmProvider choice = routingStrategy.route(request, capable, ctx);
            return choice != null && !healthRegistry.isAvailable(choice.name()) ? choice : null;
        } catch (GatewayException notRoutable) {
            return null;
        }
    }

    private void setRouteIdAttribute(String routeId) {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.getRequest().setAttribute("gateway.route.id", routeId);
        }
    }

    private boolean isFallbackEligible(GatewayException e) {
        // PROVIDER_RATE_LIMITED: the upstream credential is near quota — try the next provider on
        // the route before surfacing a 429 to the client, exactly like a provider error or open circuit.
        return "PROVIDER_ERROR".equals(e.getCode()) || "PROVIDER_CIRCUIT_OPEN".equals(e.getCode())
                || "PROVIDER_RATE_LIMITED".equals(e.getCode());
    }

    // -------------------------------------------------------------------------
    // Route fallback chains (#7)
    // -------------------------------------------------------------------------

    private boolean fallbackEnabled = true;
    private int fallbackMaxAttempts = 3;
    private java.time.Duration fallbackDeadline = java.time.Duration.ofSeconds(60);
    private List<com.dvarahq.core.resilience.FallbackTargetGuard> fallbackGuards = List.of();
    private List<com.dvarahq.core.resilience.PrimaryTargetGuard> primaryGuards = List.of();
    private List<com.dvarahq.core.resilience.FallbackListener> fallbackListeners = List.of();

    /** {@code dvara.llm-gateway.resilience.fallback.*}: on or off, and how far a failover may go. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFallbackSettings(com.dvarahq.autoconfigure.GatewayProperties properties) {
        var f = properties.getResilience().getFallback();
        this.fallbackEnabled = f.isEnabled();
        this.fallbackMaxAttempts = Math.max(0, f.getMaxAttempts());
        this.fallbackDeadline = f.getDeadline() != null ? f.getDeadline() : java.time.Duration.ofSeconds(60);
    }

    /**
     * The resilience settings in force, when the resilience module is on. Failover reads its switch, attempt limit and
     * deadline from them on every failover, so they can change while the gateway runs; without them the values given
     * to {@link #setFallbackSettings} hold.
     */
    private com.dvarahq.autoconfigure.resilience.ResilienceSettings resilienceSettings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setResilienceSettings(com.dvarahq.autoconfigure.resilience.ResilienceSettings settings) {
        this.resilienceSettings = settings;
    }

    private com.dvarahq.autoconfigure.GatewayProperties.FallbackConfig liveFallback() {
        return resilienceSettings == null ? null : resilienceSettings.current().getFallback();
    }

    private boolean fallbackOn() {
        var f = liveFallback();
        return f == null ? fallbackEnabled : f.isEnabled();
    }

    private int fallbackMaxAttempts() {
        var f = liveFallback();
        return f == null ? fallbackMaxAttempts : Math.max(0, f.getMaxAttempts());
    }

    private java.time.Duration fallbackDeadline() {
        var f = liveFallback();
        return f == null || f.getDeadline() == null ? fallbackDeadline : f.getDeadline();
    }

    /** Every guard a fallback target must pass (#7 REQ-CPF-05); none registered allows every target. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFallbackGuards(List<com.dvarahq.core.resilience.FallbackTargetGuard> guards) {
        this.fallbackGuards = guards != null ? List.copyOf(guards) : List.of();
    }

    /** Told when a fallback served a request; none registered changes nothing. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFallbackListeners(List<com.dvarahq.core.resilience.FallbackListener> listeners) {
        this.fallbackListeners = listeners != null ? List.copyOf(listeners) : List.of();
    }

    /** Every guard the first target must pass, with the model it is sent; none registered allows every target. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrimaryGuards(List<com.dvarahq.core.resilience.PrimaryTargetGuard> guards) {
        this.primaryGuards = guards != null ? List.copyOf(guards) : List.of();
    }

    /** A first target a guard refused: the guard, so it can be told once the refusal is the answer, and its error. */
    private record Refusal(com.dvarahq.core.resilience.PrimaryTargetGuard guard, GatewayException error) {
        void report(ChatRequest request, String provider) {
            try {
                guard.refused(request, provider, error);
            } catch (RuntimeException e) {
                // The caller is refused whether or not the guard could record it.
                log.warn("Guard {} failed to record a refusal: {}", guard.getClass().getSimpleName(), e.getMessage());
            }
        }
    }

    /**
     * The first guard's refusal of the request, with the model it will be sent, on the provider routing picked;
     * null when every guard allows it. Not asked when that provider is paused: nothing is sent to it.
     */
    private Refusal primaryRefusal(ChatRequest request, Selection selection) {
        if (primaryGuards.isEmpty() || selection.unavailable() != null) {
            return null;
        }
        for (com.dvarahq.core.resilience.PrimaryTargetGuard guard : primaryGuards) {
            GatewayException error = guard.refuse(request, selection.provider().name());
            if (error != null) {
                return new Refusal(guard, error);
            }
        }
        return null;
    }

    /**
     * The first target was refused: the matched route's chain may serve the request, its targets asked of the
     * fallback guards. Only a route's chain: the same model on another provider is the model that was refused.
     * When no target serves it, the refusal is the answer.
     */
    private <T> T afterRefusal(Refusal refusal, ChatRequest request, LlmProvider primary, RequestContext routingCtx,
                               long startNanos, ProviderCall<T> call) {
        RouteConfig route = routingCtx.getMatchedRoute();
        if (fallbackOn() && route != null && route.getFallbacks() != null && !route.getFallbacks().isEmpty()) {
            try {
                return attemptRouteChain(route, request, primary, refusal.error(), startNanos, call, false);
            } catch (GatewayException noTargetServedIt) {
                // Whatever the chain ran into, the caller is told why the first target was refused.
            }
        }
        refusal.report(request, primary.name());
        throw refusal.error();
    }

    private <T> T attemptFallback(ChatRequest request, LlmProvider failedProvider, GatewayException originalException,
                                  RequestContext routingCtx, long startNanos, ProviderCall<T> call) {
        if (!fallbackOn()) {
            throw originalException;
        }
        RouteConfig route = routingCtx.getMatchedRoute();
        if (route != null) {
            return attemptRouteChain(route, request, failedProvider, originalException, startNanos, call);
        }
        return attemptRegistryFallback(request, failedProvider, originalException, call);
    }

    /**
     * A matched route fails over along its own chain and nowhere else (#7 REQ-CPF-02): each target in
     * order, as a fresh request with that target's model (REQ-CPF-04), and only if the provider serves that
     * model, can take what the request needs, is healthy, and every guard allows it (REQ-CPF-05). At most
     * {@code max-attempts} targets, none started after the deadline (REQ-CPF-07). A route with no chain does
     * not fail over.
     */
    private <T> T attemptRouteChain(RouteConfig route, ChatRequest request, LlmProvider failedProvider,
                                    GatewayException originalException, long startNanos, ProviderCall<T> call) {
        return attemptRouteChain(route, request, failedProvider, originalException, startNanos, call, true);
    }

    /**
     * {@code reportDecisive} is false when the first target was refused by a {@link
     * com.dvarahq.core.resilience.PrimaryTargetGuard}: that refusal is then the answer, so a fallback guard's error
     * is not reported as one.
     */
    private <T> T attemptRouteChain(RouteConfig route, ChatRequest request, LlmProvider failedProvider,
                                    GatewayException originalException, long startNanos, ProviderCall<T> call,
                                    boolean reportDecisive) {
        List<RouteConfig.FallbackTarget> chain = route.getFallbacks() == null ? List.of() : route.getFallbacks();
        if (chain.isEmpty()) {
            throw originalException;
        }
        int maxAttempts = fallbackMaxAttempts();
        java.time.Duration deadline = fallbackDeadline();
        long deadlineNanos = startNanos + deadline.toNanos();
        int attempts = 0;
        boolean capabilityMismatch = false;
        GuardRefusal decisive = null;   // the first refusal by a guard that names the caller's error
        for (int i = 0; i < chain.size(); i++) {
            RouteConfig.FallbackTarget target = chain.get(i);
            if (attempts >= maxAttempts || System.nanoTime() > deadlineNanos) {
                log.warn("Route [{}]: fallback stopped before target {} ({}): {} attempt(s) made, limit {}, deadline {}",
                        route.getId(), i + 1, target.describe(), attempts, maxAttempts, deadline);
                break;
            }
            LlmProvider provider = registry.current().stream().filter(p -> p.name().equals(target.provider())).findFirst().orElse(null);
            if (provider == null) {
                log.warn("Route [{}]: fallback target {} names a provider that is not configured; skipped",
                        route.getId(), target.describe());
                continue;
            }
            // A fresh request per attempt: the caller's and every other attempt's are left as they were.
            ChatRequest mapped = target.model() == null ? request : request.toBuilder().model(target.model()).build();
            if (provider.name().equals(failedProvider.name()) && mapped.getModel().equals(request.getModel())) {
                continue;   // the call that just failed
            }
            if (!provider.supports(mapped)) {
                log.warn("Route [{}]: fallback provider [{}] does not serve model [{}]; skipped",
                        route.getId(), provider.name(), mapped.getModel());
                continue;
            }
            if (capabilityFilter(List.of(provider), mapped).isEmpty()
                    || (carriesImage(mapped) && !provider.capabilities().supportsVision())
                    || (mapped.needsAnthropic() && !provider.speaksAnthropicMessages())
                    || (mapped.namesGeminiCache() && !provider.servesGeminiCachedContent())
                    || (mapped.getResponsesApiOnly() != null && !mapped.getResponsesApiOnly().isEmpty()
                            && !provider.takesResponsesApi())) {
                capabilityMismatch = true;
                log.info("Route [{}]: fallback {} cannot take what the request needs; skipped",
                        route.getId(), target.describe());
                continue;
            }
            if (!healthRegistry.isAvailable(provider.name())) {
                log.debug("Route [{}]: fallback provider [{}] is paused; skipped", route.getId(), provider.name());
                continue;
            }
            GuardRefusal refused = refusal(mapped, provider.name());
            if (refused != null) {
                log.info("Route [{}]: fallback {} refused: {}", route.getId(), target.describe(), refused.reason());
                if (decisive == null && refused.error() != null) {
                    decisive = refused;
                }
                continue;
            }
            attempts++;
            try {
                log.info("Route [{}]: falling back from [{}] to {} (attempt {} of the chain)",
                        route.getId(), failedProvider.name(), target.describe(), i + 1);
                metrics.recordFallback(failedProvider.name(), provider.name());
                setProviderAttribute(provider.name());
                setServedModelAttribute(mapped.getModel());   // billed as the model that served it
                clearCredentialFingerprint();
                T served = call.execute(provider, mapped);
                notifyServed(mapped, failedProvider.name(), provider.name());
                return served;
            } catch (GatewayException e) {
                log.warn("Route [{}]: fallback {} also failed: {}", route.getId(), target.describe(), e.getCode());
                metrics.recordProviderError(provider.name(), e.getCode());
            }
        }
        if (decisive != null) {
            if (reportDecisive) {
                decisive.report();
            }
            throw decisive.error();
        }
        if (attempts == 0 && capabilityMismatch) {
            throw new GatewayException("FAILOVER_CAPABILITY_MISMATCH",
                    "Failover blocked: no fallback on this route can take what the request needs. The primary "
                            + "provider [" + failedProvider.name() + "] failed: " + originalException.getMessage());
        }
        throw originalException;
    }

    /** The first guard's refusal to send {@code request} to {@code provider}, or null when all allow it. */
    private GuardRefusal refusal(ChatRequest request, String provider) {
        for (com.dvarahq.core.resilience.FallbackTargetGuard guard : fallbackGuards) {
            String reason = guard.refuse(request, provider);
            if (reason != null) {
                return new GuardRefusal(guard, request, provider, reason, guard.error(request, provider, reason));
            }
        }
        return null;
    }

    /** A fallback a guard refused, with the error it names for the caller (null when it names none). */
    private record GuardRefusal(com.dvarahq.core.resilience.FallbackTargetGuard guard, ChatRequest request,
                                String provider, String reason, GatewayException error) {
        void report() {
            try {
                guard.refused(request, provider, error);
            } catch (RuntimeException e) {
                // The caller is refused whether or not the guard could record it.
                log.warn("Guard {} failed to record a refusal: {}", guard.getClass().getSimpleName(), e.getMessage());
            }
        }
    }

    /** Tells every listener that a fallback served the request. A listener cannot fail the request. */
    private void notifyServed(ChatRequest request, String failedProvider, String servedBy) {
        for (com.dvarahq.core.resilience.FallbackListener listener : fallbackListeners) {
            try {
                listener.served(request, failedProvider, servedBy);
            } catch (RuntimeException e) {
                log.warn("Fallback listener {} failed: {}", listener.getClass().getSimpleName(), e.getMessage());
            }
        }
    }

    private static boolean carriesImage(ChatRequest request) {
        return request.getMessages() != null && request.getMessages().stream()
                .filter(m -> m != null && m.getContent() != null)
                .flatMap(m -> m.getContent().stream())
                .anyMatch(b -> b instanceof com.dvarahq.core.model.ContentBlock.ImageBlock);
    }

    /**
     * A request that matched no route: the providers registered here that serve the same model, as
     * before #7. It never changes the model, so it never crosses to another model family.
     */
    private <T> T attemptRegistryFallback(ChatRequest request, LlmProvider failedProvider,
                                          GatewayException originalException, ProviderCall<T> call) {
        List<LlmProvider> fallbacks = fallbackResolver.resolve(request, failedProvider, registry.current());

        // Apply capability filtering to fallback candidates
        List<LlmProvider> capableFallbacks = capabilityFilter(fallbacks, request);
        if (request.needsAnthropic()) {
            capableFallbacks = capableFallbacks.stream().filter(LlmProvider::speaksAnthropicMessages).toList();
        }
        if (request.namesGeminiCache()) {
            capableFallbacks = capableFallbacks.stream().filter(LlmProvider::servesGeminiCachedContent).toList();
        }

        if (capableFallbacks.isEmpty() && !fallbacks.isEmpty() && hasResponseFormatRequirement(request)) {
            // Fallbacks exist but none support the required capability
            String formatType = responseFormatTypeName(request.getResponseFormat());
            throw new GatewayException("FAILOVER_CAPABILITY_MISMATCH",
                    "Failover blocked: no fallback provider supports response_format: " + formatType
                    + ". Primary provider [" + failedProvider.name() + "] failed: " + originalException.getMessage());
        }
        if (capableFallbacks.isEmpty() && !fallbacks.isEmpty() && hasToolsRequirement(request)) {
            // fallbacks exist but none support function calling.
            throw new GatewayException("FAILOVER_CAPABILITY_MISMATCH",
                    "Failover blocked: no fallback provider supports " + toolsRequirementName(request) + "."
                    + " Primary provider [" + failedProvider.name() + "] failed: " + originalException.getMessage());
        }

        GuardRefusal decisive = null;   // the first refusal by a guard that names the caller's error
        for (LlmProvider fallback : capableFallbacks) {
            if (!healthRegistry.isAvailable(fallback.name())) {
                log.debug("Skipping unhealthy fallback provider [{}]", fallback.name());
                continue;
            }
            GuardRefusal refused = refusal(request, fallback.name());
            if (refused != null) {
                log.info("Fallback provider [{}] refused: {}", fallback.name(), refused.reason());
                if (decisive == null && refused.error() != null) {
                    decisive = refused;
                }
                continue;
            }
            try {
                log.info("Falling back from [{}] to [{}] for model [{}]",
                        failedProvider.name(), fallback.name(), request.getModel());
                metrics.recordFallback(failedProvider.name(), fallback.name());
                setProviderAttribute(fallback.name());
                // The provider identity moves with the fallback; so must the credential it went out
                // under. The interceptor stamps a fingerprint during the call and nothing else clears
                // it, so a fallback that does not go through the interceptor (Gemini, Bedrock, Ollama)
                // would inherit the failed primary's — a usage row naming one provider and another's
                // credential. A fallback that does go through it re-stamps its own.
                clearCredentialFingerprint();
                T served = call.execute(fallback, request);
                notifyServed(request, failedProvider.name(), fallback.name());
                return served;
            } catch (GatewayException e) {
                log.warn("Fallback provider [{}] also failed: {}", fallback.name(), e.getMessage());
                metrics.recordProviderError(fallback.name(), e.getCode());
            }
        }

        if (decisive != null) {
            decisive.report();
            throw decisive.error();
        }
        throw originalException;
    }

    // -------------------------------------------------------------------------
    // Capability filtering
    // -------------------------------------------------------------------------

    List<LlmProvider> capabilityFilter(List<LlmProvider> candidates, ChatRequest request) {
        List<LlmProvider> result = candidates;

        ResponseFormat format = request.getResponseFormat();
        if (format instanceof ResponseFormat.JsonSchema) {
            result = result.stream()
                    .filter(p -> p.capabilities().supportsStructuredOutputs())
                    .toList();
        } else if (format instanceof ResponseFormat.JsonObject) {
            result = result.stream()
                    .filter(p -> p.capabilities().supportsJsonMode())
                    .toList();
        }

        // a request carrying function-calling tools needs a tool-capable
        // provider. Filtering here (instead of silent-dropping at buildBody)
        // guarantees tools are either translated by a capable provider or the
        // request is explicitly rejected below — never quietly ignored.
        if (hasToolsRequirement(request)) {
            result = result.stream()
                    .filter(p -> p.capabilities().supportsToolCalls())
                    .toList();
            // on a stream the call has to come back through the provider's stream decoder,
            // and only a provider that declares it puts every fragment on the chunk. The same filter
            // serves the primary and every fallback, so a failover cannot land on a provider whose
            // stream would drop the call the primary would have relayed.
            if (request.isStream()) {
                result = result.stream()
                        .filter(p -> p.capabilities().supportsStreamingToolCalls())
                        .toList();
            }
        }

        return result;
    }

    /** What the refusal names: function calling, or function calling on a stream. */
    /**
     * The strategy's choice, with a truthful reason when there is none. A strategy says NO_PROVIDER, "no
     * provider configured for model ... set the key", when a provider that serves the model is configured
     * and was only left out because it cannot take something the request needs, such as tools. The
     * caller was then told to set a key that was already set.
     */
    private LlmProvider routeExplainingAbsence(ChatRequest request, List<LlmProvider> candidates,
                                               List<LlmProvider> capable, RequestContext ctx) {
        try {
            return routingStrategy.route(request, candidates, ctx);
        } catch (GatewayException e) {
            if (!"NO_PROVIDER".equals(e.getCode())) {
                throw e;
            }
            // The only providers for this model are paused, while others are healthy: that is a temporary
            // outage, answered as one (503, retryable), not "not configured" (400, which a client doesn't
            // retry and which is untrue). The all-paused case is answered before the strategy runs.
            List<String> pausedForModel = capable.stream()
                    .filter(p -> !candidates.contains(p))
                    .filter(p -> p.supports(request))
                    .map(LlmProvider::name)
                    .toList();
            if (!pausedForModel.isEmpty()) {
                throw new GatewayException("PROVIDER_CIRCUIT_OPEN",
                        "No provider for model " + request.getModel() + " is available right now: "
                        + pausedForModel + " paused after too many recent failures. Retry shortly; each is"
                        + " tried again after a short cooldown.");
            }
            List<String> servesModel = registry.current().stream()
                    .filter(p -> !capable.contains(p))
                    .filter(p -> p.supports(request))
                    .map(LlmProvider::name)
                    .toList();
            if (servesModel.isEmpty()) {
                throw e;
            }
            String needs = hasToolsRequirement(request) ? toolsRequirementName(request)
                    : hasResponseFormatRequirement(request)
                            ? "response_format: " + responseFormatTypeName(request.getResponseFormat())
                            : "everything this request asks for";
            throw new GatewayException("NO_CAPABLE_PROVIDER", "Provider " + String.join(", ", servesModel)
                    + " serves model " + request.getModel() + " but does not support " + needs + ".");
        }
    }

    private static String toolsRequirementName(ChatRequest request) {
        return request.isStream() ? "tool calls on a stream (streamed function calling)"
                : "tool calls (function calling)";
    }

    private static boolean hasResponseFormatRequirement(ChatRequest request) {
        ResponseFormat format = request.getResponseFormat();
        return format != null && !(format instanceof ResponseFormat.Text);
    }

    /**
     * Whether this request needs a provider that can carry tools — either because it offers
     * definitions, or because its history replays a call only a tool-capable provider can represent.
     * A client is not obliged to resend {@code tools} on a later turn, and a provider that cannot
     * carry the call would drop it and answer plain chat with a 200.
     */
    private static boolean hasToolsRequirement(ChatRequest request) {
        if (request.getTools() != null && !request.getTools().isEmpty()) {
            return true;
        }
        return request.getMessages() != null && request.getMessages().stream()
                .anyMatch(m -> m != null && m.getToolCalls() != null && !m.getToolCalls().isEmpty());
    }

    static String responseFormatTypeName(ResponseFormat format) {
        if (format instanceof ResponseFormat.JsonSchema) return "json_schema";
        if (format instanceof ResponseFormat.JsonObject) return "json_object";
        if (format instanceof ResponseFormat.Text) return "text";
        return "unknown";
    }

    /**
     * Request attribute naming the model the call was actually sent to: the caller's, a pinned or tiered
     * route's, or a fallback target's mapped model. Usage and cost are recorded against it, so a call a
     * backup model served is priced as that model, not as the one the caller named.
     */
    public static final String SERVED_MODEL_ATTR = "gateway.served.model";

    private void setServedModelAttribute(String model) {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null && model != null) {
            attrs.getRequest().setAttribute(SERVED_MODEL_ATTR, model);
        }
    }

    private void setProviderAttribute(String providerName) {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.getRequest().setAttribute("gateway.provider", providerName);
        }
    }

    private void clearCredentialFingerprint() {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.getRequest().removeAttribute(CredentialInterceptor.FINGERPRINT_ATTRIBUTE);
        }
    }

    private void addSessionId(Observation obs) {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            String sessionId = (String) attrs.getRequest().getAttribute(TraceIdFilter.SESSION_ATTR);
            if (sessionId != null) {
                obs.highCardinalityKeyValue("session_id", sessionId);
            }
        }
    }

    /** Maps a DVARA provider name to its OTel GenAI {@code gen_ai.provider.name} value (lower-cased fallback). */
    private static String genAiProviderName(String providerName) {
        String key = providerName == null ? "" : providerName.toLowerCase(Locale.ROOT);
        return GEN_AI_PROVIDER_NAME.getOrDefault(key, key);
    }

    /** The deprecated {@code gen_ai.system} value: the provider name, with the two values the convention renamed. */
    private static String genAiSystem(String providerName) {
        String key = providerName == null ? "" : providerName.toLowerCase(Locale.ROOT);
        return GEN_AI_SYSTEM_OLD_VALUES.getOrDefault(key, genAiProviderName(providerName));
    }

    /**
     * Names on the span the provider that sends the answer. The span starts with the first provider tried; after a
     * failover the provider that answered replaces it, so the trace shows who served the call. The requested model
     * stays as it was asked for, and the served model is on the response attributes.
     */
    private void nameServingProvider(Observation obs, String providerName) {
        obs.lowCardinalityKeyValue("provider", providerName);
        addGenAiProviderAttrs(obs, providerName);
    }

    private void addGenAiProviderAttrs(Observation obs, String providerName) {
        if (!genaiSemconvEnabled) return;
        obs.lowCardinalityKeyValue("gen_ai.provider.name", genAiProviderName(providerName));
        obs.lowCardinalityKeyValue("gen_ai.system", genAiSystem(providerName));
    }

    /**
     * Adds OTel GenAI semantic-convention <em>request</em> attributes to the span,
     * alongside (never replacing) the existing provider/model attributes. Gated by
     * {@code management.tracing.genai-semconv.enabled} (default true).
     *
     * <p>{@code gen_ai.provider.name} (and the deprecated {@code gen_ai.system}, kept for dashboards that read it),
     * {@code gen_ai.request.model} and
     * {@code gen_ai.operation.name} are low-cardinality (bounded sets). The
     * request-specific {@code max_tokens}/{@code temperature} are emitted as
     * high-cardinality so they land on the span without inflating metric tag
     * cardinality (they feed traces, not meters).
     */
    private void addGenAiRequestAttrs(Observation obs, String providerName, String model,
                                      String operation, Integer maxTokens, Double temperature) {
        if (!genaiSemconvEnabled) return;
        addGenAiProviderAttrs(obs, providerName);
        if (model != null) obs.lowCardinalityKeyValue("gen_ai.request.model", model);
        obs.lowCardinalityKeyValue("gen_ai.operation.name", operation);
        if (maxTokens != null) obs.highCardinalityKeyValue("gen_ai.request.max_tokens", String.valueOf(maxTokens));
        if (temperature != null) obs.highCardinalityKeyValue("gen_ai.request.temperature", String.valueOf(temperature));
    }

    /**
     * Adds OTel GenAI semantic-convention <em>response</em> attributes (all
     * high-cardinality: usage tokens, response id/model, finish reasons). Gated by
     * the same flag. No-op on a null response.
     */
    private void addGenAiResponseAttrs(Observation obs, ChatResponse response) {
        if (!genaiSemconvEnabled || response == null) return;
        if (response.getUsage() != null) {
            obs.highCardinalityKeyValue("gen_ai.usage.input_tokens",
                    String.valueOf(response.getUsage().getPromptTokens()));
            obs.highCardinalityKeyValue("gen_ai.usage.output_tokens",
                    String.valueOf(response.getUsage().getCompletionTokens()));
        }
        if (response.getModel() != null) {
            obs.highCardinalityKeyValue("gen_ai.response.model", response.getModel());
        }
        if (response.getId() != null) {
            obs.highCardinalityKeyValue("gen_ai.response.id", response.getId());
        }
        if (response.getChoices() != null && !response.getChoices().isEmpty()) {
            String finishReasons = response.getChoices().stream()
                    .map(ChatResponse.Choice::getFinishReason)
                    .filter(java.util.Objects::nonNull)
                    .collect(Collectors.joining(","));
            if (!finishReasons.isEmpty()) {
                obs.highCardinalityKeyValue("gen_ai.response.finish_reasons", finishReasons);
            }
        }
    }

    private void recordCanaryMetrics(String providerName, ChatRequest request,
                                      ChatResponse response, long latencyMs, boolean error,
                                      RequestContext routingCtx) {
        Optional.ofNullable(routingCtx.getMatchedRoute()).ifPresent(routeConfig -> {
            CanaryConfig canary = routeConfig.getCanaryConfig();
            if (canary == null) return;
            // A scoped canary compares traffic from its own workspace only. Every other workspace is
            // sent to the baseline and is not part of the test, so counting it skewed the baseline arm.
            String scope = canary.getWorkspaceScope();
            if (scope != null && !scope.isBlank()) {
                Object ws = request.getMetadata() != null ? request.getMetadata().get("workspace_id") : null;
                if (ws == null || !scope.equals(ws.toString())) return;
            }

            String variant;
            if (providerName.equals(canary.getBaselineProvider())) {
                variant = "baseline";
            } else if (providerName.equals(canary.getCandidateProvider())) {
                variant = "candidate";
            } else {
                return;
            }

            double cost = 0.0;
            if (!error && response != null && costEstimator != null) {
                cost = costEstimator.calculateActualCost(request, response);
            }

            canaryMetricsCollector.record(routeConfig.getId(), variant, latencyMs, cost, error);
            metrics.recordCanaryRequest(routeConfig.getId(), variant, request.getModel());

            setCanaryVariantAttribute(variant);
        });
    }

    /**
     * On a canary route, the stream is counted once for its variant when it ends or fails, with the
     * time to its end as its latency. Off a canary route it is returned as it came.
     */
    private Iterator<SseChunk> countedForCanary(Iterator<SseChunk> stream, String providerName, ChatRequest request,
                                                RequestContext routingCtx, long startNanos) {
        RouteConfig route = routingCtx.getMatchedRoute();
        if (stream == null || route == null || route.getCanaryConfig() == null) {
            return stream;
        }
        return new CanaryCountedStream(stream, (usage, error) -> {
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
            ChatResponse priced = usage == null ? null
                    : ChatResponse.builder().model(request.getModel()).usage(usage).build();
            try {
                recordCanaryMetrics(providerName, request, priced, latencyMs, error, routingCtx);
            } catch (RuntimeException e) {
                // Counting must never break the caller's stream.
                log.warn("Could not record canary metrics for a streamed call on route {}", route.getId(), e);
            }
        });
    }

    private void setCanaryVariantAttribute(String variant) {
        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.getRequest().setAttribute("gateway.canary.variant", variant);
        }
    }

    private void dispatchShadowIfConfigured(ChatRequest request, ChatResponse response, long startNanos,
                                              RequestContext routingCtx) {
        long primaryLatencyMs = (System.nanoTime() - startNanos) / 1_000_000;
        Optional.ofNullable(routingCtx.getMatchedRoute()).ifPresent(routeConfig -> {
            if (routeConfig.getShadowConfig() != null && shadowDispatcher != null) {
                try {
                    shadowDispatcher.dispatchShadow(request, response, primaryLatencyMs, routeConfig);
                } catch (Exception e) {
                    log.debug("Shadow dispatch failed: {}", e.getMessage());
                }
            }
        });
    }

    private void recordIntelligentRoutingMetric(RequestContext ctx) {
        if (ctx.getResolvedComplexity() != null && ctx.getResolvedModel() != null) {
            metrics.recordIntelligentRouting(ctx.getResolvedComplexity(), ctx.getResolvedModel());
        }
    }

    @FunctionalInterface
    private interface ProviderCall<T> {
        T execute(LlmProvider provider, ChatRequest request);
    }
}