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
package com.dvarahq.providers.perplexity;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PerplexityProviderDecisionsTest {

    private MockRestServiceServer server;
    private PerplexityProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new PerplexityProvider(name -> "provider.perplexity.api-key".equals(name)
                ? Optional.of("pplx-key") : Optional.empty(), "https://api.perplexity.ai", builder);
    }

    @Test
    void itsDeciderModelsAreDecisionModels_notChatModels() {
        assertThat(provider.supportsDecisions("perplexity/pplx-decider-v1.3")).isTrue();
        assertThat(provider.supportsDecisions("perplexity/guardian-1-decider")).isTrue();
        assertThat(provider.supportsDecisions("perplexity/sonar")).isFalse();
        assertThatThrownBy(() -> provider.chat(ChatRequest.builder().model("perplexity/pplx-decider-v1.3")
                .messages(List.of(MultimodalMessage.user("hi"))).build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"));
    }

    @Test
    void aCallGoesToTheDecisionsApi_asWritten_withTheModelUnprefixed() throws Exception {
        server.expect(requestTo("https://api.perplexity.ai/v1/decisions"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Authorization", "Bearer pplx-key"))
              .andExpect(jsonPath("$.model").value("pplx-decider-v1.3"))
              .andExpect(jsonPath("$.mode").value("web_grounding"))
              .andExpect(jsonPath("$.questions.q.type").value("choice"))
              .andRespond(withSuccess("""
                      {"answers":{"q":{"type":"choice","choice":"a","probabilities":{"a":0.8,"b":0.2},"confidence":0.8}},
                       "usage":{"input_tokens":55,"output_tokens":2,"tool_calls_details":{"search":1}}}
                      """, MediaType.APPLICATION_JSON));

        ObjectNode body = (ObjectNode) JsonMapper.instance().readTree("""
                {"state":"s","mode":"web_grounding",
                 "questions":{"q":{"type":"choice","instructions":"which?","criteria":{"a":"A","b":"B"}}}}
                """);
        DecisionResponse answered = provider.decide(DecisionRequest.builder()
                .model("perplexity/pplx-decider-v1.3").body(body).build());

        server.verify();
        assertThat(answered.getInputTokens()).isEqualTo(55);
        assertThat(answered.getBody().path("usage").path("tool_calls_details").path("search").asInt()).isEqualTo(1);
    }
}
