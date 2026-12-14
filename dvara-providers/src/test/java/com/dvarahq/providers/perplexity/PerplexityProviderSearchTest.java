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

class PerplexityProviderSearchTest {

    private MockRestServiceServer server;
    private PerplexityProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = name -> "provider.perplexity.api-key".equals(name) ? Optional.of("pplx-key") : Optional.empty();
        provider = new PerplexityProvider(secrets, "https://api.perplexity.ai", builder);
    }

    @Test
    void onlyTheSearchModelSearches_andAChatCallToItIsRefused() {
        assertThat(provider.supportsSearch("perplexity/search")).isTrue();
        assertThat(provider.supportsSearch("perplexity/sonar")).isFalse();
        assertThatThrownBy(() -> provider.chat(ChatRequest.builder().model("perplexity/search")
                        .messages(List.of(com.dvarahq.core.model.MultimodalMessage.user("hi"))).build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"));
    }

    @Test
    void aSearchSendsTheQueryAndTheListToKeep_withTheBearerKey_andMapsTheResults() {
        server.expect(requestTo("https://api.perplexity.ai/search"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Authorization", "Bearer pplx-key"))
              .andExpect(jsonPath("$.query").value("spring boot 4"))
              .andExpect(jsonPath("$.max_results").value(3))
              .andExpect(jsonPath("$.search_domain_filter[0]").value("spring.io"))
              .andExpect(jsonPath("$.search_domain_filter.length()").value(1))
              .andRespond(withSuccess("""
                      {"id":"s-1","results":[{"title":"Spring Boot","url":"https://spring.io/projects/spring-boot",
                       "snippet":"Spring Boot makes it easy","date":"2025-11-20","last_updated":"2026-01-02"}]}
                      """, MediaType.APPLICATION_JSON));

        SearchResponse res = provider.search(SearchRequest.builder()
                .model("perplexity/search").query("spring boot 4").maxResults(3)
                .includeDomains(List.of("spring.io")).excludeDomains(List.of("spam.example"))
                .includeAnswer(true).build());

        assertThat(res.results()).singleElement().satisfies(r -> {
            assertThat(r.url()).isEqualTo("https://spring.io/projects/spring-boot");
            assertThat(r.snippet()).isEqualTo("Spring Boot makes it easy");
            assertThat(r.score()).isNull();
            assertThat(r.publishedAt()).isEqualTo("2025-11-20");
        });
        // the Search API writes no answer, even when one is asked for
        assertThat(res.answer()).isNull();
        server.verify();
    }

    @Test
    void withNoListToKeep_theListToDropIsSentWithALeadingMinus() {
        server.expect(requestTo("https://api.perplexity.ai/search"))
              .andExpect(jsonPath("$.search_domain_filter[0]").value("-spam.example"))
              .andExpect(jsonPath("$.max_results").doesNotExist())
              .andRespond(withSuccess("{\"results\":[]}", MediaType.APPLICATION_JSON));

        provider.search(SearchRequest.builder().model("perplexity/search").query("q")
                .includeDomains(List.of()).excludeDomains(List.of("spam.example")).build());
        server.verify();
    }

    @Test
    void aListLongerThanPerplexityTakesIsNotSent() {
        List<String> many = java.util.stream.IntStream.range(0, PerplexityProvider.MAX_FILTER_DOMAINS + 1)
                .mapToObj(i -> "d" + i + ".example").toList();
        server.expect(requestTo("https://api.perplexity.ai/search"))
              .andExpect(jsonPath("$.search_domain_filter").doesNotExist())
              .andRespond(withSuccess("{\"results\":[]}", MediaType.APPLICATION_JSON));

        provider.search(SearchRequest.builder().model("perplexity/search").query("q").includeDomains(many).build());
        server.verify();
    }
}
