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
package com.dvarahq.gateway.core.a2a;

import com.dvarahq.gateway.core.oauth.UpstreamOAuth;
import com.dvarahq.gateway.core.oauth.UpstreamOAuthRules;
import com.dvarahq.gateway.core.oauth.UpstreamOAuthSubjectSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The rules for an A2A agent that obtains its peer credential with OAuth 2.0 client credentials, and how the
 * peer's Agent Card fills the setting; token exchange for a DELEGATED agent, and the delegation choice.
 */
public final class A2aUpstreamOAuthRules {

    private A2aUpstreamOAuthRules() {
    }

    /**
     * Every problem with the agent's OAuth setting, in plain words; empty when there are none or it has none.
     *
     * @param plaintextAllowed see {@link UpstreamOAuthRules#problems}; false wherever an agent is saved
     */
    public static List<String> problems(A2aAgent agent, boolean plaintextAllowed) {
        return problems(agent, plaintextAllowed, false);
    }

    /**
     * As {@link #problems(A2aAgent, boolean)}, with the authorization code grant accepted when
     * {@code authorizationCodeAllowed}: only a gateway that gets the access from the control plane passes true. Such an agent is
     * STORED, an OAUTH2 or OPENID_CONNECT one, and its declared flow, when set, is AUTHORIZATION_CODE.
     */
    public static List<String> problems(A2aAgent agent, boolean plaintextAllowed, boolean authorizationCodeAllowed) {
        List<String> problems = new ArrayList<>();
        UpstreamOAuth oauth = agent.getUpstreamOAuth();
        if (oauth == null || oauth.isEmpty()) {
            return problems;
        }
        if (oauth.isTokenExchange()) {
            // The caller's token, from the delegated header, is exchanged for one the peer accepts as Bearer.
            if (agent.getAuthMode() != A2aAuthMode.DELEGATED) {
                problems.add("Token exchange trades the caller's token for one the peer accepts; it is for a "
                        + "DELEGATED agent. Use DELEGATED, or the client credentials grant.");
            }
            if (oauth.getSubjectTokenSource() != null
                    && oauth.getSubjectTokenSource() != UpstreamOAuthSubjectSource.DELEGATED_HEADER) {
                problems.add("An A2A caller authenticates with an API key, so the token to exchange comes from the "
                        + "X-Dvara-Delegated-Authorization header (DELEGATED_HEADER).");
            }
        } else if (oauth.isAuthorizationCode()) {
            if (agent.getAuthMode() == A2aAuthMode.DELEGATED) {
                problems.add("The authorization code grant acts with an administrator's consent, the agent's own "
                        + "access; a DELEGATED agent forwards the caller's token instead. Use STORED.");
            }
            if (agent.getAuthScheme() != A2aAuthScheme.OAUTH2
                    && agent.getAuthScheme() != A2aAuthScheme.OPENID_CONNECT) {
                problems.add("The authorization code grant is for an OAUTH2 or OPENID_CONNECT agent.");
            }
            if (agent.getOauthFlow() != null && agent.getOauthFlow() != A2aOAuthFlow.AUTHORIZATION_CODE) {
                problems.add("The agent's OAuth flow is " + agent.getOauthFlow()
                        + "; the authorization code grant needs AUTHORIZATION_CODE.");
            }
        } else {
            if (agent.getAuthMode() == A2aAuthMode.DELEGATED) {
                problems.add("OAuth client credentials obtain the agent's own token; a DELEGATED agent forwards the "
                        + "caller's token instead. Use STORED, or token exchange.");
            }
            if (agent.getAuthScheme() != A2aAuthScheme.OAUTH2
                    && agent.getAuthScheme() != A2aAuthScheme.OPENID_CONNECT) {
                problems.add("OAuth client credentials are for an OAUTH2 or OPENID_CONNECT agent.");
            }
            if (agent.getOauthFlow() != null && agent.getOauthFlow() != A2aOAuthFlow.CLIENT_CREDENTIALS) {
                problems.add("The agent's OAuth flow is " + agent.getOauthFlow()
                        + "; the gateway obtains tokens only with CLIENT_CREDENTIALS.");
            }
        }
        if (agent.getCredentialRef() != null && !agent.getCredentialRef().isBlank()) {
            problems.add("An agent that obtains its token with OAuth has no stored credential. Clear the credential "
                    + "reference; the client secret goes in the OAuth settings.");
        }
        problems.addAll(UpstreamOAuthRules.problems(oauth, plaintextAllowed, authorizationCodeAllowed));
        return problems;
    }

    /**
     * Why an agent's delegation choice does not fit, or null. A DELEGATED agent exchanges the caller's token or
     * passes it through by an explicit choice; never both, never neither. A STORED agent passes nothing through.
     */
    public static String delegationProblem(A2aAgent agent) {
        boolean exchange = agent.getUpstreamOAuth() != null && agent.getUpstreamOAuth().isTokenExchange();
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            if (exchange && agent.isDelegatedPassthrough()) {
                return "A DELEGATED agent either exchanges the caller's token or passes it through, not both.";
            }
            if (!exchange && !agent.isDelegatedPassthrough()) {
                return "A DELEGATED agent must say how the caller's token reaches the peer: exchange it for a token "
                        + "scoped to the peer (token exchange), or pass it through unchanged.";
            }
        } else if (agent.isDelegatedPassthrough()) {
            return "Passing the caller's token through is for a DELEGATED agent.";
        }
        return null;
    }

    /** {@link #problems} with HTTPS required, as one exception for a form or an import. */
    public static void validate(A2aAgent agent) {
        List<String> problems = problems(agent, false);
        String delegation = delegationProblem(agent);
        if (delegation != null) {
            problems = new ArrayList<>(problems);
            problems.add(delegation);
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join(" ", problems));
        }
    }

    /**
     * The token URL the peer's Agent Card declares for the client credentials flow, or null: an OAuth 2.0 scheme's
     * {@code flows.clientCredentials.tokenUrl} in the card's {@code securitySchemes}.
     */
    public static String cardTokenUrl(Map<String, Object> card) {
        Map<?, ?> body = cardFlow(card, A2aOAuthFlow.CLIENT_CREDENTIALS);
        return body == null ? null : text(body, "tokenUrl", "token_url");
    }

    /**
     * What the card's authorization code flow declares: its authorization URL, token URL and offered scopes
     * (the keys of its {@code scopes} map, in card order). Null when the card declares no such flow.
     */
    public static CardAuthorizationCode cardAuthorizationCode(Map<String, Object> card) {
        Map<?, ?> body = cardFlow(card, A2aOAuthFlow.AUTHORIZATION_CODE);
        if (body == null) {
            return null;
        }
        List<String> scopes = new ArrayList<>();
        if (body.get("scopes") instanceof Map<?, ?> offered) {
            for (Object name : offered.keySet()) {
                if (name != null && !String.valueOf(name).isBlank()) {
                    scopes.add(String.valueOf(name).trim());
                }
            }
        }
        return new CardAuthorizationCode(text(body, "authorizationUrl", "authorization_url"),
                text(body, "tokenUrl", "token_url"), List.copyOf(scopes));
    }

    /** The authorization code flow an Agent Card declares; a URL the card leaves out is null. */
    public record CardAuthorizationCode(String authorizationUrl, String tokenUrl, List<String> scopes) {
    }

    /**
     * Fills blank settings from the agent's Agent Card, so the setting follows what the peer declares rather than a
     * guess. A value the operator typed is kept. Client credentials take the card's token URL; the
     * authorization code grant takes the card's authorization URL, token URL and, when none were typed, the scopes the
     * card offers. The filled values then meet the same rules as typed ones ({@link #problems}), so a plain
     * {@code http://} URL from a card is refused where a typed one would be.
     */
    public static void fillFromCard(A2aAgent agent) {
        UpstreamOAuth oauth = agent.getUpstreamOAuth();
        if (oauth == null || oauth.isEmpty() || oauth.isTokenExchange()) {
            return;   // The card names a client credentials token URL, not a token exchange one
        }
        if (oauth.isAuthorizationCode()) {
            CardAuthorizationCode declared = cardAuthorizationCode(agent.getAgentCard());
            if (declared == null) {
                return;
            }
            UpstreamOAuth.UpstreamOAuthBuilder filled = oauth.toBuilder();
            if (blank(oauth.getAuthorizationUrl()) && declared.authorizationUrl() != null) {
                filled.authorizationUrl(declared.authorizationUrl());
            }
            if (blank(oauth.getTokenUrl()) && declared.tokenUrl() != null) {
                filled.tokenUrl(declared.tokenUrl());
            }
            if ((oauth.getScopes() == null || oauth.getScopes().isEmpty()) && !declared.scopes().isEmpty()) {
                filled.scopes(declared.scopes());
            }
            agent.setUpstreamOAuth(filled.build());
            return;
        }
        if (!blank(oauth.getTokenUrl())) {
            return;
        }
        String declared = cardTokenUrl(agent.getAgentCard());
        if (declared != null) {
            agent.setUpstreamOAuth(oauth.toBuilder().tokenUrl(declared).build());
        }
    }

    /** The body of the first flow of this kind the card declares, in the three shapes A2aSecuritySchemes reads. */
    private static Map<?, ?> cardFlow(Map<String, Object> card, A2aOAuthFlow wanted) {
        if (card == null || !(card.get("securitySchemes") instanceof Map<?, ?> schemes)) {
            return null;
        }
        for (Object value : schemes.values()) {
            if (!(value instanceof Map<?, ?> scheme)) {
                continue;
            }
            // The same three shapes A2aSecuritySchemes reads: v1.0 camel and snake case, and v0.3's OpenAPI shape.
            Object flows = null;
            if (scheme.get("oauth2SecurityScheme") instanceof Map<?, ?> v1) {
                flows = v1.get("flows");
            } else if (scheme.get("oauth2_security_scheme") instanceof Map<?, ?> v1Snake) {
                flows = v1Snake.get("flows");
            } else if ("oauth2".equalsIgnoreCase(String.valueOf(scheme.get("type")))) {
                flows = scheme.get("flows");
            }
            if (!(flows instanceof Map<?, ?> flowMap)) {
                continue;
            }
            for (Map.Entry<?, ?> f : flowMap.entrySet()) {
                if (A2aOAuthFlow.fromCardKey(String.valueOf(f.getKey())) == wanted
                        && f.getValue() instanceof Map<?, ?> body) {
                    return body;
                }
            }
        }
        return null;
    }

    private static String text(Map<?, ?> body, String camel, String snake) {
        Object value = body.get(camel) != null ? body.get(camel) : body.get(snake);
        return value instanceof String t && !t.isBlank() ? t.trim() : null;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
