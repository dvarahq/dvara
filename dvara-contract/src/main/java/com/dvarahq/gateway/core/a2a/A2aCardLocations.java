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

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * Where a peer's Agent Card is looked for, in order: the well-known path at the endpoint's origin
 * ({@code https://host/.well-known/agent-card.json}, A2A v1.0.1 § 8.2), then the same path under the endpoint's own
 * path ({@code https://host/runtimes/x/invocations/.well-known/agent-card.json}), which is where AWS Bedrock AgentCore
 * Runtime serves an agent's card. The second is asked for only when the first gave no card.
 *
 * <p>Both are on the endpoint's own origin, by construction: the same scheme, host and port. A card is never read from
 * another host (the same-origin rule of {@code docs/adr/A2A-AGENT-CARD-TRUST.md}), so the egress check on the endpoint
 * covers both, and each is still checked again before it is fetched. The endpoint's query is kept on the second
 * (AgentCore names the endpoint's qualifier there); its fragment and user info never are.</p>
 */
public final class A2aCardLocations {

    /** The card's well-known path (A2A v1.0.1 § 8.2). */
    public static final String WELL_KNOWN_PATH = "/.well-known/agent-card.json";

    private A2aCardLocations() {
    }

    /**
     * The card URLs to try for {@code endpointUrl}, in order: the origin's well-known path, then the endpoint path's,
     * when the endpoint has a path of its own. Empty for an endpoint that is not an absolute URL with a host.
     */
    public static List<String> of(String endpointUrl) {
        if (endpointUrl == null || endpointUrl.isBlank()) {
            return List.of();
        }
        URI uri;
        try {
            uri = URI.create(endpointUrl.trim());
        } catch (IllegalArgumentException e) {
            return List.of();
        }
        if (uri.getScheme() == null || uri.getHost() == null) {
            return List.of();
        }
        String origin = uri.getScheme() + "://" + uri.getHost() + (uri.getPort() > -1 ? ":" + uri.getPort() : "");
        List<String> urls = new ArrayList<>(2);
        urls.add(origin + WELL_KNOWN_PATH);
        String path = uri.getRawPath();
        while (path != null && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path != null && !path.isEmpty() && !path.endsWith(WELL_KNOWN_PATH)) {
            String underPath = origin + path + WELL_KNOWN_PATH
                    + (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty() ? "?" + uri.getRawQuery() : "");
            if (!underPath.equals(urls.getFirst())) {
                urls.add(underPath);
            }
        }
        return List.copyOf(urls);
    }

    /**
     * The card URLs to try for an agent whose operator may have given the card's address. With no address,
     * {@link #of(String)}. With one, that address alone, and only when {@link #rejectCardUrl} accepts it: an address on
     * another origin gives no location at all, so a card is never read from another host, even from a bundle that
     * says otherwise.
     */
    public static List<String> of(String endpointUrl, String cardUrl) {
        if (cardUrl == null || cardUrl.isBlank()) {
            return of(endpointUrl);
        }
        return rejectCardUrl(endpointUrl, cardUrl) == null ? List.of(cardUrl.trim()) : List.of();
    }

    /** {@link #of(String, String)} for an agent's own endpoint and card address. Empty for a null agent. */
    public static List<String> forAgent(A2aAgent agent) {
        return agent == null ? List.of() : of(agent.getEndpointUrl(), agent.getCardUrl());
    }

    /**
     * Why {@code cardUrl} cannot be this agent's card address, or null when it can. It must be an absolute
     * {@code http} or {@code https} URL with no user info and no fragment, on the endpoint's own origin: the same
     * scheme, the same host (letter case aside) and the same port, a default port counting as given. A query is
     * allowed. The egress check is not made here; the page and the import make it as for the endpoint.
     */
    public static String rejectCardUrl(String endpointUrl, String cardUrl) {
        if (cardUrl == null || cardUrl.isBlank()) {
            return null;
        }
        URI card;
        URI endpoint;
        try {
            card = URI.create(cardUrl.trim());
        } catch (IllegalArgumentException e) {
            return "The card address is not a valid URL.";
        }
        if (card.getScheme() == null || card.getHost() == null
                || !("http".equalsIgnoreCase(card.getScheme()) || "https".equalsIgnoreCase(card.getScheme()))) {
            return "The card address must be an absolute http or https URL.";
        }
        if (card.getRawUserInfo() != null) {
            return "The card address must not carry a user name or password.";
        }
        if (card.getRawFragment() != null) {
            return "The card address must not have a fragment (#...).";
        }
        try {
            endpoint = endpointUrl == null ? null : URI.create(endpointUrl.trim());
        } catch (IllegalArgumentException e) {
            endpoint = null;
        }
        if (endpoint == null || endpoint.getScheme() == null || endpoint.getHost() == null) {
            return "The card address can only be checked against a valid endpoint URL.";
        }
        boolean sameOrigin = card.getScheme().equalsIgnoreCase(endpoint.getScheme())
                && card.getHost().equalsIgnoreCase(endpoint.getHost())
                && port(card) == port(endpoint);
        if (!sameOrigin) {
            return "The card must be on the endpoint's own host: the same scheme, host and port as "
                    + endpoint.getScheme() + "://" + endpoint.getHost()
                    + (endpoint.getPort() > -1 ? ":" + endpoint.getPort() : "") + ".";
        }
        return null;
    }

    private static int port(URI uri) {
        if (uri.getPort() > -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** The first location: the well-known path at the endpoint's origin; null for a malformed endpoint. */
    public static String atOrigin(String endpointUrl) {
        List<String> urls = of(endpointUrl);
        return urls.isEmpty() ? null : urls.getFirst();
    }
}
