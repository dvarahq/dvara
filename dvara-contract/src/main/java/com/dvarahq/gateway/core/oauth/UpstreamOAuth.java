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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * How the gateway obtains an OAuth 2.0 access token for an MCP server or an A2A agent: the client credentials grant
 * (RFC 6749 section 4.4) for the server's own token, or token exchange (RFC 8693) for a token that acts
 * for the caller.
 *
 * <p>Holds no secret. The client secret is a credential reference ({@link #clientSecretRef}), resolved per workspace
 * like any other. The token the gateway obtains lives in memory on the pod that fetched it, until shortly before it
 * expires; it is never stored, logged, audited or exported. The rules are in {@link UpstreamOAuthRules}.
 *
 * <p>{@code CLIENT_CREDENTIALS} is for a {@code STORED} server or agent; {@code TOKEN_EXCHANGE} for a {@code DELEGATED}
 * one, where the caller's token is the {@code subject_token} and the gateway, authenticated as this client, is the
 * actor.
 *
 * <p>{@code AUTHORIZATION_CODE} is for an upstream that allows access only on behalf of a user who consented:
 * an administrator connects it once in the control plane (authorization code with PKCE, S256), and the long-lived
 * grant the authorization server returns is stored in the workspace's credentials and named by {@link #refreshTokenRef}.
 * The consent half is {@link UpstreamOAuthConsent}. Until the gateway can renew from a stored grant, the rules refuse
 * this grant wherever a setting is saved or used ({@link UpstreamOAuthRules#problems}), so nothing reaches a gateway.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpstreamOAuth {

    /** The client credentials grant: the server's or agent's own token. Stored so a row says which grant it means. */
    public static final String CLIENT_CREDENTIALS = "CLIENT_CREDENTIALS";

    /** RFC 8693 token exchange: a token for the upstream that acts for the caller. */
    public static final String TOKEN_EXCHANGE = "TOKEN_EXCHANGE";

    /** The authorization code grant with PKCE, connected once by an administrator who consented. */
    public static final String AUTHORIZATION_CODE = "AUTHORIZATION_CODE";

    /** RFC 8693 section 3 token type identifiers. */
    public static final String ACCESS_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token";
    public static final String JWT_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:jwt";
    public static final String ID_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:id_token";

    /** The grant. Null is {@link #CLIENT_CREDENTIALS}. */
    private String grant;

    /** Token exchange only: where the caller's token comes from. Null is the delegated header. */
    private UpstreamOAuthSubjectSource subjectTokenSource;

    /** Token exchange only: the {@code subject_token_type} sent. Null is {@link #ACCESS_TOKEN_TYPE}. */
    private String subjectTokenType;

    /** Token exchange only: the {@code requested_token_type} sent. Null is {@link #ACCESS_TOKEN_TYPE}. */
    private String requestedTokenType;

    /** Token exchange only: how the gateway shows it is the actor. Null is {@link UpstreamOAuthActor#CLIENT}. */
    private UpstreamOAuthActor actor;

    /**
     * Token exchange only: whether an issued JWT must carry an {@code act} claim, so the token itself shows the
     * gateway acted for the caller. Null is true. An opaque token cannot be checked and is recorded as such.
     */
    private Boolean requireActClaim;

    /** The token endpoint, an {@code https://} URL. */
    private String tokenUrl;

    /** The client id the authorization server issued to the gateway. Not a secret. */
    private String clientId;

    /** A credential reference naming the client secret on the Credentials page. Never the secret itself. */
    private String clientSecretRef;

    /** How the client id and secret are sent. Null is {@link UpstreamOAuthClientAuth#CLIENT_SECRET_BASIC}. */
    private UpstreamOAuthClientAuth clientAuth;

    /** The scopes asked for. Empty asks for none, so the server's default applies. */
    private List<String> scopes;

    /** An {@code audience} parameter, for servers that use one (Auth0, Okta and others). Optional. */
    private String audience;

    /** A resource indicator, RFC 8707: the absolute URI of the server the token is for. Optional. */
    private String resource;

    /**
     * Token exchange only: the customer's identity provider the exchange is sent to, which then issues the token the
     * upstream receives. Null is a plain RFC 8693 exchange at {@link #tokenUrl}. Entra uses its on-behalf-of flow; with
     * any preset an issued JWT need not carry an {@code act} claim unless {@link #requireActClaim} says so.
     */
    private UpstreamOAuthIdentityProvider identityProvider;

    /**
     * Authorization code only: the authorization server's authorization endpoint, an {@code https://} URL the
     * administrator's browser is sent to for consent. Never holds a secret.
     */
    private String authorizationUrl;

    /**
     * Authorization code only: a credential reference naming the long-lived grant (the refresh token) the
     * control plane stored after consent. Never the grant itself. Blank until the server or agent is connected.
     */
    private String refreshTokenRef;

    /** Whether nothing is set, which is the same as no OAuth. */
    @JsonIgnore
    public boolean isEmpty() {
        return blank(tokenUrl) && blank(clientId) && blank(clientSecretRef) && blank(audience) && blank(resource)
                && (scopes == null || scopes.isEmpty()) && clientAuth == null && !isTokenExchange()
                && subjectTokenSource == null && blank(subjectTokenType) && blank(requestedTokenType) && actor == null
                && requireActClaim == null && identityProvider == null && !isAuthorizationCode()
                && blank(authorizationUrl) && blank(refreshTokenRef);
    }

    /** Whether this asks for the authorization code grant. */
    @JsonIgnore
    public boolean isAuthorizationCode() {
        return grant != null && AUTHORIZATION_CODE.equalsIgnoreCase(grant.trim());
    }

    /** whether this asks for a token exchange rather than the client credentials grant. */
    @JsonIgnore
    public boolean isTokenExchange() {
        return grant != null && TOKEN_EXCHANGE.equalsIgnoreCase(grant.trim());
    }

    /** the subject token source in force: the delegated header when none is set. */
    @JsonIgnore
    public UpstreamOAuthSubjectSource effectiveSubjectTokenSource() {
        return subjectTokenSource != null ? subjectTokenSource : UpstreamOAuthSubjectSource.DELEGATED_HEADER;
    }

    /** the subject token type in force. */
    @JsonIgnore
    public String effectiveSubjectTokenType() {
        return blank(subjectTokenType) ? ACCESS_TOKEN_TYPE : subjectTokenType.trim();
    }

    /** the requested token type in force. */
    @JsonIgnore
    public String effectiveRequestedTokenType() {
        return blank(requestedTokenType) ? ACCESS_TOKEN_TYPE : requestedTokenType.trim();
    }

    /** the actor mode in force: client authentication only when none is set. */
    @JsonIgnore
    public UpstreamOAuthActor effectiveActor() {
        return actor != null ? actor : UpstreamOAuthActor.CLIENT;
    }

    /**
     * whether an issued JWT with no {@code act} claim is refused. When not set: true for a plain exchange, false when
     * an identity provider issues the token, since an identity provider's token often names no actor and the gateway
     * records itself as the actor anyway.
     */
    @JsonIgnore
    public boolean effectiveRequireActClaim() {
        return requireActClaim != null ? requireActClaim : identityProvider == null;
    }

    /** whether this exchange uses the identity provider's on-behalf-of flow (Entra) instead of RFC 8693. */
    @JsonIgnore
    public boolean isOnBehalfOf() {
        return isTokenExchange() && identityProvider != null && identityProvider.usesOnBehalfOf();
    }

    /** The client authentication in force: Basic when none is set. */
    @JsonIgnore
    public UpstreamOAuthClientAuth effectiveClientAuth() {
        return clientAuth != null ? clientAuth : UpstreamOAuthClientAuth.CLIENT_SECRET_BASIC;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
