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
package com.dvarahq.providers.deepinfra;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * DeepInfra: hosted open models behind an OpenAI-compatible API at {@code https://api.deepinfra.com/v1/openai}, with a
 * bearer key. Model ids are routed as {@code deepinfra/<org>/<model>}, for example
 * {@code deepinfra/meta-llama/Llama-3.3-70B-Instruct}. A {@code json_schema} response format is refused; JSON mode works.
 */
public class DeepInfraProvider extends AbstractOpenAiCompatibleProvider {

    public DeepInfraProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("deepinfra", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.deepinfra.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
    }

    public DeepInfraProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    DeepInfraProvider(RestClient restClient) {
        super("deepinfra", restClient);
    }

    @Override
    protected String upstreamLabel() {
        return "DeepInfra";
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        if (request.getResponseFormat() instanceof ResponseFormat.JsonSchema) {
            throw new GatewayException("UNSUPPORTED_RESPONSE_FORMAT",
                    "DeepInfra provider does not support json_schema response format. Supported formats: [text, json_object]");
        }
        Map<String, Object> body = super.buildChatBody(request);
        body.put("model", stripPrefix(request.getModel()));
        return body;
    }

    /** Strip the "deepinfra/" prefix that the routing key uses. */
    private static String stripPrefix(String model) {
        return model != null && model.startsWith("deepinfra/") ? model.substring(10) : model;
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ true,
                /* vision */ true,
                /* tool calls */ true,
                /* structured outputs */ false,
                /* json mode */ true,
                /* batch */ false,
                /* streamed tool calls */ true,
                /* max context */ 131_072);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of("deepinfra/");
    }

    /** The host's model list, each id carrying the routing prefix so a listed model routes back here. */
    @Override
    public List<ModelInfo> listModels() {
        return listOaiCompatModels("deepinfra").stream()
                .map(m -> new ModelInfo("deepinfra/" + m.id(), m.ownedBy(), m.created()))
                .toList();
    }
}
