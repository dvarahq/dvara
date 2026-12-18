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
package com.dvarahq.providers.typesafe;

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
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * TypeSafe's System One API, which serves decision models only, at {@code https://api.typesafe.ai} with a bearer key.
 *
 * <p>A model is named {@code typesafe/<model>}, such as {@code typesafe/jev-latest}, and sent to
 * {@code POST /v1/systemone} without the prefix. The same API is served by other hosts, such as OpenJev; the base URL
 * names the host, and any model it serves can be named. The caller's body goes as it was written: question types such
 * as {@code box}, images in {@code assets}, and the {@code TypeSafe-Danger-Zone-*} headers that switch on images and
 * long states reach TypeSafe unchanged. A chat call is refused.
 */
public class TypeSafeProvider extends AbstractLlmProvider {

    /** The prefix that routes a model here. */
    static final String PREFIX = "typesafe/";

    /** The models TypeSafe lists, so {@code /v1/models} shows them. */
    static final List<String> MODELS = List.of("typesafe/jev-latest", "typesafe/jev-preview");

    private final RestClient restClient;

    public TypeSafeProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("typesafe");
        this.restClient = builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.typesafe.api-key", "Authorization", key -> "Bearer " + key))
                .build();
    }

    public TypeSafeProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. */
    TypeSafeProvider(RestClient restClient) {
        super("typesafe");
        this.restClient = restClient;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        throw new GatewayException("UNSUPPORTED_CAPABILITY", "TypeSafe serves decision models only, so it cannot "
                + "answer a chat call for '" + (request == null ? null : request.getModel())
                + "'. Send it to /v1/decisions, or route chat to another provider.");
    }

    @Override
    public boolean supportsDecisions(String model) {
        return model != null && model.startsWith(PREFIX) && model.length() > PREFIX.length();
    }

    @Override
    public DecisionResponse decide(DecisionRequest request) {
        String model = request.getModel().substring(PREFIX.length());
        return DecisionWire.post(restClient, "/v1/systemone", DecisionWire.withModel(request, model), request,
                "TypeSafe");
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
        return MODELS.stream().map(m -> new ModelInfo(m, "typesafe")).toList();
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of();   // no chat model: a chat call never routes here by name
    }
}
