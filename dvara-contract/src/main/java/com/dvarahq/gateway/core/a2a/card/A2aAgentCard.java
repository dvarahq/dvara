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
package com.dvarahq.gateway.core.a2a.card;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A peer's Agent Card read into one model, whichever version wrote it. See
 * {@code docs/adr/A2A-AGENT-CARD-SIGNATURES.md}.
 *
 * <p>The two shapes:
 * <ul>
 *   <li><b>v1.0</b>: {@code supportedInterfaces[]}, each entry with its own {@code url}, {@code protocolBinding},
 *       {@code protocolVersion} and {@code tenant}; the extended card is declared by
 *       {@code capabilities.extendedAgentCard}.</li>
 *   <li><b>v0.3</b>: top-level {@code url}, {@code preferredTransport} (default {@code JSONRPC}),
 *       {@code additionalInterfaces[]} and {@code protocolVersion} (default {@code 0.3.0}); the extended card is
 *       declared by {@code supportsAuthenticatedExtendedCard}.</li>
 * </ul>
 * A card is v1.0 when it has a {@code supportedInterfaces} key, and v0.3 otherwise. A v1.0 server that also serves
 * v0.3 callers may write the v0.3 fields beside the v1.0 ones; the card is still v1.0, and those fields are not part
 * of it (they are not covered by its signature either: see {@link A2aCardCanonicalForms}).
 *
 * <p><b>Fails closed.</b> A structure the card's version defines, but with the wrong JSON type, is refused with
 * {@link Malformed}: {@code supportedInterfaces}, {@code additionalInterfaces}, {@code skills} or
 * {@code signatures} that is not an array, an entry that is not an object, {@code capabilities} or
 * {@code securitySchemes} that is not an object, or a signature without a string {@code protected} and
 * {@code signature}. Before, a card whose {@code signatures} could not be read was treated as unsigned, and a
 * {@code supportedInterfaces} that was not an array made the card read as v0.3. Fields this model does not know are
 * left alone, as A2A §5.7 asks.
 *
 * <p>Moved from a2a-gateway-core with the canonical forms and the signature verifier, unchanged, so the control plane
 * can check a catalog card the way the gateway checks a discovered one without starting the A2A plane.
 */
public record A2aAgentCard(String version, String name, List<Interface> interfaces, boolean extendedCard,
                           List<Signature> signatures) {

    /** The A2A protocol version a v1.0 card is written in; the gateway's {@code A2aProtocolVersions.V1_0}. */
    public static final String V1_0 = "1.0";
    /** The A2A protocol version a card without {@code supportedInterfaces} is read as; {@code A2aProtocolVersions.V0_3}. */
    public static final String V0_3 = "0.3";

    /** One interface the card offers. Values are the peer's text; nothing here has been checked against the registry. */
    public record Interface(String url, String protocolBinding, String protocolVersion, String tenant) {
    }

    /** One {@code AgentCardSignature}: the base64url protected header and signature, as served. */
    public record Signature(String protectedHeader, String signature) {
    }

    /** A card whose structure does not match its version. The message says which field, never the peer's values. */
    public static final class Malformed extends IllegalArgumentException {
        public Malformed(String message) {
            super(message);
        }
    }

    /** True when the card is written in the v1.0 shape. */
    public boolean isV1() {
        return V1_0.equals(version);
    }

    /** The version a card is written in: {@code 1.0} when it has {@code supportedInterfaces}, else {@code 0.3}. */
    public static String versionOf(Map<String, Object> card) {
        return card != null && card.containsKey("supportedInterfaces")
                ? V1_0 : V0_3;
    }

    /**
     * Read a card.
     *
     * @throws Malformed when a structure the card's version defines has the wrong JSON type
     */
    public static A2aAgentCard parse(Map<String, Object> card) {
        if (card == null) {
            throw new Malformed("no card");
        }
        String version = versionOf(card);
        boolean v1 = V1_0.equals(version);
        object(card, "capabilities");
        object(card, "securitySchemes");
        objects(card, "skills");
        List<Interface> interfaces = new ArrayList<>();
        if (v1) {
            for (Map<?, ?> m : objects(card, "supportedInterfaces")) {
                interfaces.add(new Interface(text(m.get("url")), text(m.get("protocolBinding")),
                        text(m.get("protocolVersion")), text(m.get("tenant"))));
            }
        } else {
            String version03 = card.containsKey("protocolVersion") ? text(card.get("protocolVersion")) : "0.3.0";
            if (card.get("url") instanceof String url) {
                String transport = card.containsKey("preferredTransport")
                        ? text(card.get("preferredTransport")) : "JSONRPC";
                interfaces.add(new Interface(url, transport, version03, null));
            }
            for (Map<?, ?> m : objects(card, "additionalInterfaces")) {
                interfaces.add(new Interface(text(m.get("url")), text(m.get("transport")), version03, null));
            }
        }
        boolean extended = v1
                ? card.get("capabilities") instanceof Map<?, ?> caps && truthy(caps.get("extendedAgentCard"))
                : truthy(card.get("supportsAuthenticatedExtendedCard"));
        List<Signature> signatures = new ArrayList<>();
        for (Map<?, ?> m : objects(card, "signatures")) {
            if (!(m.get("protected") instanceof String p) || !(m.get("signature") instanceof String s)) {
                throw new Malformed("a signatures entry has no string 'protected' and 'signature'");
            }
            signatures.add(new Signature(p, s));
        }
        return new A2aAgentCard(version, text(card.get("name")), List.copyOf(interfaces), extended,
                List.copyOf(signatures));
    }

    /** The objects of an array field; empty when the field is absent or null. */
    private static List<Map<?, ?>> objects(Map<String, Object> card, String field) {
        Object value = card.get(field);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new Malformed("'" + field + "' is not an array");
        }
        List<Map<?, ?>> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                throw new Malformed("an entry of '" + field + "' is not an object");
            }
            out.add(m);
        }
        return out;
    }

    private static void object(Map<String, Object> card, String field) {
        Object value = card.get(field);
        if (value != null && !(value instanceof Map<?, ?>)) {
            throw new Malformed("'" + field + "' is not an object");
        }
    }

    private static String text(Object value) {
        return value instanceof String s ? s : null;
    }

    private static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value));
    }
}
