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

import com.dvarahq.gateway.core.a2a.A2aPeerProtocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The interfaces of the Agent Card the gateway serves at {@code /a2a/{agentId}/.well-known/agent-card.json}.
 * See {@code docs/adr/A2A-VERSION-POLICY.md} § 8 and § 13.
 *
 * <p>The card served is the peer's, governed: skills filtered, trust stamped. Its interfaces described the peer, so a
 * caller could read {@code 1.0} or the peer's own URL there, and then be refused by the gateway, or go round it. A
 * caller talks to the gateway, so the interfaces must describe the gateway: the agent's URL on the gateway, the
 * JSON-RPC binding, and only the versions the gateway serves.
 *
 * <p>The card is served in one version, the one the caller names in {@code A2A-Version} (1.0 when it names
 * none). The two versions write {@code securitySchemes} under the same key in different shapes, so one card cannot be
 * read by both versions' SDKs once a scheme is declared:
 * <ul>
 *   <li>v1.0: {@code supportedInterfaces}, one JSON-RPC entry per served version, newest first. No {@code tenant}: the
 *       gateway decides the tenant it sends the peer, so a caller has none to send. The v0.3 interface fields
 *       ({@code url}, {@code preferredTransport}, {@code additionalInterfaces}, {@code protocolVersion}) are written
 *       beside them, as a v1.0 server that also serves v0.3 may (the a2a-python SDK does), so a v0.3 client that names
 *       no version still finds the gateway's URL. Schemes and requirements are in the v1.0 shape.</li>
 *   <li>v0.3: {@code url}, {@code preferredTransport} ({@code JSONRPC}), {@code additionalInterfaces} (the same
 *       entry, as v0.3 §5.6 asks) and {@code protocolVersion} ({@code 0.3}). No {@code supportedInterfaces}, which
 *       would make the card a v1.0 card. Schemes and requirements are in the v0.3 shape.</li>
 * </ul>
 * The schemes are rewritten by {@link A2aCardSecurity}. Everything else on the card is the peer's, as before, except
 * the peer's {@code signatures}: they signed the peer's card, not this one, so a caller that checked them would
 * see a mismatch. {@code x-dvara-signature-trust} says what the gateway found when it checked the peer's.
 *
 * <p>The card's extended-card flag ({@code capabilities.extendedAgentCard} in 1.0,
 * {@code supportsAuthenticatedExtendedCard} in 0.3) describes the gateway, so it is false. The flag tells a client to
 * call {@code GetExtendedAgentCard} (or {@code agent/getAuthenticatedExtendedCard}) on the card's interface, and the
 * gateway does not serve that method: it answers {@code UnsupportedOperationError}. A peer's extended card reaches the
 * caller another way: when the caller's credential lets the gateway fetch it, the card served at this URL is the
 * extended card ({@code x-dvara-card-kind: EXTENDED}). Only a flag the peer wrote is changed; none is added.
 */
public final class A2aServedCard {

    private A2aServedCard() {
    }

    /**
     * A copy of the card whose interfaces are the gateway's, in the newest version served. For tests and callers that
     * name no version.
     */
    public static Map<String, Object> rewrite(Map<String, Object> card, String agentUrl, List<String> served) {
        return rewrite(card, agentUrl, served, served.getLast());
    }

    /**
     * A copy of the card whose interfaces are the gateway's, written in {@code version}.
     *
     * @param card     the governed peer card
     * @param agentUrl the agent's base URL on the gateway, {@code <origin>/a2a/{agentId}}
     * @param served   the versions the gateway serves, oldest first ({@link A2aProtocolVersions#served()})
     * @param version  the version the card is served in: one of {@code served}
     */
    public static Map<String, Object> rewrite(Map<String, Object> card, String agentUrl, List<String> served,
                                              String version) {
        Map<String, Object> out = new LinkedHashMap<>(card);
        out.remove("signatures");
        if (A2aProtocolVersions.V1_0.equals(version)) {
            List<Map<String, Object>> interfaces = new ArrayList<>();
            for (int i = served.size() - 1; i >= 0; i--) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("url", agentUrl);
                entry.put("protocolBinding", A2aPeerProtocol.JSONRPC);
                entry.put("protocolVersion", served.get(i));
                interfaces.add(entry);
            }
            out.put("supportedInterfaces", interfaces);
        } else {
            out.remove("supportedInterfaces");
            out.remove("supported_interfaces");
        }
        out.put("url", agentUrl);
        out.put("preferredTransport", A2aPeerProtocol.JSONRPC);
        out.put("additionalInterfaces", List.of(Map.of("url", agentUrl, "transport", A2aPeerProtocol.JSONRPC)));
        out.put("protocolVersion", A2aProtocolVersions.V0_3);
        A2aCardSecurity.write(out, version);
        withdrawExtendedCardFlag(out);
        return out;
    }

    /** The v0.3 flag, at the card's top level, in either JSON spelling. */
    private static final List<String> V03_FLAG = List.of("supportsAuthenticatedExtendedCard",
            "supports_authenticated_extended_card");

    /** The v1.0 flag, in {@code capabilities}, in either JSON spelling. */
    private static final List<String> V1_FLAG = List.of("extendedAgentCard", "extended_agent_card");

    /**
     * Sets every extended-card flag the peer wrote to false, in both versions' places: the 1.0 card keeps the
     * v0.3 fields beside its own for a 0.3 client that names no version, and a peer's card may be served in the other
     * version.
     */
    private static void withdrawExtendedCardFlag(Map<String, Object> card) {
        for (String key : V03_FLAG) {
            if (card.containsKey(key)) {
                card.put(key, false);
            }
        }
        if (card.get("capabilities") instanceof Map<?, ?> caps && V1_FLAG.stream().anyMatch(caps::containsKey)) {
            Map<String, Object> copy = new LinkedHashMap<>();
            caps.forEach((k, v) -> copy.put(String.valueOf(k), V1_FLAG.contains(String.valueOf(k)) ? false : v));
            card.put("capabilities", copy);
        }
    }
}
