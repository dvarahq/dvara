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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the A2A v1.0 {@code tenant} field means next to a DVARA workspace, in one place.
 *
 * <p>The two are different things on the same hop. A DVARA <b>workspace</b> is an authorization boundary the
 * gateway enforces: whose policy, credentials, budget, audit chain and rows. It comes from the caller's API
 * key and nothing else. The A2A {@code tenant} is a <b>peer-side routing</b> value: "an opaque string used for
 * routing requests to a specific agent or tenant when multiple agents are served behind a single A2A
 * endpoint ... the protocol does not define its format or semantics" (v1.0 {@code AgentInterface.tenant}).
 * The gateway neither controls nor can verify it.
 *
 * <h2>The mapping</h2>
 * <ul>
 *   <li><b>What we send.</b> The agent's configured {@link A2aAgent#getPeerTenant() peer tenant} when set;
 *       otherwise the {@code tenant} of the peer card's interface at the agent's endpoint, which v1.0 says
 *       clients MUST send when set; otherwise nothing. <b>Never the workspace id</b>: it is an internal
 *       identifier, and sending it would assert something about the peer's isolation that DVARA cannot.</li>
 *   <li><b>What we do with what we receive.</b> A caller's {@code params.tenant} is recorded, on the hop row
 *       and the audit events, as {@code requested_tenant}, and is <b>not forwarded</b>: the value the peer
 *       gets is the one the registry decides. With a stored credential, forwarding it would let a caller pick
 *       another tenant on the peer's side using the workspace's credential.</li>
 *   <li><b>What we never do with it.</b> It never participates in a DVARA authorization decision: not the
 *       workspace, the agent lookup, policy, approval, the cap, credentials or loop detection. It is data about
 *       the peer, the same discipline as for the caller-supplied skill.</li>
 * </ul>
 */
public final class A2aTenants {

    /** The field name on every v1.0 request message. */
    public static final String FIELD = "tenant";

    /** A recorded or configured tenant is capped at this length; the protocol gives it no format. */
    public static final int MAX_LENGTH = 255;

    private A2aTenants() {
    }

    /** The {@code tenant} the caller put on its request, for the record only; null when none. */
    public static String requested(A2aRequest request) {
        if (request == null || request.getParams() == null) {
            return null;
        }
        return clean(request.getParams().get(FIELD));
    }

    /**
     * The {@code tenant} DVARA sends to this agent: the registry row's value, else the {@code tenant} of the card
     * interface chosen for the hop (§8.3.2: "exactly the value declared in the selected {@code AgentInterface}
     * entry", none when it declares none), else the card interface default for the agent's endpoint, else null.
     * Never derived from the caller's request or the workspace.
     */
    public static String outbound(A2aAgent agent) {
        if (agent == null) {
            return null;
        }
        String configured = clean(agent.getPeerTenant());
        if (configured != null) {
            return configured;
        }
        A2aPeerProtocol chosen = agent.getPeerProtocol();
        if (chosen != null && !chosen.isRefused() && chosen.source() == A2aPeerProtocol.Source.INTERFACES) {
            return clean(chosen.tenant());
        }
        return interfaceDefault(agent.getAgentCard(), agent.getEndpointUrl());
    }

    /**
     * The params DVARA forwards: a copy with the caller's {@code tenant} replaced by {@link #outbound}, or removed
     * when there is none. The request's own params are not changed, so the caller's value stays on the record.
     */
    public static Map<String, Object> forwardedParams(A2aRequest request) {
        Map<String, Object> params = request.getParams();
        String outbound = outbound(request.getResolvedAgent());
        if (params == null) {
            return outbound == null ? Map.of() : new LinkedHashMap<>(Map.of(FIELD, outbound));
        }
        if (!params.containsKey(FIELD) && outbound == null) {
            return params;
        }
        Map<String, Object> copy = new LinkedHashMap<>(params);
        copy.remove(FIELD);
        if (outbound != null) {
            copy.put(FIELD, outbound);
        }
        return copy;
    }

    /**
     * The v1.0 card's {@code supportedInterfaces[].tenant} for the interface whose {@code url} is the agent's
     * endpoint (a trailing slash ignored). Null when the card names none, or none matches.
     */
    static String interfaceDefault(Map<String, Object> card, String endpointUrl) {
        if (card == null || endpointUrl == null) {
            return null;
        }
        Object interfaces = card.get("supportedInterfaces");
        if (!(interfaces instanceof List<?> list)) {
            return null;
        }
        String endpoint = trimSlash(endpointUrl);
        for (Object i : list) {
            if (i instanceof Map<?, ?> m && m.get("url") != null
                    && trimSlash(m.get("url").toString()).equalsIgnoreCase(endpoint)) {
                return clean(m.get(FIELD));
            }
        }
        return null;
    }

    /**
     * Add {@code requested_tenant} and {@code peer_tenant} to an audit payload, each only when there is one, so a
     * peer-side routing question ("which tenant did this hop land on?") is answerable afterwards.
     */
    public static void stamp(Map<String, Object> payload, A2aRequest request) {
        String requested = requested(request);
        if (requested != null) {
            payload.put("requested_tenant", requested);
        }
        String sent = outbound(request.getResolvedAgent());
        if (sent != null) {
            payload.put("peer_tenant", sent);
        }
    }

    /** Refuse a configured peer tenant the forms should not store; null when acceptable. */
    public static String rejectConfigured(String peerTenant) {
        if (peerTenant == null || peerTenant.isBlank()) {
            return null;
        }
        if (peerTenant.trim().length() > MAX_LENGTH) {
            return "The peer tenant is longer than " + MAX_LENGTH + " characters";
        }
        if (peerTenant.chars().anyMatch(Character::isISOControl)) {
            return "The peer tenant contains control characters";
        }
        return null;
    }

    private static String clean(Object value) {
        if (!(value instanceof String s) || s.isBlank()) {
            return null;
        }
        String t = s.trim();
        return t.length() > MAX_LENGTH ? t.substring(0, MAX_LENGTH) : t;
    }

    private static String trimSlash(String url) {
        String u = url.trim();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }
}
