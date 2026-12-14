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
package com.dvarahq.providers.tavily;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.SearchRequest;
import com.dvarahq.core.model.SearchResponse;
import com.dvarahq.core.provider.AbstractLlmProvider;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tavily, which serves web search only, at {@code https://api.tavily.com} with a bearer key.
 *
 * <p>A model is named {@code tavily/search} for a basic search or {@code tavily/advanced} for an advanced one, which
 * costs more and returns better snippets. Domain lists and the result count are passed on. A written answer is asked
 * for only when the caller wants one. A chat call is refused, so this provider claims no chat model.
 */
public class TavilyProvider extends AbstractLlmProvider {

    /** A basic search, and an advanced one: dearer, with better snippets. */
    static final String BASIC = "tavily/search";
    static final String ADVANCED = "tavily/advanced";

    /** Tavily returns at most this many results. */
    static final int MAX_RESULTS = 20;

    private final RestClient restClient;

    public TavilyProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("tavily");
        this.restClient = builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.tavily.api-key", "Authorization", key -> "Bearer " + key))
                .build();
    }

    public TavilyProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        throw new GatewayException("UNSUPPORTED_CAPABILITY", "Tavily serves web search only, so it cannot answer a "
                + "chat call for '" + (request == null ? null : request.getModel())
                + "'. Send it to /v1/search, or route chat to another provider.");
    }

    @Override
    public boolean supportsSearch(String model) {
        return BASIC.equals(model) || ADVANCED.equals(model);
    }

    @Override
    public SearchResponse search(SearchRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", request.getQuery());
        body.put("search_depth", ADVANCED.equals(request.getModel()) ? "advanced" : "basic");
        if (request.getMaxResults() != null) {
            body.put("max_results", Math.min(request.getMaxResults(), MAX_RESULTS));
        }
        if (request.getIncludeDomains() != null && !request.getIncludeDomains().isEmpty()) {
            body.put("include_domains", request.getIncludeDomains());
        }
        if (request.getExcludeDomains() != null && !request.getExcludeDomains().isEmpty()) {
            body.put("exclude_domains", request.getExcludeDomains());
        }
        body.put("include_answer", request.isIncludeAnswer());
        TavilyResponse res = restClient.post()
                .uri("/search")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, r) -> {
                    throw ProviderErrors.refusal("Tavily", r, "Tavily search error");
                })
                .body(TavilyResponse.class);
        List<SearchResponse.Result> results = new ArrayList<>();
        if (res != null && res.results() != null) {
            for (TavilyResult r : res.results()) {
                results.add(new SearchResponse.Result(r.title(), r.url(), r.content(), r.score(), r.publishedDate()));
            }
        }
        String answer = res == null || res.answer() == null || res.answer().isBlank() ? null : res.answer();
        // Tavily writes its answer from the results it returns, so they are what the answer draws on.
        List<String> citations = answer == null ? List.of()
                : results.stream().map(SearchResponse.Result::url).toList();
        return new SearchResponse(results, answer, citations);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record TavilyResponse(String answer, List<TavilyResult> results) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record TavilyResult(String title, String url, String content, Double score,
                        @JsonProperty("published_date") String publishedDate) {}

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ false,
                /* vision */ false,
                /* tool calls */ false,
                /* structured outputs */ false,
                /* json mode */ false,
                /* batch */ false,
                /* max context */ 0);
    }

    /** The two search models, so {@code /v1/models} shows them. */
    @Override
    public List<ModelInfo> listModels() {
        return List.of(new ModelInfo(BASIC, "tavily"), new ModelInfo(ADVANCED, "tavily"));
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of();   // no chat model: a chat call never routes here by name
    }
}
