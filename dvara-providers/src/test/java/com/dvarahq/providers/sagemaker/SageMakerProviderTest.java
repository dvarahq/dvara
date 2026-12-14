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
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Amazon SageMaker AI against a stub of the runtime: the endpoint's path, no model in the body, a chat, a stream
 * wrapped in Amazon Event Stream frames, embeddings, and the request's SigV4 signature for the {@code sagemaker}
 * service.
 */
class SageMakerProviderTest {

    private static final String RUNTIME = "https://runtime.sagemaker.eu-west-1.amazonaws.com";

    private static final String ANSWER = """
            {"id":"c1","object":"chat.completion","created":1,"model":"m",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}
            """;

    private static SecretProvider secrets() {
        SecretProvider secrets = mock(SecretProvider.class);
        when(secrets.requireSecret(eq("provider.sagemaker.access-key"), any())).thenReturn("AKIDEXAMPLE");
        when(secrets.requireSecret(eq("provider.sagemaker.secret-key"), any()))
                .thenReturn("wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY");
        return secrets;
    }

    private static SageMakerProvider provider(RestClient.Builder builder) {
        return new SageMakerProvider(builder.baseUrl(RUNTIME).build());
    }

    @Test
    void claimsItsPrefixedModelsOnly() {
        SageMakerProvider provider = new SageMakerProvider(secrets(), "eu-west-1", RestClient.builder());
        assertThat(provider.name()).isEqualTo("sagemaker");
        assertThat(provider.supports(request("sagemaker/llama-endpoint").build())).isTrue();
        assertThat(provider.supports(request("bedrock/anthropic.claude").build())).isFalse();
        assertThat(provider.supportsEmbedding("sagemaker/bge-endpoint")).isTrue();
    }

    @Test
    void chatGoesToTheEndpoint() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(RUNTIME + "/endpoints/llama-endpoint/invocations"))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andExpect(jsonPath("$.messages[0].content").value("hi"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        ChatResponse response = provider(builder).chat(request("sagemaker/llama-endpoint").build());

        server.verify();
        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("hi");
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(4);
    }

    @Test
    void streamUnwrapsTheContainersEventsFromTheirFrames() {
        // The container's SSE, cut across frames at arbitrary points, as SageMaker does.
        String sse = """
                data: {"id":"s1","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"role":"assistant","content":"Hel"},"finish_reason":null}]}

                data: {"id":"s1","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"content":"lo"},"finish_reason":"stop"}]}

                data: [DONE]

                """;
        byte[] all = sse.getBytes(StandardCharsets.UTF_8);
        byte[] body = concat(payloadPart(slice(all, 0, 40)), payloadPart(slice(all, 40, 170)),
                payloadPart(slice(all, 170, all.length)));
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(RUNTIME + "/endpoints/llama-endpoint/invocations-response-stream"))
                .andExpect(jsonPath("$.stream").value(true))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andRespond(withSuccess(body, MediaType.parseMediaType("application/vnd.amazon.eventstream")));

        List<SseChunk> chunks = new ArrayList<>();
        provider(builder).streamChat(request("sagemaker/llama-endpoint").stream(true).build())
                .forEachRemaining(chunks::add);

        server.verify();
        assertThat(chunks).extracting(SseChunk::getDelta).contains("Hel", "lo");
    }

    @Test
    void aModelStreamErrorEndsTheStreamAsAFailure() {
        byte[] body = concat(payloadPart("data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                        .getBytes(StandardCharsets.UTF_8)),
                frame(Map.of(":message-type", "exception", ":exception-type", "ModelStreamError"),
                        "{\"Message\":\"container crashed\"}".getBytes(StandardCharsets.UTF_8)));
        EventStreamPayloads payloads = new EventStreamPayloads(new ByteArrayInputStream(body));

        assertThatThrownBy(() -> payloads.readAllBytes())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("ModelStreamError");
    }

    @Test
    void embeddingsAcceptOpenAisShapeOrABareArray() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(RUNTIME + "/endpoints/bge-endpoint/invocations"))
                .andExpect(jsonPath("$.input[0]").value("hello"))
                .andRespond(withSuccess("[[0.5,0.25]]", MediaType.APPLICATION_JSON));

        EmbeddingResponse response = provider(builder).embed(EmbeddingRequest.builder()
                .model("sagemaker/bge-endpoint").input(List.of("hello")).build());

        server.verify();
        assertThat(response.getData().get(0).getEmbedding()).containsExactly(0.5, 0.25);
        assertThat(response.getModel()).isEqualTo("sagemaker/bge-endpoint");
    }

    @Test
    void signsForTheSagemakerServiceInTheEndpointsRegion() throws IOException {
        SageMakerProvider.SigV4Interceptor interceptor = new SageMakerProvider.SigV4Interceptor(secrets(), "eu-west-1");
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.POST,
                URI.create(RUNTIME + "/endpoints/llama-endpoint/invocations"));
        request.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        ClientHttpRequestExecution execution = mock(ClientHttpRequestExecution.class);
        when(execution.execute(any(), any())).thenReturn(new MockClientHttpResponse(new byte[0], 200));

        interceptor.intercept(request, "{}".getBytes(StandardCharsets.UTF_8), execution);

        String authorization = request.getHeaders().getFirst("Authorization");
        assertThat(authorization).startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/")
                .contains("/eu-west-1/sagemaker/aws4_request")
                .contains("SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date");
        assertThat(request.getHeaders().getFirst("x-amz-date")).isNotBlank();
        // SHA-256 of "{}".
        assertThat(request.getHeaders().getFirst("x-amz-content-sha256"))
                .isEqualTo("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a");
    }

    private static ChatRequest.ChatRequestBuilder request(String model) {
        return ChatRequest.builder().model(model).messages(List.of(MultimodalMessage.user("hi")));
    }

    private static byte[] slice(byte[] bytes, int from, int to) {
        return java.util.Arrays.copyOfRange(bytes, from, to);
    }

    private static byte[] payloadPart(byte[] payload) {
        return frame(Map.of(":message-type", "event", ":event-type", "PayloadPart"), payload);
    }

    private static byte[] concat(byte[]... frames) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] f : frames) out.writeBytes(f);
        return out.toByteArray();
    }

    /** One Amazon Event Stream frame with string headers. */
    private static byte[] frame(Map<String, String> headers, byte[] payload) {
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        headers.forEach((name, value) -> {
            byte[] n = name.getBytes(StandardCharsets.UTF_8);
            byte[] v = value.getBytes(StandardCharsets.UTF_8);
            h.write(n.length);
            h.writeBytes(n);
            h.write(7);
            h.write((v.length >> 8) & 0xff);
            h.write(v.length & 0xff);
            h.writeBytes(v);
        });
        byte[] hb = h.toByteArray();
        int total = 12 + hb.length + payload.length + 4;
        ByteBuffer buf = ByteBuffer.allocate(total);
        buf.putInt(total).putInt(hb.length);
        buf.putInt((int) crc(buf.array(), 0, 8));
        buf.put(hb).put(payload);
        buf.putInt((int) crc(buf.array(), 0, total - 4));
        return buf.array();
    }

    private static long crc(byte[] bytes, int off, int len) {
        CRC32 crc = new CRC32();
        crc.update(bytes, off, len);
        return crc.getValue();
    }
}
