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
package com.dvarahq.providers.openai;

import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.model.DecisionShape;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OpenAiProviderDecisionsTest {

    private MockRestServiceServer server;
    private OpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new OpenAiProvider(name -> "provider.openai.api-key".equals(name)
                ? Optional.of("sk-test") : Optional.empty(), "https://api.openai.com/v1", builder);
    }

    @Test
    void itsLunaModelsAreDecisionModels_inOpenAisShape() {
        assertThat(provider.supportsDecisions("gpt-6-luna")).isTrue();
        assertThat(provider.supportsDecisions("gpt-5.6-luna")).isTrue();
        assertThat(provider.supportsDecisions("gpt-4o")).isFalse();
        assertThat(provider.supportsDecisions("typesafe/jev-latest")).isFalse();
        assertThat(provider.decisionShape("gpt-6-luna")).isEqualTo(DecisionShape.OPENAI);
    }

    @Test
    void aCallGoesToTheDecisionsApi_asWritten_withTheBearerKey() throws Exception {
        server.expect(requestTo("https://api.openai.com/v1/decisions"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Authorization", "Bearer sk-test"))
              .andExpect(content().json("""
                      {"model":"gpt-6-luna","input":[{"type":"message","role":"user",
                        "content":[{"type":"input_text","text":"refund please"}]}],
                       "instructions":"You triage tickets","safety_identifier":"u-1",
                       "questions":[{"name":"refund","type":"predicate","description":"Wants a refund?"}]}
                      """, true))
              .andRespond(withSuccess("""
                      {"answers":[{"name":"refund","type":"predicate","probability":0.93,"confidence":0.9}],
                       "usage":{"input_tokens":42,"output_tokens":3}}
                      """, MediaType.APPLICATION_JSON));

        ObjectNode body = (ObjectNode) JsonMapper.instance().readTree("""
                {"input":[{"type":"message","role":"user","content":[{"type":"input_text","text":"refund please"}]}],
                 "instructions":"You triage tickets","safety_identifier":"u-1",
                 "questions":[{"name":"refund","type":"predicate","description":"Wants a refund?"}]}
                """);
        DecisionResponse answered = provider.decide(DecisionRequest.builder()
                .model("gpt-6-luna").body(body).shape(DecisionShape.OPENAI).build());

        server.verify();
        assertThat(answered.getInputTokens()).isEqualTo(42);
        assertThat(answered.getOutputTokens()).isEqualTo(3);
        assertThat(answered.getBody().path("answers").get(0).path("probability").asDouble()).isEqualTo(0.93);
    }
}
