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
package com.dvarahq.providers.databricks;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.HostedEmbeddings;
import com.dvarahq.providers.support.ProviderErrors;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * Databricks Model Serving, one of the data platform hosts: a model served by a workspace's serving endpoint, called
 * at {@code <workspace>/serving-endpoints/<endpoint>/invocations} with OpenAI's chat body. Model ids are routed as
 * {@code databricks/<endpoint>}; the endpoint names the model, so the body carries none.
 *
 * <p>The workspace is signed in to with a personal access token ({@code provider.databricks.api-key}), or with OAuth
 * machine-to-machine through {@link DatabricksOAuthTokens}. An embedding endpoint takes OpenAI's embeddings body at the
 * same path.
 */
public class DatabricksProvider extends AbstractOpenAiCompatibleProvider {

    static final String PREFIX = "databricks/";

    private final RestClient client;

    /** Signed in with a personal access token. */
    public DatabricksProvider(SecretProvider secretProvider, String workspaceUrl, RestClient.Builder builder) {
        this(builder.baseUrl(workspaceUrl), new CredentialInterceptor(secretProvider, "provider.databricks.api-key",
                "Authorization", key -> "Bearer " + key));
    }

    /** Signed in with OAuth machine-to-machine. */
    public DatabricksProvider(DatabricksOAuthTokens tokens, String workspaceUrl, RestClient.Builder builder) {
        this(builder.baseUrl(workspaceUrl), (request, body, execution) -> {
            request.getHeaders().setBearerAuth(tokens.token(CredentialInterceptor.resolveWorkspaceId()).value());
            // The fingerprint names the service principal, not the short-lived token.
            CredentialInterceptor.recordFingerprint("databricks-oauth:" + tokens.clientId());
            return execution.execute(request, body);
        });
    }

    private DatabricksProvider(RestClient.Builder builder, ClientHttpRequestInterceptor signIn) {
        this(builder.requestInterceptor(signIn).build());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    DatabricksProvider(RestClient restClient) {
        super("databricks", restClient);
        this.client = restClient;
    }

    @Override
    protected String upstreamLabel() {
        return "Databricks";
    }

    @Override
    protected String chatUri() {
        return "/serving-endpoints/{endpoint}/invocations";
    }

    @Override
    protected Object[] chatUriVars(ChatRequest request) {
        return new Object[]{endpoint(request.getModel())};
    }

    @Override
    protected boolean includeModelInBody() {
        return false;
    }

    /** Not every served model takes {@code stream_options}; a stream is billed on the token estimate when none comes. */
    @Override
    protected boolean asksForStreamUsage() {
        return false;
    }

    @Override
    public boolean supportsEmbedding(String model) {
        return model != null && model.startsWith(PREFIX);
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        Map<String, Object> body = HostedEmbeddings.body(request);
        String answer = client.post()
                .uri(chatUri(), endpoint(request.getModel()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(s -> s.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, "Databricks embedding error");
                })
                .body(String.class);
        return HostedEmbeddings.read(answer, request.getModel(), upstreamLabel());
    }

    static String endpoint(String model) {
        return model != null && model.startsWith(PREFIX) ? model.substring(PREFIX.length()) : model;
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
                /* max context */ 128_000);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of(PREFIX);
    }

    /** A workspace's endpoints are its own; none are listed. */
    @Override
    public List<ModelInfo> listModels() {
        return List.of();
    }
}
