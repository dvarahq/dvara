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
package com.dvarahq.providers.typesafe;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TypeSafeProviderTest {

    private MockRestServiceServer server;
    private TypeSafeProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = name -> "provider.typesafe.api-key".equals(name) ? Optional.of("ts-key") : Optional.empty();
        provider = new TypeSafeProvider(secrets, "https://api.typesafe.ai", builder);
    }

    private static ObjectNode body(String json) throws Exception {
        return (ObjectNode) JsonMapper.instance().readTree(json);
    }

    @Test
    void itServesDecisionModelsByItsPrefix_andNoChat() {
        assertThat(provider.supportsDecisions("typesafe/jev-latest")).isTrue();
        assertThat(provider.supportsDecisions("typesafe/")).isFalse();
        assertThat(provider.supportsDecisions("perplexity/pplx-decider-v1.3")).isFalse();
        assertThat(provider.listModels()).extracting(m -> m.id())
                .containsExactly("typesafe/jev-latest", "typesafe/jev-preview");
        assertThat(provider.supports(ChatRequest.builder().model("typesafe/jev-latest").build())).isFalse();
        assertThatThrownBy(() -> provider.chat(ChatRequest.builder().model("typesafe/jev-latest").build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"));
    }

    @Test
    void aCallGoesToSystemOne_asWritten_withTheModelUnprefixed_theBearerKey_andTheDangerZoneHeaders() throws Exception {
        server.expect(requestTo("https://api.typesafe.ai/v1/systemone"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Authorization", "Bearer ts-key"))
              .andExpect(header("TypeSafe-Danger-Zone-Images", "true"))
              .andExpect(jsonPath("$.model").value("jev-latest"))
              .andExpect(jsonPath("$.state").value("a ticket"))
              .andExpect(jsonPath("$.questions.q1.type").value("box"))
              .andExpect(jsonPath("$.assets[0]").value("https://example.com/a.png"))
              .andRespond(withSuccess("""
                      {"answers":{"q1":{"type":"box","box":{"top":1,"bottom":2,"left":3,"right":4},"confidence":null}},
                       "usage":{"input_tokens":120,"output_tokens":3},"extra":"kept"}
                      """, MediaType.APPLICATION_JSON));

        DecisionResponse answered = provider.decide(DecisionRequest.builder()
                .model("typesafe/jev-latest")
                .body(body("""
                        {"state":"a ticket","questions":{"q1":{"type":"box","instructions":"the logo"}},
                         "assets":["https://example.com/a.png"]}
                        """))
                .headers(Map.of("TypeSafe-Danger-Zone-Images", "true"))
                .build());

        server.verify();
        assertThat(answered.getInputTokens()).isEqualTo(120);
        assertThat(answered.getOutputTokens()).isEqualTo(3);
        assertThat(answered.isUsageReported()).isTrue();
        assertThat(answered.getBody().path("answers").path("q1").path("box").path("right").asInt()).isEqualTo(4);
        assertThat(answered.getBody().path("extra").asText()).isEqualTo("kept");
    }

    @Test
    void anOpenJevHostIsReachedThroughTheBaseUrl() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer other = MockRestServiceServer.bindTo(builder).build();
        TypeSafeProvider openJev = new TypeSafeProvider(name -> Optional.of("k"), "https://openjev.example.com", builder);
        other.expect(requestTo("https://openjev.example.com/v1/systemone"))
             .andExpect(jsonPath("$.model").value("kev-1"))
             .andRespond(withSuccess("{\"answers\":{}}", MediaType.APPLICATION_JSON));

        DecisionResponse answered = openJev.decide(DecisionRequest.builder()
                .model("typesafe/kev-1").body(body("{\"state\":\"s\",\"questions\":{}}")).build());

        other.verify();
        assertThat(answered.isUsageReported()).isFalse();
        assertThat(answered.getInputTokens()).isZero();
    }

    @Test
    void aRefusalIsTypeSafesOwnError() throws Exception {
        server.expect(requestTo("https://api.typesafe.ai/v1/systemone"))
              .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
                      .body("{\"detail\":[{\"loc\":[\"body\",\"questions\"],\"msg\":\"bad\",\"type\":\"value_error\"}]}"));

        assertThatThrownBy(() -> provider.decide(DecisionRequest.builder()
                .model("typesafe/jev-latest").body(body("{\"state\":\"s\",\"questions\":{}}")).build()))
                .isInstanceOf(GatewayException.class);
    }
}
