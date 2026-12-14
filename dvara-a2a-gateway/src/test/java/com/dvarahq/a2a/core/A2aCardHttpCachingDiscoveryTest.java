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
package com.dvarahq.a2a.core;

import com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * A peer's Agent Card is kept for as long as the peer says, within the gateway's bounds, and asked about
 * again with its {@code ETag} (A2A v1.0.1 §8.6.2). A 304 keeps the card and its signature check; a changed card is
 * checked again.
 */
class A2aCardHttpCachingDiscoveryTest {

    private static final String CARD_URL = "https://researcher.example.com/.well-known/agent-card.json";
    private static final String CARD_V1 = """
            {"name":"Researcher","skills":[{"id":"summarize"}]}""";
    private static final String CARD_V2 = """
            {"name":"Researcher v2","skills":[{"id":"summarize"}]}""";

    private final ApiKeyRepository apiKeyRepository = mock(ApiKeyRepository.class);
    private final A2aAgentRepository agentRepository = mock(A2aAgentRepository.class);
    private final A2aDiscoveryProperties properties = new A2aDiscoveryProperties();
    private MockRestServiceServer server;
    private DefaultA2aDiscoveryService service;
    private A2aCardSignatureVerifier verifier;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        service = new DefaultA2aDiscoveryService(new A2aCallerAuthenticator(apiKeyRepository), agentRepository,
                mock(A2aAuditWriter.class), builder.build(), properties);
        verifier = spy(new A2aCardSignatureVerifier());
        service.cardVerifier = verifier;
        when(apiKeyRepository.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId("t1").name("ci-key").status(ApiKeyStatus.ACTIVE).build()));
        when(agentRepository.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(Optional.of(
                A2aAgent.builder().id(UUID.randomUUID().toString()).agentId("researcher").workspaceId("t1")
                        .endpointUrl("https://researcher.example.com/a2a").status(A2aAgentStatus.ACTIVE).build()));
    }

    private static HttpHeaders caching(String cacheControl, String etag) {
        HttpHeaders h = new HttpHeaders();
        h.set(HttpHeaders.CACHE_CONTROL, cacheControl);
        if (etag != null) {
            h.setETag(etag);
        }
        return h;
    }

    @Test
    void anExpiredCardIsAskedAboutWithItsEtag_andA304KeepsTheCheckedCard() {
        properties.setCardMinTtlSeconds(0);
        server.expect(requestTo(CARD_URL)).andExpect(headerDoesNotExist(HttpHeaders.IF_NONE_MATCH))
                .andRespond(withSuccess(CARD_V1, MediaType.APPLICATION_JSON).headers(caching("max-age=0", "\"v1\"")));
        server.expect(requestTo(CARD_URL)).andExpect(header(HttpHeaders.IF_NONE_MATCH, "\"v1\""))
                .andRespond(withStatus(HttpStatus.NOT_MODIFIED).headers(caching("max-age=0", "\"v1\"")));

        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("name", "Researcher");
        Map<String, Object> second = service.discoverCard("researcher", "raw", false);

        server.verify();
        assertThat(second).containsEntry("name", "Researcher").containsEntry("x-dvara-signature-trust", "UNSIGNED");
        // Checked once, when the body arrived. Neither serving it nor the 304 checks it again.
        verify(verifier, times(1)).verify(any(), any(), any());   // With the key-set source (none here)
    }

    @Test
    void aChangedCardOnRevalidationIsServedAndCheckedAgain() {
        properties.setCardMinTtlSeconds(0);
        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(CARD_V1, MediaType.APPLICATION_JSON).headers(caching("max-age=0", "\"v1\"")));
        server.expect(requestTo(CARD_URL)).andExpect(header(HttpHeaders.IF_NONE_MATCH, "\"v1\""))
                .andRespond(withSuccess(CARD_V2, MediaType.APPLICATION_JSON).headers(caching("max-age=0", "\"v2\"")));
        server.expect(requestTo(CARD_URL)).andExpect(header(HttpHeaders.IF_NONE_MATCH, "\"v2\""))
                .andRespond(withStatus(HttpStatus.NOT_MODIFIED));

        service.discoverCard("researcher", "raw", false);
        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("name", "Researcher v2");
        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("name", "Researcher v2");

        server.verify();
        verify(verifier, times(2)).verify(any(), any(), any());
    }

    @Test
    void thePeersMaxAgeKeepsTheCardEvenWhenTheDefaultWouldRefetch() {
        properties.setCardTtlSeconds(0);   // the fixed rule would fetch on every call
        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(CARD_V1, MediaType.APPLICATION_JSON).headers(caching("max-age=600", "\"v1\"")));

        service.discoverCard("researcher", "raw", false);
        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("name", "Researcher");

        server.verify();   // one request: a second would fail here
    }

    @Test
    void aHostileMaxAgeIsCutToTheCeiling() {
        properties.setCardMaxTtlSeconds(0);
        server.expect(requestTo(CARD_URL)).andRespond(
                withSuccess(CARD_V1, MediaType.APPLICATION_JSON).headers(caching("max-age=2592000", "\"v1\"")));
        server.expect(requestTo(CARD_URL)).andExpect(header(HttpHeaders.IF_NONE_MATCH, "\"v1\""))
                .andRespond(withStatus(HttpStatus.NOT_MODIFIED));

        service.discoverCard("researcher", "raw", false);
        service.discoverCard("researcher", "raw", false);

        server.verify();
    }

    @Test
    void noStoreKeepsNoValidatorsToAskWith() {
        properties.setCardMinTtlSeconds(0);
        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(CARD_V1, MediaType.APPLICATION_JSON).headers(caching("no-store", "\"v1\"")));
        server.expect(requestTo(CARD_URL)).andExpect(headerDoesNotExist(HttpHeaders.IF_NONE_MATCH))
                .andRespond(withSuccess(CARD_V1, MediaType.APPLICATION_JSON));

        service.discoverCard("researcher", "raw", false);
        service.discoverCard("researcher", "raw", false);

        server.verify();
    }

    @Test
    void theHopPathRevalidatesTheSameWay() {
        properties.setCardMinTtlSeconds(0);
        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(CARD_V1, MediaType.APPLICATION_JSON).headers(caching("max-age=0", "\"v1\"")));
        server.expect(requestTo(CARD_URL)).andExpect(header(HttpHeaders.IF_NONE_MATCH, "\"v1\""))
                .andRespond(withStatus(HttpStatus.NOT_MODIFIED));
        A2aAgent agent = A2aAgent.builder().id("row-1").agentId("researcher").workspaceId("t1")
                .endpointUrl("https://researcher.example.com/a2a").status(A2aAgentStatus.ACTIVE).build();

        assertThat(service.loadCard(agent).card()).containsEntry("name", "Researcher");
        assertThat(service.loadCard(agent).card()).containsEntry("name", "Researcher");

        server.verify();
    }
}
