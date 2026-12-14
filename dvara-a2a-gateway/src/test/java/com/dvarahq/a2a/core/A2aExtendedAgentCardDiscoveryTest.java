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

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * A peer may give an authenticated caller a fuller Agent Card than the public one. When the public card
 * says it does ({@code capabilities.extendedAgentCard} in A2A v1.0, {@code supportsAuthenticatedExtendedCard} in
 * v0.3), discovery fetches it with the agent's credential and governs against it: the skills allow-list is applied
 * to the extended card, its signature is checked, it is cached per credential, and the audit event says which card
 * was served.
 */
class A2aExtendedAgentCardDiscoveryTest {

    private static final String ENDPOINT = "https://researcher.example.com/a2a";
    private static final String CARD_URL = "https://researcher.example.com/.well-known/agent-card.json";

    private final ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aAuditWriter auditWriter = mock(A2aAuditWriter.class);
    private final com.dvarahq.core.secret.SecretProvider secrets = mock(com.dvarahq.core.secret.SecretProvider.class);
    private final com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver owned =
            mock(com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver.class);
    private MockRestServiceServer server;
    private DefaultA2aDiscoveryService service;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        A2aDiscoveryProperties properties = new A2aDiscoveryProperties();
        properties.setCardTtlSeconds(3600);
        service = new DefaultA2aDiscoveryService(new A2aCallerAuthenticator(apiKeys), agents, auditWriter,
                builder.build(), properties);
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId("t1").name("ci-key").status(ApiKeyStatus.ACTIVE).build()));
        when(owned.resolveOwned("t1", "a2a.peer.token")).thenReturn(Optional.of("peer-secret"));
    }

    private A2aAgent register(String workspace, String credentialRef, List<String> allow) {
        A2aAgent agent = A2aAgent.builder().id("row-" + workspace).agentId("researcher").workspaceId(workspace)
                .endpointUrl(ENDPOINT).authScheme(A2aAuthScheme.API_KEY).authMode(A2aAuthMode.STORED)
                .credentialRef(credentialRef).skillsAllowList(allow).status(A2aAgentStatus.ACTIVE).build();
        when(agents.findByAgentIdAndWorkspaceId("researcher", workspace)).thenReturn(Optional.of(agent));
        return agent;
    }

    private void publicCard(String body) {
        server.expect(requestTo(CARD_URL)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    private static final String V1_PUBLIC = """
            {"name":"Researcher","capabilities":{"extendedAgentCard":true},
             "securitySchemes":{"key":{"apiKeySecurityScheme":{"location":"header","name":"X-API-Key"}}},
             "skills":[{"id":"summarize"}]}""";

    private static final String EXTENDED_RESULT = """
            {"jsonrpc":"2.0","id":"1","result":{"name":"Researcher (extended)",
             "capabilities":{"extendedAgentCard":true},
             "skills":[{"id":"summarize"},{"id":"admin-export"}]}}""";

    private Map<String, Object> auditPayload() {
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, atLeastOnce()).write(event.capture());
        return event.getValue().payload();
    }

    /** Runs on main as well: a public card that declares an extended card, and no credential to fetch it with. */
    @Test
    void withNoCredentialThePublicCardIsServed_andTheEventSaysSo() {
        register("t1", null, null);
        publicCard("""
                {"name":"Researcher","supportsAuthenticatedExtendedCard":true,"skills":[{"id":"summarize"}]}""");

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Researcher").containsEntry("x-dvara-card-kind", "PUBLIC");
        Map<String, Object> payload = auditPayload();
        assertThat(payload).containsEntry("card_kind", "PUBLIC").containsEntry("extended_card_declared", true);
        assertThat(payload.get("extended_card_skipped")).asString().contains("credential");
    }

    @Test
    void theExtendedCardIsFetchedWithTheCredential_andTheAllowListIsAppliedToIt() {
        service.setCredentials(secrets, owned);
        register("t1", "a2a.peer.token", List.of("admin-export"));
        publicCard(V1_PUBLIC);
        server.expect(requestTo(ENDPOINT)).andExpect(method(HttpMethod.POST))
                .andExpect(header("X-API-Key", "peer-secret"))
                .andExpect(header("A2A-Version", "1.0"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("\"GetExtendedAgentCard\"")))
                .andRespond(withSuccess(EXTENDED_RESULT, MediaType.APPLICATION_JSON));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        server.verify();
        assertThat(card).containsEntry("name", "Researcher (extended)").containsEntry("x-dvara-card-kind", "EXTENDED");
        assertThat((List<?>) card.get("skills")).singleElement()
                .satisfies(s -> assertThat(((Map<?, ?>) s).get("id")).isEqualTo("admin-export"));
        Map<String, Object> payload = auditPayload();
        assertThat(payload).containsEntry("card_kind", "EXTENDED").containsEntry("extended_only_skill_count", 1);
        assertThat(payload).containsKey("card_trust_state");
    }

    @Test
    void theV03MethodIsUsedForAV03Card() {
        service.setCredentials(secrets, owned);
        register("t1", "a2a.peer.token", null);
        publicCard("""
                {"name":"Researcher","supportsAuthenticatedExtendedCard":true,"skills":[]}""");
        server.expect(requestTo(ENDPOINT))
                // The 0.3 method names its version too; it was sent with none.
                .andExpect(header("A2A-Version", "0.3"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("\"agent/getAuthenticatedExtendedCard\"")))
                .andRespond(withSuccess(EXTENDED_RESULT, MediaType.APPLICATION_JSON));

        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("x-dvara-card-kind", "EXTENDED");
        server.verify();
    }

    /**
     * A 1.0 card whose first usable interface is HTTP+JSON is asked for its extended card over REST:
     * {@code GET /extendedAgentCard} (§ 11.3.4), and the answer is the card itself, with no envelope.
     */
    @Test
    void anHttpJsonFirstCardIsAskedOverRest() {
        service.setCredentials(secrets, owned);
        service.setProtocolPolicy(new A2aProtocolVersions(true));
        register("t1", "a2a.peer.token", null);
        publicCard("""
                {"name":"Researcher","capabilities":{"extendedAgentCard":true},"skills":[{"id":"summarize"}],
                 "supportedInterfaces":[
                   {"url":"https://researcher.example.com/a2a","protocolBinding":"HTTP+JSON","protocolVersion":"1.0"},
                   {"url":"https://researcher.example.com/a2a","protocolBinding":"JSONRPC","protocolVersion":"1.0"}]}""");
        server.expect(requestTo(ENDPOINT + "/extendedAgentCard")).andExpect(method(HttpMethod.GET))
                .andExpect(header("X-API-Key", "peer-secret"))
                .andExpect(header("A2A-Version", "1.0"))
                .andExpect(content().string(""))
                .andRespond(withSuccess("""
                        {"name":"Researcher (extended)","skills":[{"id":"summarize"},{"id":"admin-export"}]}""",
                        MediaType.parseMediaType("application/a2a+json")));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        server.verify();
        assertThat(card).containsEntry("name", "Researcher (extended)").containsEntry("x-dvara-card-kind", "EXTENDED");
    }

    /** The fetch accepts either JSON type, and reads an extended card answered as application/a2a+json. */
    @Test
    void theExtendedCardFetchAcceptsBothJsonTypes() {
        service.setCredentials(secrets, owned);
        register("t1", "a2a.peer.token", null);
        publicCard(V1_PUBLIC);
        server.expect(requestTo(ENDPOINT))
                .andExpect(header("Content-Type", "application/json"))
                .andExpect(header("Accept", "application/json, application/a2a+json"))
                .andRespond(withSuccess(EXTENDED_RESULT, MediaType.parseMediaType("application/a2a+json")));

        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("x-dvara-card-kind", "EXTENDED");
        server.verify();
    }

    /** The peer said there is a fuller card; serving the public one would govern against the wrong card. */
    @Test
    void anExtendedCardThatCannotBeFetchedIsCardUnavailable() {
        service.setCredentials(secrets, owned);
        register("t1", "a2a.peer.token", null);
        publicCard(V1_PUBLIC);
        server.expect(requestTo(ENDPOINT)).andRespond(withServerError());

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_UNAVAILABLE"))
                .hasMessageContaining("extended");
    }

    @Test
    void theExtendedCardIsCachedPerCredential_andNeverPersistedOnTheRow() {
        service.setCredentials(secrets, owned);
        register("t1", "a2a.peer.token", null);
        publicCard(V1_PUBLIC);
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(EXTENDED_RESULT, MediaType.APPLICATION_JSON));

        service.discoverCard("researcher", "raw", false);
        // the second call is served from the cache: no further request is expected by the mock server
        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("x-dvara-card-kind", "EXTENDED");
        server.verify();

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> persisted = ArgumentCaptor.forClass((Class) Map.class);
        verify(agents, atLeastOnce()).updateCard(any(), persisted.capture(), any(), any());
        assertThat(persisted.getAllValues()).allSatisfy(c -> assertThat(c).containsEntry("name", "Researcher"));
    }

    @Test
    void aDelegatedAgentFetchesTheExtendedCardWithTheCallersToken() {
        A2aAgent agent = register("t1", null, null);
        agent.setAuthMode(A2aAuthMode.DELEGATED);
        agent.setDelegatedPassthrough(true);   // An explicit choice
        publicCard(V1_PUBLIC);
        server.expect(requestTo(ENDPOINT)).andExpect(header("Authorization", "Bearer caller-obo"))
                .andRespond(withSuccess(EXTENDED_RESULT, MediaType.APPLICATION_JSON));

        assertThat(service.discoverCard("researcher", "raw", false, "caller-obo"))
                .containsEntry("x-dvara-card-kind", "EXTENDED");
        server.verify();
    }

    /** A DELEGATED agent that exchanges: the extended card is fetched with the exchanged token, never the caller's. */
    @Test
    void aDelegatedAgentThatExchangesFetchesTheExtendedCardWithTheExchangedToken() throws Exception {
        try (var tokenEndpoint = new com.dvarahq.gateway.core.oauth.StubTokenEndpoint()) {
            when(owned.resolveOwned("t1", "a2a.client-secret")).thenReturn(Optional.of("client-s3cr3t"));
            service.setCredentials(secrets, owned);
            service.setUpstreamOAuth(new com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth(
                    new com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient(
                            com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests(),
                            java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(5),
                            java.time.Duration.ofSeconds(30), java.time.Clock.systemUTC()),
                    secrets, owned, null));
            A2aAgent agent = register("t1", null, null);
            agent.setAuthMode(A2aAuthMode.DELEGATED);
            agent.setUpstreamOAuth(com.dvarahq.gateway.core.oauth.UpstreamOAuth.builder()
                    .grant(com.dvarahq.gateway.core.oauth.UpstreamOAuth.TOKEN_EXCHANGE)
                    .tokenUrl(tokenEndpoint.url()).clientId("dvara-gw").clientSecretRef("a2a.client-secret").build());
            publicCard(V1_PUBLIC);
            server.expect(requestTo(ENDPOINT)).andExpect(request -> assertThat(request.getHeaders()
                            .getFirst("Authorization")).isEqualTo("Bearer " + tokenEndpoint.issuedTokens.getFirst()))
                    .andRespond(withSuccess(EXTENDED_RESULT, MediaType.APPLICATION_JSON));

            assertThat(service.discoverCard("researcher", "raw", false, "caller-obo"))
                    .containsEntry("x-dvara-card-kind", "EXTENDED");
            server.verify();
            assertThat(tokenEndpoint.last().form()).containsEntry("subject_token", "caller-obo");
        }
    }

    /** The caller's own API key as the delegated token is refused on discovery too, before any fetch. */
    @Test
    void theCallersOwnKeyAsTheDelegatedTokenIsRefusedOnDiscovery() {
        A2aAgent agent = register("t1", null, null);
        agent.setAuthMode(A2aAuthMode.DELEGATED);
        agent.setDelegatedPassthrough(true);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false, "raw"))
                .isInstanceOf(com.dvarahq.core.exception.GatewayException.class)
                .extracting(e -> ((com.dvarahq.core.exception.GatewayException) e).getCode())
                .isEqualTo("A2A_TOKEN_PASSTHROUGH");
        server.verify();   // nothing fetched
    }
}
