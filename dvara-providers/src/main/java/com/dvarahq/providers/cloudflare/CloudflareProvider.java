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
package com.dvarahq.providers.cloudflare;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.provider.AbstractLlmProvider;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.DecisionWire;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * Cloudflare Workers AI's decision model, Clef, with a bearer API token. The base URL names the account:
 * {@code https://api.cloudflare.com/client/v4/accounts/<account id>/ai}.
 *
 * <p>A model is named {@code cloudflare/clef}, or {@code cloudflare/} and a Workers AI model id such as
 * {@code @cf/cloudflare/clef}. It is sent to {@code POST <base>/run/<model id>}, with the caller's body less
 * {@code model}: images in {@code images} and every other field go as written. Cloudflare wraps its answer in
 * {@code {result, success, errors}}; the answer returned is {@code result}, unchanged. A chat call is refused.
 */
public class CloudflareProvider extends AbstractLlmProvider {

    /** The prefix that routes a model here. */
    static final String PREFIX = "cloudflare/";

    /** Clef's routing name, as {@code /v1/models} shows it. */
    static final String CLEF = "cloudflare/clef";

    private final RestClient restClient;

    public CloudflareProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("cloudflare");
        this.restClient = builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.cloudflare.api-key", "Authorization", key -> "Bearer " + key))
                .build();
    }

    public CloudflareProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. */
    CloudflareProvider(RestClient restClient) {
        super("cloudflare");
        this.restClient = restClient;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        throw new GatewayException("UNSUPPORTED_CAPABILITY", "This provider serves Cloudflare's decision model only, "
                + "so it cannot answer a chat call for '" + (request == null ? null : request.getModel())
                + "'. Send it to /v1/decisions, or route chat to another provider.");
    }

    @Override
    public boolean supportsDecisions(String model) {
        return model != null && model.startsWith(PREFIX) && model.length() > PREFIX.length();
    }

    /** The Workers AI model id a routing name stands for: {@code clef} is {@code @cf/cloudflare/clef}. */
    static String modelId(String model) {
        String rest = model.substring(PREFIX.length());
        return rest.startsWith("@") ? rest : "@cf/cloudflare/" + rest;
    }

    @Override
    public DecisionResponse decide(DecisionRequest request) {
        ObjectNode body = request.getBody().deepCopy();
        body.remove("model");
        Map<String, String> headers = request.getHeaders() == null ? Map.of() : request.getHeaders();
        JsonNode answer = restClient.post()
                .uri("/run/" + modelId(request.getModel()))
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> headers.forEach(h::set))
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal("Cloudflare", res, "Cloudflare decision error");
                })
                .body(JsonNode.class);
        return DecisionWire.read(unwrap(answer), "Cloudflare");
    }

    /** The answer inside Cloudflare's envelope; an envelope that says the call failed is a provider error. */
    static JsonNode unwrap(JsonNode answer) {
        if (answer == null || !answer.isObject() || !answer.has("result")) {
            return answer;
        }
        if (answer.has("success") && !answer.get("success").asBoolean(true)) {
            JsonNode errors = answer.path("errors");
            String detail = errors.isArray() && !errors.isEmpty() ? errors.get(0).path("message").asText("") : "";
            throw new GatewayException("PROVIDER_ERROR", "Cloudflare refused the decision call"
                    + (detail.isBlank() ? "" : ": " + detail));
        }
        return answer.get("result");
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ false,
                /* vision */ true,
                /* tool calls */ false,
                /* structured outputs */ false,
                /* json mode */ false,
                /* batch */ false,
                /* max context */ 0);
    }

    @Override
    public List<ModelInfo> listModels() {
        return List.of(new ModelInfo(CLEF, "cloudflare"));
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of();   // no chat model: a chat call never routes here by name
    }
}
