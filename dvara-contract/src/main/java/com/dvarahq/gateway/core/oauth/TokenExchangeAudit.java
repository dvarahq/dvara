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
package com.dvarahq.gateway.core.oauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * what a call's token exchange is recorded as: never a token, only fingerprints and the settings and claims that
 * say who acted for whom, toward which upstream. The field names follow the RFC 8693 mapping in the delegation design
 * (doc 18 section 16.3), so a later bridge reads the same fields: {@code subject} is the root of authority,
 * {@code actor} the party acting, {@code audience} the upstream.
 *
 * @param subjectTokenFingerprint the caller's token, as {@link #fingerprint}
 * @param issuedTokenFingerprint  the token the authorization server issued, as {@link #fingerprint}
 * @param subject                 the caller's {@code sub}, only when the gateway verified the caller's token itself
 *                                (an MCP OAuth caller); null otherwise, never read from a token nobody verified
 * @param actorClientId           the client id the gateway authenticated as
 * @param actorSubject            the issued JWT's {@code act.sub}, or null (opaque token, or none)
 * @param audience                the {@code audience} asked for, or null
 * @param resource                the {@code resource} asked for, or null
 * @param scopesRequested         the scopes asked for, or empty
 * @param scopesGranted           the scopes the answer named, or null when it named none
 * @param issuedTokenType         the answer's {@code issued_token_type}
 * @param tokenFormat             {@code jwt} when the issued token could be read as one, {@code opaque} otherwise
 * @param expiresAt               when the gateway stops using the issued token
 * @param cached                  whether the token came from this pod's memory rather than the token endpoint just now
 */
public record TokenExchangeAudit(String subjectTokenFingerprint, String issuedTokenFingerprint, String subject,
                                 String actorClientId, String actorSubject, String audience, String resource,
                                 List<String> scopesRequested, List<String> scopesGranted, String issuedTokenType,
                                 String tokenFormat, Instant expiresAt, boolean cached) {

    /** {@code delegation_mode} of a call whose token was exchanged. */
    public static final String EXCHANGE = "exchange";

    /** {@code delegation_mode} of a call that sent the caller's own token, by the operator's explicit choice. */
    public static final String PASSTHROUGH = "passthrough";

    /** The same record with {@code subject} set: the caller's verified {@code sub}. */
    public TokenExchangeAudit withSubject(String verifiedSubject) {
        return new TokenExchangeAudit(subjectTokenFingerprint, issuedTokenFingerprint, verifiedSubject, actorClientId,
                actorSubject, audience, resource, scopesRequested, scopesGranted, issuedTokenType, tokenFormat,
                expiresAt, cached);
    }

    /** The scopes a record row keeps: the granted ones when the answer named them, else the ones asked for. */
    public List<String> recordedScopes() {
        List<String> scopes = scopesGranted != null ? scopesGranted : scopesRequested;
        return scopes == null || scopes.isEmpty() ? null : scopes;
    }

    /** Writes the record's fields into an audit payload. Never a token. */
    public void putOnAudit(Map<String, Object> payload) {
        payload.put("delegation_mode", EXCHANGE);
        payload.put("subject_token_fingerprint", subjectTokenFingerprint);
        payload.put("issued_token_fingerprint", issuedTokenFingerprint);
        if (subject != null) {
            payload.put("subject", subject);
        }
        payload.put("actor", actorClientId);
        if (actorSubject != null) {
            payload.put("actor_subject", actorSubject);
        }
        if (audience != null) {
            payload.put("audience", audience);
        }
        if (resource != null) {
            payload.put("resource", resource);
        }
        payload.put("scopes_requested", scopesRequested == null ? List.of() : scopesRequested);
        if (scopesGranted != null) {
            payload.put("scopes_granted", scopesGranted);
        }
        payload.put("issued_token_type", issuedTokenType);
        payload.put("issued_token_format", tokenFormat);
        payload.put("expires_at", expiresAt == null ? null : expiresAt.toString());
        payload.put("cached", cached);
    }

    /** The fingerprint records use for a caller's or an issued token: {@code sha256:} and 12 hex digits. */
    public static String fingerprint(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash).substring(0, 12);
        } catch (Exception e) {
            return "sha256:unavailable";
        }
    }
}
