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
package com.dvarahq.providers.nomic;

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

/** Nomic against a stub of its API: which models it takes, an embedding call, and the refusals. */
class NomicProviderTest {

    private static final String BASE_URL = "https://api-atlas.nomic.ai/v1";

    private static final String ANSWER = """
            {"model":"nomic-embed-text-v1.5","inference_mode":"remote",
             "embeddings":[[0.1,-0.2],[0.3,0.4]],
             "usage":{"prompt_tokens":7,"total_tokens":7}}
            """;

    private MockRestServiceServer server;
    private NomicProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = key -> Optional.of("key-nomic").filter(k -> key.equals("provider.nomic.api-key"));
        provider = new NomicProvider(secrets, BASE_URL, builder);
    }

    @Test
    void takesNomicEmbeddingModelsOnly() {
        assertThat(provider.name()).isEqualTo("nomic");
        assertThat(provider.supportsEmbedding("nomic-embed-text-v1.5")).isTrue();
        assertThat(provider.supportsEmbedding("nomic/nomic-embed-text-v2")).isTrue();
        assertThat(provider.supportsEmbedding("text-embedding-3-small")).isFalse();
        assertThat(provider.supportsEmbedding(null)).isFalse();
        assertThat(provider.supports(chat("nomic-embed-text-v1.5"))).isFalse();
    }

    @Test
    void embeds() {
        server.expect(requestTo(BASE_URL + "/embedding/text"))
                .andExpect(header("Authorization", "Bearer key-nomic"))
                .andExpect(jsonPath("$.model").value("nomic-embed-text-v1.5"))
                .andExpect(jsonPath("$.texts[1]").value("b"))
                .andExpect(jsonPath("$.task_type").value("search_document"))
                .andExpect(jsonPath("$.dimensionality").value(256))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        EmbeddingResponse response = provider.embed(EmbeddingRequest.builder()
                .model("nomic/nomic-embed-text-v1.5").input(List.of("a", "b")).dimensions(256).build());

        server.verify();
        assertThat(response.getObject()).isEqualTo("list");
        assertThat(response.getModel()).isEqualTo("nomic-embed-text-v1.5");
        assertThat(response.getData()).hasSize(2);
        assertThat(response.getData().get(1).getIndex()).isEqualTo(1);
        assertThat(response.getData().get(1).getEmbedding()).containsExactly(0.3, 0.4);
        assertThat(response.getUsage().getPromptTokens()).isEqualTo(7);
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(7);
    }

    @Test
    void oneStringGoesAsAListOfOne() {
        server.expect(requestTo(BASE_URL + "/embedding/text"))
                .andExpect(jsonPath("$.texts[0]").value("hello"))
                .andExpect(jsonPath("$.dimensionality").doesNotExist())
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        provider.embed(EmbeddingRequest.builder().model("nomic-embed-text-v1.5").input("hello").build());

        server.verify();
    }

    @Test
    void refusesTokenIds() {
        assertThatThrownBy(() -> provider.embed(EmbeddingRequest.builder()
                .model("nomic-embed-text-v1.5").input(List.of(1, 2, 3)).build()))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("text only");
    }

    @Test
    void refusesChat() {
        assertThatThrownBy(() -> provider.chat(chat("nomic-embed-text-v1.5")))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"))
                .hasMessageContaining("embeddings only");
    }

    @Test
    void upstreamRefusalIsAGatewayError() {
        server.expect(requestTo(BASE_URL + "/embedding/text"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"detail\":\"bad model\"}"));

        assertThatThrownBy(() -> provider.embed(EmbeddingRequest.builder().model("nomic-embed-x").input("a").build()))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("400");
    }

    private static ChatRequest chat(String model) {
        return ChatRequest.builder().model(model)
                .messages(List.of(MultimodalMessage.user("hi"))).build();
    }
}
