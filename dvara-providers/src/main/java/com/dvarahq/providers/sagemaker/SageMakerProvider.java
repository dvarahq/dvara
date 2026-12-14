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
package com.dvarahq.providers.sagemaker;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.bedrock.AwsSigV4;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.HostedEmbeddings;
import com.dvarahq.providers.support.OpenAiCompatibleStreamDecoder;
import com.dvarahq.providers.support.ProviderErrors;
import com.dvarahq.providers.support.StreamTransport;
import org.springframework.http.HttpRequest;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Amazon SageMaker AI, one of the data platform hosts: a model deployed to a SageMaker endpoint whose container speaks
 * OpenAI's chat API (vLLM, SGLang, the Large Model Inference container, Text Generation Inference's messages API).
 * Model ids are routed as {@code sagemaker/<endpoint>}; the endpoint names the model, so the body carries none.
 *
 * <p>Calls go to {@code runtime.sagemaker.<region>.amazonaws.com/endpoints/<endpoint>/invocations}, signed with AWS
 * Signature Version 4 for the {@code sagemaker} service with {@code provider.sagemaker.access-key} and
 * {@code provider.sagemaker.secret-key}. A stream goes to {@code invocations-response-stream}: AWS wraps the
 * container's own server-sent events in Amazon Event Stream frames, which {@link EventStreamPayloads} unwraps. An
 * embedding endpoint takes OpenAI's embeddings body at {@code invocations}.
 */
public class SageMakerProvider extends AbstractOpenAiCompatibleProvider {

    static final String PREFIX = "sagemaker/";

    private final RestClient client;

    public SageMakerProvider(SecretProvider secretProvider, String region, RestClient.Builder builder) {
        this(builder.baseUrl("https://runtime.sagemaker." + region + ".amazonaws.com")
                .requestInterceptor(new SigV4Interceptor(secretProvider, region))
                .build());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    SageMakerProvider(RestClient restClient) {
        super("sagemaker", restClient);
        this.client = restClient;
    }

    @Override
    protected String upstreamLabel() {
        return "SageMaker";
    }

    @Override
    protected String chatUri() {
        return "/endpoints/{endpoint}/invocations";
    }

    @Override
    protected Object[] chatUriVars(ChatRequest request) {
        return new Object[]{endpoint(request.getModel())};
    }

    @Override
    protected boolean includeModelInBody() {
        return false;
    }

    /** Not every serving container takes {@code stream_options}; a stream is billed on the token estimate. */
    @Override
    protected boolean asksForStreamUsage() {
        return false;
    }

    @Override
    public Iterator<SseChunk> streamChat(ChatRequest request) {
        Map<String, Object> body = buildChatBody(request);
        body.put("stream", true);
        return client.post()
                .uri("/endpoints/{endpoint}/invocations-response-stream", endpoint(request.getModel()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " streaming error");
                    }
                    InputStream responseBody = res.getBody();
                    BufferedReader reader = new BufferedReader(new InputStreamReader(
                            new EventStreamPayloads(responseBody), StandardCharsets.UTF_8));
                    return new OpenAiCompatibleStreamDecoder(() -> StreamTransport.release(res, responseBody), reader,
                            request.getModel(), upstreamLabel());
                }, false);
    }

    @Override
    public boolean supportsEmbedding(String model) {
        return model != null && model.startsWith(PREFIX);
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        String answer = client.post()
                .uri(chatUri(), endpoint(request.getModel()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(HostedEmbeddings.body(request))
                .retrieve()
                .onStatus(s -> s.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, "SageMaker embedding error");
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

    /** An account's endpoints are its own; none are listed. */
    @Override
    public List<ModelInfo> listModels() {
        return List.of();
    }

    /** Signs each request with AWS Signature Version 4 for the {@code sagemaker} service. */
    static class SigV4Interceptor implements ClientHttpRequestInterceptor {

        private final SecretProvider secretProvider;
        private final String region;

        SigV4Interceptor(SecretProvider secretProvider, String region) {
            this.secretProvider = secretProvider;
            this.region = region;
        }

        @Override
        public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
                throws IOException {
            try {
                String workspaceId = CredentialInterceptor.resolveWorkspaceId();
                String accessKey = secretProvider.requireSecret("provider.sagemaker.access-key", workspaceId);
                String secretKey = secretProvider.requireSecret("provider.sagemaker.secret-key", workspaceId);
                // A report about a leaked AWS key names its access key id, so the call is attributed to that.
                CredentialInterceptor.recordFingerprint(accessKey);
                URI uri = request.getURI();
                AwsSigV4.Signed signed = AwsSigV4.sign(request.getMethod().name(), uri,
                        request.getHeaders().getFirst("Content-Type"), body, accessKey, secretKey, region, "sagemaker",
                        Instant.now());
                request.getHeaders().set("x-amz-date", signed.amzDate());
                request.getHeaders().set("x-amz-content-sha256", signed.contentSha256());
                if (request.getHeaders().getFirst("Host") == null) {
                    request.getHeaders().set("Host", uri.getHost());
                }
                request.getHeaders().set("Authorization", signed.authorization());
            } catch (Exception e) {
                throw new IOException("SigV4 signing failed", e);
            }
            return execution.execute(request, body);
        }
    }
}
