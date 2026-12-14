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

/**
 * The A2A version and binding the gateway uses for one peer, chosen from the peer's Agent Card.
 *
 * <p>A2A v1.0.1 §8.3.2: a client takes the first entry of the card's {@code supportedInterfaces} it supports, and
 * sends that entry's {@code tenant}. Toward peers the gateway implements the JSON-RPC binding, and the HTTP+JSON binding
 * at 1.0, and serves the versions of its version policy. A card with no {@code supportedInterfaces} (a v0.3 card), or no card, is 0.3 over JSON-RPC.
 *
 * @param version the {@code Major.Minor} sent in {@code A2A-Version}; null when refused
 * @param binding the binding used, such as {@link #JSONRPC}; null when refused
 * @param tenant  the chosen entry's {@code tenant}, or null when it names none. Used only when {@link #source} is
 *                {@link Source#INTERFACES}: a v0.3 card has no tenant
 * @param source  where the choice came from
 * @param refusal why no entry can be used, naming what the peer offers; null when one was chosen
 * @param url     the chosen entry's {@code url} when it is not the registered endpoint; null when it is, and for a
 *                v0.3 card or no card. It is the peer's own text: the gateway's choice ({@code A2aPeerProtocols}) checks
 *                it on every hop ({@link A2aPeerInterfaces#urlRefusal} and the card's signature) before a hop is sent to it
 * @param refusalCode the error code of a refusal: {@link #REFUSED_CODE} when no entry can be used, {@link #URL_REFUSED_CODE}
 *                when the chosen entry's URL failed a check; null when one was chosen
 */
public record A2aPeerProtocol(String version, String binding, String tenant, Source source, String refusal,
                             String url, String refusalCode) {

    /** A choice that sends to the registered endpoint. A refusal gets {@link #REFUSED_CODE}. */
    public A2aPeerProtocol(String version, String binding, String tenant, Source source, String refusal) {
        this(version, binding, tenant, source, refusal, null, refusal != null ? REFUSED_CODE : null);
    }

    /** The JSON-RPC binding (§9). */
    public static final String JSONRPC = "JSONRPC";
    /** The HTTP+JSON/REST binding (§11). Implemented toward peers at A2A 1.0; the gateway does not serve it. */
    public static final String HTTP_JSON = "HTTP+JSON";
    /** The gRPC binding (§10). Not implemented. */
    public static final String GRPC = "GRPC";

    /** The code a hop is refused with when the peer offers no interface the gateway can use. */
    public static final String REFUSED_CODE = "A2A_PEER_PROTOCOL_UNSUPPORTED";

    /**
     * The code a hop is refused with when the URL of the chosen card interface fails a check: it is not on the
     * registered endpoint's scheme, host and port, it is not a plain http(s) URL, or the card's signature does not let
     * its URLs be followed.
     */
    public static final String URL_REFUSED_CODE = "A2A_PEER_URL_REFUSED";

    /** Where a choice came from. */
    public enum Source {
        /** The card's {@code supportedInterfaces} (a v1.0 card). */
        INTERFACES,
        /** A card with no {@code supportedInterfaces}: a v0.3 card, read as 0.3 over JSON-RPC. */
        V03_CARD,
        /** No card could be read: today's default, 0.3 over JSON-RPC. */
        NO_CARD
    }

    /** 0.3 over JSON-RPC: what a v0.3 card, or no card, means. */
    public static A2aPeerProtocol v03(Source source) {
        return new A2aPeerProtocol("0.3", JSONRPC, null, source, null);
    }

    public static A2aPeerProtocol refused(String reason) {
        return new A2aPeerProtocol(null, null, null, Source.INTERFACES, reason);
    }

    /** A choice whose entry's URL failed a check. Nothing is sent: the hop is refused and recorded. */
    public static A2aPeerProtocol urlRefused(String reason) {
        return new A2aPeerProtocol(null, null, null, Source.INTERFACES, reason, null, URL_REFUSED_CODE);
    }

    /** This choice, sent to {@code url} instead of the registered endpoint. */
    public A2aPeerProtocol withUrl(String url) {
        return new A2aPeerProtocol(version, binding, tenant, source, refusal, url, refusalCode);
    }

    public boolean isRefused() {
        return refusal != null;
    }

    /**
     * Where a hop to this agent is sent: the URL of the chosen card interface once it passed its checks, else
     * the registered endpoint.
     */
    public static String hopUrl(A2aAgent agent) {
        A2aPeerProtocol chosen = agent.getPeerProtocol();
        return chosen != null && !chosen.isRefused() && chosen.url() != null ? chosen.url() : agent.getEndpointUrl();
    }
}
