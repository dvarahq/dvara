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
package com.dvarahq.providers.fireworks;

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
 * Fireworks AI: hosted open models at {@code https://api.fireworks.ai/inference/v1}, speaking OpenAI's chat API with
 * a bearer key. Model ids are routed as {@code fireworks/accounts/<account>/models/<model>}, for example
 * {@code fireworks/accounts/fireworks/models/llama-v3p3-70b-instruct}.
 */
public class FireworksProvider extends AbstractOpenAiCompatibleProvider {

    public FireworksProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("fireworks", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.fireworks.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
    }

    public FireworksProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    FireworksProvider(RestClient restClient) {
        super("fireworks", restClient);
    }

    @Override
    protected String upstreamLabel() {
        return "Fireworks AI";
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        Map<String, Object> body = super.buildChatBody(request);
        body.put("model", stripPrefix(request.getModel()));
        return body;
    }

    /** Strip the "fireworks/" prefix that the routing key uses. */
    private static String stripPrefix(String model) {
        return model != null && model.startsWith("fireworks/") ? model.substring(10) : model;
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
                /* max context */ 131_072);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of("fireworks/");
    }

    /** The host's model list, each id carrying the routing prefix so a listed model routes back here. */
    @Override
    public List<ModelInfo> listModels() {
        return listOaiCompatModels("fireworks").stream()
                .map(m -> new ModelInfo("fireworks/" + m.id(), m.ownedBy(), m.created()))
                .toList();
    }
}
