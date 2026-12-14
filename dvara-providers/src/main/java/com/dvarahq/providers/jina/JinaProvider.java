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
package com.dvarahq.providers.jina;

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
 * Jina AI, which serves embeddings only.
 *
 * <p>It takes Jina's model names as they are ({@code jina-embeddings-v3}, {@code jina-clip-v2}), or with a
 * {@code jina/} prefix, which is removed before the call. The request is OpenAI's shape, {@code dimensions}
 * included. Text only: an image input is refused. A chat call is refused, since Jina has no chat API, so this
 * provider claims no chat model.
 */
public class JinaProvider extends AbstractLlmProvider {

    static final String PREFIX = "jina/";

    private final RestClient restClient;

    public JinaProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("jina");
        this.restClient = builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.jina.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build();
    }

    public JinaProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        throw EmbeddingOnly.noChat("Jina AI", request);
    }

    @Override
    public boolean supportsEmbedding(String model) {
        return model != null && (model.startsWith("jina-") || model.startsWith(PREFIX));
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        String model = EmbeddingOnly.stripPrefix(request.getModel(), PREFIX);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", EmbeddingOnly.texts(request.getInput(), "Jina AI"));
        if (request.getDimensions() != null) body.put("dimensions", request.getDimensions());

        JinaEmbeddings jina = restClient.post()
                .uri("/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal("Jina AI", res, "Jina AI embedding error");
                })
                .body(JinaEmbeddings.class);
        if (jina == null || jina.getData() == null) {
            throw new GatewayException("PROVIDER_ERROR", "Jina AI returned an empty response");
        }

        List<EmbeddingResponse.EmbeddingData> data = jina.getData().stream()
                .map(d -> EmbeddingResponse.EmbeddingData.builder()
                        .object("embedding")
                        .index(d.getIndex())
                        .embedding(d.getEmbedding())
                        .build())
                .toList();
        JinaUsage usage = jina.getUsage();
        int total = usage == null ? 0 : usage.getTotalTokens();
        int prompt = usage == null || usage.getPromptTokens() == null ? total : usage.getPromptTokens();
        return EmbeddingResponse.builder()
                .object("list")
                .model(jina.getModel() != null ? jina.getModel() : model)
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
    private static class JinaEmbeddings {
        private String model;
        private List<JinaEmbedding> data;
        private JinaUsage usage;
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    private static class JinaEmbedding {
        private int index;
        private List<Double> embedding;
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    private static class JinaUsage {
        @JsonProperty("prompt_tokens") private Integer promptTokens;
        @JsonProperty("total_tokens") private int totalTokens;
    }
}
