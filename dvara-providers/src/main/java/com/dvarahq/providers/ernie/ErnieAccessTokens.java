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
package com.dvarahq.providers.ernie;

import com.dvarahq.core.exception.GatewayException;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The access token Baidu's older ERNIE API takes: a client id and client secret are exchanged at
 * {@code /oauth/2.0/token} for a token that lasts about 30 days. The token is kept, replaced an hour before it
 * expires, and fetched by one call at a time. A call the upstream answers with "token invalid" or "token
 * expired" drops it, so the next call fetches a new one.
 */
public class ErnieAccessTokens {

    private static final Logger log = LoggerFactory.getLogger(ErnieAccessTokens.class);

    /** How long before expiry a token is replaced. */
    static final Duration REFRESH_BEFORE_EXPIRY = Duration.ofHours(1);
    /** A token answer with no expiry is taken to last this long. */
    static final Duration DEFAULT_LIFETIME = Duration.ofDays(1);
    private static final int REASON_LIMIT = 300;

    /** A token and when it expires. {@code toString} never shows the token. */
    public record AccessToken(String value, Instant expiresAt) {
        @Override
        public String toString() {
            return "AccessToken[expiresAt=" + expiresAt + "]";
        }
    }

    private final RestClient http;
    private final String clientId;
    private final Supplier<String> clientSecret;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile AccessToken token;

    /**
     * @param http         a client whose base URL is the token host, for example {@code https://aip.baidubce.com}
     * @param clientId     the application's API key (client id)
     * @param clientSecret the application's secret key, read only when a token has to be fetched
     */
    public ErnieAccessTokens(RestClient http, String clientId, Supplier<String> clientSecret) {
        this(http, clientId, clientSecret, Clock.systemUTC());
    }

    ErnieAccessTokens(RestClient http, String clientId, Supplier<String> clientSecret, Clock clock) {
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException("ERNIE: the access-token mode needs a client id");
        }
        this.http = http;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.clock = clock;
    }

    /** The kept token while it is fresh, else a new one. */
    public AccessToken token() {
        AccessToken kept = token;
        if (fresh(kept)) {
            return kept;
        }
        lock.lock();
        try {
            kept = token;
            if (fresh(kept)) {
                return kept;
            }
            try {
                AccessToken fetched = fetch();
                token = fetched;
                return fetched;
            } catch (RuntimeException e) {
                if (kept != null && clock.instant().isBefore(kept.expiresAt())) {
                    log.warn("Could not refresh the ERNIE access token; using the current one until it expires at "
                            + "{}: {}", kept.expiresAt(), e.getMessage());
                    return kept;
                }
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Drops this token if it is still the kept one, so the next call fetches a new one. */
    public void invalidate(AccessToken rejected) {
        lock.lock();
        try {
            if (token != null && rejected != null && token.value().equals(rejected.value())) {
                token = null;
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean fresh(AccessToken t) {
        return t != null && clock.instant().isBefore(t.expiresAt().minus(REFRESH_BEFORE_EXPIRY));
    }

    AccessToken fetch() {
        String secret = clientSecret.get();
        if (secret == null || secret.isBlank()) {
            throw new GatewayException("CREDENTIAL_NOT_FOUND", "ERNIE: the access-token mode has no client secret");
        }
        JsonNode answer;
        try {
            answer = http.post()
                    .uri(u -> u.path("/oauth/2.0/token")
                            .queryParam("grant_type", "client_credentials")
                            .queryParam("client_id", clientId)
                            .queryParam("client_secret", secret)
                            .build())
                    .retrieve()
                    .onStatus(s -> s.isError(), (req, res) -> {
                        throw GatewayException.upstream(res.getStatusCode().value(),
                                "ERNIE token request failed with status " + res.getStatusCode().value());
                    })
                    .body(JsonNode.class);
        } catch (RestClientException e) {
            throw new GatewayException("PROVIDER_ERROR", "ERNIE token request failed: " + e.getMessage(), e);
        }
        if (answer == null) {
            throw new GatewayException("PROVIDER_ERROR", "ERNIE token request returned no body");
        }
        String value = answer.path("access_token").asText("");
        if (value.isBlank()) {
            String reason = answer.path("error_description").asText(answer.path("error").asText("no access_token"));
            throw new GatewayException("PROVIDER_ERROR", "ERNIE token request was refused: "
                    + (reason.length() > REASON_LIMIT ? reason.substring(0, REASON_LIMIT) : reason));
        }
        long seconds = answer.path("expires_in").asLong(0);
        Duration lifetime = seconds > 0 ? Duration.ofSeconds(seconds) : DEFAULT_LIFETIME;
        return new AccessToken(value, clock.instant().plus(lifetime));
    }
}
