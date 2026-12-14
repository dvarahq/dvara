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
package com.dvarahq.providers.databricks;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * OAuth machine-to-machine sign-in to a Databricks workspace: a service principal's client id and secret are
 * exchanged at the workspace's {@code /oidc/v1/token} for a short-lived access token, scope {@code all-apis}. A token
 * is kept until five minutes before it expires, one per secret holder (the install, or a workspace with its own
 * secret), and fetched by one call at a time.
 */
public class DatabricksOAuthTokens {

    static final Duration REFRESH_BEFORE_EXPIRY = Duration.ofMinutes(5);
    static final Duration DEFAULT_LIFETIME = Duration.ofHours(1);
    private static final int REASON_LIMIT = 300;

    /** A token and when it stops being accepted. Its {@code toString} leaves the value out. */
    public record AccessToken(String value, Instant expiresAt) {
        @Override
        public String toString() {
            return "AccessToken[expiresAt=" + expiresAt + "]";
        }
    }

    private final RestClient http;
    private final String tokenUrl;
    private final String clientId;
    private final Function<String, String> clientSecret;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, AccessToken> tokens = new ConcurrentHashMap<>();

    /**
     * @param http         a client for absolute URLs, with no base URL of its own
     * @param workspaceUrl the workspace, for example {@code https://adb-123.4.azuredatabricks.net}
     * @param clientSecret the service principal's secret for a workspace id, or for {@code null}: the install's
     */
    public DatabricksOAuthTokens(RestClient http, String workspaceUrl, String clientId,
                                 Function<String, String> clientSecret) {
        this(http, workspaceUrl, clientId, clientSecret, Clock.systemUTC());
    }

    DatabricksOAuthTokens(RestClient http, String workspaceUrl, String clientId, Function<String, String> clientSecret,
                          Clock clock) {
        if (workspaceUrl == null || workspaceUrl.isBlank() || clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException("Databricks OAuth needs the workspace URL and a client id.");
        }
        this.http = http;
        this.tokenUrl = workspaceUrl.replaceAll("/+$", "") + "/oidc/v1/token";
        this.clientId = clientId.trim();
        this.clientSecret = clientSecret;
        this.clock = clock;
    }

    public String clientId() {
        return clientId;
    }

    /** A token for the secret holder: the cached one while fresh, else a new one. */
    public AccessToken token(String workspaceId) {
        String key = workspaceId == null ? "" : workspaceId;
        AccessToken cached = tokens.get(key);
        if (fresh(cached)) {
            return cached;
        }
        lock.lock();
        try {
            cached = tokens.get(key);
            if (fresh(cached)) {
                return cached;
            }
            AccessToken fetched = fetch(clientSecret.apply(workspaceId));
            tokens.put(key, fetched);
            return fetched;
        } finally {
            lock.unlock();
        }
    }

    private boolean fresh(AccessToken token) {
        return token != null && clock.instant().plus(REFRESH_BEFORE_EXPIRY).isBefore(token.expiresAt());
    }

    private AccessToken fetch(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new GatewayException("PROVIDER_ERROR", "Databricks: no client secret is set for OAuth sign-in");
        }
        String basic = Base64.getEncoder().encodeToString((clientId + ":" + secret).getBytes(StandardCharsets.UTF_8));
        String body = http.post()
                .uri(tokenUrl)
                .header("Authorization", "Basic " + basic)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body("grant_type=client_credentials&scope=all-apis")
                .retrieve()
                .onStatus(s -> s.isError(), (req, res) -> {
                    throw refused(res.getStatusCode().value(), new String(res.getBody().readNBytes(8192),
                            StandardCharsets.UTF_8));
                })
                .body(String.class);
        try {
            JsonNode json = JsonMapper.instance().readTree(body);
            String value = json.path("access_token").asText(null);
            if (value == null || value.isBlank()) {
                throw new GatewayException("PROVIDER_ERROR", "Databricks: the token endpoint returned no access_token");
            }
            long seconds = json.path("expires_in").asLong(0);
            Duration lifetime = seconds > 0 ? Duration.ofSeconds(seconds) : DEFAULT_LIFETIME;
            return new AccessToken(value, clock.instant().plus(lifetime));
        } catch (GatewayException e) {
            throw e;
        } catch (Exception e) {
            throw new GatewayException("PROVIDER_ERROR", "Databricks: the token endpoint's answer could not be read");
        }
    }

    private static GatewayException refused(int status, String body) {
        String reason = "";
        try {
            JsonNode json = JsonMapper.instance().readTree(body);
            String error = json.path("error").asText(null);
            String description = json.path("error_description").asText(null);
            reason = error == null ? "" : ": " + error + (description == null ? "" : ": " + description);
        } catch (Exception ignored) {
            // No readable reason; the status still says what happened.
        }
        reason = reason.replaceAll("\\p{Cntrl}+", " ");
        if (reason.length() > REASON_LIMIT) {
            reason = reason.substring(0, REASON_LIMIT) + "…";
        }
        return new GatewayException("PROVIDER_ERROR",
                "Databricks: the workspace refused the OAuth token request with " + status + reason);
    }
}
