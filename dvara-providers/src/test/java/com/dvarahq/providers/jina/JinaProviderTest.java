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
package com.dvarahq.providers.jina;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Jina AI against a stub of its API: which models it takes, an embedding call, and the refusals. */
class JinaProviderTest {

    private static final String BASE_URL = "https://api.jina.ai/v1";

    private static final String ANSWER = """
            {"object":"list","model":"jina-embeddings-v3",
             "data":[{"object":"embedding","index":0,"embedding":[0.1,-0.2]},
                     {"object":"embedding","index":1,"embedding":[0.3,0.4]}],
             "usage":{"prompt_tokens":6,"total_tokens":7}}
            """;

    private MockRestServiceServer server;
    private JinaProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = key -> Optional.of("key-jina").filter(k -> key.equals("provider.jina.api-key"));
        provider = new JinaProvider(secrets, BASE_URL, builder);
    }

    @Test
    void takesJinaEmbeddingModelsOnly() {
        assertThat(provider.name()).isEqualTo("jina");
        assertThat(provider.supportsEmbedding("jina-embeddings-v3")).isTrue();
        assertThat(provider.supportsEmbedding("jina/jina-clip-v2")).isTrue();
        assertThat(provider.supportsEmbedding("text-embedding-3-small")).isFalse();
        assertThat(provider.supportsEmbedding(null)).isFalse();
        assertThat(provider.supports(chat("jina-embeddings-v3"))).isFalse();
    }

    @Test
    void embeds() {
        server.expect(requestTo(BASE_URL + "/embeddings"))
                .andExpect(header("Authorization", "Bearer key-jina"))
                .andExpect(jsonPath("$.model").value("jina-embeddings-v3"))
                .andExpect(jsonPath("$.input[1]").value("b"))
                .andExpect(jsonPath("$.dimensions").value(256))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        EmbeddingResponse response = provider.embed(EmbeddingRequest.builder()
                .model("jina/jina-embeddings-v3").input(List.of("a", "b")).dimensions(256).build());

        server.verify();
        assertThat(response.getObject()).isEqualTo("list");
        assertThat(response.getModel()).isEqualTo("jina-embeddings-v3");
        assertThat(response.getData()).hasSize(2);
        assertThat(response.getData().get(1).getEmbedding()).containsExactly(0.3, 0.4);
        assertThat(response.getUsage().getPromptTokens()).isEqualTo(6);
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(7);
    }

    @Test
    void oneStringGoesAsAListOfOne() {
        server.expect(requestTo(BASE_URL + "/embeddings"))
                .andExpect(jsonPath("$.input[0]").value("hello"))
                .andExpect(jsonPath("$.dimensions").doesNotExist())
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        provider.embed(EmbeddingRequest.builder().model("jina-embeddings-v3").input("hello").build());

        server.verify();
    }

    @Test
    void refusesTokenIds() {
        assertThatThrownBy(() -> provider.embed(EmbeddingRequest.builder()
                .model("jina-embeddings-v3").input(List.of(1, 2, 3)).build()))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("text only");
    }

    @Test
    void refusesChat() {
        assertThatThrownBy(() -> provider.chat(chat("jina-embeddings-v3")))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"))
                .hasMessageContaining("embeddings only");
    }

    @Test
    void upstreamRefusalIsAGatewayError() {
        server.expect(requestTo(BASE_URL + "/embeddings"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"detail\":\"bad model\"}"));

        assertThatThrownBy(() -> provider.embed(EmbeddingRequest.builder().model("jina-x").input("a").build()))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("400");
    }

    private static ChatRequest chat(String model) {
        return ChatRequest.builder().model(model)
                .messages(List.of(MultimodalMessage.user("hi"))).build();
    }
}
