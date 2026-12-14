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
package com.dvarahq.providers.tavily;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.SearchRequest;
import com.dvarahq.core.model.SearchResponse;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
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
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TavilyProviderTest {

    private MockRestServiceServer server;
    private TavilyProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = name -> "provider.tavily.api-key".equals(name) ? Optional.of("tvly-key") : Optional.empty();
        provider = new TavilyProvider(secrets, "https://api.tavily.com", builder);
    }

    @Test
    void itSearchesWithItsTwoModelsAndClaimsNoChat() {
        assertThat(provider.supportsSearch("tavily/search")).isTrue();
        assertThat(provider.supportsSearch("tavily/advanced")).isTrue();
        assertThat(provider.supportsSearch("perplexity/search")).isFalse();
        assertThat(provider.listModels()).extracting(m -> m.id()).containsExactly("tavily/search", "tavily/advanced");
        assertThat(provider.supports(ChatRequest.builder().model("tavily/search").build())).isFalse();
        assertThatThrownBy(() -> provider.chat(ChatRequest.builder().model("tavily/search").build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"));
    }

    @Test
    void aSearchSendsTheQueryDomainsAndDepth_withTheBearerKey_andMapsTheResults() {
        server.expect(requestTo("https://api.tavily.com/search"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Authorization", "Bearer tvly-key"))
              .andExpect(jsonPath("$.query").value("java virtual threads"))
              .andExpect(jsonPath("$.search_depth").value("advanced"))
              .andExpect(jsonPath("$.max_results").value(5))
              .andExpect(jsonPath("$.include_domains[0]").value("openjdk.org"))
              .andExpect(jsonPath("$.exclude_domains[0]").value("spam.example"))
              .andExpect(jsonPath("$.include_answer").value(true))
              .andRespond(withSuccess("""
                      {"query":"java virtual threads","answer":"They are lightweight threads.",
                       "results":[{"title":"JEP 444","url":"https://openjdk.org/jeps/444",
                                   "content":"Virtual threads are lightweight threads","score":0.98,
                                   "published_date":"2023-09-19","raw_content":null}],
                       "response_time":1.2}
                      """, MediaType.APPLICATION_JSON));

        SearchResponse res = provider.search(SearchRequest.builder()
                .model("tavily/advanced").query("java virtual threads").maxResults(5)
                .includeDomains(List.of("openjdk.org")).excludeDomains(List.of("spam.example"))
                .includeAnswer(true).build());

        assertThat(res.results()).singleElement().satisfies(r -> {
            assertThat(r.title()).isEqualTo("JEP 444");
            assertThat(r.url()).isEqualTo("https://openjdk.org/jeps/444");
            assertThat(r.snippet()).isEqualTo("Virtual threads are lightweight threads");
            assertThat(r.score()).isEqualTo(0.98);
            assertThat(r.publishedAt()).isEqualTo("2023-09-19");
        });
        assertThat(res.answer()).isEqualTo("They are lightweight threads.");
        assertThat(res.citations()).containsExactly("https://openjdk.org/jeps/444");
        server.verify();
    }

    @Test
    void aBasicSearchLeavesOutWhatWasNotAsked_andCapsTheResultCount() {
        server.expect(requestTo("https://api.tavily.com/search"))
              .andExpect(jsonPath("$.search_depth").value("basic"))
              .andExpect(jsonPath("$.max_results").value(TavilyProvider.MAX_RESULTS))
              .andExpect(jsonPath("$.include_domains").doesNotExist())
              .andExpect(jsonPath("$.exclude_domains").doesNotExist())
              .andExpect(jsonPath("$.include_answer").value(false))
              .andRespond(withSuccess("{\"results\":[]}", MediaType.APPLICATION_JSON));

        SearchResponse res = provider.search(SearchRequest.builder()
                .model("tavily/search").query("q").maxResults(40).build());

        assertThat(res.results()).isEmpty();
        assertThat(res.answer()).isNull();
        assertThat(res.citations()).isEmpty();
        server.verify();
    }

    @Test
    void aRefusalFromTavilyIsAGatewayError() {
        server.expect(requestTo("https://api.tavily.com/search"))
              .andRespond(withStatus(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                      .body("{\"detail\":{\"error\":\"Unauthorized: missing or invalid API key.\"}}"));

        assertThatThrownBy(() -> provider.search(SearchRequest.builder().model("tavily/search").query("q").build()))
                .isInstanceOf(GatewayException.class);
    }
}
