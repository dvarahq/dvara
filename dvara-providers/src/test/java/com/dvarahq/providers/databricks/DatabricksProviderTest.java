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
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Databricks Model Serving against a stub of a workspace: the serving endpoint's path, no model in the body, a chat,
 * a stream, embeddings, and both sign-ins.
 */
class DatabricksProviderTest {

    private static final String WORKSPACE = "https://adb-1.2.azuredatabricks.net";

    private static final String ANSWER = """
            {"id":"c1","object":"chat.completion","created":1,"model":"m",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}
            """;

    private static final String STREAM = """
            data: {"id":"s1","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"role":"assistant","content":"Hel"},"finish_reason":null}]}

            data: {"id":"s1","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"content":"lo"},"finish_reason":"stop"}]}

            data: [DONE]

            """;

    private static final String EMBEDDINGS = """
            {"object":"list","model":"bge","data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}],
             "usage":{"prompt_tokens":2,"total_tokens":2}}
            """;

    private final SecretProvider secrets = key -> Optional.of("dapi-token").filter(k -> key.equals("provider.databricks.api-key"));

    @Test
    void claimsItsPrefixedModelsOnly() {
        DatabricksProvider provider = new DatabricksProvider(secrets, WORKSPACE, RestClient.builder());
        assertThat(provider.name()).isEqualTo("databricks");
        assertThat(provider.supports(request("databricks/llama-endpoint").build())).isTrue();
        assertThat(provider.supports(request("gpt-4o").build())).isFalse();
        assertThat(provider.supportsEmbedding("databricks/bge-endpoint")).isTrue();
        assertThat(provider.supportsEmbedding("text-embedding-3-small")).isFalse();
    }

    @Test
    void chatGoesToTheServingEndpointWithTheToken() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        DatabricksProvider provider = new DatabricksProvider(secrets, WORKSPACE, builder);
        server.expect(requestTo(WORKSPACE + "/serving-endpoints/llama-endpoint/invocations"))
                .andExpect(header("Authorization", "Bearer dapi-token"))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andExpect(jsonPath("$.messages[0].content").value("hi"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(request("databricks/llama-endpoint").build());

        server.verify();
        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("hi");
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(4);
    }

    @Test
    void streamAsksForNoUsage() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        DatabricksProvider provider = new DatabricksProvider(secrets, WORKSPACE, builder);
        server.expect(requestTo(WORKSPACE + "/serving-endpoints/llama-endpoint/invocations"))
                .andExpect(jsonPath("$.stream").value(true))
                .andExpect(jsonPath("$.stream_options").doesNotExist())
                .andRespond(withSuccess(STREAM, MediaType.TEXT_EVENT_STREAM));

        List<SseChunk> chunks = new ArrayList<>();
        provider.streamChat(request("databricks/llama-endpoint").stream(true).build()).forEachRemaining(chunks::add);

        server.verify();
        assertThat(chunks).extracting(SseChunk::getDelta).contains("Hel", "lo");
    }

    @Test
    void embeddingsGoToTheEmbeddingEndpoint() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        DatabricksProvider provider = new DatabricksProvider(secrets, WORKSPACE, builder);
        server.expect(requestTo(WORKSPACE + "/serving-endpoints/bge-endpoint/invocations"))
                .andExpect(header("Authorization", "Bearer dapi-token"))
                .andExpect(jsonPath("$.input[0]").value("hello"))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andRespond(withSuccess(EMBEDDINGS, MediaType.APPLICATION_JSON));

        EmbeddingResponse response = provider.embed(EmbeddingRequest.builder()
                .model("databricks/bge-endpoint").input(List.of("hello")).build());

        server.verify();
        assertThat(response.getData()).hasSize(1);
        assertThat(response.getData().get(0).getEmbedding()).containsExactly(0.1, 0.2);
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(2);
    }

    @Test
    void oauthFetchesOneTokenAndKeepsItWhileFresh() {
        RestClient.Builder tokenBuilder = RestClient.builder();
        MockRestServiceServer tokenServer = MockRestServiceServer.bindTo(tokenBuilder).build();
        tokenServer.expect(once(), requestTo(WORKSPACE + "/oidc/v1/token"))
                .andExpect(method(HttpMethod.POST))
                // base64("sp-client:sp-secret")
                .andExpect(header("Authorization", "Basic c3AtY2xpZW50OnNwLXNlY3JldA=="))
                .andExpect(content().string("grant_type=client_credentials&scope=all-apis"))
                .andRespond(withSuccess("""
                        {"access_token":"oauth-token","token_type":"Bearer","expires_in":3600}
                        """, MediaType.APPLICATION_JSON));
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-14T10:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        DatabricksOAuthTokens tokens = new DatabricksOAuthTokens(tokenBuilder.build(), WORKSPACE + "/", "sp-client",
                workspaceId -> "sp-secret", clock);

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        DatabricksProvider provider = new DatabricksProvider(tokens, WORKSPACE, builder);
        server.expect(org.springframework.test.web.client.ExpectedCount.twice(),
                        requestTo(WORKSPACE + "/serving-endpoints/llama-endpoint/invocations"))
                .andExpect(header("Authorization", "Bearer oauth-token"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        provider.chat(request("databricks/llama-endpoint").build());
        now.set(now.get().plus(Duration.ofMinutes(30)));
        provider.chat(request("databricks/llama-endpoint").build());

        server.verify();
        tokenServer.verify();
    }

    @Test
    void oauthRenewsATokenNearItsExpiry() {
        RestClient.Builder tokenBuilder = RestClient.builder();
        MockRestServiceServer tokenServer = MockRestServiceServer.bindTo(tokenBuilder).build();
        tokenServer.expect(org.springframework.test.web.client.ExpectedCount.twice(), requestTo(WORKSPACE + "/oidc/v1/token"))
                .andRespond(withSuccess("""
                        {"access_token":"oauth-token","expires_in":600}
                        """, MediaType.APPLICATION_JSON));
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-14T10:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        DatabricksOAuthTokens tokens = new DatabricksOAuthTokens(tokenBuilder.build(), WORKSPACE, "sp-client",
                workspaceId -> "sp-secret", clock);

        tokens.token(null);
        now.set(now.get().plus(Duration.ofMinutes(6)));
        tokens.token(null);

        tokenServer.verify();
    }

    private static ChatRequest.ChatRequestBuilder request(String model) {
        return ChatRequest.builder().model(model).messages(List.of(MultimodalMessage.user("hi")));
    }
}
