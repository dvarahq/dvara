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

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.apikey.ApiKeyValidity;

import java.util.Optional;

/**
 * Resolves a caller's DVARA API key to its {@link ApiKey} (and thus workspace) for the A2A plane.
 * Shared by {@code A2aAuthFilter} (the hop chain, order 100) and {@code DefaultA2aDiscoveryService}
 * so both authenticate identically. Throws {@link GatewayException} with the A2A auth codes;
 * callers map that to their surface (the filter → an {@code A2aResponse} error, the controller →
 * the {@code A2aExceptionHandler}).
 */
public class A2aCallerAuthenticator {

    private final ApiKeyRepository apiKeyRepository;

    /** Where a revoked key is recorded, as {@code API_KEY_REVOKED_BLOCK}. Null records nothing. */
    private com.dvarahq.core.audit.AuditWriter auditWriter;

    public A2aCallerAuthenticator(ApiKeyRepository apiKeyRepository) {
        this.apiKeyRepository = apiKeyRepository;
    }

    public A2aCallerAuthenticator(ApiKeyRepository apiKeyRepository, com.dvarahq.core.audit.AuditWriter auditWriter) {
        this.apiKeyRepository = apiKeyRepository;
        this.auditWriter = auditWriter;
    }

    public void setAuditWriter(com.dvarahq.core.audit.AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /**
     * @throws GatewayException {@code A2A_AUTH_REQUIRED} (missing), {@code A2A_AUTH_INVALID}
     *                          (unknown), {@code A2A_AUTH_REVOKED} (non-ACTIVE) or {@code A2A_AUTH_EXPIRED}
     *                          (past its expiry)
     */
    /** The service-token check; null accepts none. */
    private com.dvarahq.gateway.core.auth.ServiceTokenVerifier serviceTokens;

    public void setServiceTokens(com.dvarahq.gateway.core.auth.ServiceTokenVerifier serviceTokens) {
        this.serviceTokens = serviceTokens;
    }

    /**
     * Who called: the API key, or (C-AUTH) a service token with a stand-in key for it — the token's workspace and
     * scopes, named {@code service:<sub>}, with an id of {@value #SERVICE_KEY_PREFIX} and the subject, so everything
     * that reads a key (audit, allowed users' {@code apiKeys}, budgets) reads it.
     *
     * @param service the service token's caller; null for an API key
     */
    public record Caller(ApiKey key, com.dvarahq.gateway.core.auth.ServiceTokenVerifier.ServiceCaller service,
                         com.dvarahq.gateway.core.auth.UserTokenVerifier.VerifiedUser user) {
        public Caller(ApiKey key, com.dvarahq.gateway.core.auth.ServiceTokenVerifier.ServiceCaller service) {
            this(key, service, null);
        }
    }

    /** The id prefix of a signed-in user's stand-in key. */
    public static final String USER_KEY_PREFIX = "user:";

    /** The check of a user's token from a trusted identity provider; null accepts none as the caller. */
    private com.dvarahq.gateway.core.auth.UserTokenVerifier userTokens;

    public void setUserTokens(com.dvarahq.gateway.core.auth.UserTokenVerifier userTokens) {
        this.userTokens = userTokens;
    }

    /** The id prefix of a service token's stand-in key. */
    public static final String SERVICE_KEY_PREFIX = "service:";

    /** As {@link #authenticate}, telling a service token apart. */
    public Caller authenticateCaller(String rawKey) {
        if (rawKey != null && serviceTokens != null
                && com.dvarahq.gateway.core.auth.jwt.SignedJwtVerifier.looksLikeJwt(rawKey.trim())) {
            var outcome = serviceTokens.check(rawKey.trim());
            if (outcome instanceof com.dvarahq.gateway.core.auth.ServiceTokenVerifier.Refused refused) {
                throw new Refusal("A2A_AUTH_INVALID", refused.reason(), tokenReason(refused.reason()),
                        SERVICE_TOKEN, rawKey.trim());
            }
            if (outcome instanceof com.dvarahq.gateway.core.auth.ServiceTokenVerifier.Service service) {
                var s = service.caller();
                ApiKey standIn = ApiKey.builder()
                        .id(SERVICE_KEY_PREFIX + s.subject())
                        .workspaceId(s.workspaceId())
                        .name(s.principal())
                        .scopes(standInScopes(s.scopes()))
                        .status(com.dvarahq.core.apikey.ApiKeyStatus.ACTIVE)
                        .build();
                return new Caller(standIn, s);
            }
        }
        if (rawKey != null && userTokens != null
                && com.dvarahq.gateway.core.auth.jwt.SignedJwtVerifier.looksLikeJwt(rawKey.trim())) {
            Caller user = signedIn(rawKey.trim());
            if (user != null) {
                return user;
            }
        }
        return new Caller(authenticate(rawKey), null);
    }

    /**
     * A user signed in at a trusted identity provider, calling with its own token instead of an API key. The
     * token's workspace (its issuer's bound workspace, or its workspace claim) is the caller's; a token that names none
     * is refused. Null when the token is no user's token at all, so the API-key check decides.
     */
    private Caller signedIn(String token) {
        var outcome = userTokens.check(token);
        if (outcome instanceof com.dvarahq.gateway.core.auth.UserTokenVerifier.WrongAudience wrong) {
            throw new Refusal("A2A_AUTH_INVALID", "The token is not for this gateway's agents: " + wrong.reason(),
                    A2aAuthRefusals.WRONG_AUDIENCE, BEARER_TOKEN, token);
        }
        if (!(outcome instanceof com.dvarahq.gateway.core.auth.UserTokenVerifier.Verified verified)) {
            return null;
        }
        var user = verified.user();
        if (user.workspaceId() == null || user.workspaceId().isBlank()) {
            throw new Refusal("A2A_AUTH_INVALID", "The token names no workspace", A2aAuthRefusals.NO_WORKSPACE,
                    BEARER_TOKEN, token);
        }
        ApiKey standIn = ApiKey.builder()
                .id(USER_KEY_PREFIX + user.subject())
                .workspaceId(user.workspaceId())
                .name(user.email() != null && !user.email().isBlank() ? user.email() : user.subject())
                .scopes(java.util.List.of(com.dvarahq.gateway.core.apikey.PlaneApiKeyScope.A2A_SEND.value(),
                        com.dvarahq.gateway.core.apikey.PlaneApiKeyScope.A2A_READ.value()))
                .status(com.dvarahq.core.apikey.ApiKeyStatus.ACTIVE)
                .build();
        return new Caller(standIn, null, user);
    }

    /**
     * A service token's scopes on its stand-in key: as granted, plus plain {@code a2a:send} when only narrow
     * {@code a2a:send:<agent>} ones are, so a doorway's operation check passes and the target is checked against the
     * narrow ones ({@link com.dvarahq.gateway.core.auth.NarrowScopes#allowsAgent}). An empty list is never sent:
     * a service token with no scope may do nothing a scope governs.
     */
    static java.util.List<String> standInScopes(java.util.List<String> scopes) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>(scopes);
        if (com.dvarahq.gateway.core.auth.NarrowScopes.narrows(scopes,
                com.dvarahq.gateway.core.auth.NarrowScopes.A2A_SEND_PREFIX)) {
            out.add("a2a:send");
        }
        if (com.dvarahq.gateway.core.auth.NarrowScopes.narrows(scopes,
                com.dvarahq.gateway.core.auth.NarrowScopes.MCP_CALL_PREFIX)) {
            out.add("mcp:call");
        }
        if (out.isEmpty()) {
            out.add("none");   // a key with no scopes is unrestricted; a token with none is not
        }
        return java.util.List.copyOf(out);
    }

    public ApiKey authenticate(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new Refusal("A2A_AUTH_REQUIRED", "Bearer API key required", A2aAuthRefusals.MISSING, null, null);
        }
        Optional<ApiKey> found = apiKeyRepository.findByKeyHash(ApiKeyGenerator.hash(rawKey));
        if (found.isEmpty()) {
            boolean jwt = com.dvarahq.gateway.core.auth.jwt.SignedJwtVerifier.looksLikeJwt(rawKey.trim());
            throw new Refusal("A2A_AUTH_INVALID", "Invalid API key", A2aAuthRefusals.UNKNOWN,
                    jwt ? BEARER_TOKEN : API_KEY, rawKey.trim());
        }
        ApiKey apiKey = found.get();
        // The rule /v1 uses, from one place, so the planes cannot drift apart again.
        switch (ApiKeyValidity.of(apiKey)) {
            case REVOKED -> {
                // Recorded, as /v1 records it. A key revoked on the revocation list reads as revoked here too.
                com.dvarahq.gateway.core.apikey.RevokedKeyRefusal.record(auditWriter, "a2a", "A2A_AUTH_REVOKED", apiKey);
                throw new GatewayException("A2A_AUTH_REVOKED", "API key has been revoked");
            }
            case EXPIRED -> {
                com.dvarahq.gateway.core.apikey.ExpiredKeyRefusal.record(auditWriter, "a2a", "A2A_AUTH_EXPIRED", apiKey);
                throw new GatewayException("A2A_AUTH_EXPIRED", "API key has expired");
            }
            case VALID -> { }
        }
        return apiKey;
    }

    /** {@code auth_method} of a refusal: an API key. */
    public static final String API_KEY = "api_key";
    /** {@code auth_method} of a refusal: a token that claims to be a service token. */
    public static final String SERVICE_TOKEN = "service_token";
    /** {@code auth_method} of a refusal: a token that is neither a service token nor a known key. */
    public static final String BEARER_TOKEN = "bearer_token";

    /**
     * A caller credential refused for what it is (none, unknown, a refused service token), with what the audit
     * may name. A revoked or expired key is a plain {@link GatewayException}: it is recorded as
     * {@code API_KEY_REVOKED_BLOCK} or {@code API_KEY_EXPIRED_BLOCK} already.
     */
    public static final class Refusal extends GatewayException {

        private final String reason;
        private final String authMethod;
        private final String fingerprint;
        private final String tokenJti;
        private final String tokenClientId;

        Refusal(String code, String message, String reason, String authMethod, String credential) {
            super(code, message);
            this.reason = reason;
            this.authMethod = authMethod;
            this.fingerprint = credential == null ? null : com.dvarahq.a2a.core.audit.A2aAuditEvents.fingerprint(credential);
            String jti = null;
            String clientId = null;
            if (credential != null && com.dvarahq.gateway.core.auth.jwt.SignedJwtVerifier.looksLikeJwt(credential)) {
                // Unverified: the refused token's own claims, read only to name it. Never trusted for a workspace.
                try {
                    var claims = com.nimbusds.jwt.SignedJWT.parse(credential).getJWTClaimsSet();
                    jti = identifier(claims.getJWTID());
                    Object client = claims.getClaim("client_id");
                    if (client == null) {
                        client = claims.getClaim("azp");
                    }
                    clientId = client instanceof String c ? identifier(c) : null;
                } catch (Exception unreadable) {
                    // A token that does not parse is named by its fingerprint alone.
                }
            }
            this.tokenJti = jti;
            this.tokenClientId = clientId;
        }

        /** One of the {@link A2aAuthRefusals} reasons. */
        public String reason() {
            return reason;
        }

        /** {@link #API_KEY}, {@link #SERVICE_TOKEN}, {@link #BEARER_TOKEN}, or null when nothing was sent. */
        public String authMethod() {
            return authMethod;
        }

        /** {@code sha256:} and 12 hex digits of the credential; null when nothing was sent. */
        public String fingerprint() {
            return fingerprint;
        }

        /** The refused token's {@code jti}, unverified; null for none. */
        public String tokenJti() {
            return tokenJti;
        }

        /** The refused token's {@code client_id} or {@code azp}, unverified; null for none. */
        public String tokenClientId() {
            return tokenClientId;
        }
    }

    /** A claim fit to record: printable identifier characters, at most 128. Else null. */
    static String identifier(String value) {
        if (value == null || value.isBlank() || value.length() > 128 || !value.matches("[A-Za-z0-9._:@/+=-]+")) {
            return null;
        }
        return value;
    }

    /**
     * The reason of a refused service token, from the verifier's sentence. The sentences are the verifier's own
     * ({@code McpServiceTokenVerifier}); one it does not name is {@link A2aAuthRefusals#INVALID}.
     */
    static String tokenReason(String sentence) {
        String s = sentence == null ? "" : sentence.toLowerCase(java.util.Locale.ROOT);
        if (s.contains("not issued for this gateway")) {
            return A2aAuthRefusals.WRONG_AUDIENCE;
        }
        if (s.contains("names no workspace")) {
            return A2aAuthRefusals.NO_WORKSPACE;
        }
        if (s.contains("service-tokens is off")) {
            return A2aAuthRefusals.ISSUER_NOT_ACCEPTED;
        }
        if (s.contains("expired")) {
            return A2aAuthRefusals.EXPIRED;
        }
        return A2aAuthRefusals.INVALID;
    }
}
