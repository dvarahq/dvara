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
package com.dvarahq.providers.openrouter;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * OpenRouter: one API in front of many model vendors, at {@code https://openrouter.ai/api/v1}, speaking OpenAI's chat
 * API with a bearer key. Model ids are routed as {@code openrouter/<vendor>/<model>}, for example
 * {@code openrouter/meta-llama/llama-3.3-70b-instruct}. Which features work depends on the model behind the id, so the
 * capabilities declared are the widest OpenRouter offers and the upstream refuses what its model lacks.
 */
public class OpenRouterProvider extends AbstractOpenAiCompatibleProvider {

    public OpenRouterProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("openrouter", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.openrouter.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
    }

    public OpenRouterProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    OpenRouterProvider(RestClient restClient) {
        super("openrouter", restClient);
    }

    @Override
    protected String upstreamLabel() {
        return "OpenRouter";
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        Map<String, Object> body = super.buildChatBody(request);
        body.put("model", stripPrefix(request.getModel()));
        return body;
    }

    /** Strip the "openrouter/" prefix that the routing key uses. */
    private static String stripPrefix(String model) {
        return model != null && model.startsWith("openrouter/") ? model.substring(11) : model;
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ true,
                /* vision */ true,
                /* tool calls */ true,
                /* structured outputs */ true,
                /* json mode */ true,
                /* batch */ false,
                /* streamed tool calls */ true,
                /* max context */ 1_048_576);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of("openrouter/");
    }

    /** The host's model list, each id carrying the routing prefix so a listed model routes back here. */
    @Override
    public List<ModelInfo> listModels() {
        return listOaiCompatModels("openrouter").stream()
                .map(m -> new ModelInfo("openrouter/" + m.id(), m.ownedBy(), m.created()))
                .toList();
    }
}
