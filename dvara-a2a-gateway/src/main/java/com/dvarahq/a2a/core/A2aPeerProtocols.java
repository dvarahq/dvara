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

import com.dvarahq.core.util.TtlLruCache;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aPeerInterfaces;
import com.dvarahq.gateway.core.a2a.A2aPeerProtocol;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Chooses the A2A version and binding for each peer from its Agent Card. See
 * {@code docs/adr/A2A-VERSION-POLICY.md} § 8.
 *
 * <p>A2A v1.0.1 §8.3.2: a client parses {@code supportedInterfaces}, takes "the first supported transport", prefers
 * earlier entries, and sends the chosen entry's {@code tenant}. Here an entry is supported when its binding is one the
 * gateway implements toward peers, and its version is one the version policy serves (0.3, and 1.0 only under
 * {@code a2a.protocol.serve-v1}). The bindings are JSON-RPC at either version, and HTTP+JSON at 1.0 (the 0.3
 * REST transport had other paths and shapes, and is not implemented). gRPC is not. So a 1.0 entry is passed over for a
 * later 0.3 one while 1.0 is not served, the card's order decides between JSON-RPC and HTTP+JSON, and a peer that
 * offers nothing usable is refused before anything is sent.
 *
 * <p>A card with no {@code supportedInterfaces} is a v0.3 card, read as 0.3 over JSON-RPC. So is no card at all: a
 * card that cannot be fetched keeps the hop on what it did before this choice existed.
 *
 * <p>Entries whose {@code url} is the registered endpoint are preferred, and all entries are considered when none is.
 * The hop goes to the chosen entry's {@code url}, but only once that URL has passed, on this hop, the checks a
 * registered endpoint passes: it is on the endpoint's scheme, host and port
 * ({@link A2aPeerInterfaces#urlRefusal}), the connector applies the HTTPS rule to it, and the connection to it is
 * address-checked ({@code RegisteredUpstreamEgress}). The card is the peer's own text, so the card's signature counts
 * too: a card whose signature is {@code INVALID} never gives a URL, and while a key is pinned for the agent, or
 * {@code a2a.discovery.require-signed-cards} is on, only a URL the {@code VERIFIED} signature covers is followed. A URL
 * that fails is never replaced by the registered endpoint without a word: the hop is refused with
 * {@link A2aPeerProtocol#URL_REFUSED_CODE}, recorded and audited, and nothing is sent.
 *
 * <p>The choice is cached per agent for the card TTL, and made again as soon as the card is fetched again.
 */
public class A2aPeerProtocols {

    /** The card a hop reads, and when it was fetched. */
    public record PeerCard(Map<String, Object> card, Instant fetchedAt) {
    }

    /**
     * Where cards come from.
     *
     * @param peek the card this process holds now, without fetching; null when it holds none
     * @param load the card, fetched when it is missing or past its TTL; null when it cannot be had
     */
    public record CardSource(Function<A2aAgent, PeerCard> peek, Function<A2aAgent, PeerCard> load) {

        /** No cards: every peer is 0.3 over JSON-RPC. */
        public static CardSource none() {
            return new CardSource(a -> null, a -> null);
        }
    }

    /**
     * The extensions the card declares are kept with the choice, read from the same card. With the
     * card's signature, checked against the key pinned when it was read: whether a URL from the card may be followed.
     */
    private record Cached(Instant fetchedAt, A2aPeerProtocol choice,
                          List<com.dvarahq.a2a.core.extension.A2aExtensions.Declared> extensions,
                          com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier.Result trust, String pinnedKey) {
    }

    private final com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier verifier =
            new com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier();
    private volatile boolean requireSignedCards;

    private static final int MAX_CACHED = 5_000;

    private final A2aProtocolVersions policy;
    private final CardSource cards;
    private final TtlLruCache<Cached> cache;

    /**
     * @param ttlSeconds how long a choice is kept: the card TTL, {@code a2a.discovery.card-ttl-seconds}
     */
    public A2aPeerProtocols(A2aProtocolVersions policy, CardSource cards, long ttlSeconds) {
        this.policy = policy != null ? policy : A2aProtocolVersions.defaults();
        this.cards = cards != null ? cards : CardSource.none();
        this.cache = new TtlLruCache<>(MAX_CACHED, (int) Math.max(1, Math.min(ttlSeconds, Integer.MAX_VALUE)));
    }

    /** {@code a2a.discovery.require-signed-cards}: only a URL a {@code VERIFIED} signature covers is followed. */
    public void setRequireSignedCards(boolean requireSignedCards) {
        this.requireSignedCards = requireSignedCards;
    }

    /**
     * The choice for this agent: from the cache while its card is the same, else made from the card now. The
     * chosen entry's URL is checked here, on every hop, against the agent's endpoint as it is now: a refusal when it
     * fails, else the choice the hop is sent with ({@link A2aPeerProtocol#hopUrl}).
     */
    public A2aPeerProtocol choose(A2aAgent agent) {
        Cached cached = resolve(agent);
        A2aPeerProtocol choice = cached.choice();
        if (choice.isRefused() || choice.url() == null) {
            return choice;
        }
        String why = A2aPeerInterfaces.urlRefusal(choice.url(), agent.getEndpointUrl());
        if (why == null) {
            why = signatureRefusal(agent, cached, choice.url());
        }
        return why == null ? choice : A2aPeerProtocol.urlRefused(why);
    }

    /**
     * Why the card's signature does not let a hop follow its {@code url}, or null when it does. An
     * {@code INVALID} card gives no URL. While a key is pinned, or signed cards are required, the card must be
     * {@code VERIFIED} and the URL must be in what the signature covers.
     */
    private String signatureRefusal(A2aAgent agent, Cached cached, String url) {
        var trust = cached.trust();
        var state = trust != null ? trust.state() : null;
        if (state == com.dvarahq.gateway.core.a2a.A2aCardTrustState.INVALID) {
            return "the card's signature is invalid (" + trust.detail() + "), so its URL is not followed";
        }
        boolean pinned = agent.getAgentPublicKey() != null && !agent.getAgentPublicKey().isBlank();
        if (!pinned && !requireSignedCards) {
            return null;
        }
        if (state != com.dvarahq.gateway.core.a2a.A2aCardTrustState.VERIFIED) {
            return "the card is " + (state != null ? state : "not checked") + ", and "
                    + (pinned ? "a key is pinned for the agent" : "signed cards are required")
                    + ", so only a URL its verified signature covers is followed";
        }
        if (!signedUrls(trust.signedCard()).contains(trimSlash(url))) {
            return "the card's URL is not covered by its verified signature";
        }
        return null;
    }

    /** Every interface URL a card names: {@code supportedInterfaces}, the v0.3 {@code url} and {@code additionalInterfaces}. */
    private static java.util.Set<String> signedUrls(Map<String, Object> card) {
        java.util.Set<String> urls = new java.util.HashSet<>();
        if (card == null) {
            return urls;
        }
        if (card.get("url") instanceof String u) {
            urls.add(trimSlash(u));
        }
        for (String list : List.of("supportedInterfaces", "additionalInterfaces")) {
            if (card.get(list) instanceof List<?> entries) {
                for (Object e : entries) {
                    if (e instanceof Map<?, ?> m && m.get("url") instanceof String u) {
                        urls.add(trimSlash(u));
                    }
                }
            }
        }
        return urls;
    }

    private static String trimSlash(String s) {
        String t = s.strip().toLowerCase(java.util.Locale.ROOT);
        return t.endsWith("/") ? t.substring(0, t.length() - 1) : t;
    }

    /**
     * The extensions the agent's Agent Card declares under {@code capabilities.extensions}, from the same
     * cached card as the choice; empty when no card can be read.
     */
    public List<com.dvarahq.a2a.core.extension.A2aExtensions.Declared> declaredExtensions(A2aAgent agent) {
        return resolve(agent).extensions();
    }

    private Cached resolve(A2aAgent agent) {
        String key = agent.getWorkspaceId() + "/" + agent.cardCacheKey();   // Per runtime when routed
        Cached cached = cache.get(key);
        if (cached != null && Objects.equals(cached.pinnedKey(), agent.getAgentPublicKey())) {
            PeerCard now = cards.peek().apply(agent);
            if (now == null || Objects.equals(now.fetchedAt(), cached.fetchedAt())) {
                return cached;
            }
        }
        PeerCard card;
        try {
            card = cards.load().apply(agent);
        } catch (RuntimeException e) {
            card = null;   // a card that cannot be read leaves the hop on 0.3 over JSON-RPC, as before
        }
        A2aPeerProtocol choice = select(card != null ? card.card() : null, agent.getEndpointUrl(), policy);
        // The signature matters only when the card gives a URL: checked once per card and pinned key.
        com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier.Result trust = null;
        if (choice.url() != null) {
            try {
                trust = verifier.verify(card.card(), agent.getAgentPublicKey());
            } catch (RuntimeException e) {
                trust = null;   // not checked: a pinned key or required signature then refuses the URL
            }
        }
        Cached made = new Cached(card != null ? card.fetchedAt() : null, choice,
                List.copyOf(com.dvarahq.a2a.core.extension.A2aExtensions.declared(card != null ? card.card() : null)),
                trust, agent.getAgentPublicKey());
        cache.put(key, made);
        return made;
    }

    /**
     * The choice a card gives, following §8.3.2. Pure: the same card, endpoint and policy give the same choice. The
     * rule itself is {@link A2aPeerInterfaces#select}, which the control plane also runs when an agent is saved.
     *
     * @param card        the peer's Agent Card, or null
     * @param endpointUrl the agent's registered endpoint, where the hop is sent
     */
    public static A2aPeerProtocol select(Map<String, Object> card, String endpointUrl, A2aProtocolVersions policy) {
        return A2aPeerInterfaces.select(card, endpointUrl, policy.served());
    }
}
