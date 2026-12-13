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

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The rules an {@link UpstreamOAuth} setting must follow (including token exchange). The control plane applies them when an MCP server or an A2A
 * agent is saved on either role path or imported; the gateway applies them again before it asks for a token.
 */
public final class UpstreamOAuthRules {

    /** The most scopes one setting can ask for. */
    public static final int MAX_SCOPES = 20;

    private static final int MAX_LENGTH = 2048;

    /** the subject token types a token exchange may name. */
    public static final List<String> SUBJECT_TOKEN_TYPES = List.of(UpstreamOAuth.ACCESS_TOKEN_TYPE,
            UpstreamOAuth.JWT_TOKEN_TYPE, UpstreamOAuth.ID_TOKEN_TYPE);

    /** the token types a token exchange may ask for: ones an upstream accepts as a bearer token. */
    public static final List<String> REQUESTED_TOKEN_TYPES = List.of(UpstreamOAuth.ACCESS_TOKEN_TYPE,
            UpstreamOAuth.JWT_TOKEN_TYPE);

    /** An RFC 6749 section 3.3 scope token: printable ASCII except space, double quote and backslash. */
    private static final Pattern SCOPE = Pattern.compile("[\\x21\\x23-\\x5B\\x5D-\\x7E]{1,256}");

    /** Why a setting with the authorization code grant is refused for now. */
    public static final String AUTHORIZATION_CODE_UNAVAILABLE = "The authorization code grant cannot be used yet: "
            + "a gateway cannot renew access from a stored grant. Use CLIENT_CREDENTIALS or TOKEN_EXCHANGE.";

    private UpstreamOAuthRules() {
    }

    /**
     * Every problem with an authorization code setting, in plain words, for the consent flow
     * ({@link UpstreamOAuthConsent}); empty when there are none. The grant must be {@code AUTHORIZATION_CODE}; the
     * authorization URL and the token URL must be {@code https://} (a plain {@code http://} one only when
     * {@code plaintextAllowed}); the client, its secret reference, the scopes, the audience and the resource follow the
     * same rules as every grant. Token exchange settings are refused. The stored grant may be blank: it is set after
     * consent.
     */
    public static List<String> authorizationCodeProblems(UpstreamOAuth oauth, boolean plaintextAllowed) {
        List<String> problems = new ArrayList<>();
        if (oauth == null || !oauth.isAuthorizationCode()) {
            problems.add("The grant must be AUTHORIZATION_CODE.");
            return problems;
        }
        String urlProblem = endpointProblem("authorization URL", oauth.getAuthorizationUrl(), plaintextAllowed,
                "the user's browser is sent to it");
        if (urlProblem != null) {
            problems.add(urlProblem);
        }
        if (!blank(oauth.getRefreshTokenRef()) && !printable(oauth.getRefreshTokenRef())) {
            problems.add("The stored grant reference is not valid.");
        }
        // Every other field follows the client credentials rules: the same client, endpoint, scope and resource checks.
        problems.addAll(problems(oauth.toBuilder().grant(UpstreamOAuth.CLIENT_CREDENTIALS).authorizationUrl(null)
                .refreshTokenRef(null).build(), plaintextAllowed));
        return problems;
    }

    /**
     * Every problem with the setting, in plain words; empty when there are none. Null passes.
     *
     * @param plaintextAllowed whether an {@code http://} token URL passes. False wherever a setting is saved. The
     *                         gateway passes true and leaves HTTPS to {@code UpstreamOAuthTokenClient} (the gateway side), which knows
     *                         whether it runs against a test server on loopback.
     */
    public static List<String> problems(UpstreamOAuth oauth, boolean plaintextAllowed) {
        return problems(oauth, plaintextAllowed, false);
    }

    /**
     * {@link #problems(UpstreamOAuth, boolean)}, with the authorization code grant accepted when
     * {@code authorizationCodeAllowed}: only a gateway whose control plane holds and renews the grant passes true. Then such a setting follows {@link #authorizationCodeProblems}.
     */
    public static List<String> problems(UpstreamOAuth oauth, boolean plaintextAllowed,
                                        boolean authorizationCodeAllowed) {
        if (authorizationCodeAllowed && oauth != null && oauth.isAuthorizationCode()) {
            return authorizationCodeProblems(oauth, plaintextAllowed);
        }
        List<String> problems = new ArrayList<>();
        if (oauth == null) {
            return problems;
        }
        if (oauth.isAuthorizationCode()) {
            // The consent half exists (UpstreamOAuthConsent); a gateway cannot yet renew from a stored grant,
            // so a setting with this grant is refused wherever it is saved or used, and no call is sent with it.
            problems.add(AUTHORIZATION_CODE_UNAVAILABLE);
        } else if (oauth.getGrant() != null && !oauth.getGrant().isBlank()
                && !UpstreamOAuth.CLIENT_CREDENTIALS.equalsIgnoreCase(oauth.getGrant().trim())
                && !oauth.isTokenExchange()) {
            problems.add("The grant must be CLIENT_CREDENTIALS or TOKEN_EXCHANGE.");
        }
        if (!oauth.isAuthorizationCode()
                && (!blank(oauth.getAuthorizationUrl()) || !blank(oauth.getRefreshTokenRef()))) {
            problems.add("The authorization URL and the stored grant are for the authorization code grant only.");
        }
        if (oauth.isTokenExchange()) {
            // the token types are the RFC 8693 section 3 identifiers the gateway can send and use.
            if (!SUBJECT_TOKEN_TYPES.contains(oauth.effectiveSubjectTokenType())) {
                problems.add("The subject token type must be one of " + String.join(", ", SUBJECT_TOKEN_TYPES) + ".");
            }
            if (!REQUESTED_TOKEN_TYPES.contains(oauth.effectiveRequestedTokenType())) {
                problems.add("The requested token type must be one of " + String.join(", ", REQUESTED_TOKEN_TYPES)
                        + ": the upstream needs a token it accepts as Bearer.");
            }
        } else if (oauth.getSubjectTokenSource() != null || !blank(oauth.getSubjectTokenType())
                || !blank(oauth.getRequestedTokenType()) || oauth.getActor() != null
                || oauth.getRequireActClaim() != null || oauth.getIdentityProvider() != null) {
            problems.add("The subject token, requested token type, actor, act claim and identity provider settings "
                    + "are for token exchange only.");
        }
        if (oauth.isOnBehalfOf()) {
            // Entra's on-behalf-of flow sends the caller's token as an assertion and names the target by scope.
            if (oauth.getScopes() == null || oauth.getScopes().stream().allMatch(UpstreamOAuthRules::blank)) {
                problems.add("Entra's on-behalf-of flow needs at least one scope, such as api://<app>/.default.");
            }
            if (oauth.effectiveActor() != UpstreamOAuthActor.CLIENT) {
                problems.add("Entra's on-behalf-of flow names the gateway as the actor by its client; an actor token "
                        + "is not sent.");
            }
            if (!blank(oauth.getRequestedTokenType())
                    && !UpstreamOAuth.ACCESS_TOKEN_TYPE.equals(oauth.effectiveRequestedTokenType())) {
                problems.add("Entra's on-behalf-of flow issues an access token only.");
            }
            if (UpstreamOAuth.ID_TOKEN_TYPE.equals(oauth.effectiveSubjectTokenType())) {
                problems.add("Entra's on-behalf-of flow exchanges the caller's access token, not an ID token.");
            }
        }
        String urlProblem = tokenUrlProblem(oauth.getTokenUrl(), plaintextAllowed);
        if (urlProblem != null) {
            problems.add(urlProblem);
        }
        if (blank(oauth.getClientId())) {
            problems.add("OAuth needs a client id.");
        } else if (!printable(oauth.getClientId())) {
            problems.add("The client id holds a line break or another control character, or is too long.");
        }
        if (blank(oauth.getClientSecretRef())) {
            problems.add("OAuth needs the client secret as a credential reference.");
        } else if (!printable(oauth.getClientSecretRef())) {
            problems.add("The client secret reference is not valid.");
        }
        List<String> scopes = oauth.getScopes() != null ? oauth.getScopes() : List.of();
        if (scopes.size() > MAX_SCOPES) {
            problems.add("At most " + MAX_SCOPES + " scopes.");
        }
        for (String scope : scopes) {
            if (scope == null || !SCOPE.matcher(scope.trim()).matches()) {
                problems.add("Scope '" + (scope == null ? "" : scope.trim())
                        + "' is not valid: one word, no spaces, quotes or backslashes.");
            }
        }
        if (!blank(oauth.getAudience()) && !printable(oauth.getAudience())) {
            problems.add("The audience holds a line break or another control character, or is too long.");
        }
        if (!blank(oauth.getResource())) {
            String resource = oauth.getResource().trim();
            URI uri = parse(resource);
            if (uri == null || !uri.isAbsolute() || uri.getFragment() != null || !printable(resource)) {
                problems.add("The resource must be an absolute URI with no fragment (RFC 8707).");
            }
        }
        return problems;
    }

    /** {@link #problems} with HTTPS required, as one exception for a form or an import. */
    public static void validate(UpstreamOAuth oauth) {
        List<String> problems = problems(oauth, false);
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join(" ", problems));
        }
    }

    /** Why a token URL cannot be used, or null. */
    public static String tokenUrlProblem(String url, boolean plaintextAllowed) {
        return endpointProblem("token URL", url, plaintextAllowed, "the client secret is sent to it");
    }

    private static String endpointProblem(String name, String url, boolean plaintextAllowed, String why) {
        if (blank(url)) {
            return "OAuth needs a" + (name.startsWith("a") ? "n " : " ") + name + ".";
        }
        URI uri = parse(url.trim());
        if (uri == null || uri.getHost() == null || uri.getHost().isBlank()) {
            return "The " + name + " is not a valid URL.";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !("http".equals(scheme) && plaintextAllowed)) {
            return "The " + name + " must start with https://: " + why + ".";
        }
        if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            return "The " + name + " cannot hold a user name, a password or a fragment.";
        }
        return null;
    }

    /** Reads the form's scopes: separated by spaces, commas or new lines. Null for blank text. */
    public static List<String> parseScopes(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        List<String> scopes = new ArrayList<>(new LinkedHashSet<>(Arrays.stream(text.split("[\\s,]+"))
                .map(String::trim).filter(s -> !s.isEmpty()).toList()));
        return scopes.isEmpty() ? null : scopes;
    }

    /** The scopes as the form shows them, one space between each. */
    public static String formatScopes(List<String> scopes) {
        return scopes == null ? "" : String.join(" ", scopes);
    }

    private static URI parse(String value) {
        try {
            return new URI(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean printable(String value) {
        if (value.length() > MAX_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
