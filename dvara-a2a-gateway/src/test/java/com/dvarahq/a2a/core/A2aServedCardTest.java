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

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Agent Card the gateway serves advertises the gateway: its URL for the agent, JSON-RPC, and only the
 * versions it serves, in the v1.0 shape ({@code supportedInterfaces}) and the v0.3 shape ({@code url},
 * {@code preferredTransport}, {@code additionalInterfaces}, {@code protocolVersion}).
 */
@SuppressWarnings("unchecked")
class A2aServedCardTest {

    private static final String GATEWAY = "https://gw.example.com/a2a/researcher";

    /** A v1.0 peer that offers 1.0 only, over two bindings, with a tenant, and the v0.3 fields pointing at itself. */
    private static final Map<String, Object> PEER = Map.of(
            "name", "Researcher",
            "skills", List.of(Map.of("id", "summarize")),
            "url", "https://peer.internal/a2a",
            "preferredTransport", "GRPC",
            "protocolVersion", "1.0",
            "additionalInterfaces", List.of(Map.of("url", "https://peer.internal/grpc", "transport", "GRPC")),
            "supportedInterfaces", List.of(
                    Map.of("url", "https://peer.internal/a2a", "protocolBinding", "JSONRPC", "protocolVersion", "1.0",
                            "tenant", "acme"),
                    Map.of("url", "https://peer.internal/rest", "protocolBinding", "HTTP+JSON", "protocolVersion", "1.0")));

    @Test
    void theServedCardNamesOnlyWhatTheGatewayServes() {
        Map<String, Object> served = A2aServedCard.rewrite(PEER, GATEWAY, new A2aProtocolVersions(false).served());

        // With 0.3 the only version served, the card is a 0.3 card: no supportedInterfaces.
        assertThat(served).doesNotContainKey("supportedInterfaces");
        assertThat(served).containsEntry("url", GATEWAY)
                .containsEntry("preferredTransport", "JSONRPC")
                .containsEntry("protocolVersion", "0.3")
                .containsEntry("additionalInterfaces", List.of(Map.of("url", GATEWAY, "transport", "JSONRPC")))
                .containsEntry("name", "Researcher")
                .containsEntry("skills", PEER.get("skills"));
        assertThat(served.toString()).doesNotContain("peer.internal").doesNotContain("acme");
    }

    @Test
    void with10ServedBothVersionsAreListed_newestFirst() {
        // The default since 1.0 is served.
        Map<String, Object> served = A2aServedCard.rewrite(PEER, GATEWAY, A2aProtocolVersions.defaults().served());

        assertThat(served.get("supportedInterfaces")).isEqualTo(List.of(
                Map.of("url", GATEWAY, "protocolBinding", "JSONRPC", "protocolVersion", "1.0"),
                Map.of("url", GATEWAY, "protocolBinding", "JSONRPC", "protocolVersion", "0.3")));
        assertThat(served).containsEntry("protocolVersion", "0.3");
    }

    /** The peer's signatures signed the peer's card; the card served is another one, so they are not served. */
    @Test
    void thePeersSignaturesAreNotServed() {
        Map<String, Object> signed = new java.util.LinkedHashMap<>(PEER);
        signed.put("signatures", List.of(Map.of("protected", "p", "signature", "s")));

        Map<String, Object> served = A2aServedCard.rewrite(signed, GATEWAY, A2aProtocolVersions.defaults().served());

        assertThat(served).doesNotContainKey("signatures").containsEntry("name", "Researcher");
    }

    /** The card is written in the version asked for: at 0.3 it has no supportedInterfaces, so it reads as 0.3. */
    @Test
    void theCardIsWrittenInTheVersionAskedFor() {
        Map<String, Object> v1 = A2aServedCard.rewrite(PEER, GATEWAY, A2aProtocolVersions.defaults().served(), "1.0");
        Map<String, Object> v03 = A2aServedCard.rewrite(PEER, GATEWAY, A2aProtocolVersions.defaults().served(), "0.3");

        assertThat(com.dvarahq.gateway.core.a2a.card.A2aAgentCard.versionOf(v1)).isEqualTo("1.0");
        assertThat(com.dvarahq.gateway.core.a2a.card.A2aAgentCard.versionOf(v03)).isEqualTo("0.3");
        assertThat(v03).doesNotContainKey("supportedInterfaces").containsEntry("url", GATEWAY)
                .containsEntry("protocolVersion", "0.3");
        // the 1.0 card keeps the 0.3 interface fields beside its own, for a 0.3 client that names no version
        assertThat(v1).containsKey("supportedInterfaces").containsEntry("url", GATEWAY);
        // the no-version overload is the newest served
        assertThat(A2aServedCard.rewrite(PEER, GATEWAY, A2aProtocolVersions.defaults().served())).isEqualTo(v1);
    }

    /** Each scheme and requirement is written in the card's version, whichever version the peer wrote. */
    @Test
    void schemesAndRequirementsAreWrittenInTheCardsVersion() {
        Map<String, Object> peer03 = Map.of("name", "P",
                "securitySchemes", Map.of("key", Map.of("type", "apiKey", "in", "header", "name", "X-Key")),
                "security", List.of(Map.of("key", List.of("s1"))),
                "skills", List.of(Map.of("id", "a", "security", List.of(Map.of("key", List.of())))));

        Map<String, Object> v1 = A2aServedCard.rewrite(peer03, GATEWAY, A2aProtocolVersions.defaults().served(), "1.0");
        assertThat(v1.get("securitySchemes")).isEqualTo(Map.of("key",
                Map.of("apiKeySecurityScheme", Map.of("location", "header", "name", "X-Key"))));
        assertThat(v1).doesNotContainKey("security").containsEntry("securityRequirements",
                List.of(Map.of("schemes", Map.of("key", Map.of("list", List.of("s1"))))));
        assertThat(((List<Map<String, Object>>) v1.get("skills")).getFirst())
                .doesNotContainKey("security").containsKey("securityRequirements");

        Map<String, Object> back = A2aServedCard.rewrite(v1, GATEWAY, A2aProtocolVersions.defaults().served(), "0.3");
        assertThat(back.get("securitySchemes")).isEqualTo(peer03.get("securitySchemes"));
        assertThat(back.get("security")).isEqualTo(peer03.get("security"));
        assertThat(back).doesNotContainKeys("securityRequirements", A2aCardSecurity.OMITTED_KEY);
    }

    /**
     * A requirement that names a scheme left out is left out; when every requirement named one, the card
     * says nothing rather than a requirement the caller cannot meet. pkceRequired, which 0.3 cannot say, is named.
     */
    @Test
    void whatCannotBeWrittenAt03IsLeftOutAndNamed() {
        Map<String, Object> peer1 = Map.of("name", "P", "supportedInterfaces", List.of(),
                "securitySchemes", Map.of(
                        "device", Map.of("oauth2SecurityScheme", Map.of("flows", Map.of("deviceCode",
                                Map.of("deviceAuthorizationUrl", "https://i/d", "tokenUrl", "https://i/t")))),
                        "code", Map.of("oauth2_security_scheme", Map.of("flows", Map.of("authorization_code",
                                Map.of("authorizationUrl", "https://i/a", "tokenUrl", "https://i/t",
                                        "pkceRequired", true, "scopes", Map.of("read_all", "r")))))),
                "securityRequirements", List.of(Map.of("schemes", Map.of("device", Map.of("list", List.of())))));

        Map<String, Object> v03 = A2aServedCard.rewrite(peer1, GATEWAY, A2aProtocolVersions.defaults().served(), "0.3");

        assertThat(v03.get("securitySchemes")).isEqualTo(Map.of("code", Map.of("type", "oauth2",
                "flows", Map.of("authorizationCode", Map.of("authorizationUrl", "https://i/a", "tokenUrl", "https://i/t",
                        "scopes", Map.of("read_all", "r"))))));
        assertThat(v03).doesNotContainKeys("security", "securityRequirements");
        assertThat((List<Map<String, Object>>) v03.get(A2aCardSecurity.OMITTED_KEY))
                .extracting(m -> m.get("scheme") + "|" + m.get("requirement"))
                .containsExactlyInAnyOrder("device|null", "code|null", "null|the card");
    }

    /**
     * The extended-card flag describes the gateway, which does not serve the extended-card method: every flag
     * the peer wrote is false on the card served, in both versions, and the rest of {@code capabilities} is kept.
     */
    @Test
    void thePeersExtendedCardFlagIsNotServed() {
        Map<String, Object> peer1 = Map.of("name", "P", "supportedInterfaces", List.of(),
                "capabilities", Map.of("streaming", true, "extendedAgentCard", true));
        Map<String, Object> peer03 = Map.of("name", "P", "supportsAuthenticatedExtendedCard", true,
                "capabilities", Map.of("pushNotifications", true));
        List<String> served = A2aProtocolVersions.defaults().served();

        for (String version : List.of("1.0", "0.3")) {
            Map<String, Object> from1 = A2aServedCard.rewrite(peer1, GATEWAY, served, version);
            assertThat((Map<String, Object>) from1.get("capabilities")).as("a 1.0 peer, served at " + version)
                    .containsEntry("extendedAgentCard", false).containsEntry("streaming", true);
            assertThat(com.dvarahq.gateway.core.a2a.card.A2aAgentCard.parse(from1).extendedCard()).isFalse();

            Map<String, Object> from03 = A2aServedCard.rewrite(peer03, GATEWAY, served, version);
            assertThat(from03).as("a 0.3 peer, served at " + version)
                    .containsEntry("supportsAuthenticatedExtendedCard", false);
            assertThat((Map<String, Object>) from03.get("capabilities")).doesNotContainKey("extendedAgentCard")
                    .containsEntry("pushNotifications", true);
            assertThat(com.dvarahq.gateway.core.a2a.card.A2aAgentCard.parse(from03).extendedCard()).isFalse();
        }
        // a card that says nothing gets no flag added
        assertThat(A2aServedCard.rewrite(PEER, GATEWAY, served, "1.0"))
                .doesNotContainKeys("capabilities", "supportsAuthenticatedExtendedCard");
    }
}
