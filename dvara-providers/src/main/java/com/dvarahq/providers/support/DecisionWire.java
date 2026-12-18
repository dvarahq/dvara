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
import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.Map;

/**
 * The wire every decision-model provider shares: a body of {@code state} and {@code questions} (with {@code model},
 * when the provider takes it there) and an answer of {@code answers} and {@code usage}, whose
 * {@code input_tokens} are what a call is billed on. Each provider's adapter says where the call goes and how the
 * model is named; this sends the body as the caller wrote it, and reads the answer without changing it.
 */
public final class DecisionWire {

    private DecisionWire() {
    }

    /**
     * Posts {@code body} to {@code uri} with the request's provider headers, and reads the answer. A refusal is the
     * provider's own error, with its status.
     */
    public static DecisionResponse post(RestClient client, String uri, ObjectNode body, DecisionRequest request,
                                        String label) {
        Map<String, String> headers = request.getHeaders() == null ? Map.of() : request.getHeaders();
        JsonNode answer = client.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> headers.forEach(h::set))
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(label, res, label + " decision error");
                })
                .body(JsonNode.class);
        return read(answer, label);
    }

    /** The answer as the provider sent it, and the tokens its {@code usage} counts. */
    public static DecisionResponse read(JsonNode answer, String label) {
        if (answer == null || !answer.isObject()) {
            throw new GatewayException("PROVIDER_ERROR", label + " returned no decision");
        }
        ObjectNode body = (ObjectNode) answer;
        JsonNode usage = body.get("usage");
        boolean reported = usage != null && usage.isObject()
                && (usage.has("input_tokens") || usage.has("output_tokens"));
        return DecisionResponse.builder()
                .body(body)
                .inputTokens(reported ? Math.max(0, usage.path("input_tokens").asLong(0)) : 0)
                .outputTokens(reported ? Math.max(0, usage.path("output_tokens").asLong(0)) : 0)
                .usageReported(reported)
                .build();
    }

    /** The caller's body with {@code model} set to the name the provider knows the model by. */
    public static ObjectNode withModel(DecisionRequest request, String providerModel) {
        ObjectNode body = request.getBody().deepCopy();
        body.put("model", providerModel);
        return body;
    }
}
