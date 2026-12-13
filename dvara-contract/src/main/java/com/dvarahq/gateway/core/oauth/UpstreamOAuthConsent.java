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

import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.core.type.TypeReference;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The consent half of the authorization code grant with PKCE (RFC 6749 section 4.1, RFC 7636), for an MCP
 * server or an A2A agent an administrator connects once. Plain functions with no transport: the control plane sends the
 * requests with its own egress rules, and a gateway will send the renewal the same way.
 *
 * <ol>
 *   <li>{@link #start} makes a fresh proof key (a 32-byte verifier, its S256 challenge) and a fresh 32-byte state, and
 *   the authorization URL to send the browser to. The URL holds the client id, the redirect, the scopes, the state and
 *   the challenge; never the client secret and never the verifier. The verifier and the state stay on the server side,
 *   in the administrator's session.</li>
 *   <li>{@link #callback} reads the redirect's parameters. The state is checked first, in constant time, for every
 *   answer, a refusal included: an answer with no state or another state is {@link Refused} and nothing is stored. A
 *   refusal at the authorization server (A1) is {@link Declined}. Only an answer with the matching state and a code is
 *   {@link Approved}.</li>
 *   <li>{@link #codeExchange} builds the token request that redeems the code with the verifier; {@link #refresh} the
 *   renewal from a stored grant. {@link #parse} reads the token endpoint's answer: an access token and, when sent, the
 *   long-lived grant. A wrong verifier is the authorization server's {@code invalid_grant}, reported as such.</li>
 * </ol>
 *
 * <p>PKCE with S256 is used always, even when the authorization server does not require it (BR-002). Fail closed:
 * every check that does not pass is a refusal with a short reason, never a token. No value here is logged; records
 * carry {@link TokenExchangeAudit#fingerprint fingerprints}.
 */
public final class UpstreamOAuthConsent {

    /** The PKCE method, always (RFC 7636 section 4.2). */
    public static final String CHALLENGE_METHOD = "S256";

    /** How long an access token that does not say when it expires is used. */
    public static final Duration DEFAULT_LIFETIME = Duration.ofSeconds(60);

    /** The longest access token or grant accepted. */
    static final int MAX_TOKEN_LENGTH = 8192;

    /** The parameters this class writes into the authorization URL; an authorization URL may not set any itself. */
    static final Set<String> OWN_PARAMETERS = Set.of("response_type", "client_id", "redirect_uri", "scope", "state",
            "code_challenge", "code_challenge_method", "resource", "audience", "client_secret", "code_verifier");

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private UpstreamOAuthConsent() {
    }

    /**
     * A consent request: where to send the browser, and what to keep in the administrator's session until the answer
     * comes back. Kept server side only; {@link #toString} never shows the verifier or the state.
     */
    public record Request(URI authorizationUri, String state, String codeVerifier, String codeChallenge,
                          String redirectUri) {
        @Override
        public String toString() {
            return "Request[authorizationUri=" + authorizationUri.getScheme() + "://" + authorizationUri.getAuthority()
                    + authorizationUri.getPath() + ", redirectUri=" + redirectUri + "]";
        }
    }

    /** What the redirect from the authorization server means. */
    public sealed interface Callback permits Approved, Declined, Refused {
    }

    /** The administrator approved: a code to redeem with the verifier. */
    public record Approved(String code) implements Callback {
        @Override
        public String toString() {
            return "Approved[]";   // never the code
        }
    }

    /**
     * The authorization server answered with an error, such as {@code access_denied} when the administrator declined
     * (A1). Nothing is stored.
     *
     * @param error the OAuth error code, or {@code invalid_error} when it is not one
     */
    public record Declined(String error) implements Callback {
    }

    /**
     * The answer does not belong to this request (A3): no state, another state, or no code. Nothing is stored, and the
     * attempt is recorded.
     *
     * @param reason {@code state_missing}, {@code state_mismatch}, {@code code_missing} or {@code code_invalid}
     */
    public record Refused(String reason) implements Callback {
    }

    /**
     * A token request to send as {@code application/x-www-form-urlencoded} to the token URL.
     *
     * @param authorization the {@code Authorization} header (client secret Basic), or null when the secret is in the
     *                      body (client secret post)
     */
    public record TokenRequest(URI tokenUri, String body, String authorization) {
        @Override
        public String toString() {
            return "TokenRequest[tokenUri=" + tokenUri + "]";   // never the body or the header: they hold secrets
        }
    }

    /** What the token endpoint's answer gives. */
    public sealed interface Answer permits Granted, Failed {
    }

    /**
     * An access token for calls and, when the server sent one, the long-lived grant to store by reference. A renewal
     * that sends a new grant rotated it: the new one replaces the stored one, and the old one must not be used again.
     *
     * @param refreshToken the grant, or null when the answer has none (a renewal that keeps the stored one)
     * @param scopes       the scopes granted, or the ones asked for when the answer names none
     */
    public record Granted(String accessToken, String refreshToken, Instant expiresAt, List<String> scopes)
            implements Answer {
        @Override
        public String toString() {
            return "Granted[access=" + TokenExchangeAudit.fingerprint(accessToken) + ", grant="
                    + (refreshToken == null ? "none" : TokenExchangeAudit.fingerprint(refreshToken)) + ", expiresAt="
                    + expiresAt + ", scopes=" + scopes + "]";
        }
    }

    /**
     * No token.
     *
     * @param reason  a short, stable reason for the record, such as {@code invalid_grant}: the code, the verifier or
     *                the stored grant was refused (A2, A3)
     * @param message plain words; never a secret, a token or the endpoint's answer
     */
    public record Failed(String reason, String message) implements Answer {
    }

    /**
     * Starts a consent request with a fresh proof key and state.
     *
     * @param redirectUri      the control plane's callback, registered at the authorization server; {@code https://},
     *                         or a plain {@code http://} one on loopback when {@code plaintextAllowed}
     * @param plaintextAllowed whether {@code http://} endpoints pass; false outside tests
     * @throws IllegalArgumentException with every problem, when the setting or the redirect cannot be used
     */
    public static Request start(UpstreamOAuth oauth, String redirectUri, boolean plaintextAllowed,
                                SecureRandom random) {
        List<String> problems = new ArrayList<>(UpstreamOAuthRules.authorizationCodeProblems(oauth, plaintextAllowed));
        String redirectProblem = redirectProblem(redirectUri, plaintextAllowed);
        if (redirectProblem != null) {
            problems.add(redirectProblem);
        }
        URI base = problems.isEmpty() ? URI.create(oauth.getAuthorizationUrl().trim()) : null;
        if (base != null && base.getRawQuery() != null) {
            for (String pair : base.getRawQuery().split("&")) {
                String name = pair.contains("=") ? pair.substring(0, pair.indexOf('=')) : pair;
                if (OWN_PARAMETERS.contains(name.toLowerCase(Locale.ROOT))) {
                    problems.add("The authorization URL cannot set '" + name + "' itself.");
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join(" ", problems));
        }
        String verifier = randomValue(random);
        String state = randomValue(random);
        String challenge = challenge(verifier);
        List<String> query = new ArrayList<>();
        query.add("response_type=code");
        query.add("client_id=" + enc(oauth.getClientId().trim()));
        query.add("redirect_uri=" + enc(redirectUri.trim()));
        List<String> scopes = scopes(oauth);
        if (!scopes.isEmpty()) {
            query.add("scope=" + enc(String.join(" ", scopes)));
        }
        query.add("state=" + enc(state));
        query.add("code_challenge=" + enc(challenge));
        query.add("code_challenge_method=" + CHALLENGE_METHOD);
        if (!blank(oauth.getResource())) {
            query.add("resource=" + enc(oauth.getResource().trim()));
        }
        if (!blank(oauth.getAudience())) {
            query.add("audience=" + enc(oauth.getAudience().trim()));
        }
        String url = oauth.getAuthorizationUrl().trim();
        url += (base.getRawQuery() == null ? "?" : "&") + String.join("&", query);
        return new Request(URI.create(url), state, verifier, challenge, redirectUri.trim());
    }

    /** The S256 challenge of a verifier: BASE64URL(SHA-256(ASCII(verifier))), no padding (RFC 7636 section 4.2). */
    public static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * Reads the redirect's query parameters against the state kept for the request. The state is checked first, for
     * every answer.
     *
     * @param expectedState the state kept in the administrator's session; null or blank refuses every answer
     */
    public static Callback callback(String expectedState, Map<String, String> parameters) {
        Map<String, String> p = parameters == null ? Map.of() : parameters;
        String state = p.get("state");
        if (blank(state) || blank(expectedState)) {
            return new Refused("state_missing");
        }
        if (!MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8),
                expectedState.getBytes(StandardCharsets.UTF_8))) {
            return new Refused("state_mismatch");
        }
        String error = p.get("error");
        if (!blank(error)) {
            return new Declined(error.matches("[a-z_]{1,64}") ? error : "invalid_error");
        }
        String code = p.get("code");
        if (blank(code)) {
            return new Refused("code_missing");
        }
        if (code.length() > MAX_TOKEN_LENGTH || !printable(code)) {
            return new Refused("code_invalid");
        }
        return new Approved(code);
    }

    /**
     * The token request that redeems an approved code with the request's verifier.
     *
     * @param clientSecret the resolved client secret; never put in a URL
     */
    public static TokenRequest codeExchange(UpstreamOAuth oauth, Approved approved, Request request,
                                            String clientSecret) {
        List<String> form = new ArrayList<>();
        form.add("grant_type=authorization_code");
        form.add("code=" + enc(approved.code()));
        form.add("redirect_uri=" + enc(request.redirectUri()));
        form.add("code_verifier=" + enc(request.codeVerifier()));
        if (!blank(oauth.getResource())) {
            form.add("resource=" + enc(oauth.getResource().trim()));
        }
        return withClient(oauth, clientSecret, form);
    }

    /**
     * The renewal request from a stored grant (RFC 6749 section 6). The scopes asked for are the setting's, never more
     * than the grant holds.
     */
    public static TokenRequest refresh(UpstreamOAuth oauth, String refreshToken, String clientSecret) {
        if (blank(refreshToken)) {
            throw new IllegalArgumentException("There is no stored grant to renew from.");
        }
        List<String> form = new ArrayList<>();
        form.add("grant_type=refresh_token");
        form.add("refresh_token=" + enc(refreshToken.trim()));
        List<String> scopes = scopes(oauth);
        if (!scopes.isEmpty()) {
            form.add("scope=" + enc(String.join(" ", scopes)));
        }
        if (!blank(oauth.getResource())) {
            form.add("resource=" + enc(oauth.getResource().trim()));
        }
        return withClient(oauth, clientSecret, form);
    }

    /**
     * Reads the token endpoint's answer to {@link #codeExchange} or {@link #refresh}.
     *
     * @param status the HTTP status
     * @param body   the answer, already bounded by the caller; null when there was none or it was too long
     * @param asked  when the request was sent, which {@code expires_in} counts from
     */
    public static Answer parse(UpstreamOAuth oauth, int status, String body, Instant asked) {
        if (status < 200 || status >= 300) {
            String error = errorCode(body);
            if ("invalid_grant".equals(error)) {
                // A wrong verifier, a used or expired code, or a stored grant revoked or expired.
                return new Failed("invalid_grant", "The authorization server refused the code or the stored grant ("
                        + status + " invalid_grant)");
            }
            return new Failed("token_endpoint_status", "The token endpoint answered " + status
                    + (error != null ? " (" + error + ")" : ""));
        }
        Map<String, Object> answer;
        try {
            answer = body == null ? null : JsonMapper.instance().readValue(body, MAP);
        } catch (Exception e) {
            answer = null;
        }
        if (answer == null) {
            return new Failed("token_response_invalid", "The token endpoint's answer is not JSON");
        }
        if (!(answer.get("access_token") instanceof String token) || !usable(token)) {
            return new Failed("token_response_invalid", "The token endpoint's answer holds no usable access token");
        }
        // RFC 6749 section 5.1: token_type is required, and only a bearer token is sent on.
        if (!(answer.get("token_type") instanceof String type) || !"bearer".equalsIgnoreCase(type.trim())) {
            return new Failed("token_type_not_bearer", "The token endpoint issued a token that is not a bearer token");
        }
        String grant = null;
        Object refresh = answer.get("refresh_token");
        if (refresh != null) {
            if (!(refresh instanceof String r) || !usable(r)) {
                return new Failed("token_response_invalid", "The token endpoint's answer holds a grant that cannot "
                        + "be stored");
            }
            grant = r;
        }
        List<String> requested = scopes(oauth);
        List<String> granted = requested;
        if (answer.get("scope") instanceof String scope) {
            granted = Arrays.stream(scope.trim().split("\\s+")).filter(x -> !x.isEmpty()).toList();
            if (!requested.isEmpty() && !requested.containsAll(granted)) {
                // Narrower is accepted, wider never: the gateway acts with no more than the administrator approved.
                return new Failed("scope_widened", "The token endpoint granted scopes that were not asked for");
            }
        }
        Duration lifetime = DEFAULT_LIFETIME;
        Object expiresIn = answer.get("expires_in");
        if (expiresIn instanceof Number n) {
            lifetime = Duration.ofSeconds(Math.max(0, n.longValue()));
        } else if (expiresIn instanceof String s && s.trim().matches("\\d{1,10}")) {
            lifetime = Duration.ofSeconds(Long.parseLong(s.trim()));
        }
        return new Granted(token, grant, asked.plus(lifetime), granted);
    }

    /** Why a redirect URI cannot be used, or null: absolute, no fragment, {@code https://} (RFC 6749 section 3.1.2). */
    static String redirectProblem(String redirectUri, boolean plaintextAllowed) {
        if (blank(redirectUri)) {
            return "The consent flow needs a redirect URI.";
        }
        URI uri;
        try {
            uri = new URI(redirectUri.trim());
        } catch (Exception e) {
            return "The redirect URI is not a valid URL.";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (uri.getHost() == null || !("https".equals(scheme) || ("http".equals(scheme) && plaintextAllowed))) {
            return "The redirect URI must be an https:// URL.";
        }
        if (uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            return "The redirect URI cannot hold a fragment, a user name or a password.";
        }
        return null;
    }

    private static TokenRequest withClient(UpstreamOAuth oauth, String clientSecret, List<String> form) {
        if (blank(clientSecret)) {
            throw new IllegalArgumentException("The OAuth client secret could not be resolved.");
        }
        String clientId = oauth.getClientId().trim();
        String authorization = null;
        if (oauth.effectiveClientAuth() == UpstreamOAuthClientAuth.CLIENT_SECRET_POST) {
            form.add("client_id=" + enc(clientId));
            form.add("client_secret=" + enc(clientSecret));
        } else {
            // RFC 6749 section 2.3.1: each part form-encoded, then joined and Base64-encoded.
            String pair = enc(clientId) + ":" + enc(clientSecret);
            authorization = "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
        }
        return new TokenRequest(URI.create(oauth.getTokenUrl().trim()), String.join("&", form), authorization);
    }

    private static List<String> scopes(UpstreamOAuth oauth) {
        return oauth.getScopes() == null ? List.of()
                : oauth.getScopes().stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
    }

    /** 32 random bytes, base64url with no padding: 43 characters, inside RFC 7636's 43 to 128. */
    private static String randomValue(SecureRandom random) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String errorCode(String body) {
        try {
            Map<String, Object> answer = body == null ? null : JsonMapper.instance().readValue(body, MAP);
            if (answer != null && answer.get("error") instanceof String e && e.matches("[a-z_]{1,64}")) {
                return e;
            }
        } catch (Exception ignored) {
            // not JSON: no code to report
        }
        return null;
    }

    private static boolean usable(String token) {
        return !token.isBlank() && token.length() <= MAX_TOKEN_LENGTH && printable(token);
    }

    private static boolean printable(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
