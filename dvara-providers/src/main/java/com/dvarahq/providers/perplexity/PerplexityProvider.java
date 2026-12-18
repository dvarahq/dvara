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
package com.dvarahq.providers.perplexity;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.model.SearchRequest;
import com.dvarahq.core.model.SearchResponse;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.DecisionWire;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Perplexity: search-grounded models at {@code https://api.perplexity.ai}, whose chat API follows OpenAI's with a bearer
 * key. Model ids are routed as {@code perplexity/<model>}, for example {@code perplexity/sonar}. No tool calls are
 * declared, and a {@code json_schema} response format is refused. Perplexity publishes no model list, so
 * {@link #listModels()} returns none when the host has no {@code /models}.
 */
public class PerplexityProvider extends AbstractOpenAiCompatibleProvider {

    public PerplexityProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("perplexity", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.perplexity.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
    }

    public PerplexityProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    PerplexityProvider(RestClient restClient) {
        super("perplexity", restClient);
    }

    @Override
    protected String upstreamLabel() {
        return "Perplexity";
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        if (request.getResponseFormat() instanceof ResponseFormat.JsonSchema) {
            throw new GatewayException("UNSUPPORTED_RESPONSE_FORMAT",
                    "Perplexity provider does not support json_schema response format. Supported formats: [text]");
        }
        if (supportsDecisions(request.getModel())) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", request.getModel() + " is a Perplexity decision "
                    + "model, which answers /v1/decisions, not a chat call. Name a chat model such as perplexity/sonar.");
        }
        if (SEARCH_MODEL.equals(request.getModel())) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", SEARCH_MODEL + " is Perplexity's Search API, "
                    + "which answers /v1/search, not a chat call. Name a chat model such as perplexity/sonar.");
        }
        Map<String, Object> body = super.buildChatBody(request);
        body.put("model", stripPrefix(request.getModel()));
        return body;
    }

    /** The model name that selects Perplexity's Search API rather than a chat model. */
    static final String SEARCH_MODEL = "perplexity/search";

    /** The most domains Perplexity takes in one filter, and the most results it returns. */
    static final int MAX_FILTER_DOMAINS = 20;
    static final int MAX_RESULTS = 20;

    @Override
    public boolean supportsSearch(String model) {
        return SEARCH_MODEL.equals(model);
    }

    /**
     * Perplexity's Search API, {@code POST /search}. Its domain filter is either a list to keep or a list to drop
     * (each name with a leading {@code -}), never both, and at most {@value #MAX_FILTER_DOMAINS} names: the list to
     * keep is sent when there is one, else the list to drop, and a list too long is not sent. The gateway checks
     * every result against both lists anyway. Perplexity writes no answer here, so none is returned.
     */
    @Override
    public SearchResponse search(SearchRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", request.getQuery());
        if (request.getMaxResults() != null) {
            body.put("max_results", Math.max(1, Math.min(request.getMaxResults(), MAX_RESULTS)));
        }
        List<String> include = request.getIncludeDomains() == null ? List.of() : request.getIncludeDomains();
        List<String> exclude = request.getExcludeDomains() == null ? List.of() : request.getExcludeDomains();
        List<String> filter = !include.isEmpty() ? include
                : exclude.stream().map(d -> "-" + d).toList();
        if (!filter.isEmpty() && filter.size() <= MAX_FILTER_DOMAINS) {
            body.put("search_domain_filter", filter);
        }
        PplxSearchResponse res = restClient.post()
                .uri("/search")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, r) -> {
                    throw ProviderErrors.refusal(
                            upstreamLabel(), r, upstreamLabel() + " search error");
                })
                .body(PplxSearchResponse.class);
        List<SearchResponse.Result> results = new ArrayList<>();
        if (res != null && res.results() != null) {
            for (PplxResult r : res.results()) {
                results.add(new SearchResponse.Result(
                        r.title(), r.url(), r.snippet(), null, r.date()));
            }
        }
        return new SearchResponse(results, null, List.of());
    }

    /** The decision models Perplexity lists, so {@code /v1/models} shows them. */
    static final List<String> DECISION_MODELS = List.of("perplexity/pplx-decider-latest",
            "perplexity/pplx-decider-v1.3", "perplexity/pplx-decider-flash-v1.3", "perplexity/guardian-1-decider");

    /** A Perplexity decision model: a name with {@code decider} in it, such as {@code perplexity/pplx-decider-v1.3}. */
    @Override
    public boolean supportsDecisions(String model) {
        return model != null && model.startsWith("perplexity/") && model.contains("decider");
    }

    /**
     * Perplexity's Decisions API, {@code POST /v1/decisions}, with the model named without its prefix. The caller's
     * body goes as written, so {@code mode: "web_grounding"} and the {@code locate} question type work; Perplexity
     * refuses a field it does not take with its own 400.
     */
    @Override
    public DecisionResponse decide(DecisionRequest request) {
        return DecisionWire.post(restClient, "/v1/decisions",
                DecisionWire.withModel(request, stripPrefix(request.getModel())), request, upstreamLabel());
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PplxSearchResponse(List<PplxResult> results) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PplxResult(String title, String url, String snippet, String date) {}

    /** Strip the "perplexity/" prefix that the routing key uses. */
    private static String stripPrefix(String model) {
        return model != null && model.startsWith("perplexity/") ? model.substring(11) : model;
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ true,
                /* vision */ false,
                /* tool calls */ false,
                /* structured outputs */ false,
                /* json mode */ false,
                /* batch */ false,
                /* streamed tool calls */ false,
                /* max context */ 127_072);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of("perplexity/");
    }

    /** The host's model list, each id carrying the routing prefix so a listed model routes back here. */
    @Override
    public List<ModelInfo> listModels() {
        // The Search API is no model Perplexity lists, so it is named here: the one model /v1/search takes.
        List<ModelInfo> models = new ArrayList<>(listOaiCompatModels("perplexity").stream()
                .map(m -> new ModelInfo("perplexity/" + m.id(), m.ownedBy(), m.created()))
                .toList());
        models.add(new ModelInfo(SEARCH_MODEL, "perplexity"));
        // Nor are the decision models, which answer /v1/decisions.
        DECISION_MODELS.stream()
                .filter(m -> models.stream().noneMatch(listed -> m.equals(listed.id())))
                .forEach(m -> models.add(new ModelInfo(m, "perplexity")));
        return models;
    }
}
