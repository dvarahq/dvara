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
package com.dvarahq.providers.vllm;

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
 * vLLM: a server you run that speaks OpenAI's chat API ({@code vllm serve <model>}). It has no hosted address, so a
 * base URL is required, for example {@code http://vllm.internal:8000/v1}. A server started without {@code --api-key}
 * ignores the key, so any value works; one started with it checks the bearer key. Structured output follows
 * {@code response_format} through vLLM's guided decoding. Model ids are routed as {@code vllm/<served-model-name>}.
 */
public class VllmProvider extends AbstractOpenAiCompatibleProvider {

    public VllmProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("vllm", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.vllm.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
    }

    public VllmProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    VllmProvider(RestClient restClient) {
        super("vllm", restClient);
    }

    @Override
    protected String upstreamLabel() {
        return "vLLM";
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        Map<String, Object> body = super.buildChatBody(request);
        body.put("model", stripPrefix(request.getModel()));
        return body;
    }

    /** Strip the "vllm/" prefix that the routing key uses. */
    private static String stripPrefix(String model) {
        return model != null && model.startsWith("vllm/") ? model.substring(5) : model;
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
        return List.of("vllm/");
    }

    /** The host's model list, each id carrying the routing prefix so a listed model routes back here. */
    @Override
    public List<ModelInfo> listModels() {
        return listOaiCompatModels("vllm").stream()
                .map(m -> new ModelInfo("vllm/" + m.id(), m.ownedBy(), m.created()))
                .toList();
    }
}
