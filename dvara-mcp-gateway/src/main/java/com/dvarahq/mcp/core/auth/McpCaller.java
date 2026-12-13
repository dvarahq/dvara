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

import java.util.List;

/**
 * Who is calling the MCP plane, once their credential has been checked. Holds no credential: the
 * raw API key or access token never leaves the authenticator, so this can be logged and audited.
 *
 * @param method      how the caller authenticated
 * @param workspaceId the workspace the call belongs to
 * @param principal   the name recorded as the call's user: the API key's name, or the token's {@code sub}
 * @param apiKeyId    the API key's id; null for an OAuth caller
 * @param scopes      the key's or the token's scopes
 * @param issuer      the authorization server that issued the token; null for an API key
 * @param subject     the token's {@code sub}; null for an API key
 * @param client      the OAuth client the token was issued to; null for an API key
 * @param claims      the token's top-level claims with a text, number or true/false value, for an upstream header
 *                    templated from one; empty for an API key. Claims, never the token.
 * @param groups      the token's groups claim, for MCP policy ({@code context.auth.groups}); empty for an API
 *                    key or a token without one
 * @param agentId     the calling agent a service token names ({@code dvara_agent_caller}); null for none
 * @param delegatedUser the user on whose behalf an API key or service caller acts: the verified
 *                    {@code X-Dvara-Delegated-Authorization} token, for allowed users, listing, narrow scopes and
 *                    audit alike; null for none
 * @param controlPlaneServiceToken true only when the control plane issued this caller token through its runtime-service
 *                    branch; never inferred from a caller-controlled subject
 */
public record McpCaller(Method method, String workspaceId, String principal, String apiKeyId,
                        List<String> scopes, String issuer, String subject, McpClientIdentity client,
                        java.util.Map<String, String> claims, List<String> groups, String agentId,
                        com.dvarahq.gateway.core.auth.UserTokenVerifier.VerifiedUser delegatedUser,
                        boolean controlPlaneServiceToken) {

    public enum Method {
        API_KEY,
        OAUTH,
        /** A service token (the control plane's for a runtime, or an identity provider's client). */
        SERVICE;

        /** The value recorded in audit events and offered to policy. */
        public String value() {
            return name().toLowerCase();
        }
    }

    public McpCaller {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
        claims = claims == null ? java.util.Map.of() : java.util.Map.copyOf(claims);
        groups = groups == null ? List.of() : List.copyOf(groups);
    }

    /** A caller acting for no one, with no calling agent. */
    public McpCaller(Method method, String workspaceId, String principal, String apiKeyId,
                     List<String> scopes, String issuer, String subject, McpClientIdentity client,
                     java.util.Map<String, String> claims, List<String> groups) {
        this(method, workspaceId, principal, apiKeyId, scopes, issuer, subject, client, claims, groups, null, null,
                false);
    }

    public McpCaller(Method method, String workspaceId, String principal, String apiKeyId,
                     List<String> scopes, String issuer, String subject, McpClientIdentity client,
                     java.util.Map<String, String> claims, List<String> groups, String agentId,
                     com.dvarahq.gateway.core.auth.UserTokenVerifier.VerifiedUser delegatedUser) {
        this(method, workspaceId, principal, apiKeyId, scopes, issuer, subject, client, claims, groups, agentId,
                delegatedUser, false);
    }

    /** This caller, acting for {@code user}. */
    public McpCaller withDelegatedUser(com.dvarahq.gateway.core.auth.UserTokenVerifier.VerifiedUser user) {
        return new McpCaller(method, workspaceId, principal, apiKeyId, scopes, issuer, subject, client, claims, groups,
                agentId, user, controlPlaneServiceToken);
    }

    /** Every credential's scopes the call carries: the caller's, then the delegated user's token's. */
    public List<List<String>> credentialScopes() {
        return delegatedUser == null ? List.of(scopes) : List.of(scopes, delegatedUser.scopes());
    }

    /**
     * Whether this is an enrolled agent runtime reading the catalogue for startup discovery, rather than an
     * agent or user attempting to use a server. The control plane's runtime token has an {@code agents:<runtimeId>} subject
     * and names neither a calling agent nor a delegated user. This distinction is intentionally narrow: other
     * service clients, and every execution-time token, remain subject to the server's allowed users.
     */
    public boolean runtimeCatalogueDiscovery() {
        return method == Method.SERVICE && controlPlaneServiceToken && subject != null && subject.startsWith("agents:")
                && agentId == null && delegatedUser == null;
    }

    /**
     * Whether this caller may call {@code tool} of {@code serverId}: every credential that narrows
     * {@code mcp:call} to tools names this one.
     */
    public boolean mayCallTool(String serverId, String tool) {
        return com.dvarahq.gateway.core.auth.NarrowScopes.allowsTool(credentialScopes(), serverId, tool);
    }

    /** A caller with claims and no groups. */
    public McpCaller(Method method, String workspaceId, String principal, String apiKeyId,
                     List<String> scopes, String issuer, String subject, McpClientIdentity client,
                     java.util.Map<String, String> claims) {
        this(method, workspaceId, principal, apiKeyId, scopes, issuer, subject, client, claims, List.of());
    }

    /**
     * The names in a token's groups claim: a list of strings, or one string holding names split by spaces or
     * commas. Anything else, and blank names, are left out. Empty when the claim is absent.
     */
    public static List<String> groups(java.util.Map<String, Object> claims, String claimName) {
        if (claims == null || claimName == null || claimName.isBlank()) {
            return List.of();
        }
        Object value = claims.get(claimName);
        java.util.List<String> out = new java.util.ArrayList<>();
        if (value instanceof java.util.Collection<?> list) {
            for (Object item : list) {
                if (item instanceof String s && !s.isBlank()) {
                    out.add(s.strip());
                }
            }
        } else if (value instanceof String s) {
            for (String part : s.split("[\\s,]+")) {
                if (!part.isBlank()) {
                    out.add(part);
                }
            }
        }
        return List.copyOf(new java.util.LinkedHashSet<>(out));
    }

    /** The caller with no claims: an API key, or a token whose claims are not offered. */
    public McpCaller(Method method, String workspaceId, String principal, String apiKeyId,
                     List<String> scopes, String issuer, String subject, McpClientIdentity client) {
        this(method, workspaceId, principal, apiKeyId, scopes, issuer, subject, client, null);
    }

    /** The claims an upstream header can be templated from: text, number and true/false values only. */
    public static java.util.Map<String, String> templatableClaims(java.util.Map<String, Object> claims) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        if (claims != null) {
            claims.forEach((name, value) -> {
                if (name != null && (value instanceof String || value instanceof Number || value instanceof Boolean)) {
                    out.put(name, String.valueOf(value));
                }
            });
        }
        return out;
    }

    /** The caller with no client identity. */
    public McpCaller(Method method, String workspaceId, String principal, String apiKeyId,
                     List<String> scopes, String issuer, String subject) {
        this(method, workspaceId, principal, apiKeyId, scopes, issuer, subject, null, null);
    }
}
