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
package com.dvarahq.providers.cloudflare;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.secret.SecretProvider;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class CloudflareProviderTest {

    private static final String BASE = "https://api.cloudflare.com/client/v4/accounts/acct123/ai";

    private MockRestServiceServer server;
    private CloudflareProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = name -> "provider.cloudflare.api-key".equals(name) ? Optional.of("cf-token") : Optional.empty();
        provider = new CloudflareProvider(secrets, BASE, builder);
    }

    private static ObjectNode body(String json) throws Exception {
        return (ObjectNode) JsonMapper.instance().readTree(json);
    }

    @Test
    void clefIsNamedByItsShortNameOrItsWorkersAiId() {
        assertThat(provider.supportsDecisions("cloudflare/clef")).isTrue();
        assertThat(CloudflareProvider.modelId("cloudflare/clef")).isEqualTo("@cf/cloudflare/clef");
        assertThat(CloudflareProvider.modelId("cloudflare/@cf/cloudflare/clef")).isEqualTo("@cf/cloudflare/clef");
        assertThat(provider.supportsDecisions("typesafe/jev-latest")).isFalse();
        assertThat(provider.listModels()).extracting(m -> m.id()).containsExactly("cloudflare/clef");
    }

    @Test
    void aCallRunsTheModel_withoutModelInTheBody_andTheAnswerIsTakenOutOfItsEnvelope() throws Exception {
        server.expect(requestTo(BASE + "/run/@cf/cloudflare/clef"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Authorization", "Bearer cf-token"))
              .andExpect(jsonPath("$.model").doesNotExist())
              .andExpect(jsonPath("$.state.ticket").value("refund please"))
              .andExpect(jsonPath("$.images[0]").value("aGVsbG8="))
              .andRespond(withSuccess("""
                      {"result":{"answers":{"refund":{"type":"noul","noul":0.93}},
                                 "usage":{"input_tokens":40,"output_tokens":1}},
                       "success":true,"errors":[],"messages":[]}
                      """, MediaType.APPLICATION_JSON));

        DecisionResponse answered = provider.decide(DecisionRequest.builder()
                .model("cloudflare/clef")
                .body(body("""
                        {"model":"cloudflare/clef","state":{"ticket":"refund please"},
                         "questions":{"refund":{"type":"noul","instructions":"wants a refund?"}},"images":["aGVsbG8="]}
                        """))
                .build());

        server.verify();
        assertThat(answered.getInputTokens()).isEqualTo(40);
        assertThat(answered.getBody().has("success")).isFalse();
        assertThat(answered.getBody().path("answers").path("refund").path("noul").asDouble()).isEqualTo(0.93);
    }

    @Test
    void anEnvelopeThatSaysTheCallFailed_isAProviderError() throws Exception {
        server.expect(requestTo(BASE + "/run/@cf/cloudflare/clef"))
              .andRespond(withSuccess("{\"result\":null,\"success\":false,\"errors\":[{\"message\":\"too many questions\"}]}",
                      MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> provider.decide(DecisionRequest.builder()
                .model("cloudflare/clef").body(body("{\"state\":\"s\",\"questions\":{}}")).build()))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("too many questions");
    }
}
