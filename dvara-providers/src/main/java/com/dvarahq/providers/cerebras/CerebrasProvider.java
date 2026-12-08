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
package com.dvarahq.providers.cerebras;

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
 * Cerebras: hosted inference at {@code https://api.cerebras.ai/v1}, speaking OpenAI's chat API with a bearer key.
 * Model ids are routed as {@code cerebras/<model>}, for example {@code cerebras/llama-3.3-70b}.
 */
public class CerebrasProvider extends AbstractOpenAiCompatibleProvider {

    public CerebrasProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("cerebras", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.cerebras.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
    }

    public CerebrasProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    CerebrasProvider(RestClient restClient) {
        super("cerebras", restClient);
    }

    @Override
    protected String upstreamLabel() {
        return "Cerebras";
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        Map<String, Object> body = super.buildChatBody(request);
        body.put("model", stripPrefix(request.getModel()));
        return body;
    }

    /** Strip the "cerebras/" prefix that the routing key uses. */
    private static String stripPrefix(String model) {
        return model != null && model.startsWith("cerebras/") ? model.substring(9) : model;
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ true,
                /* vision */ false,
                /* tool calls */ true,
                /* structured outputs */ true,
                /* json mode */ true,
                /* batch */ false,
                /* streamed tool calls */ true,
                /* max context */ 131_072);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of("cerebras/");
    }

    /** The host's model list, each id carrying the routing prefix so a listed model routes back here. */
    @Override
    public List<ModelInfo> listModels() {
        return listOaiCompatModels("cerebras").stream()
                .map(m -> new ModelInfo("cerebras/" + m.id(), m.ownedBy(), m.created()))
                .toList();
    }
}
