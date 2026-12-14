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
package com.dvarahq.providers.support;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Embeddings from a hosted model endpoint that takes OpenAI's embeddings body. The body is {@code input} (and
 * {@code dimensions} when asked), without {@code model}, since the endpoint already names the model. The answer is
 * read as OpenAI's {@code data[].embedding} with its {@code usage}, or as a bare array of vectors, which some serving
 * containers return; a bare array reports no tokens.
 */
public final class HostedEmbeddings {

    private HostedEmbeddings() {
    }

    /** The request body. */
    public static Map<String, Object> body(EmbeddingRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", request.getInput());
        if (request.getDimensions() != null) body.put("dimensions", request.getDimensions());
        return body;
    }

    /**
     * The answer as the gateway's embedding response.
     *
     * @param model the model as the caller named it, reported back when the answer names none
     */
    public static EmbeddingResponse read(String answer, String model, String upstreamLabel) {
        JsonNode json;
        try {
            json = JsonMapper.instance().readTree(answer);
        } catch (Exception e) {
            throw new GatewayException("PROVIDER_ERROR", upstreamLabel + ": the embedding answer could not be read");
        }
        JsonNode vectors = json.isArray() ? json : json.path("data");
        if (!vectors.isArray()) {
            throw new GatewayException("PROVIDER_ERROR", upstreamLabel + ": the embedding answer holds no vectors");
        }
        List<EmbeddingResponse.EmbeddingData> data = new ArrayList<>();
        int i = 0;
        for (JsonNode item : vectors) {
            JsonNode vector = item.isArray() ? item : item.path("embedding");
            List<Double> values = new ArrayList<>(vector.size());
            vector.forEach(v -> values.add(v.asDouble()));
            data.add(EmbeddingResponse.EmbeddingData.builder()
                    .object("embedding")
                    .index(item.isObject() && item.has("index") ? item.path("index").asInt() : i)
                    .embedding(values)
                    .build());
            i++;
        }
        JsonNode usage = json.path("usage");
        return EmbeddingResponse.builder()
                .object("list")
                .model(json.path("model").isTextual() ? json.path("model").asText() : model)
                .data(data)
                .usage(EmbeddingResponse.Usage.builder()
                        .promptTokens(usage.path("prompt_tokens").asInt(0))
                        .totalTokens(usage.path("total_tokens").asInt(0))
                        .build())
                .build();
    }
}
