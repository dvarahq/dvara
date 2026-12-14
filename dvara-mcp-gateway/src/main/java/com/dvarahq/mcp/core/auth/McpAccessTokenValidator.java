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

import com.dvarahq.gateway.core.auth.jwt.SignedJwtVerifier;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.MalformedURLException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Validates an OAuth access token presented to the MCP plane, as MCP 2026-07-28 requires of a
 * resource server (<i>Token Handling</i>, <i>Access Token Privilege Restriction</i>).
 *
 * <p>In order, and each failure is a 401 {@code invalid_token}:</p>
 * <ol>
 *   <li>The token is a <b>signed</b> JWT. Unsigned ({@code alg: none}) and encrypted tokens are refused.</li>
 *   <li>Its algorithm is asymmetric (RSA, RSA-PSS, EC, EdDSA). An HMAC token is refused: its key is a
 *       shared secret, so anyone who can verify it can mint it.</li>
 *   <li>Its {@code iss} is <b>exactly</b> a configured issuer — simple string comparison, no case folding
 *       or trailing-slash leniency (RFC 9207's rule, applied to the token).</li>
 *   <li>The signature verifies against <b>that issuer's</b> keys. Keys are held per issuer, so a token
 *       signed by one authorization server and claiming another's {@code iss} fails here: a credential
 *       is bound to the server that issued it.</li>
 *   <li>{@code exp} is present and not passed, {@code nbf} (if present) has come, within the clock skew;
 *       {@code sub} is present.</li>
 *   <li>{@code aud} names this gateway's resource (RFC 8707). A token issued for another resource is
 *       refused however valid it is otherwise.</li>
 *   <li>It names a workspace: the issuer's bound workspace, or the workspace claim.</li>
 * </ol>
 *
 * <p>Nothing here logs or returns the token. Refusal messages name the check that failed.</p>
 *
 * <p>The signature, algorithm, issuer and time checks are {@link SignedJwtVerifier}'s, the same code {@code /v1} uses
 * for a token from a workspace's identity provider, so the two planes cannot check tokens differently.</p>
 */
public class McpAccessTokenValidator {

    private static final Logger log = LoggerFactory.getLogger(McpAccessTokenValidator.class);

    /** Asymmetric algorithms only. */
    static final Set<JWSAlgorithm> ALLOWED_ALGORITHMS = SignedJwtVerifier.ASYMMETRIC_ALGORITHMS;

    /** How long a failed key discovery is remembered, so forged tokens cannot drive outbound fetches. */
    private static final Duration DISCOVERY_FAILURE_BACKOFF = Duration.ofSeconds(30);

    /** Supplies the verification keys for one authorization server. */
    @FunctionalInterface
    public interface KeySourceProvider {
        JWKSource<SecurityContext> keysFor(McpOAuthProperties.AuthorizationServer server);
    }

    /** A token that passed every check. Carries claims, never the token. */
    public record ValidatedToken(String issuer, String subject, String workspaceId, List<String> scopes,
                                 String clientId, Map<String, Object> claims) {
    }

    /**
     * The claims that name the OAuth client a token was issued to, in the order they are read:
     * {@code client_id} (RFC 9068), {@code azp} (OpenID Connect), {@code cid} (Okta), {@code appid} (Entra v1).
     */
    static final List<String> CLIENT_ID_CLAIMS = List.of("client_id", "azp", "cid", "appid");

    /** A token that failed a check. The message is safe to return to the caller. */
    public static class InvalidTokenException extends RuntimeException {
        public InvalidTokenException(String message) {
            super(message);
        }
    }

    private final McpOAuthProperties properties;
    private final KeySourceProvider keySourceProvider;
    private final Clock clock;
    private final Map<String, McpOAuthProperties.AuthorizationServer> serversByIssuer = new LinkedHashMap<>();
    private final Map<String, JWKSource<SecurityContext>> keySources = new ConcurrentHashMap<>();
    private final Map<String, Instant> discoveryFailures = new ConcurrentHashMap<>();
    private final String canonicalResource;

    /**
     * Issuers that arrive after start, from the control plane's MCP sign-in settings on the config bundle. Asked on
     * every token whose issuer is not configured here; a configured issuer always wins. None until set.
     */
    private volatile java.util.function.Supplier<? extends java.util.Collection<McpOAuthProperties.AuthorizationServer>>
            additionalServers = List::of;

    public McpAccessTokenValidator(McpOAuthProperties properties, KeySourceProvider keySourceProvider) {
        this(properties, keySourceProvider, Clock.systemUTC());
    }

    McpAccessTokenValidator(McpOAuthProperties properties, KeySourceProvider keySourceProvider, Clock clock) {
        this.properties = properties;
        this.keySourceProvider = keySourceProvider;
        this.clock = clock;
        for (McpOAuthProperties.AuthorizationServer server : properties.getAuthorizationServers()) {
            serversByIssuer.put(server.getIssuer(), server);
        }
        this.canonicalResource = canonical(properties.getResource());
    }

    /**
     * Also accept tokens from {@code servers}, asked again for each token, so a change delivered on the
     * config bundle applies to the next call. A server's keys are held per issuer and key address: a changed address
     * fetches new keys.
     */
    public void setAdditionalServers(
            java.util.function.Supplier<? extends java.util.Collection<McpOAuthProperties.AuthorizationServer>> servers) {
        this.additionalServers = servers != null ? servers : List::of;
    }

    /** The issuers tokens are accepted from now: the configured ones, then those added later. */
    public List<String> issuers() {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>(serversByIssuer.keySet());
        for (McpOAuthProperties.AuthorizationServer server : additionalServers.get()) {
            if (server.getIssuer() != null) {
                out.add(server.getIssuer());
            }
        }
        return List.copyOf(out);
    }

    /** The settings of the issuer {@code issuer} as tokens are checked against them now; null for none. */
    public McpOAuthProperties.AuthorizationServer serverSettings(String issuer) {
        return issuer == null ? null : serverFor(issuer);
    }

    private McpOAuthProperties.AuthorizationServer serverFor(String issuer) {
        McpOAuthProperties.AuthorizationServer configured = serversByIssuer.get(issuer);
        if (configured != null) {
            return configured;
        }
        for (McpOAuthProperties.AuthorizationServer server : additionalServers.get()) {
            if (issuer.equals(server.getIssuer())) {
                return server;
            }
        }
        return null;
    }

    /**
     * Keys fetched from each server's {@code jwk-set-uri}, or from the {@code jwks_uri} its metadata
     * names; cached and refreshed by Nimbus.
     */
    public static KeySourceProvider remoteKeys(McpOAuthProperties properties,
                                               AuthorizationServerMetadataResolver resolver) {
        int timeoutMs = (int) properties.getMetadataTimeout().toMillis();
        return server -> {
            String jwks = server.getJwkSetUri();
            if (jwks == null || jwks.isBlank()) {
                jwks = resolver.resolve(server.getIssuer()).jwksUri().toString();
            }
            try {
                return JWKSourceBuilder.<SecurityContext>create(URI.create(jwks).toURL(),
                        new DefaultResourceRetriever(timeoutMs, timeoutMs, 512 * 1024)).build();
            } catch (MalformedURLException | IllegalArgumentException e) {
                throw new AuthorizationServerMetadataResolver.DiscoveryException(
                        "JWK Set URI for issuer " + server.getIssuer() + " is not a URL: " + jwks);
            }
        };
    }

    /** True when {@code token} has the shape of a JWS compact serialization, so it is not an API key. */
    public static boolean looksLikeJwt(String token) {
        return SignedJwtVerifier.looksLikeJwt(token);
    }

    public ValidatedToken validate(String token) {
        try {
            SignedJWT jwt = SignedJwtVerifier.parseSigned(token);
            SignedJwtVerifier.requireAlgorithm(jwt, ALLOWED_ALGORITHMS);

            String issuer = SignedJwtVerifier.claimedIssuer(jwt);
            McpOAuthProperties.AuthorizationServer server = issuer == null ? null : serverFor(issuer);
            if (server == null) {
                throw new InvalidTokenException("Token issuer is not a trusted authorization server for this resource");
            }

            // The checks shared with /v1: signature against this issuer's keys, iss, exp, nbf, sub.
            JWTClaimsSet claims = SignedJwtVerifier.verify(jwt, server.getIssuer(), keySource(server),
                    ALLOWED_ALGORITHMS, properties.getClockSkew(), Set.of("sub"), clock);

            if (!audienceNamesResource(claims.getAudience()) && !audienceListed(claims.getAudience(), server)) {
                throw new InvalidTokenException("Token was not issued for this resource (aud does not include "
                        + properties.getResource() + ")");
            }

            String workspace = workspaceOf(claims, server);
            Map<String, Object> json = claims.toJSONObject();
            List<String> scopes = server.getScopeClaims() == null || server.getScopeClaims().isEmpty()
                    ? scopesOf(claims) : mappedScopes(json, server);
            return new ValidatedToken(issuer, claims.getSubject(), workspace, scopes, clientIdOf(claims), json);
        } catch (SignedJwtVerifier.InvalidTokenException e) {
            throw new InvalidTokenException(e.getMessage());
        }
    }

    /**
     * A user's token sent on the user's behalf: the same signature, algorithm, issuer, time and {@code sub}
     * checks as {@link #validate}. And its audience ({@link
     * com.dvarahq.gateway.core.auth.UserTokenAudiences}): one of the issuer's {@code audiences}, or, for an MCP
     * authorization server or an MCP sign-in provider set in the control plane, this plane's resource. An issuer with neither has its
     * tokens refused. The workspace the token names is read, not required. Never use it to admit a caller to the MCP
     * plane.
     *
     * @throws WrongAudienceException for a trusted, valid token issued for another app
     */
    public ValidatedToken validateUser(String token) {
        try {
            SignedJWT jwt = SignedJwtVerifier.parseSigned(token);
            SignedJwtVerifier.requireAlgorithm(jwt, ALLOWED_ALGORITHMS);
            String issuer = SignedJwtVerifier.claimedIssuer(jwt);
            McpOAuthProperties.AuthorizationServer server = issuer == null ? null : serverFor(issuer);
            if (server == null) {
                throw new InvalidTokenException("Token issuer is not trusted for user tokens");
            }
            JWTClaimsSet claims = SignedJwtVerifier.verify(jwt, server.getIssuer(), keySource(server),
                    ALLOWED_ALGORITHMS, properties.getClockSkew(), Set.of("sub"), clock);
            String problem = com.dvarahq.gateway.core.auth.UserTokenAudiences.problem(claims.getAudience(),
                    userAudiences(server));
            if (problem != null) {
                throw new WrongAudienceException(problem);
            }
            Map<String, Object> json = claims.toJSONObject();
            return new ValidatedToken(issuer, claims.getSubject(), userWorkspace(json, server), List.of(),
                    clientIdOf(claims), json);
        } catch (SignedJwtVerifier.InvalidTokenException e) {
            throw new InvalidTokenException(e.getMessage());
        }
    }

    /** A trusted, valid user token issued for another app. The message is safe to log. */
    public static class WrongAudienceException extends InvalidTokenException {
        public WrongAudienceException(String message) {
            super(message);
        }
    }

    /**
     * Issuers listed for user tokens only ({@code dvara.user-tokens.issuers}): their own {@code audiences}
     * count, never this plane's resource.
     */
    private volatile Set<String> userTokenOnlyIssuers = Set.of();

    public void setUserTokenOnlyIssuers(java.util.Collection<String> issuers) {
        this.userTokenOnlyIssuers = issuers == null ? Set.of() : Set.copyOf(issuers);
    }

    /** The audiences a user token from {@code server} may name. Empty refuses its tokens. */
    public List<String> userAudiences(McpOAuthProperties.AuthorizationServer server) {
        List<String> out = new java.util.ArrayList<>();
        if (server.getAudiences() != null) {
            server.getAudiences().stream().filter(a -> a != null && !a.isBlank()).forEach(out::add);
        }
        if (!userTokenOnlyIssuers.contains(server.getIssuer()) && properties.getResource() != null
                && !properties.getResource().isBlank()) {
            out.add(properties.getResource().trim());
        }
        return out;
    }

    /** The workspace a user token names: its issuer's bound one, its workspace claim, or {@code workspace}. */
    private String userWorkspace(Map<String, Object> json, McpOAuthProperties.AuthorizationServer server) {
        if (server.getWorkspace() != null && !server.getWorkspace().isBlank()) {
            return server.getWorkspace();
        }
        String claimName = server.getWorkspaceClaim() != null && !server.getWorkspaceClaim().isBlank()
                ? server.getWorkspaceClaim() : properties.getWorkspaceClaim();
        String fromClaim = claimName == null ? null
                : com.dvarahq.gateway.core.mcp.signin.McpClaims.text(json, claimName);
        if (fromClaim == null && json.get("workspace") instanceof String w && !w.isBlank()) {
            fromClaim = w;   // the control plane's product and exchanged tokens
        }
        return fromClaim;
    }

    /** Every issuer tokens are accepted from now, configured first, with its user-token audiences. */
    public Map<String, List<String>> userAudiencesByIssuer() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (McpOAuthProperties.AuthorizationServer s : serversByIssuer.values()) {
            out.put(s.getIssuer(), userAudiences(s));
        }
        for (McpOAuthProperties.AuthorizationServer s : additionalServers.get()) {
            if (s.getIssuer() != null) {
                out.putIfAbsent(s.getIssuer(), userAudiences(s));
            }
        }
        return out;
    }

    /** Keys are held per issuer and key address, so a provider whose key address changes gets fresh keys. */
    private static String keyCacheKey(McpOAuthProperties.AuthorizationServer server) {
        String jwks = server.getJwkSetUri();
        return jwks == null || jwks.isBlank() ? server.getIssuer() : server.getIssuer() + "\n" + jwks;
    }

    private JWKSource<SecurityContext> keySource(McpOAuthProperties.AuthorizationServer server) {
        String cacheKey = keyCacheKey(server);
        JWKSource<SecurityContext> existing = keySources.get(cacheKey);
        if (existing != null) {
            return existing;
        }
        Instant failedAt = discoveryFailures.get(cacheKey);
        if (failedAt != null && failedAt.plus(DISCOVERY_FAILURE_BACKOFF).isAfter(clock.instant())) {
            throw new InvalidTokenException("The token's authorization server is not reachable; try again later");
        }
        try {
            JWKSource<SecurityContext> created = keySourceProvider.keysFor(server);
            keySources.put(cacheKey, created);
            discoveryFailures.remove(cacheKey);
            return created;
        } catch (RuntimeException e) {
            discoveryFailures.put(cacheKey, clock.instant());
            log.warn("MCP OAuth: could not load keys for authorization server {}: {}", server.getIssuer(),
                    e.getMessage());
            throw new InvalidTokenException("The token's authorization server is not reachable; try again later");
        }
    }

    /** Loads each server's keys now, so a misconfigured issuer is in the startup log. Never throws. */
    public void warmUp() {
        for (McpOAuthProperties.AuthorizationServer server : serversByIssuer.values()) {
            try {
                keySource(server);
                log.info("MCP OAuth: accepting access tokens from {} for resource {}", server.getIssuer(),
                        properties.getResource());
            } catch (InvalidTokenException e) {
                // keySource has logged the reason.
            }
        }
    }

    private boolean audienceNamesResource(List<String> audience) {
        if (audience == null) {
            return false;
        }
        for (String aud : audience) {
            if (aud != null && canonical(aud).equals(canonicalResource)) {
                return true;
            }
        }
        return false;
    }

    /** An audience the issuer's settings list besides the resource, compared as written or as a URI. */
    private static boolean audienceListed(List<String> audience, McpOAuthProperties.AuthorizationServer server) {
        if (audience == null || server.getAudiences() == null || server.getAudiences().isEmpty()) {
            return false;
        }
        for (String aud : audience) {
            for (String accepted : server.getAudiences()) {
                if (aud != null && accepted != null && (aud.equals(accepted) || canonical(aud).equals(canonical(accepted)))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The scopes of a token from an issuer with its own scope claims: every value of each claim (a
     * space-separated string or an array), passed through the issuer's mappings; a value with no mapping is kept.
     */
    static List<String> mappedScopes(Map<String, Object> claims, McpOAuthProperties.AuthorizationServer server) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        Map<String, String> mappings = server.getScopeMappings() == null ? Map.of() : server.getScopeMappings();
        for (String claim : server.getScopeClaims()) {
            for (String value : com.dvarahq.gateway.core.mcp.signin.McpClaims.words(claims, claim)) {
                out.add(mappings.getOrDefault(value, value));
            }
        }
        return List.copyOf(out);
    }

    /**
     * The resource URI as compared: scheme and host lowercased (the specification asks servers to accept
     * uppercase ones), one trailing slash dropped. Path, port and query are compared as written.
     */
    static String canonical(String uri) {
        if (uri == null) {
            return "";
        }
        String value = uri.trim();
        try {
            URI parsed = URI.create(value);
            if (parsed.getScheme() != null && parsed.getRawAuthority() != null) {
                String path = parsed.getRawPath() == null ? "" : parsed.getRawPath();
                value = parsed.getScheme().toLowerCase(Locale.ROOT) + "://"
                        + parsed.getRawAuthority().toLowerCase(Locale.ROOT) + path
                        + (parsed.getRawQuery() != null ? "?" + parsed.getRawQuery() : "");
            }
        } catch (IllegalArgumentException e) {
            // compared as written
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private String workspaceOf(JWTClaimsSet claims, McpOAuthProperties.AuthorizationServer server) {
        String claimName = server.getWorkspaceClaim() != null && !server.getWorkspaceClaim().isBlank()
                ? server.getWorkspaceClaim() : properties.getWorkspaceClaim();
        // A namespaced name is read as written; a dotted one that no claim has is read as a path.
        String fromClaim = com.dvarahq.gateway.core.mcp.signin.McpClaims.text(claims.toJSONObject(), claimName);
        String bound = server.getWorkspace();
        if (bound != null && !bound.isBlank()) {
            if (fromClaim != null && !fromClaim.equals(bound)) {
                throw new InvalidTokenException("Token names a workspace its issuer is not bound to");
            }
            return bound;
        }
        if (fromClaim == null) {
            throw new InvalidTokenException("Token names no workspace (claim " + claimName + ")");
        }
        return fromClaim;
    }

    static String clientIdOf(JWTClaimsSet claims) {
        for (String name : CLIENT_ID_CLAIMS) {
            if (claims.getClaim(name) instanceof String value && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** As {@link #scopesOf(JWTClaimsSet)}, from claims as JSON. */
    public static List<String> scopesOf(Map<String, Object> claims) {
        List<String> scopes = new ArrayList<>();
        if (claims != null) {
            addScopes(scopes, claims.get("scope"));
            addScopes(scopes, claims.get("scp"));
        }
        return scopes.stream().distinct().toList();
    }

    /** {@code scope} (RFC 9068, space-separated) or {@code scp} (Entra and others, string or array). */
    static List<String> scopesOf(JWTClaimsSet claims) {
        List<String> scopes = new ArrayList<>();
        addScopes(scopes, claims.getClaim("scope"));
        addScopes(scopes, claims.getClaim("scp"));
        return scopes.stream().distinct().toList();
    }

    private static void addScopes(List<String> into, Object value) {
        if (value instanceof String s) {
            Arrays.stream(s.trim().split("\\s+")).filter(v -> !v.isBlank()).forEach(into::add);
        } else if (value instanceof List<?> list) {
            list.stream().filter(String.class::isInstance).map(String.class::cast).forEach(into::add);
        }
    }

}
