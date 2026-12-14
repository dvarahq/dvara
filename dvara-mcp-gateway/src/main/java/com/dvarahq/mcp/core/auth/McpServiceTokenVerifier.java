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

import com.dvarahq.gateway.core.auth.ServiceTokenVerifier;

import java.util.List;
import java.util.Map;

/**
 * The gateway's {@link ServiceTokenVerifier}, over the issuers and keys user tokens are checked with
 * ({@code dvara.user-tokens.issuers}, the MCP plane's authorization servers, the control plane's MCP sign-in providers).
 * Signature, issuer, expiry and audience are {@link McpAccessTokenValidator#validateUser}'s.
 *
 * <ul>
 *   <li>A1, the control plane: an issuer with {@code service-tokens: true}, {@code dvara_principal: service}; the workspace is
 *       {@code workspace} (required), the scopes {@code scope}, the agent {@code dvara_agent_caller}.</li>
 *   <li>A4, an identity provider's client: an issuer's {@code service-clients} entry whose client the token is
 *       ({@link McpOAuthProperties.ServiceClient}); workspace, scopes and agent from the entry.</li>
 * </ul>
 * A token that says it is a service token ({@code dvara_principal: service}) and fails is refused; any other token
 * that is not one of these is {@link NotService}, for the other checks.
 */
public class McpServiceTokenVerifier implements ServiceTokenVerifier {

    /** The claim and value the control plane marks its service tokens with. */
    public static final String PRINCIPAL_CLAIM = "dvara_principal";
    public static final String SERVICE = "service";
    /** The claim naming the calling agent. */
    public static final String AGENT_CLAIM = "dvara_agent_caller";

    private final McpAccessTokenValidator validator;

    public McpServiceTokenVerifier(McpAccessTokenValidator validator) {
        this.validator = validator;
    }

    @Override
    public Outcome check(String token) {
        if (token == null || !McpAccessTokenValidator.looksLikeJwt(token.trim())) {
            return new NotService();
        }
        String raw = token.trim();
        McpAccessTokenValidator.ValidatedToken t;
        try {
            t = validator.validateUser(raw);
        } catch (McpAccessTokenValidator.WrongAudienceException e) {
            return claimsService(raw) ? new Refused(INVALID, "The service token was not issued for this gateway: "
                    + e.getMessage()) : new NotService();
        } catch (RuntimeException e) {
            return claimsService(raw) ? new Refused(INVALID, "The service token is not valid: " + e.getMessage())
                    : new NotService();
        }
        Map<String, Object> claims = t.claims();
        McpOAuthProperties.AuthorizationServer server = validator.serverSettings(t.issuer());
        boolean controlPlaneService = SERVICE.equals(claims.get(PRINCIPAL_CLAIM));
        if (controlPlaneService) {
            if (server == null || !server.isServiceTokens()) {
                return new Refused(INVALID, "Service tokens from this issuer are not accepted (service-tokens is off)");
            }
            if (!(claims.get("workspace") instanceof String workspace) || workspace.isBlank()) {
                return new Refused(INVALID, "The service token names no workspace");
            }
            return new Service(new ServiceCaller(t.issuer(), t.subject(), t.clientId(), workspace.trim(),
                    McpAccessTokenValidator.scopesOf(claims), text(claims.get(AGENT_CLAIM)), true));
        }
        if (server != null && server.getServiceClients() != null) {
            for (McpOAuthProperties.ServiceClient client : server.getServiceClients()) {
                if (client == null || client.getClientId() == null || client.getClientId().isBlank()
                        || client.getWorkspace() == null || client.getWorkspace().isBlank()) {
                    continue;
                }
                if (isClient(client, claims, t.subject())) {
                    List<String> scopes = client.getScopes() != null && !client.getScopes().isEmpty()
                            ? client.getScopes() : McpAccessTokenValidator.scopesOf(claims);
                    return new Service(new ServiceCaller(t.issuer(), t.subject(), client.getClientId(),
                            client.getWorkspace().trim(), scopes, text(client.getAgent()), false));
                }
            }
        }
        return new NotService();
    }

    /** A client-credentials token of {@code client}: its {@code client_id}/{@code clientId}, or its {@code sub}. */
    static boolean isClient(McpOAuthProperties.ServiceClient client, Map<String, Object> claims, String subject) {
        String id = client.getClientId().trim();
        if (id.equals(text(claims.get("client_id"))) || id.equals(text(claims.get("clientId")))
                || id.equals(subject)) {
            return true;
        }
        return client.getSubject() != null && !client.getSubject().isBlank()
                && client.getSubject().trim().equals(subject);
    }

    /** Whether the token, unverified, says it is a service token from the control plane. */
    private static boolean claimsService(String token) {
        try {
            return SERVICE.equals(com.nimbusds.jwt.SignedJWT.parse(token).getJWTClaimsSet().getClaim(PRINCIPAL_CLAIM));
        } catch (Exception e) {
            return false;
        }
    }

    private static String text(Object value) {
        return value instanceof String s && !s.isBlank() ? s.trim() : null;
    }
}
