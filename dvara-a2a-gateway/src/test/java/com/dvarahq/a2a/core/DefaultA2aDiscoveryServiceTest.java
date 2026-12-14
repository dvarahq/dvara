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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Tier-1/2 test for governed Agent Card discovery. Mocks the repos + audit writer and binds
 * a {@link MockRestServiceServer} to the card-fetch {@link RestClient}. Covers fetch/cache, TTL,
 * forced refresh, skills allow-list filtering, auth/agent errors, and fail-soft on fetch failure.
 */
class DefaultA2aDiscoveryServiceTest {

    private final ApiKeyRepository apiKeyRepository = mock(ApiKeyRepository.class);
    private final A2aAgentRepository agentRepository = mock(A2aAgentRepository.class);
    private final A2aAuditWriter auditWriter = mock(A2aAuditWriter.class);
    private final A2aDiscoveryProperties properties = new A2aDiscoveryProperties();

    private RestClient.Builder builder;
    private MockRestServiceServer server;
    private DefaultA2aDiscoveryService service;

    private static final String CARD_URL = "https://researcher.example.com/.well-known/agent-card.json";
    /** The second location: under the endpoint's own path ({@code /a2a}). */
    private static final String CARD_UNDER_PATH = "https://researcher.example.com/a2a/.well-known/agent-card.json";
    private static final String PEER_CARD = """
            {"name":"Researcher","skills":[{"id":"summarize"},{"id":"translate"}]}""";

    @BeforeEach
    void setUp() {
        builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        service = new DefaultA2aDiscoveryService(
                new A2aCallerAuthenticator(apiKeyRepository), agentRepository, auditWriter,
                builder.build(), properties);
        when(apiKeyRepository.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId("t1").name("ci-key").status(ApiKeyStatus.ACTIVE).build()));
    }

    private A2aAgent agent(Map<String, Object> card, Instant fetchedAt, List<String> allow) {
        return A2aAgent.builder()
                .id(UUID.randomUUID().toString()).agentId("researcher").workspaceId("t1")
                .endpointUrl("https://researcher.example.com/a2a")
                .agentCard(card).cardFetchedAt(fetchedAt).skillsAllowList(allow)
                .status(A2aAgentStatus.ACTIVE).build();
    }

    private void registerAgent(A2aAgent a) {
        when(agentRepository.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(Optional.of(a));
    }

    @Test
    void fetchesAndCaches_whenCardEmpty() {
        registerAgent(agent(null, null, null));
        server.expect(requestTo(CARD_URL)).andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Researcher");
        server.verify();
        // The refresh writes the card columns and never the whole row.
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> savedCard = ArgumentCaptor.forClass((Class) Map.class);
        ArgumentCaptor<Instant> fetchedAt = ArgumentCaptor.forClass(Instant.class);
        verify(agentRepository).updateCard(any(), savedCard.capture(), fetchedAt.capture(), any());
        assertThat(savedCard.getValue()).containsKey("skills");
        assertThat(fetchedAt.getValue()).isNotNull();
        verify(agentRepository, never()).save(any());
        verify(auditWriter).write(any(AuditEvent.class));
    }

    @Test
    void servesCached_whenFresh_noHttpCall() {
        properties.setCardTtlSeconds(3600);
        registerAgent(agent(Map.of("name", "Cached", "skills", List.of()), Instant.now(), null));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Cached");
        server.verify(); // no request expected
        verify(agentRepository, never()).updateCard(any(), any(), any(), any());
    }

    @Test
    void forcedRefresh_refetches_evenWhenFresh() {
        properties.setCardTtlSeconds(3600);
        registerAgent(agent(Map.of("name", "Cached"), Instant.now(), null));
        server.expect(requestTo(CARD_URL)).andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> card = service.discoverCard("researcher", "raw", true);

        assertThat(card).containsEntry("name", "Researcher");
        server.verify();
        verify(agentRepository).updateCard(any(), any(), any(), any());
    }

    @Test
    void refetches_whenCardStale() {
        properties.setCardTtlSeconds(60);
        registerAgent(agent(Map.of("name", "Old"), Instant.now().minusSeconds(3600), null));
        server.expect(requestTo(CARD_URL)).andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Researcher");
        server.verify();
    }

    @Test
    void filtersSkills_byAllowList() {
        properties.setCardTtlSeconds(3600);
        registerAgent(agent(
                Map.of("name", "R", "skills", List.of(Map.of("id", "summarize"), Map.of("id", "translate"))),
                Instant.now(), List.of("summarize")));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat((List<?>) card.get("skills")).hasSize(1);
        assertThat(((Map<?, ?>) ((List<?>) card.get("skills")).get(0)).get("id")).isEqualTo("summarize");
    }

    @Test
    void authInvalid_throws() {
        when(apiKeyRepository.findByKeyHash(any())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_AUTH_INVALID"));
    }

    @Test
    void agentNotFound_throws() {
        when(agentRepository.findByAgentIdAndWorkspaceId("ghost", "t1")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.discoverCard("ghost", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_AGENT_NOT_FOUND"));
    }

    @Test
    void suspendedAgent_throwsUnavailable() {
        A2aAgent suspended = agent(Map.of("name", "R"), Instant.now(), null);
        suspended.setStatus(A2aAgentStatus.SUSPENDED);
        registerAgent(suspended);
        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_AGENT_UNAVAILABLE"));
    }

    @Test
    void fetchFails_servesStaleCached_failSoft() {
        properties.setCardTtlSeconds(60);
        registerAgent(agent(Map.of("name", "Stale"), Instant.now().minusSeconds(3600), null));
        server.expect(requestTo(CARD_URL)).andRespond(withServerError());
        server.expect(requestTo(CARD_UNDER_PATH)).andRespond(withServerError());

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Stale"); // served stale, no throw
        server.verify();
    }

    @Test
    void emptyCardFromPeer_servesStaleCached_failSoft() {
        properties.setCardTtlSeconds(60);
        registerAgent(agent(Map.of("name", "Stale"), Instant.now().minusSeconds(3600), null));
        server.expect(requestTo(CARD_URL)).andRespond(withSuccess("{}", org.springframework.http.MediaType.APPLICATION_JSON));
        server.expect(requestTo(CARD_UNDER_PATH))   // No card at the origin: the endpoint's path is asked
                .andRespond(withSuccess("{}", org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Stale"); // empty peer card → stale served, no throw
        server.verify();
        verify(agentRepository, never()).updateCard(any(), any(), any(), any()); // junk not cached
    }

    @Test
    void fetchFails_noCache_throwsCardUnavailable() {
        registerAgent(agent(null, null, null));
        server.expect(requestTo(CARD_URL)).andRespond(withServerError());
        server.expect(requestTo(CARD_UNDER_PATH)).andRespond(withServerError());
        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_UNAVAILABLE"));
    }

    /**
     * AWS Bedrock AgentCore serves the card under the invocation path, not at the origin. The origin's 404 is
     * not the end: the card is read from the endpoint's own path, with the endpoint's query, on the same origin.
     */
    @Test
    void aCardServedOnlyUnderTheEndpointPathIsRead() {
        A2aAgent a = agent(null, null, null);
        a.setEndpointUrl("https://researcher.example.com/runtimes/arn%3Aaws%3Ax/invocations/?qualifier=DEFAULT");
        registerAgent(a);
        server.expect(requestTo(CARD_URL)).andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                .withStatus(org.springframework.http.HttpStatus.NOT_FOUND));
        server.expect(requestTo(java.net.URI.create("https://researcher.example.com/runtimes/arn%3Aaws%3Ax/invocations"
                        + "/.well-known/agent-card.json?qualifier=DEFAULT")))
                .andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Researcher");
        server.verify();
    }

    /** A peer that cannot be reached is not asked again under the path: it is the same host. */
    @Test
    void anUnreachablePeerIsNotAskedAgainUnderThePath() {
        properties.setCardTtlSeconds(60);
        registerAgent(agent(Map.of("name", "Stale"), Instant.now().minusSeconds(3600), null));
        server.expect(requestTo(CARD_URL)).andRespond(request -> {
            throw new java.net.ConnectException("refused");
        });

        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("name", "Stale");
        server.verify();
    }

    /**
     * The operator gave the card's address: it is the only one asked. The strict mock server fails the test on
     * any request to the well-known path or the endpoint's path.
     */
    @Test
    void anOperatorsCardAddressIsTheOnlyOneAsked() {
        A2aAgent a = agent(null, null, null);
        a.setCardUrl("https://researcher.example.com/meta/card.json?v=2");
        registerAgent(a);
        server.expect(requestTo(java.net.URI.create("https://researcher.example.com/meta/card.json?v=2")))
                .andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));

        assertThat(service.discoverCard("researcher", "raw", false)).containsEntry("name", "Researcher");
        server.verify();
    }

    /**
     * BR-001 — an address on another origin is never asked, even when the bundle carries one: the card is not
     * read from another host, and the request is refused as for a malformed endpoint.
     */
    @Test
    void aCardAddressOnAnotherOriginIsNeverAsked() {
        A2aAgent a = agent(null, null, null);
        a.setCardUrl("https://evil.example.com/card.json");
        registerAgent(a);

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(com.dvarahq.core.exception.GatewayException.class)
                .hasMessageContaining("not on the endpoint's own origin");
        server.verify();   // nothing was asked
    }

    @Test
    void wellKnownUrl_derivesFromEndpointOrigin() {
        assertThat(DefaultA2aDiscoveryService.wellKnownUrl("https://peer.example.com/a2a/rpc"))
                .isEqualTo("https://peer.example.com/.well-known/agent-card.json");
        assertThat(DefaultA2aDiscoveryService.wellKnownUrl("http://localhost:8075/a2a"))
                .isEqualTo("http://localhost:8075/.well-known/agent-card.json");
    }

    @Test
    void filterSkills_emptyAllowList_returnsCardUnchanged() {
        Map<String, Object> card = Map.of("skills", List.of(Map.of("id", "a")));
        assertThat(DefaultA2aDiscoveryService.filterSkills(card, List.of())).isSameAs(card);
        assertThat(DefaultA2aDiscoveryService.filterSkills(card, null)).isSameAs(card);
    }

    // ---- signed Agent Card verification at discovery -------------------------------------

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static com.nimbusds.jose.jwk.OctetKeyPair ed(String kid) throws Exception {
        return new com.nimbusds.jose.jwk.gen.OctetKeyPairGenerator(com.nimbusds.jose.jwk.Curve.Ed25519)
                .keyID(kid).generate();
    }

    /** Build a mutable card and append a real detached-JWS signature over its JCS canonicalization. */
    private static Map<String, Object> signedCard(com.nimbusds.jose.jwk.OctetKeyPair key) throws Exception {
        Map<String, Object> card = new java.util.LinkedHashMap<>();
        card.put("name", "Researcher");
        card.put("skills", List.of(Map.of("id", "summarize")));
        String canonical = new org.erdtman.jcs.JsonCanonicalizer(JSON.writeValueAsString(card)).getEncodedString();
        String payloadB64 = com.nimbusds.jose.util.Base64URL
                .encode(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        com.nimbusds.jose.JWSHeader header =
                new com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.EdDSA).keyID(key.getKeyID())
                        .type(com.nimbusds.jose.JOSEObjectType.JOSE).build();
        String protectedB64 = header.toBase64URL().toString();
        byte[] signingInput = (protectedB64 + "." + payloadB64).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        com.nimbusds.jose.util.Base64URL sig = new com.nimbusds.jose.crypto.Ed25519Signer(key).sign(header, signingInput);
        card.put("signatures", List.of(Map.of("protected", protectedB64, "signature", sig.toString())));
        return card;
    }

    private A2aAgent pinnedAgent(Map<String, Object> card, String pinnedJwk) {
        A2aAgent a = agent(card, Instant.now(), null);
        a.setAgentPublicKey(pinnedJwk);
        return a;
    }

    @Test
    void signedCard_pinnedKey_servedVerified_withStamp() throws Exception {
        properties.setCardTtlSeconds(3600);
        com.nimbusds.jose.jwk.OctetKeyPair key = ed("k1");
        registerAgent(pinnedAgent(signedCard(key), key.toPublicJWK().toJSONString()));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("x-dvara-signature-trust", "VERIFIED").doesNotContainKey("signatures");
    }

    @Test
    void tamperedSignedCard_pinnedKey_throwsInvalid502() throws Exception {
        properties.setCardTtlSeconds(3600);
        com.nimbusds.jose.jwk.OctetKeyPair key = ed("k1");
        Map<String, Object> card = signedCard(key);
        card.put("name", "Evil");   // tamper a signed field after signing
        registerAgent(pinnedAgent(card, key.toPublicJWK().toJSONString()));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_SIGNATURE_INVALID"));
    }

    // ---- cards are verified in their own version's form, and the peer's signatures are not served ----

    private static Map<String, Object> vector(String name) throws Exception {
        try (java.io.InputStream in = DefaultA2aDiscoveryServiceTest.class.getResourceAsStream("/a2a/cards/" + name)) {
            return JSON.readValue(in, new com.fasterxml.jackson.core.type.TypeReference<java.util.LinkedHashMap<String, Object>>() { });
        }
    }

    @Test
    void dualVersionCardSignedByTheReferenceSdk_servedVerified_withoutItsUnsignedFields() throws Exception {
        properties.setCardTtlSeconds(3600);
        String key = JSON.writeValueAsString(vector("v10-dual-sdk-signed.key.json"));
        registerAgent(pinnedAgent(vector("v10-dual-sdk-signed.json"), key));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("x-dvara-signature-trust", "VERIFIED")
                .as("v0.3 fields the peer did not sign are not served as signed").doesNotContainKeys("security")
                .as("the peer's signatures cover the peer's card, not the governed one").doesNotContainKey("signatures");
    }

    @Test
    void cardWithAnUnreadableSignature_pinnedKey_throwsInvalid502() throws Exception {
        // This card was UNSIGNED, and a pinned key does not refuse UNSIGNED.
        properties.setCardTtlSeconds(3600);
        Map<String, Object> card = new java.util.LinkedHashMap<>(Map.of("name", "Researcher"));
        card.put("signatures", List.of(Map.of("protected", "not-a-header", "signature", "AAAA")));
        registerAgent(pinnedAgent(card, ed("k1").toPublicJWK().toJSONString()));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_SIGNATURE_INVALID"))
                .hasMessageContaining("no signature entry could be read");
    }

    @Test
    void malformedCardFromPeer_isNotCached_staleServed() {
        properties.setCardTtlSeconds(60);
        registerAgent(agent(Map.of("name", "Stale"), Instant.now().minusSeconds(3600), null));
        server.expect(requestTo(CARD_URL)).andRespond(withSuccess("""
                {"name":"Researcher","supportedInterfaces":"https://researcher.example.com/a2a"}""",
                org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Stale");
        server.verify();
        verify(agentRepository, never()).updateCard(any(), any(), any(), any());
    }

    @Test
    void malformedCardFromPeer_noCache_throwsCardUnavailable() {
        registerAgent(agent(null, null, null));
        server.expect(requestTo(CARD_URL)).andRespond(withSuccess("""
                {"name":"Researcher","signatures":{"protected":"p","signature":"s"}}""",
                org.springframework.http.MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_UNAVAILABLE"));
    }

    // ---- no downgrade. Before, a peer whose key is pinned could serve its card with the signatures removed,
    // and discovery served it UNSIGNED. A refusal is audited. ----

    @Test
    void unsignedCard_pinnedKey_isRefused_andAudited() throws Exception {
        properties.setCardTtlSeconds(3600);
        registerAgent(pinnedAgent(new java.util.LinkedHashMap<>(Map.of("name", "Researcher", "skills", List.of())),
                ed("k1").toPublicJWK().toJSONString()));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_SIGNATURE_INVALID"))
                .hasMessageContaining("its Agent Card is unsigned");
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(com.dvarahq.a2a.core.audit.A2aAuditEvents.CARD_REFUSED);
        assertThat(event.getValue().payload())
                .containsEntry("target_agent_id", "researcher")
                .containsEntry("card_trust_state", "UNSIGNED")
                .containsEntry("reason", "UNSIGNED_WITH_PINNED_KEY")
                .containsEntry("key_pinned", true)
                .containsEntry("card_kind", "PUBLIC");
    }

    @Test
    void selfSignedCard_withAPinnedKeyThatCannotBeRead_isRefused() throws Exception {
        // The pinned key is not a JWK, so the verifier finds no pin and the card's own key verifies it SELF_SIGNED.
        properties.setCardTtlSeconds(3600);
        com.nimbusds.jose.jwk.OctetKeyPair key = ed("k1");
        Map<String, Object> card = new java.util.LinkedHashMap<>(Map.of("name", "Researcher"));
        String canonical = new org.erdtman.jcs.JsonCanonicalizer(JSON.writeValueAsString(card)).getEncodedString();
        com.nimbusds.jose.JWSHeader header = new com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.EdDSA)
                .keyID("k1").type(com.nimbusds.jose.JOSEObjectType.JOSE).jwk(key.toPublicJWK()).build();
        String protectedB64 = header.toBase64URL().toString();
        String signingInput = protectedB64 + "." + com.nimbusds.jose.util.Base64URL
                .encode(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        card.put("signatures", List.of(Map.of("protected", protectedB64, "signature", new com.nimbusds.jose.crypto
                .Ed25519Signer(key).sign(header, signingInput.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .toString())));
        registerAgent(pinnedAgent(card, "-----BEGIN PUBLIC KEY----- not a jwk"));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_SIGNATURE_INVALID"));
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().payload()).containsEntry("card_trust_state", "SELF_SIGNED")
                .containsEntry("reason", "NOT_VERIFIED_BY_PINNED_KEY");
    }

    @Test
    void cardSignedWithoutKid_pinnedKey_isRefused() throws Exception {
        properties.setCardTtlSeconds(3600);
        com.nimbusds.jose.jwk.OctetKeyPair key = ed("k1");
        Map<String, Object> card = new java.util.LinkedHashMap<>(Map.of("name", "Researcher"));
        String canonical = new org.erdtman.jcs.JsonCanonicalizer(JSON.writeValueAsString(card)).getEncodedString();
        com.nimbusds.jose.JWSHeader header = new com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.EdDSA)
                .type(com.nimbusds.jose.JOSEObjectType.JOSE).build();
        String protectedB64 = header.toBase64URL().toString();
        String signingInput = protectedB64 + "." + com.nimbusds.jose.util.Base64URL
                .encode(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        card.put("signatures", List.of(Map.of("protected", protectedB64, "signature", new com.nimbusds.jose.crypto
                .Ed25519Signer(key).sign(header, signingInput.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .toString())));
        registerAgent(pinnedAgent(card, key.toPublicJWK().toJSONString()));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("kid and typ");
    }

    @Test
    void requireSignedCards_refusal_isAudited() {
        properties.setCardTtlSeconds(3600);
        properties.setRequireSignedCards(true);
        registerAgent(agent(Map.of("name", "Plain", "skills", List.of()), Instant.now(), null));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class);
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("A2A_CARD_REFUSED");
        assertThat(event.getValue().payload()).containsEntry("reason", "SIGNED_CARD_REQUIRED")
                .containsEntry("key_pinned", false);
    }

    @Test
    void requireSignedCards_unsignedCard_throwsInvalid() {
        properties.setCardTtlSeconds(3600);
        properties.setRequireSignedCards(true);
        registerAgent(agent(Map.of("name", "Plain", "skills", List.of()), Instant.now(), null));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_SIGNATURE_INVALID"));
    }

    @Test
    void unsignedCard_failSoft_servedUnsigned() {
        properties.setCardTtlSeconds(3600);
        registerAgent(agent(Map.of("name", "Plain", "skills", List.of()), Instant.now(), null));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("x-dvara-signature-trust", "UNSIGNED"); // served, not blocked
    }

    // ---------------------------------------------------------------------------------------
    // Discovery on a pod whose agent registry is a read-only signed bundle.
    //
    // Two separate failures live here, and fixing only the first leaves the worse one. The save
    // throws (BundleA2aAgentRepository.save -> DataPlaneReadOnly), and the bundle deliberately
    // carries no agentCard/cardFetchedAt — so the row is decoded card-less on every read and
    // isStale() is true every single time.
    // ---------------------------------------------------------------------------------------

    /**
     * Simulates a bundle-backed registry: every read decodes a <b>fresh</b> card-less agent, and
     * writes are refused.
     *
     * <p>Returning a fresh instance per call is the whole point. Handing back one shared object
     * would let the service's own {@code setAgentCard} carry state between requests, and the cache
     * test below would pass with no cache at all.
     */
    private void registerReadOnlyBundleAgent() {
        when(agentRepository.findByAgentIdAndWorkspaceId("researcher", "t1"))
                .thenAnswer(invocation -> Optional.of(agent(null, null, null)));
        org.mockito.Mockito.doThrow(
                new UnsupportedOperationException("A2aAgentRepository.save is read-only on the data plane"))
                .when(agentRepository).updateCard(any(), any(), any(), any());
    }

    @Test
    void aReadOnlyAgentRegistryDoesNotBreakDiscovery() {
        properties.setCardTtlSeconds(3600);
        registerReadOnlyBundleAgent();
        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Researcher");
        server.verify();
    }

    /**
     * The card is remembered in-process, so a second request does not re-fetch the peer.
     *
     * <p>{@link MockRestServiceServer} expects exactly one call; a second fetch fails the test.
     * Without the cache this is not a slow path but a per-request outbound HTTP call to every peer
     * a workspace has registered — which is why tolerating the failed write alone was not enough.
     */
    @Test
    void theCardIsRememberedInProcessSoASecondRequestDoesNotRefetch() {
        properties.setCardTtlSeconds(3600);
        registerReadOnlyBundleAgent();
        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> first = service.discoverCard("researcher", "raw", false);
        Map<String, Object> second = service.discoverCard("researcher", "raw", false);

        assertThat(first).containsEntry("name", "Researcher");
        assertThat(second).containsEntry("name", "Researcher");
        server.verify();   // exactly one upstream fetch across both requests
    }

    /**
     * {@code ?refresh=true} must still reach the peer. The cache is a TTL cache, not a pin — an
     * operator forcing a refresh on a bundle-served pod is usually doing it because the peer's card
     * changed, and serving them ours would answer the wrong question.
     */
    @Test
    void aForcedRefreshStillReachesThePeerThroughTheCache() {
        properties.setCardTtlSeconds(3600);
        registerReadOnlyBundleAgent();
        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));
        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));

        service.discoverCard("researcher", "raw", false);
        service.discoverCard("researcher", "raw", true);

        server.verify();   // two fetches: the cold one, then the forced one
    }

    /**
     * The cache is keyed by workspace. Two workspaces may each register an agent called {@code
     * researcher} pointing at different peers, and one must never be served the other's card.
     */
    @Test
    void theInProcessCacheIsWorkspaceScoped() {
        properties.setCardTtlSeconds(3600);
        when(agentRepository.findByAgentIdAndWorkspaceId("researcher", "t1"))
                .thenAnswer(invocation -> Optional.of(agent(null, null, null)));
        when(agentRepository.findByAgentIdAndWorkspaceId("researcher", "t2"))
                .thenAnswer(invocation -> Optional.of(A2aAgent.builder()
                        .id(UUID.randomUUID().toString()).agentId("researcher").workspaceId("t2")
                        .endpointUrl("https://other.example.com/a2a")
                        .status(A2aAgentStatus.ACTIVE).build()));
        org.mockito.Mockito.doThrow(new UnsupportedOperationException("read-only"))
                .when(agentRepository).updateCard(any(), any(), any(), any());

        server.expect(requestTo(CARD_URL))
                .andRespond(withSuccess(PEER_CARD, org.springframework.http.MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://other.example.com/.well-known/agent-card.json"))
                .andRespond(withSuccess("{\"name\":\"Other\"}", org.springframework.http.MediaType.APPLICATION_JSON));

        Map<String, Object> forT1 = service.discoverCard("researcher", "raw", false);

        when(apiKeyRepository.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k2").workspaceId("t2").name("ci-key-2").status(ApiKeyStatus.ACTIVE).build()));
        Map<String, Object> forT2 = service.discoverCard("researcher", "raw", false);

        assertThat(forT1).containsEntry("name", "Researcher");
        assertThat(forT2).containsEntry("name", "Other");
        server.verify();
    }

    /** A suspended workspace cannot discover agent cards, as it cannot call them. */
    @Test
    void aSuspendedWorkspace_cannotDiscoverACard() {
        com.dvarahq.core.workspace.WorkspaceRepository workspaces = mock(com.dvarahq.core.workspace.WorkspaceRepository.class);
        when(workspaces.findById("t1")).thenReturn(Optional.of(com.dvarahq.core.workspace.Workspace.builder()
                .id("t1").status(com.dvarahq.core.workspace.WorkspaceStatus.SUSPENDED).build()));
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                new com.dvarahq.a2a.core.filter.A2aAuthFilter(apiKeyRepository, workspaces), null, null));
        registerAgent(agent(null, null, null));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw-key", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(((GatewayException) e).getCode())
                        .isEqualTo("A2A_WORKSPACE_SUSPENDED"));
        server.verify();   // no card was fetched
    }

    /** Discovery has no A2A operation, so a scoped key may still discover. */
    @Test
    void aScopedKey_canStillDiscover() {
        when(apiKeyRepository.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId("t1").name("ci-key").status(ApiKeyStatus.ACTIVE)
                .scopes(List.of("completions:write")).build()));
        service.setDoorwayControls(new com.dvarahq.a2a.core.A2aDoorwayControls(
                new com.dvarahq.a2a.core.filter.A2aAuthFilter(apiKeyRepository,
                        mock(com.dvarahq.core.workspace.WorkspaceRepository.class)), null, null));
        registerAgent(agent(Map.of("name", "Researcher"), Instant.now(), null));

        org.assertj.core.api.Assertions.assertThat(service.discoverCard("researcher", "raw-key", false))
                .containsEntry("name", "Researcher");
    }

    // ---- A2A v1.0 OAuth flows on the served card ----

    private static final Map<String, Object> IMPLICIT_CARD = Map.of("name", "Legacy", "skills", List.of(),
            "securitySchemes", Map.of("oauth", Map.of("type", "oauth2",
                    "flows", Map.of("implicit", Map.of("authorizationUrl", "https://idp/authorize")))));

    @Test
    void aDeprecatedFlowIsFlaggedOnTheServedCardAndAudited_byDefault() {
        registerAgent(agent(IMPLICIT_CARD, Instant.now(), null));

        Map<String, Object> card = service.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("name", "Legacy");
        assertThat((List<?>) card.get("x-dvara-security-warnings")).singleElement().asString().contains("Implicit");
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().payload()).containsKey("card_security_warnings");
    }

    @Test
    void aDeprecatedFlowIsRefused_whenConfigured() {
        properties.setRejectDeprecatedOauthFlows(true);
        registerAgent(agent(IMPLICIT_CARD, Instant.now(), null));

        assertThatThrownBy(() -> service.discoverCard("researcher", "raw", false))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("A2A_CARD_SECURITY_SCHEME_INVALID"));
    }

    @Test
    void aV1CleanCardCarriesNoWarnings() {
        registerAgent(agent(Map.of("name", "Clean", "securitySchemes", Map.of("oauth",
                Map.of("oauth2SecurityScheme", Map.of("flows", Map.of("deviceCode", Map.of()))))), Instant.now(), null));

        assertThat(service.discoverCard("researcher", "raw", false)).doesNotContainKey("x-dvara-security-warnings");
    }

    @Test
    void aPkceRequirementTheStoredCredentialCannotMeetIsFlagged() {
        A2aAgent a = agent(Map.of("name", "Strict", "securitySchemes", Map.of("oauth", Map.of("oauth2SecurityScheme",
                Map.of("flows", Map.of("authorizationCode", Map.of("pkceRequired", true)))))), Instant.now(), null);
        a.setAuthScheme(com.dvarahq.gateway.core.a2a.A2aAuthScheme.OAUTH2);
        a.setOauthFlow(com.dvarahq.gateway.core.a2a.A2aOAuthFlow.AUTHORIZATION_CODE);
        registerAgent(a);

        assertThat((List<?>) service.discoverCard("researcher", "raw", false).get("x-dvara-security-warnings"))
                .singleElement().asString().contains("requires PKCE");
    }

    /**
     * A card signed with a key named only by its jku: with the agent's key-set fetch allowed, the key set is
     * asked for and the card is SELF_SIGNED (never VERIFIED); without it nothing is asked and the card shows why.
     */
    @Test
    void aJkuSignedCard_isSelfSignedOnlyWhenTheAgentAllowsTheKeySetFetch() throws Exception {
        properties.setCardTtlSeconds(3600);
        var key = com.dvarahq.gateway.core.a2a.card.A2aCardSigner.generate("peer-password-for-this-test", "o",
                Instant.now());
        Map<String, Object> card = com.dvarahq.gateway.core.a2a.card.A2aCardSigner.sign(
                new java.util.LinkedHashMap<>(Map.of("name", "Researcher", "url", "https://researcher.example.com/a2a")),
                "0.3", com.dvarahq.gateway.core.a2a.card.A2aCardSigner.privateKey(key, "peer-password-for-this-test"),
                "https://researcher.example.com/.well-known/jwks.json");
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        service.setCardKeySets(new A2aCardKeySets(null, null, null) {
            @Override
            public com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier.KeySetSource sourceFor(A2aAgent agent) {
                if (!agent.isCardKeySetFetch()) {
                    return null;
                }
                return jku -> {
                    asked.incrementAndGet();
                    try {
                        return new com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier.KeySetAnswer(
                                new com.nimbusds.jose.jwk.JWKSet(com.nimbusds.jose.jwk.JWK.parse(key.publicJwk())), null);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                };
            }
        });

        A2aAgent notAllowed = agent(card, Instant.now(), null);
        registerAgent(notAllowed);
        assertThat(service.discoverCard("researcher", "raw", false))
                .containsEntry("x-dvara-signature-trust", "INVALID");
        assertThat(asked).hasValue(0);

        A2aAgent allowed = agent(card, Instant.now(), null);
        allowed.setCardKeySetFetch(true);
        registerAgent(allowed);
        assertThat(service.discoverCard("researcher", "raw", false))
                .containsEntry("x-dvara-signature-trust", "SELF_SIGNED");
        assertThat(asked).hasValue(1);
    }
}
