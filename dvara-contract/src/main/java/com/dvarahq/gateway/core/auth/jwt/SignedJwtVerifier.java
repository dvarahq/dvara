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
package com.dvarahq.gateway.core.auth.jwt;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWT;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.JWTParser;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.BadJWTException;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.nimbusds.jwt.proc.ExpiredJWTException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Checks a signed JWT access token against one trusted issuer: the one validator both the MCP plane and
 * {@code /v1} use, so the two cannot drift apart.
 *
 * <p>In order, and each failure is an {@link InvalidTokenException} whose message is safe to return:</p>
 * <ol>
 *   <li>The token is a <b>signed</b> JWT. Unsigned ({@code alg: none}) and encrypted tokens are refused.</li>
 *   <li>Its algorithm is one the caller allows, and always asymmetric. An HMAC token is refused: its key is a
 *       shared secret, so anyone who can check it can also make one. That also rules out an HS256 token "signed"
 *       with the issuer's public key.</li>
 *   <li>The signature verifies against <b>that issuer's</b> keys. An unknown key id is a refusal; the key source
 *       decides whether to fetch the keys again first (Nimbus does, so a rotated key is picked up).</li>
 *   <li>{@code iss} equals the issuer exactly; {@code exp} is present and not passed, {@code nbf} (if present) has
 *       come, both within the clock skew; every required claim is present.</li>
 * </ol>
 *
 * <p>The audience, and anything that maps the token to a workspace, is the caller's own check: what counts as the
 * right audience differs by plane. Nothing here logs or returns the token.</p>
 */
public final class SignedJwtVerifier {

    private static final Logger log = LoggerFactory.getLogger(SignedJwtVerifier.class);

    /** Asymmetric algorithms only. A caller may narrow this set, never widen it. */
    public static final Set<JWSAlgorithm> ASYMMETRIC_ALGORITHMS = Set.of(
            JWSAlgorithm.RS256, JWSAlgorithm.RS384, JWSAlgorithm.RS512,
            JWSAlgorithm.PS256, JWSAlgorithm.PS384, JWSAlgorithm.PS512,
            JWSAlgorithm.ES256, JWSAlgorithm.ES384, JWSAlgorithm.ES512,
            JWSAlgorithm.EdDSA, JWSAlgorithm.Ed25519);

    /** A token that failed a check. The message is safe to return to the caller and never holds the token. */
    public static class InvalidTokenException extends RuntimeException {
        private final Reason reason;

        public InvalidTokenException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        /** Which check failed. */
        public Reason reason() {
            return reason;
        }
    }

    /** Which check refused the token, for a stable error code. */
    public enum Reason {
        MALFORMED, UNSIGNED, ALGORITHM, ISSUER, SIGNATURE, EXPIRED, CLAIMS, AUDIENCE, KEYS_UNAVAILABLE
    }

    private SignedJwtVerifier() {
    }

    /** True when {@code token} has the shape of a JWS compact serialization, so it is not an API key. */
    public static boolean looksLikeJwt(String token) {
        if (token == null) {
            return false;
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty()) {
            return false;
        }
        try {
            String header = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            return header.contains("\"alg\"");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** {@code token} as a signed JWT; refuses a malformed, unsigned or encrypted one. Checks no signature. */
    public static SignedJWT parseSigned(String token) {
        JWT parsed;
        try {
            parsed = JWTParser.parse(token);
        } catch (java.text.ParseException e) {
            throw new InvalidTokenException(Reason.MALFORMED, "Token is not a well-formed JWT");
        }
        if (!(parsed instanceof SignedJWT signed)) {
            throw new InvalidTokenException(Reason.UNSIGNED, "Token must be a signed JWT");
        }
        return signed;
    }

    /** The {@code iss} the token claims, before any check. Use it only to choose which issuer to check against. */
    public static String claimedIssuer(SignedJWT jwt) {
        try {
            return jwt.getJWTClaimsSet().getIssuer();
        } catch (java.text.ParseException e) {
            throw new InvalidTokenException(Reason.MALFORMED, "Token claims are not valid JSON");
        }
    }

    /** Refuses a token whose algorithm is not in {@code allowed} (itself cut down to the asymmetric set). */
    public static void requireAlgorithm(SignedJWT jwt, Set<JWSAlgorithm> allowed) {
        JWSAlgorithm alg = jwt.getHeader().getAlgorithm();
        if (!ASYMMETRIC_ALGORITHMS.contains(alg) || !allowed.contains(alg)) {
            throw new InvalidTokenException(Reason.ALGORITHM, "Token signing algorithm " + alg + " is not accepted; "
                    + (ASYMMETRIC_ALGORITHMS.contains(alg) ? "allowed: " + names(allowed) : "use an asymmetric algorithm"));
        }
    }

    /**
     * Checks the signature, the issuer, the time claims and the required claims, and returns the claims.
     *
     * @param jwt            a token from {@link #parseSigned}
     * @param issuer         the exact issuer the token must name
     * @param keys           that issuer's keys
     * @param allowed        the algorithms accepted; only the asymmetric ones among them count
     * @param clockSkew      how far {@code exp} and {@code nbf} may be off
     * @param requiredClaims the claims that must be present besides {@code iss} and {@code exp}
     * @param clock          the time to check against
     */
    public static JWTClaimsSet verify(SignedJWT jwt, String issuer, JWKSource<SecurityContext> keys,
                                      Set<JWSAlgorithm> allowed, Duration clockSkew, Set<String> requiredClaims,
                                      Clock clock) {
        requireAlgorithm(jwt, allowed);
        Set<JWSAlgorithm> usable = new LinkedHashSet<>(allowed);
        usable.retainAll(ASYMMETRIC_ALGORITHMS);
        Set<String> required = new LinkedHashSet<>(Set.of("iss", "exp"));
        required.addAll(requiredClaims);

        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(usable, keys));
        // RFC 9068 access tokens are typed at+jwt; many IdPs still send JWT or no typ at all.
        processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(
                JOSEObjectType.JWT, new JOSEObjectType("at+jwt"), new JOSEObjectType("application/at+jwt"), null));
        DefaultJWTClaimsVerifier<SecurityContext> claimsVerifier = new DefaultJWTClaimsVerifier<>(
                null, new JWTClaimsSet.Builder().issuer(issuer).build(), required, null) {
            @Override
            protected Date currentTime() {
                return Date.from(clock.instant());
            }
        };
        claimsVerifier.setMaxClockSkew((int) Math.max(0, clockSkew.toSeconds()));
        processor.setJWTClaimsSetVerifier(claimsVerifier);
        try {
            return processor.process(jwt, null);
        } catch (ExpiredJWTException e) {
            throw new InvalidTokenException(Reason.EXPIRED, "Token has expired");
        } catch (BadJWTException e) {
            throw new InvalidTokenException(Reason.CLAIMS, "Token claims are not acceptable: " + safe(e.getMessage()));
        } catch (com.nimbusds.jose.KeySourceException e) {
            // The keys could not be fetched: not the caller's fault, and not a forged token either.
            log.warn("Could not fetch the signing keys of issuer {}: {}", issuer, e.getMessage());
            throw new InvalidTokenException(Reason.KEYS_UNAVAILABLE,
                    "The issuer's signing keys could not be fetched; try again later");
        } catch (Exception e) {
            // Signature failures, unknown key ids, and key-fetch failures all land here.
            log.debug("Access token from issuer {} failed verification: {}", issuer, e.toString());
            throw new InvalidTokenException(Reason.SIGNATURE, "Token signature did not verify against the issuer's keys");
        }
    }

    private static String names(Set<JWSAlgorithm> algorithms) {
        return algorithms.stream().filter(ASYMMETRIC_ALGORITHMS::contains).map(JWSAlgorithm::getName).sorted()
                .reduce((a, b) -> a + ", " + b).orElse("none");
    }

    private static String safe(String message) {
        return message == null ? "rejected" : message;
    }
}
