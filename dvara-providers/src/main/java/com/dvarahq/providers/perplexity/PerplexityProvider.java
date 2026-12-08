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
package com.dvarahq.providers.perplexity;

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
 * Perplexity: search-grounded models at {@code https://api.perplexity.ai}, whose chat API follows OpenAI's with a bearer
 * key. Model ids are routed as {@code perplexity/<model>}, for example {@code perplexity/sonar}. No tool calls are
 * declared, and a {@code json_schema} response format is refused. Perplexity publishes no model list, so
 * {@link #listModels()} returns none when the host has no {@code /models}.
 */
public class PerplexityProvider extends AbstractOpenAiCompatibleProvider {

    public PerplexityProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("perplexity", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.perplexity.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
    }

    public PerplexityProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    PerplexityProvider(RestClient restClient) {
        super("perplexity", restClient);
    }

    @Override
    protected String upstreamLabel() {
        return "Perplexity";
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        if (request.getResponseFormat() instanceof ResponseFormat.JsonSchema) {
            throw new GatewayException("UNSUPPORTED_RESPONSE_FORMAT",
                    "Perplexity provider does not support json_schema response format. Supported formats: [text]");
        }
        Map<String, Object> body = super.buildChatBody(request);
        body.put("model", stripPrefix(request.getModel()));
        return body;
    }

    /** Strip the "perplexity/" prefix that the routing key uses. */
    private static String stripPrefix(String model) {
        return model != null && model.startsWith("perplexity/") ? model.substring(11) : model;
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ true,
                /* vision */ false,
                /* tool calls */ false,
                /* structured outputs */ false,
                /* json mode */ false,
                /* batch */ false,
                /* streamed tool calls */ false,
                /* max context */ 127_072);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of("perplexity/");
    }

    /** The host's model list, each id carrying the routing prefix so a listed model routes back here. */
    @Override
    public List<ModelInfo> listModels() {
        return listOaiCompatModels("perplexity").stream()
                .map(m -> new ModelInfo("perplexity/" + m.id(), m.ownedBy(), m.created()))
                .toList();
    }
}
