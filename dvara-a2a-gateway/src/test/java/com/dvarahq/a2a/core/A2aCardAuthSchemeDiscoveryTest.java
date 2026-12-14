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
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The peer's Agent Card says how it expects to be authenticated; the registry row says which credential DVARA
 * holds. Discovery compares the two each time it serves the card, so a disagreement is visible to the caller and
 * recorded in the audit event, rather than surfacing later as an authentication failure at the peer.
 */
class A2aCardAuthSchemeDiscoveryTest {

    private final ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aAuditWriter auditWriter = mock(A2aAuditWriter.class);
    private DefaultA2aDiscoveryService service;

    @BeforeEach
    void setUp() {
        A2aDiscoveryProperties properties = new A2aDiscoveryProperties();
        properties.setCardTtlSeconds(3600);
        service = new DefaultA2aDiscoveryService(new A2aCallerAuthenticator(apiKeys), agents, auditWriter,
                RestClient.builder().build(), properties);
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId("t1").name("ci-key").status(ApiKeyStatus.ACTIVE).build()));
    }

    private void register(Map<String, Object> card, A2aAuthScheme scheme, A2aAuthMode mode) {
        A2aAgent agent = A2aAgent.builder().id("row-1").agentId("researcher").workspaceId("t1")
                .endpointUrl("https://researcher.example.com/a2a").agentCard(card).cardFetchedAt(Instant.now())
                .authScheme(scheme).authMode(mode).credentialRef("a2a.peer.token")
                .status(A2aAgentStatus.ACTIVE).build();
        when(agents.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(Optional.of(agent));
    }

    private Map<String, Object> auditPayload() {
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        return event.getValue().payload();
    }

    private static final Map<String, Object> OAUTH_ONLY_CARD = Map.of("name", "Researcher",
            "securitySchemes", Map.of("oauth", Map.of("type", "oauth2",
                    "flows", Map.of("clientCredentials", Map.of("tokenUrl", "https://idp.example.com/token")))),
            "security", List.of(Map.of("oauth", List.of())));

    @Test
    void aStoredApiKeyAgainstACardThatAcceptsOnlyOauth2IsFlaggedAndAudited() {
        register(OAUTH_ONLY_CARD, A2aAuthScheme.API_KEY, A2aAuthMode.STORED);

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card.get("x-dvara-auth-scheme-finding")).asString()
                .contains("API_KEY").contains("OAUTH2");
        Map<String, Object> payload = auditPayload();
        assertThat(payload).containsEntry("auth_scheme_checked", true);
        assertThat(payload.get("auth_scheme_finding")).asString().contains("OAUTH2");
    }

    @Test
    void aSchemeTheCardAcceptsIsNotFlagged() {
        register(Map.of("name", "Researcher",
                "securitySchemes", Map.of("key", Map.of("type", "apiKey", "in", "header", "name", "X-API-Key"))),
                A2aAuthScheme.API_KEY, A2aAuthMode.STORED);

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).doesNotContainKey("x-dvara-auth-scheme-finding");
        Map<String, Object> payload = auditPayload();
        assertThat(payload).containsEntry("auth_scheme_checked", true);
        assertThat(payload).doesNotContainKey("auth_scheme_finding");
    }

    @Test
    void aDelegatedBearerTokenAgainstAMutualTlsOnlyV1CardIsRecorded() {
        register(Map.of("name", "Researcher",
                "securitySchemes", Map.of("mtls", Map.of("mtlsSecurityScheme", Map.of())),
                "securityRequirements", List.of(Map.of("schemes", Map.of("mtls", Map.of("list", List.of()))))),
                A2aAuthScheme.API_KEY, A2aAuthMode.DELEGATED);

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card.get("x-dvara-auth-scheme-finding")).asString()
                .contains("DELEGATED").contains("MUTUAL_TLS");
        assertThat(auditPayload().get("auth_scheme_finding")).asString().contains("bearer");
    }

    @Test
    void aCardThatDeclaresNoSchemeLeavesTheRowAsConfigured() {
        register(Map.of("name", "Researcher"), A2aAuthScheme.OAUTH2, A2aAuthMode.STORED);

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).doesNotContainKey("x-dvara-auth-scheme-finding");
        Map<String, Object> payload = auditPayload();
        assertThat(payload).containsEntry("auth_scheme_checked", true);
        assertThat(payload).doesNotContainKey("auth_scheme_finding");
    }
}
