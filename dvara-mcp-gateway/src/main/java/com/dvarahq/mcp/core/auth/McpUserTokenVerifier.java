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

import com.dvarahq.gateway.core.auth.UserTokenVerifier;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The gateway's {@link UserTokenVerifier}: a user's token is checked like an MCP access token
 * ({@link McpAccessTokenValidator#validateUser}), against the MCP plane's authorization servers, those the control plane's MCP
 * sign-in settings add, and {@code dvara.user-tokens.issuers}. Groups come from the MCP plane's groups claim
 * ({@code dvara.mcp-gateway.oauth.groups-claim}); the email from {@code email}, else a {@code sub} that is an email.
 */
public class McpUserTokenVerifier implements UserTokenVerifier {

    /** Issuers trusted for user tokens only, such as the control plane's product token issuer. */
    @ConfigurationProperties("dvara.user-tokens")
    public static class Issuers {
        private List<McpOAuthProperties.AuthorizationServer> issuers = new ArrayList<>();

        public List<McpOAuthProperties.AuthorizationServer> getIssuers() {
            return issuers;
        }

        public void setIssuers(List<McpOAuthProperties.AuthorizationServer> issuers) {
            this.issuers = issuers == null ? new ArrayList<>() : issuers;
        }
    }

    private final McpAccessTokenValidator validator;
    private final String groupsClaim;

    public McpUserTokenVerifier(McpAccessTokenValidator validator, String groupsClaim) {
        this.validator = validator;
        this.groupsClaim = groupsClaim == null || groupsClaim.isBlank() ? "groups" : groupsClaim;
        this.services = new McpServiceTokenVerifier(validator);
    }

    private final McpServiceTokenVerifier services;

    /** The service-token check over the same issuers and keys. */
    public McpServiceTokenVerifier services() {
        return services;
    }

    @Override
    public Outcome check(String token) {
        if (token == null || !McpAccessTokenValidator.looksLikeJwt(token.trim())) {
            return new NoUser("not a JWT");
        }
        try {
            McpAccessTokenValidator.ValidatedToken t = validator.validateUser(token.trim());
            // A service token is a caller, never a user on whose behalf a call is made.
            if (McpServiceTokenVerifier.SERVICE.equals(t.claims().get(McpServiceTokenVerifier.PRINCIPAL_CLAIM))) {
                return new NoUser("a service token names no user");
            }
            return new Verified(new VerifiedUser(t.issuer(), t.subject(), email(t.claims(), t.subject()),
                    McpCaller.groups(t.claims(), groupsClaim), t.workspaceId(), strings(t.claims().get("workspaces")),
                    McpAccessTokenValidator.scopesOf(t.claims())));
        } catch (McpAccessTokenValidator.WrongAudienceException e) {
            return new WrongAudience(issuerOf(token), e.getMessage());
        } catch (RuntimeException e) {
            return new NoUser(e.getMessage());
        }
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof java.util.Collection<?> list)) {
            return List.of();
        }
        return list.stream().filter(v -> v instanceof String s && !s.isBlank()).map(String::valueOf).toList();
    }

    private static String issuerOf(String token) {
        try {
            return com.nimbusds.jwt.SignedJWT.parse(token.trim()).getJWTClaimsSet().getIssuer();
        } catch (Exception e) {
            return null;
        }
    }

    private static String email(Map<String, Object> claims, String subject) {
        Object email = claims == null ? null : claims.get("email");
        String value = email instanceof String s && !s.isBlank() ? s
                : subject != null && subject.contains("@") ? subject : null;
        return value == null ? null : value.trim().toLowerCase(Locale.ROOT);
    }
}
