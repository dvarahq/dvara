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
package com.dvarahq.providers.compatible;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * One named instance of an OpenAI-compatible host, such as a vLLM server, NVIDIA NIM, Together or Fireworks.
 *
 * <p>Several instances run side by side, each with its own name, base URL, key and models. The name is the provider's
 * name everywhere: routes, health, circuit breaking, rate limits and the usage record. The key is read as the secret
 * {@code provider.<name>.api-key} on every call, so a workspace's own key for that name wins over the configured one.
 *
 * <p>An instance claims only the models it lists: an exact id, or a prefix ending in {@code *}. It declares the
 * capabilities every OpenAI-compatible chat API has (streaming, tool calls, JSON mode) and nothing a host may lack:
 * no vision, structured outputs, batch or embeddings. A route that needs those goes to a provider that declares them.
 * Its context window defaults to 128,000 tokens; a smaller model's window belongs in {@code model_limits}.
 */
public class OpenAiCompatibleInstanceProvider extends AbstractOpenAiCompatibleProvider {

    private final List<String> models;

    public OpenAiCompatibleInstanceProvider(String name, List<String> models, SecretProvider secretProvider,
                                            String baseUrl, RestClient.Builder builder) {
        super(name, builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider." + name + ".api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
        this.models = List.copyOf(models);
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    OpenAiCompatibleInstanceProvider(String name, List<String> models, RestClient restClient) {
        super(name, restClient);
        this.models = List.copyOf(models);
    }

    @Override
    protected String upstreamLabel() {
        return name();
    }

    /** True for a listed model, or one that starts with a listed prefix ending in {@code *}. */
    @Override
    public boolean supports(ChatRequest request) {
        return claims(request.getModel());
    }

    /** Whether this instance serves the model. */
    public boolean claims(String model) {
        if (model == null) return false;
        for (String listed : models) {
            if (listed.endsWith("*")) {
                if (model.startsWith(listed.substring(0, listed.length() - 1))) return true;
            } else if (listed.equals(model)) {
                return true;
            }
        }
        return false;
    }

    /** The models as configured, for a status page or a check. */
    public List<String> models() {
        return models;
    }

    @Override
    protected List<String> modelPrefixes() {
        // Not used for matching (supports() is overridden), but kept truthful for anything that lists them.
        return models.stream().map(m -> m.endsWith("*") ? m.substring(0, m.length() - 1) : m).toList();
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ true,
                /* vision */ false,
                /* tool calls */ true,
                /* structured outputs */ false,
                /* json mode */ true,
                /* batch */ false,
                /* streamed tool calls */ true,
                // A host's window depends on its model and its own settings; a smaller one is set per model in
                // model_limits, which the context-window check reads first.
                /* max context */ 128_000);
    }

    @Override
    public List<ModelInfo> listModels() {
        return listOaiCompatModels(name());
    }
}
