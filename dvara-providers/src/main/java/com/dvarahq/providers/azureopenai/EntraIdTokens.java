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
package com.dvarahq.providers.azureopenai;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Microsoft Entra ID access tokens for Azure OpenAI, so the gateway calls Azure OpenAI with its Azure identity instead
 * of a stored {@code api-key}.
 *
 * <p>Three ways to get a token, all for the Cognitive Services scope:
 * <ul>
 *   <li><b>Managed identity.</b> The identity Azure attaches to the VM, container or app. On App Service and Container
 *       Apps the token comes from {@code IDENTITY_ENDPOINT} with {@code IDENTITY_HEADER}; elsewhere from the instance
 *       metadata service. A client id picks a user-assigned identity.</li>
 *   <li><b>Workload identity.</b> On Kubernetes: the federated token in {@code AZURE_FEDERATED_TOKEN_FILE} is traded
 *       at Entra ID for an access token, read again on each refresh since the platform rotates it.</li>
 *   <li><b>Client secret.</b> A service principal's tenant, client id and secret.</li>
 * </ul>
 *
 * <p>The token is kept and replaced {@link #REFRESH_BEFORE_EXPIRY} before it expires. Only one call fetches a new
 * one while the others wait for it, so no request pays for a fetch while a token is fresh. When fetching fails and
 * the old token has not expired yet, the old one is used and the failure is logged.
 *
 * <p>Tokens, secrets and the federated token are never logged and never put in an error message.
 */
public class EntraIdTokens {

    private static final Logger log = LoggerFactory.getLogger(EntraIdTokens.class);

    /** The scope Azure OpenAI takes. */
    public static final String SCOPE = "https://cognitiveservices.azure.com/.default";
    /** The same, as the resource the managed identity endpoints take. */
    static final String RESOURCE = "https://cognitiveservices.azure.com";
    static final String DEFAULT_IMDS_URL = "http://169.254.169.254/metadata/identity/oauth2/token";
    static final String DEFAULT_AUTHORITY_HOST = "https://login.microsoftonline.com/";
    static final String CLIENT_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
    /** How long before expiry a token is replaced. */
    static final Duration REFRESH_BEFORE_EXPIRY = Duration.ofMinutes(5);
    /** A token answer with no expiry is taken to last this long. */
    static final Duration DEFAULT_LIFETIME = Duration.ofHours(1);
    private static final int REASON_LIMIT = 300;

    /** How the gateway signs in. */
    public enum Mode {
        MANAGED_IDENTITY, WORKLOAD_IDENTITY, CLIENT_SECRET;

        /** {@code managed-identity}, {@code workload-identity} or {@code client-secret}; blank means managed identity. */
        public static Mode parse(String value) {
            if (value == null || value.isBlank()) {
                return MANAGED_IDENTITY;
            }
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Azure OpenAI: unknown Entra ID mode '" + value
                        + "'; use managed-identity, workload-identity or client-secret");
            }
        }
    }

    /**
     * Where and as whom to sign in.
     *
     * @param mode               how
     * @param clientId           the identity's client id: a user-assigned managed identity, the workload identity's
     *                           application or the service principal; blank for a system-assigned managed identity
     * @param tenantId           the Entra ID tenant, for workload identity and client secret
     * @param authorityHost      Entra ID's sign-in host, for a sovereign cloud; blank means the public cloud
     * @param federatedTokenFile the workload identity's token file
     * @param identityEndpoint   App Service and Container Apps' managed identity endpoint; blank means the instance
     *                           metadata service
     * @param identityHeader     the header value that endpoint takes
     * @param imdsUrl            the instance metadata service's token URL; blank means Azure's
     */
    public record Settings(Mode mode, String clientId, String tenantId, String authorityHost, String federatedTokenFile,
                           String identityEndpoint, String identityHeader, String imdsUrl) {

        /**
         * Settings from the configured values, with the standard Azure environment variables filling what is not
         * configured: {@code AZURE_CLIENT_ID}, {@code AZURE_TENANT_ID}, {@code AZURE_AUTHORITY_HOST},
         * {@code AZURE_FEDERATED_TOKEN_FILE}, {@code IDENTITY_ENDPOINT} and {@code IDENTITY_HEADER}.
         */
        public static Settings of(Mode mode, String clientId, String tenantId, Function<String, String> env) {
            String client = or(clientId, mode == Mode.MANAGED_IDENTITY ? null : env.apply("AZURE_CLIENT_ID"));
            return new Settings(mode, client, or(tenantId, env.apply("AZURE_TENANT_ID")),
                    env.apply("AZURE_AUTHORITY_HOST"), env.apply("AZURE_FEDERATED_TOKEN_FILE"),
                    env.apply("IDENTITY_ENDPOINT"), env.apply("IDENTITY_HEADER"), null);
        }

        /** Refuses settings the mode cannot sign in with, so a mistake shows at start-up, not on the first call. */
        public Settings validated() {
            switch (mode) {
                case WORKLOAD_IDENTITY -> {
                    require(clientId, "a client id (AZURE_CLIENT_ID)");
                    require(tenantId, "a tenant id (AZURE_TENANT_ID)");
                    require(federatedTokenFile, "a federated token file (AZURE_FEDERATED_TOKEN_FILE)");
                }
                case CLIENT_SECRET -> {
                    require(clientId, "a client id");
                    require(tenantId, "a tenant id");
                }
                case MANAGED_IDENTITY -> { }
            }
            return this;
        }

        private void require(String value, String what) {
            if (blank(value)) {
                throw new IllegalArgumentException("Azure OpenAI: Entra ID " + mode.name().toLowerCase(Locale.ROOT)
                        .replace('_', '-') + " needs " + what);
            }
        }

        @Override
        public String toString() {
            return "Settings[mode=" + mode + ", clientId=" + clientId + ", tenantId=" + tenantId + "]";
        }
    }

    /** An access token and when it expires. {@code toString} never shows the token. */
    public record AccessToken(String value, Instant expiresAt) {
        @Override
        public String toString() {
            return "AccessToken[expiresAt=" + expiresAt + "]";
        }
    }

    private final RestClient http;
    private final Settings settings;
    private final Supplier<String> clientSecret;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile AccessToken token;

    /**
     * @param http         a client for absolute URLs, with no base URL of its own
     * @param clientSecret read only in client-secret mode, when a token has to be fetched
     */
    public EntraIdTokens(RestClient http, Settings settings, Supplier<String> clientSecret) {
        this(http, settings, clientSecret, Clock.systemUTC());
    }

    EntraIdTokens(RestClient http, Settings settings, Supplier<String> clientSecret, Clock clock) {
        this.http = http;
        this.settings = settings.validated();
        this.clientSecret = clientSecret;
        this.clock = clock;
    }

    public Settings settings() {
        return settings;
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
                    log.warn("Could not refresh the Azure OpenAI Entra ID token; using the current one until it "
                            + "expires at {}: {}", kept.expiresAt(), e.getMessage());
                    return kept;
                }
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean fresh(AccessToken t) {
        return t != null && clock.instant().isBefore(t.expiresAt().minus(REFRESH_BEFORE_EXPIRY));
    }

    AccessToken fetch() {
        return switch (settings.mode()) {
            case MANAGED_IDENTITY -> blank(settings.identityEndpoint()) || blank(settings.identityHeader())
                    ? fromMetadataService() : fromIdentityEndpoint();
            case WORKLOAD_IDENTITY -> {
                MultiValueMap<String, String> form = clientCredentials();
                form.add("client_assertion_type", CLIENT_ASSERTION_TYPE);
                form.add("client_assertion", federatedToken());
                yield exchange(form);
            }
            case CLIENT_SECRET -> {
                String secret = clientSecret.get();
                if (blank(secret)) {
                    throw new GatewayException("CREDENTIAL_NOT_FOUND",
                            "Azure OpenAI: Entra ID client-secret mode has no client secret");
                }
                MultiValueMap<String, String> form = clientCredentials();
                form.add("client_secret", secret);
                yield exchange(form);
            }
        };
    }

    private MultiValueMap<String, String> clientCredentials() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("client_id", settings.clientId());
        form.add("scope", SCOPE);
        return form;
    }

    /** Read on each fetch: Kubernetes replaces the file before the token in it expires. */
    private String federatedToken() {
        try {
            String text = Files.readString(Path.of(settings.federatedTokenFile()), StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) {
                throw new GatewayException("CREDENTIAL_NOT_FOUND", "Azure OpenAI: the federated token file is empty");
            }
            return text;
        } catch (IOException e) {
            throw new GatewayException("CREDENTIAL_NOT_FOUND",
                    "Azure OpenAI: could not read the federated token file (" + e.getClass().getSimpleName() + ")");
        }
    }

    String tokenUrl() {
        String host = blank(settings.authorityHost()) ? DEFAULT_AUTHORITY_HOST : settings.authorityHost().trim();
        return (host.endsWith("/") ? host : host + "/") + settings.tenantId().trim() + "/oauth2/v2.0/token";
    }

    private AccessToken exchange(MultiValueMap<String, String> form) {
        try {
            String answer = http.post()
                    .uri(tokenUrl())
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .onStatus(status -> status.isError(), (req, res) -> {
                        throw refused("Entra ID", res);
                    })
                    .body(String.class);
            return read(answer, "Entra ID");
        } catch (RestClientException e) {
            throw new GatewayException("PROVIDER_ERROR",
                    "Azure OpenAI: could not reach Entra ID (" + e.getClass().getSimpleName() + ")");
        }
    }

    private AccessToken fromMetadataService() {
        UriComponentsBuilder uri = UriComponentsBuilder
                .fromUriString(blank(settings.imdsUrl()) ? DEFAULT_IMDS_URL : settings.imdsUrl())
                .queryParam("api-version", "2018-02-01")
                .queryParam("resource", RESOURCE);
        if (!blank(settings.clientId())) {
            uri.queryParam("client_id", settings.clientId());
        }
        try {
            String answer = http.get()
                    .uri(uri.build().toUri())
                    .header("Metadata", "true")
                    .retrieve()
                    .onStatus(status -> status.isError(), (req, res) -> {
                        throw refused("The instance metadata service", res);
                    })
                    .body(String.class);
            return read(answer, "The instance metadata service");
        } catch (RestClientException e) {
            throw new GatewayException("CREDENTIAL_NOT_FOUND", "Azure OpenAI: no managed identity found (the "
                    + "instance metadata service could not be reached). Run on Azure with a managed identity, or "
                    + "choose workload-identity or client-secret");
        }
    }

    private AccessToken fromIdentityEndpoint() {
        UriComponentsBuilder uri = UriComponentsBuilder.fromUriString(settings.identityEndpoint())
                .queryParam("api-version", "2019-08-01")
                .queryParam("resource", RESOURCE);
        if (!blank(settings.clientId())) {
            uri.queryParam("client_id", settings.clientId());
        }
        try {
            String answer = http.get()
                    .uri(uri.build().toUri())
                    .header("X-IDENTITY-HEADER", settings.identityHeader())
                    .retrieve()
                    .onStatus(status -> status.isError(), (req, res) -> {
                        throw refused("The managed identity endpoint", res);
                    })
                    .body(String.class);
            return read(answer, "The managed identity endpoint");
        } catch (RestClientException e) {
            throw new GatewayException("CREDENTIAL_NOT_FOUND", "Azure OpenAI: the managed identity endpoint "
                    + "could not be reached (" + e.getClass().getSimpleName() + ")");
        }
    }

    /**
     * Reads the token. Entra ID answers {@code expires_in} in seconds; the managed identity endpoints answer it too,
     * as text, and {@code expires_on} as epoch seconds, which wins when present.
     */
    private AccessToken read(String text, String source) {
        JsonNode answer;
        try {
            answer = text == null ? null : JsonMapper.instance().readTree(text);
        } catch (IOException e) {
            answer = null;
        }
        JsonNode value = answer == null ? null : answer.get("access_token");
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new GatewayException("PROVIDER_ERROR", "Azure OpenAI: " + source + " answered with no access_token");
        }
        Instant now = clock.instant();
        Long expiresOn = seconds(answer.get("expires_on"));
        Long expiresIn = seconds(answer.get("expires_in"));
        Instant expiresAt = expiresOn != null && expiresOn > now.getEpochSecond() ? Instant.ofEpochSecond(expiresOn)
                : expiresIn != null && expiresIn > 0 ? now.plusSeconds(expiresIn) : now.plus(DEFAULT_LIFETIME);
        return new AccessToken(value.asText(), expiresAt);
    }

    private static Long seconds(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.canConvertToLong() && node.isNumber()) {
            return node.asLong();
        }
        try {
            return Long.parseLong(node.asText().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Entra ID's {@code error} and {@code error_description} are kept: they say what is wrong, and carry no secret. */
    private static GatewayException refused(String source, ClientHttpResponse res) {
        int status;
        try {
            status = res.getStatusCode().value();
        } catch (IOException e) {
            status = -1;
        }
        String reason = "";
        try (InputStream in = res.getBody()) {
            JsonNode body = JsonMapper.instance().readTree(in.readNBytes(8192));
            if (body != null) {
                String error = body.path("error").isTextual() ? body.path("error").asText() : null;
                String description = body.path("error_description").asText(null);
                reason = error == null ? "" : ": " + error + (description == null ? "" : ": " + description);
            }
        } catch (IOException | RuntimeException ignored) {
            // No readable reason; the status still says what happened.
        }
        reason = reason.replaceAll("\\p{Cntrl}+", " ");
        if (reason.length() > REASON_LIMIT) {
            reason = reason.substring(0, REASON_LIMIT) + "…";
        }
        String message = "Azure OpenAI: " + source + " refused the access-token request with " + status + reason;
        log.warn(message);
        return new GatewayException("PROVIDER_ERROR", message);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String or(String value, String fallback) {
        return blank(value) ? fallback : value.trim();
    }
}
