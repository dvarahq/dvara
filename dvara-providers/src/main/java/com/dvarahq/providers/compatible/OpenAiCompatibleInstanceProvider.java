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
import java.util.Map;
import java.util.Set;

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
 *
 * <p>A host that refuses a request field OpenAI accepts is handled with {@code drop_fields}: those top-level fields are
 * removed from every request this instance sends. {@code messages}, {@code model} and {@code stream} can never be
 * dropped. Dropping {@code stream_options} stops streams asking for usage, so they are billed on the token estimate.
 */
public class OpenAiCompatibleInstanceProvider extends AbstractOpenAiCompatibleProvider {

    /** Request fields an instance may never drop: without them there is no request. */
    public static final Set<String> NEVER_DROPPED = Set.of("messages", "model", "stream");

    private final List<String> models;
    private final Set<String> dropFields;

    public OpenAiCompatibleInstanceProvider(String name, List<String> models, SecretProvider secretProvider,
                                            String baseUrl, RestClient.Builder builder) {
        this(name, models, List.of(), secretProvider, baseUrl, builder);
    }

    public OpenAiCompatibleInstanceProvider(String name, List<String> models, List<String> dropFields,
                                            SecretProvider secretProvider, String baseUrl,
                                            RestClient.Builder builder) {
        super(name, builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider." + name + ".api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
        this.models = List.copyOf(models);
        this.dropFields = checkedDropFields(dropFields);
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    OpenAiCompatibleInstanceProvider(String name, List<String> models, RestClient restClient) {
        this(name, models, List.of(), restClient);
    }

    /** Package-private constructor for unit tests, with fields to drop. */
    OpenAiCompatibleInstanceProvider(String name, List<String> models, List<String> dropFields,
                                     RestClient restClient) {
        super(name, restClient);
        this.models = List.copyOf(models);
        this.dropFields = checkedDropFields(dropFields);
    }

    private static Set<String> checkedDropFields(List<String> fields) {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String field : fields == null ? List.<String>of() : fields) {
            if (field == null || field.isBlank()) continue;
            String f = field.strip();
            if (NEVER_DROPPED.contains(f)) {
                throw new IllegalArgumentException("'" + f + "' cannot be dropped: every request needs it");
            }
            out.add(f);
        }
        return Set.copyOf(out);
    }

    /** The request fields this instance removes before sending, as configured. */
    public Set<String> dropFields() {
        return dropFields;
    }

    @Override
    protected Map<String, Object> buildChatBody(ChatRequest request) {
        Map<String, Object> body = super.buildChatBody(request);
        dropFields.forEach(body::remove);
        return body;
    }

    @Override
    protected boolean asksForStreamUsage() {
        return !dropFields.contains("stream_options");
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
