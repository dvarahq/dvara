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
import com.dvarahq.gateway.core.a2a.A2aRequest;

import java.util.List;
import java.util.Map;

/**
 * The A2A version policy: which A2A protocol versions the gateway serves, which version a request is read as,
 * and which version each hop sends to its peer. See {@code docs/adr/A2A-VERSION-POLICY.md}.
 *
 * <p>The spec (A2A v1.0.1 §3.6) names a version by {@code Major.Minor}. A client sends it in the {@code A2A-Version}
 * header, or as a request parameter of the same name. A request that names none is a 0.3 request. A version the
 * gateway does not serve is refused with {@code VersionNotSupportedError} (JSON-RPC {@code -32009}, HTTP 400).
 *
 * <p>The gateway serves 0.3 and 1.0. {@code a2a.protocol.serve-v1} (on by default since the 1.0 method names
 * and data model landed) turns 1.0 off: a 1.0 request is then refused rather than read with 0.3 rules. Every
 * hop sends the version chosen for its peer from the peer's Agent Card ({@link A2aPeerProtocols}).
 */
public final class A2aProtocolVersions {

    /** The header, and the request parameter, that names the version (§3.6.1). */
    public static final String HEADER = "A2A-Version";

    public static final String V0_3 = "0.3";
    public static final String V1_0 = "1.0";

    /** The version of a request that names none (§3.6.2: "Agents MUST interpret empty value as 0.3 version"). */
    public static final String DEFAULT = V0_3;

    /** The JSON-RPC code of {@code VersionNotSupportedError} (§5.4). */
    public static final int VERSION_NOT_SUPPORTED_CODE = -32009;

    /** The gateway's own code for a refused inbound version: the access log, the metric and the error body. */
    public static final String REFUSED_CODE = "a2a_version_not_supported";

    /** The code a hop ends with when the peer refuses the version the gateway sent. */
    public static final String PEER_REFUSED_CODE = "A2A_PEER_VERSION_NOT_SUPPORTED";

    /** The metric tag for a request whose version was refused. Never the caller's text. */
    public static final String UNSUPPORTED = "unsupported";

    /** Where a request's version came from: recorded on the hop's audit events. */
    public enum Source {
        HEADER, PARAMETER, NONE;

        public String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * What a request's version resolved to.
     *
     * @param version   the served {@code Major.Minor} the request is read as, or null when it is not served
     * @param requested what the caller named, cut to a safe length for logs and the error body; null when it named none
     * @param source    where the version came from
     */
    public record Resolution(String version, String requested, Source source) {
        public boolean supported() {
            return version != null;
        }
    }

    private final List<String> served;

    /** @param serveV1 serve 1.0 as well as 0.3: {@code a2a.protocol.serve-v1} */
    public A2aProtocolVersions(boolean serveV1) {
        this.served = serveV1 ? List.of(V0_3, V1_0) : List.of(V0_3);
    }

    /** The default policy, as {@code a2a.protocol.serve-v1} defaults: 0.3 and 1.0. */
    public static A2aProtocolVersions defaults() {
        return new A2aProtocolVersions(true);
    }

    /** The versions the gateway serves, oldest first. Named in every refusal. */
    public List<String> served() {
        return served;
    }

    /**
     * Resolves the version a request names: the header first, else the parameter, else none (0.3).
     *
     * @param header    the {@code A2A-Version} header, or null
     * @param parameter the {@code A2A-Version} request parameter, or null
     */
    public Resolution resolve(String header, String parameter) {
        Source source;
        String raw;
        if (header != null && !header.isBlank()) {
            source = Source.HEADER;
            raw = header.strip();
        } else if (parameter != null && !parameter.isBlank()) {
            source = Source.PARAMETER;
            raw = parameter.strip();
        } else {
            return new Resolution(DEFAULT, null, Source.NONE);
        }
        String version = majorMinor(raw);
        return new Resolution(version != null && served.contains(version) ? version : null, echo(raw), source);
    }

    /**
     * The version an Agent Card is served in: the {@code A2A-Version} header, matched as for a request, else the
     * newest version served (1.0 by default). Not the request rule's 0.3: a card names the versions a client may use,
     * and a client that names none is taken to read the current card. The query parameter is not read for a card
     * (owner decision, 2026-10-10). A version the gateway does not serve resolves unsupported, and is refused.
     */
    public Resolution resolveCard(String header) {
        if (header == null || header.isBlank()) {
            return new Resolution(served.getLast(), null, Source.NONE);
        }
        return resolve(header, null);
    }

    /**
     * The {@code Major.Minor} a version string names, or null when it is not one. The patch is dropped, and leading
     * zeros with it: {@code 1.0.1} and {@code 01.0} are both {@code 1.0}.
     */
    static String majorMinor(String raw) {
        return com.dvarahq.gateway.core.a2a.A2aPeerInterfaces.majorMinor(raw);
    }

    /** The caller's text, safe to log and to return: printable ASCII only, and at most 32 characters. */
    public static String echo(String raw) {
        return com.dvarahq.gateway.core.a2a.A2aPeerInterfaces.echo(raw);
    }

    /**
     * The version the gateway sends to a peer: the one {@link A2aPeerProtocols} chose from the peer's Agent Card for
     * this hop, and 0.3 when none was chosen (the extended Agent Card fetch, a test double). Every connector
     * reads it here.
     */
    public static String peerVersion(A2aAgent agent) {
        A2aPeerProtocol chosen = agent != null ? agent.getPeerProtocol() : null;
        return chosen != null && chosen.version() != null ? chosen.version() : V0_3;
    }

    /** The binding of a hop: the chosen one, else JSON-RPC. */
    public static String peerBinding(A2aAgent agent) {
        A2aPeerProtocol chosen = agent != null ? agent.getPeerProtocol() : null;
        return chosen != null && chosen.binding() != null ? chosen.binding() : A2aPeerProtocol.JSONRPC;
    }

    /** The version on a hop row: null when no agent resolved, or the peer offers nothing usable. */
    public static String recordedPeerVersion(A2aAgent agent) {
        // A runtime the gateway fronts is not called over A2A, so no A2A version is recorded for it.
        return agent == null || (agent.getPeerProtocol() != null && agent.getPeerProtocol().isRefused())
                || com.dvarahq.a2a.core.runtime.A2aRuntimes.fronted(agent) ? null : peerVersion(agent);
    }

    /** The binding on a hop row; null as for {@link #recordedPeerVersion}. */
    public static String recordedPeerBinding(A2aAgent agent) {
        return recordedPeerVersion(agent) == null ? null : peerBinding(agent);
    }

    /**
     * The versions of a hop on its audit events: {@code a2a_version} (the caller's), {@code a2a_version_source}
     * ({@code header}, {@code parameter} or {@code none}), and {@code peer_a2a_version} and {@code peer_a2a_binding}
     * (what was sent to the peer; left out when the peer offers nothing the gateway can use). 
     * {@code peer_a2a_url} when the hop was sent to the URL of the card's interface, not the registered endpoint.
     *
     * <p>And the method on the wire: {@code a2a_method}, the name the caller sent (only when it called the
     * JSON-RPC endpoint; a route doorway names no method), and {@code peer_a2a_method}, the name sent to the peer at
     * its version. The event's {@code operation} stays the version-neutral id ({@link A2aMethods}).
     */
    public static void stamp(Map<String, Object> payload, A2aRequest request) {
        if (request.getProtocolVersion() != null) {
            payload.put("a2a_version", request.getProtocolVersion());
        }
        if (request.getProtocolVersionSource() != null) {
            payload.put("a2a_version_source", request.getProtocolVersionSource());
        }
        if (request.getCallerMethod() != null) {
            payload.put("a2a_method", request.getCallerMethod());
        }
        String peer = recordedPeerVersion(request.getResolvedAgent());
        if (peer != null) {
            payload.put("peer_a2a_version", peer);
            payload.put("peer_a2a_binding", peerBinding(request.getResolvedAgent()));
            if (request.getOperation() != null) {
                payload.put("peer_a2a_method", A2aMethods.wireName(request.getOperation(), peer));
            }
            String cardUrl = request.getResolvedAgent().getPeerProtocol() != null
                    ? request.getResolvedAgent().getPeerProtocol().url() : null;
            if (cardUrl != null) {
                payload.put("peer_a2a_url", cardUrl);   // Sent to the card's URL, not the registered endpoint
            }
        }
        // The runtime a fronted agent runs on, in place of the peer's A2A version.
        if (com.dvarahq.a2a.core.runtime.A2aRuntimes.fronted(request.getResolvedAgent())) {
            payload.put("agent_runtime", String.valueOf(request.getResolvedAgent().getRuntime().getType()));
        }
        // The extensions asked for, sent and activated, on every hop event of every doorway.
        com.dvarahq.a2a.core.extension.A2aExtensions.stamp(payload, request);
    }

    /** The JSON-RPC method a connector sends for a hop: the operation's name at the peer's version. */
    public static String peerMethod(A2aRequest request, String fallbackOperation) {
        String operation = request.getOperation() != null ? request.getOperation() : fallbackOperation;
        return A2aMethods.wireName(operation, peerVersion(request.getResolvedAgent()));
    }

    /**
     * Whether a peer's error says it does not support the version it was sent: JSON-RPC {@code -32009}, a
     * {@code google.rpc.ErrorInfo} with the reason {@code VERSION_NOT_SUPPORTED}, or the
     * REST binding's problem type (§6.4).
     */
    public static boolean isVersionNotSupported(Map<?, ?> body) {
        if (body == null) {
            return false;
        }
        if (body.get("error") instanceof Map<?, ?> error && error.get("code") instanceof Number code
                && code.intValue() == VERSION_NOT_SUPPORTED_CODE) {
            return true;
        }
        if (A2aRpcErrors.hasA2aReason(body, "VERSION_NOT_SUPPORTED")) {
            return true;
        }
        return body.get("type") instanceof String type && type.endsWith("/version-not-supported");
    }
}
