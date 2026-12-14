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
package com.dvarahq.providers.voyage;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.provider.AbstractLlmProvider;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.EmbeddingOnly;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Voyage AI, which serves embeddings only.
 *
 * <p>It takes Voyage's model names as they are ({@code voyage-3.5}, {@code voyage-code-3}), or with a
 * {@code voyage/} prefix, which is removed before the call. {@code dimensions} goes as Voyage's
 * {@code output_dimension}. Voyage reports one token count; it is both the prompt and the total. A chat call is
 * refused, since Voyage has no chat API, so this provider claims no chat model.
 */
public class VoyageProvider extends AbstractLlmProvider {

    static final String PREFIX = "voyage/";

    private final RestClient restClient;

    public VoyageProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("voyage");
        this.restClient = builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.voyage.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build();
    }

    public VoyageProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        throw EmbeddingOnly.noChat("Voyage AI", request);
    }

    @Override
    public boolean supportsEmbedding(String model) {
        return model != null && (model.startsWith("voyage-") || model.startsWith(PREFIX));
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        String model = EmbeddingOnly.stripPrefix(request.getModel(), PREFIX);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", EmbeddingOnly.texts(request.getInput(), "Voyage AI"));
        if (request.getDimensions() != null) body.put("output_dimension", request.getDimensions());

        VoyageEmbeddings voyage = restClient.post()
                .uri("/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal("Voyage AI", res, "Voyage AI embedding error");
                })
                .body(VoyageEmbeddings.class);
        if (voyage == null || voyage.getData() == null) {
            throw new GatewayException("PROVIDER_ERROR", "Voyage AI returned an empty response");
        }

        List<EmbeddingResponse.EmbeddingData> data = voyage.getData().stream()
                .map(d -> EmbeddingResponse.EmbeddingData.builder()
                        .object("embedding")
                        .index(d.getIndex())
                        .embedding(d.getEmbedding())
                        .build())
                .toList();
        int tokens = voyage.getUsage() == null ? 0 : voyage.getUsage().getTotalTokens();
        return EmbeddingResponse.builder()
                .object("list")
                .model(voyage.getModel() != null ? voyage.getModel() : model)
                .data(data)
                .usage(EmbeddingResponse.Usage.builder().promptTokens(tokens).totalTokens(tokens).build())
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
                /* max context */ 32_000);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of();   // no chat model: a chat call never routes here by name
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    private static class VoyageEmbeddings {
        private String model;
        private List<VoyageEmbedding> data;
        private VoyageUsage usage;
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    private static class VoyageEmbedding {
        private int index;
        private List<Double> embedding;
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    private static class VoyageUsage {
        @JsonProperty("total_tokens") private int totalTokens;
    }
}
