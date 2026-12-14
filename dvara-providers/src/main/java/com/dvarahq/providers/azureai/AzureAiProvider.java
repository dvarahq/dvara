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
package com.dvarahq.providers.azureai;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.azureopenai.EntraIdInterceptor;
import com.dvarahq.providers.azureopenai.EntraIdTokens;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Azure AI Foundry Models: the models a Foundry resource serves (Mistral, Llama, DeepSeek, Phi, Cohere, Grok and
 * others, as well as Azure OpenAI models) behind one inference endpoint,
 * {@code https://<resource>.services.ai.azure.com/models}.
 *
 * <p>How it differs from Azure OpenAI:
 * <ul>
 *   <li>The chat and embeddings paths are fixed ({@code /chat/completions}, {@code /embeddings}) and carry an
 *       {@code api-version} query; the deployment goes in the body's {@code model}, not in the URL.</li>
 *   <li>One resource serves many model families, so a model is asked for as {@code azure-ai/<deployment>}, the
 *       deployment's name in the resource. The prefix is removed before the call.</li>
 * </ul>
 *
 * <p>It signs in with an {@code api-key} header, or with Microsoft Entra ID ({@link EntraIdTokens}), which sends a
 * Bearer token and no key.
 *
 * <p>Embeddings go to {@code /embeddings} with the same deployment rule; a deployment that does not embed is refused
 * by Azure, and that refusal reaches the client. The resource has no model list, so {@link #listModels()} is empty.
 */
public class AzureAiProvider extends AbstractOpenAiCompatibleProvider {

    /** The provider's type and name. */
    public static final String TYPE = "azure-ai";
    /** The api-version sent when none is configured. */
    public static final String DEFAULT_API_VERSION = "2024-05-01-preview";

    private static final String MODEL_PREFIX = "azure-ai/";

    private final String apiVersion;

    public AzureAiProvider(SecretProvider secretProvider, String baseUrl, String apiVersion,
                           RestClient.Builder builder) {
        super(TYPE, builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.azure-ai.api-key",
                        "api-key", Function.identity()))
                .build());
        this.apiVersion = versionOrDefault(apiVersion);
    }

    /** Signed in with Microsoft Entra ID: each request carries {@code Authorization: Bearer} with a token from {@code tokens}. */
    public AzureAiProvider(EntraIdTokens tokens, String baseUrl, String apiVersion, RestClient.Builder builder) {
        super(TYPE, builder
                .baseUrl(baseUrl)
                .requestInterceptor(new EntraIdInterceptor(tokens))
                .build());
        this.apiVersion = versionOrDefault(apiVersion);
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    AzureAiProvider(RestClient restClient, String apiVersion) {
        super(TYPE, restClient);
        this.apiVersion = versionOrDefault(apiVersion);
    }

    /** The api-version this provider sends. */
    public String apiVersion() {
        return apiVersion;
    }

    @Override
    protected String upstreamLabel() {
        return "Azure AI Foundry";
    }

    @Override
    protected String chatUri() {
        return "/chat/completions?api-version={apiVersion}";
    }

    @Override
    protected Object[] chatUriVars(ChatRequest request) {
        return new Object[] { apiVersion };
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        Map<String, Object> body = super.buildChatBody(request);
        body.put("model", deployment(request.getModel()));
        return body;
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of(MODEL_PREFIX);
    }

    @Override
    public boolean supportsEmbedding(String model) {
        return model != null && model.startsWith(MODEL_PREFIX) && model.length() > MODEL_PREFIX.length();
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", deployment(request.getModel()));
        body.put("input", request.getInput());
        if (request.getUser() != null) body.put("user", request.getUser());
        if (request.getDimensions() != null) body.put("dimensions", request.getDimensions());

        FoundryEmbeddingResponse res = restClient.post()
                .uri("/embeddings?api-version={apiVersion}", apiVersion)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, r) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), r, "Azure AI Foundry embedding error");
                })
                .body(FoundryEmbeddingResponse.class);

        List<FoundryEmbeddingResponse.Item> items = res == null || res.getData() == null ? List.of() : res.getData();
        List<EmbeddingResponse.EmbeddingData> data = items.stream()
                .map(d -> EmbeddingResponse.EmbeddingData.builder()
                        .object("embedding")
                        .index(d.getIndex())
                        .embedding(d.getEmbedding())
                        .build())
                .toList();
        FoundryEmbeddingResponse.Usage usage = res == null ? null : res.getUsage();
        return EmbeddingResponse.builder()
                .object("list")
                .model(MODEL_PREFIX + deployment(request.getModel()))
                .data(data)
                .usage(EmbeddingResponse.Usage.builder()
                        .promptTokens(usage != null ? usage.getPromptTokens() : 0)
                        .totalTokens(usage != null ? usage.getTotalTokens() : 0)
                        .build())
                .build();
    }

    /**
     * What the resource's deployments can do, taken together. Structured outputs and vision are declared because
     * the OpenAI, Mistral and Llama deployments take them; a deployment that does not is refused by Azure, and that
     * refusal reaches the client. The resource serves no batch API.
     */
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
                /* max context */ 128_000);
    }

    /** The deployment name: the model id without the routing prefix. */
    static String deployment(String model) {
        return model != null && model.startsWith(MODEL_PREFIX) ? model.substring(MODEL_PREFIX.length()) : model;
    }

    private static String versionOrDefault(String version) {
        return version == null || version.isBlank() ? DEFAULT_API_VERSION : version.trim();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class FoundryEmbeddingResponse {
        private String model;
        private List<Item> data;
        private Usage usage;

        @Data
        @JsonIgnoreProperties(ignoreUnknown = true)
        static class Item {
            private int index;
            private List<Double> embedding;
        }

        @Data
        @JsonIgnoreProperties(ignoreUnknown = true)
        static class Usage {
            @JsonProperty("prompt_tokens") private int promptTokens;
            @JsonProperty("total_tokens") private int totalTokens;
        }
    }
}
