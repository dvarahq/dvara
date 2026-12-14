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
import com.dvarahq.gateway.core.a2a.A2aPeerProtocol;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The version and binding for a peer, from its Agent Card (A2A v1.0.1 §8.3.2: the first supported entry, in
 * the card's order, and that entry's tenant).
 */
class A2aPeerProtocolsTest {

    private static final String ENDPOINT = "https://peer.example.com/a2a";
    private static final A2aProtocolVersions V03_ONLY = new A2aProtocolVersions(false);
    private static final A2aProtocolVersions WITH_V1 = new A2aProtocolVersions(true);

    private static Map<String, Object> entry(String binding, String version) {
        return Map.of("url", ENDPOINT, "protocolBinding", binding, "protocolVersion", version);
    }

    private static Map<String, Object> card(Object... entries) {
        return Map.of("name", "peer", "supportedInterfaces", List.of(entries));
    }

    @Test
    void aPeerOffering03OnlyIsReachedIn03() {
        A2aPeerProtocol chosen = A2aPeerProtocols.select(card(entry("JSONRPC", "0.3")), ENDPOINT, V03_ONLY);
        assertThat(chosen.version()).isEqualTo("0.3");
        assertThat(chosen.binding()).isEqualTo("JSONRPC");
        assertThat(chosen.source()).isEqualTo(A2aPeerProtocol.Source.INTERFACES);
        assertThat(chosen.isRefused()).isFalse();
    }

    @Test
    void aPeerOffering10OnlyIsRefusedWhile10IsNotServed_andReachedIn10WhenItIs() {
        A2aPeerProtocol refused = A2aPeerProtocols.select(card(entry("JSONRPC", "1.0")), ENDPOINT, V03_ONLY);
        assertThat(refused.isRefused()).isTrue();
        assertThat(refused.version()).isNull();
        assertThat(refused.refusal()).isEqualTo("JSONRPC 1.0 (A2A 1.0 is not served; a2a.protocol.serve-v1 is off)");

        A2aPeerProtocol served = A2aPeerProtocols.select(card(entry("JSONRPC", "1.0")), ENDPOINT, WITH_V1);
        assertThat(served.version()).isEqualTo("1.0");
        assertThat(served.binding()).isEqualTo("JSONRPC");
    }

    /** §8.3.2: the card's order decides. 1.0 first wins when served; otherwise the later 0.3 entry is used. */
    @Test
    void aPeerOfferingBothIsReachedInTheFirstServedEntry() {
        Map<String, Object> both = card(entry("JSONRPC", "1.0"), entry("JSONRPC", "0.3"));
        assertThat(A2aPeerProtocols.select(both, ENDPOINT, V03_ONLY).version()).isEqualTo("0.3");
        assertThat(A2aPeerProtocols.select(both, ENDPOINT, WITH_V1).version()).isEqualTo("1.0");

        Map<String, Object> oldFirst = card(entry("JSONRPC", "0.3"), entry("JSONRPC", "1.0"));
        assertThat(A2aPeerProtocols.select(oldFirst, ENDPOINT, WITH_V1).version())
                .as("the peer prefers 0.3, so 0.3 it is, even with 1.0 served")
                .isEqualTo("0.3");
    }

    @Test
    void aBindingTheGatewayDoesNotImplementIsSkipped_andAloneIsRefusedNamingIt() {
        A2aPeerProtocol chosen = A2aPeerProtocols.select(
                card(entry("HTTP+JSON", "0.3"), entry("GRPC", "0.3"), entry("jsonrpc", "0.3.1")), ENDPOINT, V03_ONLY);
        assertThat(chosen.binding()).isEqualTo("JSONRPC");
        assertThat(chosen.version()).isEqualTo("0.3");

        A2aPeerProtocol refused = A2aPeerProtocols.select(
                card(entry("GRPC", "1.0"), entry("https://example.com/bindings/websocket/v1", "0.3")),
                ENDPOINT, WITH_V1);
        assertThat(refused.isRefused()).isTrue();
        assertThat(refused.refusal()).isEqualTo("GRPC 1.0 (gRPC is not supported), "
                + "https://example.com/bindings/web 0.3 (binding not implemented)");
    }

    /** HTTP+JSON is a binding the gateway speaks to a 1.0 peer; the card's order picks it or JSON-RPC. */
    @Test
    void http_json_at10IsChosenWhenTheCardListsItFirst_andJsonRpcWhenThatComesFirst() {
        A2aPeerProtocol rest = A2aPeerProtocols.select(card(entry("HTTP+JSON", "1.0"), entry("JSONRPC", "1.0")),
                ENDPOINT, WITH_V1);
        assertThat(rest.isRefused()).isFalse();
        assertThat(rest.binding()).isEqualTo("HTTP+JSON");
        assertThat(rest.version()).isEqualTo("1.0");

        A2aPeerProtocol rpc = A2aPeerProtocols.select(card(entry("JSONRPC", "1.0"), entry("HTTP+JSON", "1.0")),
                ENDPOINT, WITH_V1);
        assertThat(rpc.binding()).isEqualTo("JSONRPC");

        assertThat(A2aPeerProtocols.select(card(entry("http+json", "1.0.2")), ENDPOINT, WITH_V1).binding())
                .as("the binding name is read in any case, the version as Major.Minor").isEqualTo("HTTP+JSON");
    }

    /** The 0.3 REST transport had other paths and shapes; it is skipped, and 1.0 REST needs 1.0 served. */
    @Test
    void http_json_at03IsSkipped_and_http_json_at10IsRefusedWhile10IsNotServed() {
        A2aPeerProtocol chosen = A2aPeerProtocols.select(card(entry("HTTP+JSON", "0.3"), entry("JSONRPC", "0.3")),
                ENDPOINT, WITH_V1);
        assertThat(chosen.binding()).isEqualTo("JSONRPC");

        A2aPeerProtocol refused = A2aPeerProtocols.select(card(entry("HTTP+JSON", "0.3"), entry("HTTP+JSON", "1.0")),
                ENDPOINT, V03_ONLY);
        assertThat(refused.refusal()).isEqualTo("HTTP+JSON 0.3 (HTTP+JSON is implemented at A2A 1.0 only), "
                + "HTTP+JSON 1.0 (A2A 1.0 is not served; a2a.protocol.serve-v1 is off)");
    }

    @Test
    void anUnknownVersionIsSkipped() {
        A2aPeerProtocol refused = A2aPeerProtocols.select(card(entry("JSONRPC", "2.0")), ENDPOINT, WITH_V1);
        assertThat(refused.refusal()).isEqualTo("JSONRPC 2.0 (version not supported)");
    }

    /** §8.3.2 rule 4: the tenant is exactly the chosen entry's, or none. */
    @Test
    void theTenantIsTheChosenEntrys() {
        Map<String, Object> withTenant = Map.of("url", ENDPOINT, "protocolBinding", "JSONRPC",
                "protocolVersion", "0.3", "tenant", "researcher");
        Map<String, Object> skipped = Map.of("url", ENDPOINT, "protocolBinding", "JSONRPC",
                "protocolVersion", "1.0", "tenant", "other");
        assertThat(A2aPeerProtocols.select(card(skipped, withTenant), ENDPOINT, V03_ONLY).tenant()).isEqualTo("researcher");
        assertThat(A2aPeerProtocols.select(card(entry("JSONRPC", "0.3")), ENDPOINT, V03_ONLY).tenant()).isNull();
    }

    /** The hop goes to the registered endpoint, so an entry at another URL does not decide while one names it. */
    @Test
    void entriesForTheRegisteredEndpointComeFirst_andAllCountWhenNoneNamesIt() {
        Map<String, Object> elsewhere = Map.of("url", "https://other.example.com/rpc", "protocolBinding", "JSONRPC",
                "protocolVersion", "1.0");
        Map<String, Object> here = Map.of("url", ENDPOINT + "/", "protocolBinding", "JSONRPC", "protocolVersion", "0.3");
        assertThat(A2aPeerProtocols.select(card(elsewhere, here), ENDPOINT, WITH_V1).version()).isEqualTo("0.3");
        assertThat(A2aPeerProtocols.select(card(elsewhere), ENDPOINT, WITH_V1).version()).isEqualTo("1.0");
    }

    @Test
    void aV03CardOrNoCardIs03OverJsonRpc() {
        A2aPeerProtocol v03 = A2aPeerProtocols.select(
                Map.of("name", "old", "url", ENDPOINT, "preferredTransport", "JSONRPC", "protocolVersion", "0.3.0"),
                ENDPOINT, V03_ONLY);
        assertThat(v03).isEqualTo(A2aPeerProtocol.v03(A2aPeerProtocol.Source.V03_CARD));
        assertThat(A2aPeerProtocols.select(null, ENDPOINT, V03_ONLY))
                .isEqualTo(A2aPeerProtocol.v03(A2aPeerProtocol.Source.NO_CARD));
        assertThat(A2aPeerProtocols.select(Map.of("supportedInterfaces", List.of()), ENDPOINT, V03_ONLY).version())
                .isEqualTo("0.3");
    }

    /** A card whose interfaces are not an array is malformed. It is refused, not read as a v0.3 card. */
    @Test
    void interfacesThatAreNotAnArray_areRefused_notReadAsV03() {
        A2aPeerProtocol refused = A2aPeerProtocols.select(
                Map.of("name", "peer", "supportedInterfaces", Map.of("url", ENDPOINT)), ENDPOINT, V03_ONLY);

        assertThat(refused.isRefused()).isTrue();
        assertThat(refused.refusal()).isEqualTo("the card's supportedInterfaces is not an array");
    }

    /** The choice is kept while the card is the same, made again when it is fetched again, and never fails a hop. */
    @Test
    void theChoiceIsCachedPerCard_andMadeAgainWhenTheCardChanges() {
        AtomicReference<A2aPeerProtocols.PeerCard> held = new AtomicReference<>(
                new A2aPeerProtocols.PeerCard(card(entry("JSONRPC", "1.0"), entry("JSONRPC", "0.3")), Instant.EPOCH));
        AtomicInteger loads = new AtomicInteger();
        A2aPeerProtocols protocols = new A2aPeerProtocols(WITH_V1, new A2aPeerProtocols.CardSource(
                a -> held.get(), a -> { loads.incrementAndGet(); return held.get(); }), 300);
        A2aAgent agent = A2aAgent.builder().agentId("peer").workspaceId("ws").endpointUrl(ENDPOINT).build();

        assertThat(protocols.choose(agent).version()).isEqualTo("1.0");
        assertThat(protocols.choose(agent).version()).isEqualTo("1.0");
        assertThat(loads).hasValue(1);

        held.set(new A2aPeerProtocols.PeerCard(card(entry("JSONRPC", "0.3")), Instant.EPOCH.plusSeconds(1)));
        assertThat(protocols.choose(agent).version()).isEqualTo("0.3");
        assertThat(loads).hasValue(2);

        A2aPeerProtocols failing = new A2aPeerProtocols(WITH_V1, new A2aPeerProtocols.CardSource(
                a -> null, a -> { throw new IllegalStateException("peer down"); }), 300);
        assertThat(failing.choose(agent)).isEqualTo(A2aPeerProtocol.v03(A2aPeerProtocol.Source.NO_CARD));
    }

    /** What the connectors send: the chosen version, its media type, and 0.3 / JSON-RPC when nothing was chosen. */
    @Test
    void theConnectorsReadTheChoice() {
        A2aAgent agent = A2aAgent.builder().agentId("peer").build();
        assertThat(A2aProtocolVersions.peerVersion(agent)).isEqualTo("0.3");
        assertThat(A2aMediaTypes.peerContentType(agent).toString()).isEqualTo("application/json");

        agent.setPeerProtocol(new A2aPeerProtocol("1.0", "JSONRPC", null, A2aPeerProtocol.Source.INTERFACES, null));
        assertThat(A2aProtocolVersions.peerVersion(agent)).isEqualTo("1.0");
        assertThat(A2aProtocolVersions.recordedPeerBinding(agent)).isEqualTo("JSONRPC");
        assertThat(A2aMediaTypes.peerContentType(agent).toString()).isEqualTo("application/json");

        agent.setPeerProtocol(new A2aPeerProtocol("1.0", "HTTP+JSON", null, A2aPeerProtocol.Source.INTERFACES, null));
        assertThat(A2aMediaTypes.peerContentType(agent).toString()).isEqualTo("application/a2a+json");

        agent.setPeerProtocol(A2aPeerProtocol.refused("JSONRPC 1.0 (A2A 1.0 is not served)"));
        assertThat(A2aProtocolVersions.recordedPeerVersion(agent)).isNull();
        assertThat(A2aProtocolVersions.recordedPeerBinding(agent)).isNull();
    }

    // A hop follows the URL of the chosen card interface only once that URL passed the endpoint's checks and
    // the card's signature allows it; otherwise the hop is refused, never quietly sent to the registered endpoint.

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private static Map<String, Object> fixture(String name) throws Exception {
        try (var in = A2aPeerProtocolsTest.class.getResourceAsStream("/a2a/cards/" + name)) {
            return JSON.readValue(in, new com.fasterxml.jackson.core.type.TypeReference<
                    java.util.LinkedHashMap<String, Object>>() { });
        }
    }

    private static A2aPeerProtocol chooseFor(Map<String, Object> card, A2aAgent agent, boolean requireSigned) {
        A2aPeerProtocols protocols = new A2aPeerProtocols(WITH_V1, new A2aPeerProtocols.CardSource(
                a -> null, a -> new A2aPeerProtocols.PeerCard(card, Instant.EPOCH)), 300);
        protocols.setRequireSignedCards(requireSigned);
        return protocols.choose(agent);
    }

    private static A2aAgent agentAt(String endpoint, String pinnedKey) {
        return A2aAgent.builder().agentId("researcher").workspaceId("ws").endpointUrl(endpoint)
                .agentPublicKey(pinnedKey).build();
    }

    private static Map<String, Object> cardAt(String url) {
        return card(Map.of("url", url, "protocolBinding", "JSONRPC", "protocolVersion", "1.0"));
    }

    @Test
    void aCardUrlOnTheEndpointsHostIsFollowed() {
        A2aPeerProtocol chosen = chooseFor(cardAt("https://peer.example.com/a2a/v1"), agentAt(ENDPOINT, null), false);

        assertThat(chosen.isRefused()).isFalse();
        assertThat(chosen.url()).isEqualTo("https://peer.example.com/a2a/v1");
        A2aAgent agent = agentAt(ENDPOINT, null);
        agent.setPeerProtocol(chosen);
        assertThat(A2aPeerProtocol.hopUrl(agent)).isEqualTo("https://peer.example.com/a2a/v1");
    }

    @Test
    void aCardUrlOnAnotherHostIsRefused_notReplacedByTheEndpoint() {
        A2aPeerProtocol chosen = chooseFor(cardAt("https://evil.example.net/a2a"), agentAt(ENDPOINT, null), false);

        assertThat(chosen.isRefused()).isTrue();
        assertThat(chosen.refusalCode()).isEqualTo(A2aPeerProtocol.URL_REFUSED_CODE);
        assertThat(chosen.refusal()).contains("is not on the registered endpoint's scheme, host and port");
        assertThat(chosen.url()).isNull();
    }

    @Test
    void aCardUrlAtTheMetadataAddressIsRefused() {
        A2aPeerProtocol chosen = chooseFor(cardAt("http://169.254.169.254/latest/meta-data"),
                agentAt(ENDPOINT, null), false);

        assertThat(chosen.refusalCode()).isEqualTo(A2aPeerProtocol.URL_REFUSED_CODE);
    }

    /** The URL is checked against the endpoint as it is on this hop, not as it was when the choice was cached. */
    @Test
    void theUrlIsCheckedOnEveryHop_againstTheEndpointAsItIsNow() {
        A2aPeerProtocols protocols = new A2aPeerProtocols(WITH_V1, new A2aPeerProtocols.CardSource(
                a -> new A2aPeerProtocols.PeerCard(cardAt("https://peer.example.com/a2a/v1"), Instant.EPOCH),
                a -> new A2aPeerProtocols.PeerCard(cardAt("https://peer.example.com/a2a/v1"), Instant.EPOCH)), 300);

        assertThat(protocols.choose(agentAt(ENDPOINT, null)).isRefused()).isFalse();
        assertThat(protocols.choose(agentAt("https://moved.example.com/a2a", null)).refusalCode())
                .isEqualTo(A2aPeerProtocol.URL_REFUSED_CODE);
    }

    @Test
    void aVerifiedCardWithAPinnedKey_givesTheUrlItsSignatureCovers() throws Exception {
        String key = JSON.writeValueAsString(fixture("v10-sdk-signed.key.json"));
        A2aPeerProtocol chosen = chooseFor(fixture("v10-sdk-signed.json"),
                agentAt("https://researcher.example.com/", key), false);

        assertThat(chosen.isRefused()).as(String.valueOf(chosen.refusal())).isFalse();
        assertThat(chosen.url()).isEqualTo("https://researcher.example.com/a2a");
    }

    @Test
    void anUnsignedCardWithAPinnedKey_givesNoUrl() throws Exception {
        String key = JSON.writeValueAsString(fixture("v10-sdk-signed.key.json"));
        Map<String, Object> unsigned = fixture("v10-sdk-signed.json");
        unsigned.remove("signatures");

        A2aPeerProtocol chosen = chooseFor(unsigned, agentAt("https://researcher.example.com/", key), false);

        assertThat(chosen.refusalCode()).isEqualTo(A2aPeerProtocol.URL_REFUSED_CODE);
        assertThat(chosen.refusal()).isEqualTo("the card is UNSIGNED, and a key is pinned for the agent, so only a "
                + "URL its verified signature covers is followed");
    }

    @Test
    void aCardWhoseSignatureIsInvalid_givesNoUrl_evenWithNoPinnedKey() throws Exception {
        String key = JSON.writeValueAsString(fixture("v10-sdk-signed.key.json"));
        Map<String, Object> tampered = fixture("v10-sdk-signed.json");
        tampered.put("description", "changed after signing");

        assertThat(chooseFor(tampered, agentAt("https://researcher.example.com/", key), false).refusal())
                .startsWith("the card's signature is invalid");
    }

    @Test
    void anUnsignedCardWhileSignedCardsAreRequired_givesNoUrl() throws Exception {
        Map<String, Object> unsigned = fixture("v10-sdk-signed.json");
        unsigned.remove("signatures");

        assertThat(chooseFor(unsigned, agentAt("https://researcher.example.com/", null), false).url())
                .as("no pinned key and not required: followed").isEqualTo("https://researcher.example.com/a2a");
        assertThat(chooseFor(unsigned, agentAt("https://researcher.example.com/", null), true).refusal())
                .contains("signed cards are required");
    }
}
