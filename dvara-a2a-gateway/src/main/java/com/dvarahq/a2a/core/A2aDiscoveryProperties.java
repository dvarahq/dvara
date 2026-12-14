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

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Config for governed Agent Card discovery, prefix {@code a2a.discovery}.
 */
@ConfigurationProperties(prefix = "a2a.discovery")
public class A2aDiscoveryProperties {

    /**
     * How long a cached Agent Card is served before the next discovery re-fetches it from the
     * peer. A {@code ?refresh=true} query param forces an immediate re-fetch regardless. Default 1h.
     */
    private long cardTtlSeconds = 3600;

    /**
     * The longest a peer's Agent Card is used before it is asked for again, whatever the peer's
     * {@code Cache-Control} or {@code Expires} says, so a peer cannot keep a rotated card in the gateway. It also cuts
     * {@code card-ttl-seconds}. Default 1h, the fixed time so a peer can only shorten it.
     */
    private long cardMaxTtlSeconds = 3600;

    /**
     * The shortest time a peer may ask for: a {@code max-age=0}, {@code no-cache} or {@code no-store} is
     * raised to this, so a peer cannot make every hop fetch its card. Never above {@code card-ttl-seconds}, so a low
     * test setting there still works. Default 30s.
     */
    private long cardMinTtlSeconds = 30;

    /**
     * The {@code max-age} of the card the gateway serves at {@code /a2a/{agentId}/.well-known/agent-card.json}
     * ({@code Cache-Control: private}). {@code 0} sends {@code no-cache}: a caller keeps the card but asks with its
     * {@code ETag} every time. Default 60s.
     */
    private long servedCardMaxAgeSeconds = 60;

    /** HTTP timeout (seconds) for the peer {@code /.well-known/agent-card.json} fetch. */
    private int fetchTimeoutSeconds = 10;

    /**
     * When {@code true}, discovery requires a {@code VERIFIED} signed Agent Card: any card
     * that is not verified against the agent's pinned key is rejected with
     * {@code A2A_CARD_SIGNATURE_INVALID} (502). Default {@code false} (fail-soft — serve the card and
     * surface its trust state). A card that carries a signature but fails against a pinned key is
     * {@code INVALID} and rejected <b>regardless</b> of this flag (a pinned key means "expect this to
     * verify"). Per-workspace / per-agent granularity is a follow-up.
     */
    private boolean requireSignedCards = false;

    /**
     * When {@code true}, discovery refuses a peer Agent Card that declares an OAuth 2.0 flow A2A v1.0
     * deprecates (Implicit or Password) with {@code A2A_CARD_SECURITY_SCHEME_INVALID} (502). Default
     * {@code false}: the card is served with an {@code x-dvara-security-warnings} list and the finding is
     * audited, so a peer still on v0.3 keeps working while it is visible that it is not v1.0-clean.
     */
    private boolean rejectDeprecatedOauthFlows = false;

    public boolean isRejectDeprecatedOauthFlows() {
        return rejectDeprecatedOauthFlows;
    }

    public void setRejectDeprecatedOauthFlows(boolean rejectDeprecatedOauthFlows) {
        this.rejectDeprecatedOauthFlows = rejectDeprecatedOauthFlows;
    }

    public long getCardTtlSeconds() {
        return cardTtlSeconds;
    }

    public void setCardTtlSeconds(long cardTtlSeconds) {
        this.cardTtlSeconds = cardTtlSeconds;
    }

    public long getCardMaxTtlSeconds() {
        return cardMaxTtlSeconds;
    }

    public void setCardMaxTtlSeconds(long cardMaxTtlSeconds) {
        this.cardMaxTtlSeconds = cardMaxTtlSeconds;
    }

    public long getCardMinTtlSeconds() {
        return cardMinTtlSeconds;
    }

    public void setCardMinTtlSeconds(long cardMinTtlSeconds) {
        this.cardMinTtlSeconds = cardMinTtlSeconds;
    }

    public long getServedCardMaxAgeSeconds() {
        return servedCardMaxAgeSeconds;
    }

    public void setServedCardMaxAgeSeconds(long servedCardMaxAgeSeconds) {
        this.servedCardMaxAgeSeconds = servedCardMaxAgeSeconds;
    }

    public int getFetchTimeoutSeconds() {
        return fetchTimeoutSeconds;
    }

    public void setFetchTimeoutSeconds(int fetchTimeoutSeconds) {
        this.fetchTimeoutSeconds = fetchTimeoutSeconds;
    }

    public boolean isRequireSignedCards() {
        return requireSignedCards;
    }

    public void setRequireSignedCards(boolean requireSignedCards) {
        this.requireSignedCards = requireSignedCards;
    }

    /** The ARD static manifest at {@code GET /a2a/.well-known/ard.json}. */
    private Ard ard = new Ard();

    public Ard getArd() {
        return ard;
    }

    public void setArd(Ard ard) {
        this.ard = ard == null ? new Ard() : ard;
    }

    /**
     * The Agentic Resource Discovery (ARD v0.91) static manifest the gateway serves for a caller's agents,
     * prefix {@code a2a.discovery.ard}. Experimental and off by default: off, the path is 404. As environment
     * variables: {@code A2A_DISCOVERY_ARD_ENABLED}, {@code A2A_DISCOVERY_ARD_PUBLISHER}.
     */
    public static class Ard {

        /** The publisher domain used when none is configured. */
        public static final String DEFAULT_PUBLISHER = "dvara.local";

        /** Serve {@code GET /a2a/.well-known/ard.json}. Default {@code false}. */
        private boolean enabled = false;

        /**
         * The publisher domain in every entry's identifier, {@code urn:air:<publisher>:<workspace>:<agentId>}: a domain
         * the operator controls, e.g. {@code agents.acme.com}. Only letters, digits, dots and hyphens; anything else is
         * replaced by a hyphen. ARD treats it as a claim until a trust manifest proves it; the gateway sends none.
         */
        private String publisher = DEFAULT_PUBLISHER;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getPublisher() {
            return publisher;
        }

        public void setPublisher(String publisher) {
            this.publisher = publisher;
        }
    }
}
