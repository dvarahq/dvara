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
package com.dvarahq.mcp.core.auth;

import com.nimbusds.jwt.JWT;
import com.nimbusds.jwt.JWTParser;

import java.util.Optional;

/**
 * Binds an upstream MCP server's credential to the authorization server that issued it (MCP
 * 2026-07-28 <i>Authorization Server Binding</i>: credentials are associated with <i>"the specific
 * authorization server that issued them, keyed by the authorization server's issuer identifier"</i>).
 *
 * <p>DVARA resolves upstream credentials centrally — the server's stored {@code credential_ref}, or the
 * caller's on-behalf-of token for a {@code DELEGATED} server — so honouring the binding is the gateway's job.
 * A server with {@code credential_issuer} set accepts only a credential that is a JWT whose {@code iss} is
 * exactly that issuer. A token minted by another authorization server — replayed across servers, or left
 * over after the upstream moved to a new one — is refused before it is sent anywhere.</p>
 *
 * <p>The token's signature is not checked here: the upstream checks it, and that is its job. The issuer is
 * read only to refuse; a forged {@code iss} gains nothing, because the upstream still verifies the token
 * against its own authorization server. An opaque credential cannot show its issuer, so on a bound server it
 * is refused.</p>
 */
public final class CredentialIssuerBinding {

    private CredentialIssuerBinding() {
    }

    /** Why {@code credential} is not bound to {@code expectedIssuer}, or empty when it is (or nothing is bound). */
    public static Optional<Mismatch> check(String expectedIssuer, String credential) {
        if (expectedIssuer == null || expectedIssuer.isBlank() || credential == null || credential.isBlank()) {
            return Optional.empty();
        }
        String presented;
        try {
            JWT jwt = JWTParser.parse(credential);
            presented = jwt.getJWTClaimsSet().getIssuer();
        } catch (java.text.ParseException | RuntimeException e) {
            return Optional.of(new Mismatch(null,
                    "the credential is not a JWT, so the authorization server that issued it cannot be verified"));
        }
        if (expectedIssuer.equals(presented)) {
            return Optional.empty();
        }
        return Optional.of(new Mismatch(presented, presented == null
                ? "the credential names no issuer"
                : "the credential was issued by " + presented + ", not by " + expectedIssuer));
    }

    /** @param presentedIssuer the credential's {@code iss}, when it had one; never the credential */
    public record Mismatch(String presentedIssuer, String reason) {
    }
}
