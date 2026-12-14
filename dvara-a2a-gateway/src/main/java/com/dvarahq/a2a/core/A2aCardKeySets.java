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
import com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier.KeySetAnswer;
import com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier.KeySetSource;
import com.dvarahq.gateway.core.net.EgressGuardedHttp;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.nimbusds.jose.jwk.JWKSet;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fetches the key set a peer's Agent Card signature names in its {@code jku}, for a peer the operator allowed
 * it for ({@code A2aAgent.cardKeySetFetch}). See {@code docs/adr/A2A-SERVED-CARD-SIGNING.md}.
 *
 * <p>The checks a hop's URL passes (A2A-VERSION-POLICY § 12), so a {@code jku} reaches nowhere a hop could not:
 * <ol>
 *   <li>Allowed for this agent; otherwise no source is given and the {@code jku} is never fetched.</li>
 *   <li>A plain absolute URL on the registered endpoint's scheme, host and port (default ports filled in), with no
 *       user info or fragment. Only the path may differ.</li>
 *   <li>The address check: the request is made by the {@link RegisteredUpstreamEgress} client, which refuses
 *       loopback, link-local, cloud metadata and multicast addresses at connect time.</li>
 *   <li>At most {@link #MAX_BYTES}, within the card fetch timeout, a {@code 200} that parses as a JWK Set.</li>
 * </ol>
 * A key set that was fetched is kept for {@link #TTL}. A key from it never makes a card {@code VERIFIED}
 * ({@link com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier}).
 */
public class A2aCardKeySets {

    private static final Logger log = LoggerFactory.getLogger(A2aCardKeySets.class);

    static final int MAX_BYTES = 64 * 1024;
    static final Duration TTL = Duration.ofMinutes(5);

    private final EgressGuardedHttp http;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(JWKSet keys, Instant until) {
    }

    public A2aCardKeySets(RegisteredUpstreamEgress egress, Duration timeout, Clock clock) {
        Duration t = timeout != null ? timeout : Duration.ofSeconds(5);
        this.http = (egress != null ? egress : RegisteredUpstreamEgress.STANDARD).http()
                .connectTimeout(t).readTimeout(t).build();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** The source for this agent's card checks, or null when the operator has not allowed a {@code jku} fetch. */
    public KeySetSource sourceFor(A2aAgent agent) {
        if (agent == null || !agent.isCardKeySetFetch()) {
            return null;
        }
        return jku -> fetch(agent, jku);
    }

    KeySetAnswer fetch(A2aAgent agent, String jku) {
        String refused = rejectOrigin(jku, agent.getEndpointUrl());
        if (refused != null) {
            log.info("A2A agent {}: the card signature's jku was not fetched: {}", agent.getAgentId(), refused);
            return KeySetAnswer.refused("the jku key set is not fetched: " + refused);
        }
        Cached hit = cache.get(jku);
        if (hit != null && clock.instant().isBefore(hit.until())) {
            return new KeySetAnswer(hit.keys(), null);
        }
        try (EgressGuardedHttp.Streamed answer = http.open(new HttpGet(URI.create(jku)))) {
            if (answer.status() != 200) {
                return KeySetAnswer.refused("the jku key set could not be fetched (HTTP " + answer.status() + ")");
            }
            byte[] body;
            try (InputStream in = answer.body()) {
                body = in.readNBytes(MAX_BYTES + 1);
            }
            if (body.length > MAX_BYTES) {
                return KeySetAnswer.refused("the jku key set is larger than " + MAX_BYTES + " bytes");
            }
            JWKSet keys = JWKSet.parse(new String(body, StandardCharsets.UTF_8)).toPublicJWKSet();
            cache.put(jku, new Cached(keys, clock.instant().plus(TTL)));
            return new KeySetAnswer(keys, null);
        } catch (Exception e) {
            String why = EgressGuardedHttp.refused(e)
                    ? "the jku address is refused by the egress check"
                    : "the jku key set could not be fetched (" + e.getClass().getSimpleName() + ")";
            log.info("A2A agent {}: {}", agent.getAgentId(), why);
            return KeySetAnswer.refused(why);
        }
    }

    /** The registry check of A2A-VERSION-POLICY § 12, on a {@code jku}; null when it passes. */
    static String rejectOrigin(String jku, String endpoint) {
        URI url;
        URI registered;
        try {
            url = URI.create(jku);
            registered = URI.create(endpoint);
        } catch (Exception e) {
            return "the jku is not a URL";
        }
        if (!url.isAbsolute() || url.getHost() == null || url.getRawUserInfo() != null || url.getRawFragment() != null
                || !("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))) {
            return "the jku is not a plain absolute http(s) URL";
        }
        if (!url.getScheme().equalsIgnoreCase(registered.getScheme())
                || !url.getHost().toLowerCase(Locale.ROOT).equals(String.valueOf(registered.getHost()).toLowerCase(Locale.ROOT))
                || port(url) != port(registered)) {
            return "the jku is not on the agent's registered endpoint's scheme, host and port";
        }
        return null;
    }

    private static int port(URI u) {
        return u.getPort() >= 0 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }
}
