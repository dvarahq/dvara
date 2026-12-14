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
package com.dvarahq.providers.nomic;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.provider.AbstractLlmProvider;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.EmbeddingOnly;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Nomic, which serves embeddings only, from its Atlas API.
 *
 * <p>It takes Nomic's model names as they are ({@code nomic-embed-text-v1.5}), or with a {@code nomic/} prefix,
 * which is removed before the call. Nomic's API is not OpenAI's: the texts go as {@code texts}, {@code dimensions}
 * as {@code dimensionality}, and the vectors come back as a plain list, numbered here in the order they arrive.
 * Nomic asks what the text is for; the OpenAI request cannot say, so it is sent as {@code search_document}, Nomic's
 * own default. A chat call is refused, since Nomic has no chat API, so this provider claims no chat model.
 */
public class NomicProvider extends AbstractLlmProvider {

    static final String PREFIX = "nomic/";
    static final String TASK_TYPE = "search_document";

    private final RestClient restClient;

    public NomicProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("nomic");
        this.restClient = builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.nomic.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build();
    }

    public NomicProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        throw EmbeddingOnly.noChat("Nomic", request);
    }

    @Override
    public boolean supportsEmbedding(String model) {
        return model != null && (model.startsWith("nomic-embed") || model.startsWith(PREFIX));
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        String model = EmbeddingOnly.stripPrefix(request.getModel(), PREFIX);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("texts", EmbeddingOnly.texts(request.getInput(), "Nomic"));
        body.put("task_type", TASK_TYPE);
        if (request.getDimensions() != null) body.put("dimensionality", request.getDimensions());

        NomicEmbeddings nomic = restClient.post()
                .uri("/embedding/text")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal("Nomic", res, "Nomic embedding error");
                })
                .body(NomicEmbeddings.class);
        if (nomic == null || nomic.getEmbeddings() == null) {
            throw new GatewayException("PROVIDER_ERROR", "Nomic returned an empty response");
        }

        List<EmbeddingResponse.EmbeddingData> data = new ArrayList<>(nomic.getEmbeddings().size());
        for (int i = 0; i < nomic.getEmbeddings().size(); i++) {
            data.add(EmbeddingResponse.EmbeddingData.builder()
                    .object("embedding")
                    .index(i)
                    .embedding(nomic.getEmbeddings().get(i))
                    .build());
        }
        NomicUsage usage = nomic.getUsage();
        int total = usage == null ? 0 : usage.getTotalTokens();
        int prompt = usage == null || usage.getPromptTokens() == null ? total : usage.getPromptTokens();
        return EmbeddingResponse.builder()
                .object("list")
                .model(nomic.getModel() != null ? nomic.getModel() : model)
                .data(data)
                .usage(EmbeddingResponse.Usage.builder().promptTokens(prompt).totalTokens(total).build())
                .build();
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ false,
                /* vision */ false,
                /* tool calls */ false,
                /* structured outputs */ false,
                /* json mode */ false,
                /* batch */ false,
                /* max context */ 8_192);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of();   // no chat model: a chat call never routes here by name
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    private static class NomicEmbeddings {
        private String model;
        private List<List<Double>> embeddings;
        private NomicUsage usage;
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    private static class NomicUsage {
        @JsonProperty("prompt_tokens") private Integer promptTokens;
        @JsonProperty("total_tokens") private int totalTokens;
    }
}
