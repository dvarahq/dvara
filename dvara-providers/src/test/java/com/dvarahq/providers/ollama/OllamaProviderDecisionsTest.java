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
package com.dvarahq.providers.ollama;

import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.model.DecisionShape;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OllamaProviderDecisionsTest {

    private MockRestServiceServer server;
    private OllamaProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new OllamaProvider("http://localhost:11434", builder);
    }

    @Test
    void itsD1ModelsAreDecisionModels_inSystemOnesShape() {
        assertThat(provider.supportsDecisions("ollama/d1-omni:600m")).isTrue();
        assertThat(provider.supportsDecisions("ollama/d1-omni:2b")).isTrue();
        assertThat(provider.supportsDecisions("ollama/llama3.2")).isFalse();
        assertThat(provider.supportsDecisions("ollama/d1-")).isFalse();
        assertThat(provider.supportsDecisions("typesafe/jev-latest")).isFalse();
        assertThat(provider.decisionShape("ollama/d1-omni:600m")).isEqualTo(DecisionShape.SYSTEM_ONE);
    }

    @Test
    void aCallGoesToSystemOne_asWritten_withTheModelUnprefixed_andNoKey() throws Exception {
        server.expect(requestTo("http://localhost:11434/v1/systemone"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
              .andExpect(content().json("""
                      {"model":"d1-omni:600m","state":"Customer wants a refund",
                       "questions":{"refund":{"type":"noul","instructions":"Wants a refund?"}}}
                      """, true))
              .andRespond(withSuccess("""
                      {"answers":{"refund":{"type":"noul","noul":0.88}},
                       "usage":{"input_tokens":17,"output_tokens":1}}
                      """, MediaType.APPLICATION_JSON));

        ObjectNode body = (ObjectNode) JsonMapper.instance().readTree("""
                {"state":"Customer wants a refund",
                 "questions":{"refund":{"type":"noul","instructions":"Wants a refund?"}}}
                """);
        DecisionResponse answered = provider.decide(DecisionRequest.builder()
                .model("ollama/d1-omni:600m").body(body).build());

        server.verify();
        assertThat(answered.getInputTokens()).isEqualTo(17);
        assertThat(answered.getBody().path("answers").path("refund").path("noul").asDouble()).isEqualTo(0.88);
    }
}
