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
package com.dvarahq.gateway.core.a2a;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The rule that picks an entry of a peer's {@code supportedInterfaces}, in one place for the gateway and for
 * The control plane. See {@code docs/adr/A2A-VERSION-POLICY.md} § 8 and § 11.
 *
 * <p>The gateway runs it on every hop, with the versions its policy serves ({@code A2aPeerProtocols}). The control plane runs
 * it when an A2A agent is saved, with every version the gateway can send, so an agent whose card offers no
 * binding DVARA speaks is refused at registration and not only at hop time.
 *
 * <p>Toward peers DVARA speaks JSON-RPC at A2A 0.3 and 1.0, and HTTP+JSON at 1.0. It does not speak gRPC (an
 * owner decision, revisited only on the triggers the ADR lists).
 */
public final class A2aPeerInterfaces {

    /** Every version the gateway can send to a peer, oldest first. */
    public static final List<String> OUTBOUND_VERSIONS = List.of("0.3", "1.0");

    /** What DVARA speaks to peers, as the refusals name it. */
    public static final String SUPPORTED = "JSONRPC at A2A 0.3 or 1.0, or HTTP+JSON at A2A 1.0 (gRPC is not supported)";

    /** The most entries a refusal names. A card can list any number; the message stays short. */
    private static final int MAX_NAMED = 8;
    private static final Pattern VERSION = Pattern.compile("(\\d{1,4})\\.(\\d{1,4})(?:\\.\\d{1,6})?");
    private static final int MAX_ECHO = 32;

    private A2aPeerInterfaces() {
    }

    /**
     * The choice a card gives, following A2A v1.0.1 §8.3.2: the first entry whose binding DVARA implements and whose
     * version is in {@code served}. Pure: the same card, endpoint and versions give the same choice.
     *
     * <p>A card with no {@code supportedInterfaces} is a v0.3 card, read as 0.3 over JSON-RPC; so is no card. Only
     * entries whose {@code url} is the registered endpoint are considered, and all of them when none is.
     *
     * @param card        the peer's Agent Card, or null
     * @param endpointUrl the agent's registered endpoint
     * @param served      the versions that may be sent, such as {@link #OUTBOUND_VERSIONS}
     */
    public static A2aPeerProtocol select(Map<String, Object> card, String endpointUrl, List<String> served) {
        if (card == null || card.isEmpty()) {
            return A2aPeerProtocol.v03(A2aPeerProtocol.Source.NO_CARD);
        }
        Object listed = card.get("supportedInterfaces");
        if (listed != null && !(listed instanceof List<?>)) {
            // A v1.0 card whose interfaces are not an array is malformed, not a v0.3 card.
            return A2aPeerProtocol.refused("the card's supportedInterfaces is not an array");
        }
        if (!(listed instanceof List<?> interfaces) || interfaces.isEmpty()) {
            return A2aPeerProtocol.v03(A2aPeerProtocol.Source.V03_CARD);
        }
        List<Map<?, ?>> entries = new ArrayList<>();
        for (Object i : interfaces) {
            if (i instanceof Map<?, ?> m) {
                entries.add(m);
            }
        }
        List<Map<?, ?>> candidates = entries.stream().filter(m -> sameUrl(m.get("url"), endpointUrl)).toList();
        if (candidates.isEmpty()) {
            candidates = entries;
        }
        List<String> skipped = new ArrayList<>();
        for (Map<?, ?> m : candidates) {
            String binding = binding(m.get("protocolBinding"));
            String version = m.get("protocolVersion") instanceof String v ? majorMinor(v.strip()) : null;
            String why = unusable(binding, version, served);
            if (why == null) {
                // The entry's URL, when it is not the registered endpoint. The caller checks it before use.
                String url = m.get("url") instanceof String u && !u.isBlank() && !sameUrl(u, endpointUrl)
                        ? u.strip() : null;
                return new A2aPeerProtocol(version, binding, m.get("tenant") instanceof String t ? t : null,
                        A2aPeerProtocol.Source.INTERFACES, null).withUrl(url);
            }
            if (skipped.size() < MAX_NAMED) {
                skipped.add(named(m.get("protocolBinding")) + " " + named(m.get("protocolVersion")) + " (" + why + ")");
            }
        }
        return A2aPeerProtocol.refused(skipped.isEmpty() ? "the card lists no interface" : String.join(", ", skipped));
    }

    /**
     * Why an agent with this card cannot be registered, or null when it can: the card offers no binding and
     * version DVARA can send ({@link #OUTBOUND_VERSIONS}). No card, and a v0.3 card, are never refused here.
     */
    public static String registrationRefusal(Map<String, Object> card, String endpointUrl) {
        A2aPeerProtocol choice = select(card, endpointUrl, OUTBOUND_VERSIONS);
        return choice.isRefused() ? choice.refusal() : null;
    }

    /**
     * Why a hop may not be sent to {@code cardUrl}, the URL of the chosen card interface, or null when it may.
     * A URL from a card passes the same checks as the registered endpoint: the registry check is that it is on
     * the endpoint's scheme, host and port, since that origin is what an operator registered and the egress rules
     * allowed; the address check runs again when the hop connects ({@code RegisteredUpstreamEgress}). It must also be a
     * plain absolute http(s) URL: no user info and no fragment. The path may differ: a peer can serve each version or
     * binding at its own path.
     *
     * @param cardUrl     the entry's {@code url}
     * @param endpointUrl the agent's registered endpoint
     */
    public static String urlRefusal(String cardUrl, String endpointUrl) {
        java.net.URI card;
        java.net.URI endpoint;
        try {
            card = new java.net.URI(cardUrl.strip());
            endpoint = new java.net.URI(endpointUrl.strip());
        } catch (java.net.URISyntaxException | RuntimeException e) {
            return "the card's URL '" + echo(cardUrl) + "' is not a valid URL";
        }
        String scheme = card.getScheme() != null ? card.getScheme().toLowerCase(Locale.ROOT) : null;
        if (!card.isAbsolute() || card.getHost() == null || !("https".equals(scheme) || "http".equals(scheme))) {
            return "the card's URL '" + echo(cardUrl) + "' is not an absolute http(s) URL";
        }
        if (card.getRawUserInfo() != null || card.getRawFragment() != null) {
            return "the card's URL '" + echo(cardUrl) + "' carries user info or a fragment";
        }
        if (!scheme.equalsIgnoreCase(String.valueOf(endpoint.getScheme()))
                || !card.getHost().equalsIgnoreCase(String.valueOf(endpoint.getHost()))
                || port(card) != port(endpoint)) {
            return "the card's URL '" + echo(cardUrl) + "' is not on the registered endpoint's scheme, host and port";
        }
        return null;
    }

    private static int port(java.net.URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** Why an entry cannot be used, or null when it can. */
    private static String unusable(String binding, String version, List<String> served) {
        boolean rest = A2aPeerProtocol.HTTP_JSON.equals(binding);
        if (!A2aPeerProtocol.JSONRPC.equals(binding) && !rest) {
            return A2aPeerProtocol.GRPC.equals(binding) ? "gRPC is not supported" : "binding not implemented";
        }
        if (version == null) {
            return "no version";
        }
        if (rest && !"1.0".equals(version)) {
            return "HTTP+JSON is implemented at A2A 1.0 only";
        }
        if (served.contains(version)) {
            return null;
        }
        return "1.0".equals(version) ? "A2A 1.0 is not served; a2a.protocol.serve-v1 is off" : "version not supported";
    }

    /**
     * The {@code Major.Minor} a version string names, or null when it is not one. The patch is dropped, and leading
     * zeros with it: {@code 1.0.1} and {@code 01.0} are both {@code 1.0}.
     */
    public static String majorMinor(String raw) {
        Matcher m = VERSION.matcher(raw);
        if (!m.matches()) {
            return null;
        }
        return Integer.parseInt(m.group(1)) + "." + Integer.parseInt(m.group(2));
    }

    /** A peer's or caller's text, safe to log and to return: printable ASCII only, at most 32 characters. */
    public static String echo(String raw) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length() && out.length() < MAX_ECHO; i++) {
            char c = raw.charAt(i);
            out.append(c >= 0x20 && c < 0x7f ? c : '?');
        }
        return out.toString();
    }

    /** The binding, upper case; the spec's core names are {@code JSONRPC}, {@code GRPC} and {@code HTTP+JSON}. */
    private static String binding(Object value) {
        return value instanceof String s && !s.isBlank() ? s.strip().toUpperCase(Locale.ROOT) : null;
    }

    /** A peer's value as it is named in a refusal. */
    private static String named(Object value) {
        return value instanceof String s && !s.isBlank() ? echo(s.strip()) : "?";
    }

    private static boolean sameUrl(Object url, String endpointUrl) {
        return url instanceof String u && endpointUrl != null && trimSlash(u).equalsIgnoreCase(trimSlash(endpointUrl));
    }

    private static String trimSlash(String s) {
        String t = s.strip();
        return t.endsWith("/") ? t.substring(0, t.length() - 1) : t;
    }
}
