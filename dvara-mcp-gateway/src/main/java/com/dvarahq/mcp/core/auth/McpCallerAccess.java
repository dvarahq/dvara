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
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.registry.AllowedCallers;

import java.util.Locale;
import java.util.Map;

/**
 * Who may use an MCP server: its allowed users, checked on tools/call (the registry filter
 * refuses with {@value #CODE}) and on tools/list (an unlisted caller gets none of the server's tools, except an
 * enrolled runtime's catalogue-only startup discovery; see {@link McpCaller#runtimeCatalogueDiscovery()}).
 *
 * <p>The user is the verified OAuth caller (its {@code sub}, {@code email} claim and groups), else the verified
 * delegated token ({@link UserTokenVerifier}); the API key is the calling key. The {@code agents} list matches the
 * calling agent a service token names ({@code dvara_agent_caller}), and nothing else.
 */
public final class McpCallerAccess {

    /** The error code and audit event of a refused caller. */
    public static final String CODE = "MCP_CALLER_NOT_ALLOWED";

    private McpCallerAccess() {
    }

    /** Whether {@code caller} may use {@code server}: always, when the server has no list. */
    public static boolean admits(McpServer server, AllowedCallers.Caller caller) {
        return server == null || AllowedCallers.admittedBy(server.getAllowedUsers(), caller) != null;
    }

    /** The caller of a listing. */
    public static AllowedCallers.Caller of(McpCaller caller) {
        if (caller == null) {
            return null;
        }
        if (caller.method() == McpCaller.Method.OAUTH) {
            return new AllowedCallers.Caller(caller.subject(), email(caller.claims(), caller.subject()),
                    caller.groups(), null, null);
        }
        // An API key or service caller acting for a verified user is that user, with the calling agent
        // and key; the same caller tools/call is decided for.
        var user = caller.delegatedUser();
        return user != null
                ? new AllowedCallers.Caller(user.subject(), user.email(), user.groups(), caller.agentId(),
                        caller.apiKeyId())
                : new AllowedCallers.Caller(null, null, null, caller.agentId(), caller.apiKeyId());
    }

    /**
     * The refusal of an API key caller's delegated user token, or null: one for another workspace always;
     * one issued for another app only when the server's list names users or groups (a passed-through token may be
     * meant for the upstream). {@code [code, message]}.
     */
    public static String[] tokenRefusal(McpRequest request, McpServer server, UserTokenVerifier verifier) {
        if ("oauth".equals(request.getAuthMethod()) || verifier == null || request.getDelegatedToken() == null
                || request.getDelegatedToken().isBlank()) {
            return null;
        }
        UserTokenVerifier.Outcome outcome = verifier.check(request.getDelegatedToken());
        if (outcome instanceof UserTokenVerifier.Verified v && !v.user().fitsWorkspace(request.getWorkspaceId())) {
            return new String[]{com.dvarahq.gateway.core.auth.UserTokenAudiences.WRONG_WORKSPACE,
                    "The user token names another workspace than the caller's"};
        }
        if (outcome instanceof UserTokenVerifier.WrongAudience wrong && server != null
                && AllowedCallers.restricts(server.getAllowedUsers())
                && (!server.getAllowedUsers().users().isEmpty() || !server.getAllowedUsers().groups().isEmpty())) {
            return new String[]{com.dvarahq.gateway.core.auth.UserTokenAudiences.WRONG_AUDIENCE,
                    "The user token was not issued for this gateway: " + wrong.reason()};
        }
        return null;
    }

    /** The caller of a request; {@code verifier} reads the delegated token of an API key caller, when given. */
    public static AllowedCallers.Caller of(McpRequest request, UserTokenVerifier verifier) {
        if ("business_task".equals(request.getAuthMethod()) && request.getBusinessTaskId() != null) {
            return new AllowedCallers.Caller(request.getAuthSubject(), null, null, request.getCallingAgent(), null);
        }
        if ("oauth".equals(request.getAuthMethod())) {
            return new AllowedCallers.Caller(request.getAuthSubject(),
                    email(request.getCallerClaims(), request.getAuthSubject()), request.getAuthGroups(), null, null);
        }
        // The delegated user the auth filter read, once, for this call and its audit.
        if (request.getDelegatedUserId() != null) {
            return new AllowedCallers.Caller(request.getDelegatedUserId(), request.getDelegatedUserEmail(),
                    request.getDelegatedUserGroups(), request.getCallingAgent(), request.getApiKeyId());
        }
        if (request.getCallingAgent() != null && (verifier == null || request.getDelegatedToken() == null)) {
            return new AllowedCallers.Caller(null, null, null, request.getCallingAgent(), request.getApiKeyId());
        }
        if (verifier != null && request.getDelegatedToken() != null && !request.getDelegatedToken().isBlank()) {
            var user = verifier.verify(request.getDelegatedToken()).orElse(null);
            if (user != null && user.fitsWorkspace(request.getWorkspaceId())) {
                return new AllowedCallers.Caller(user.subject(), user.email(), user.groups(),
                        request.getCallingAgent(), request.getApiKeyId());
            }
        }
        return new AllowedCallers.Caller(null, null, null, request.getCallingAgent(), request.getApiKeyId());
    }

    private static String email(Map<String, String> claims, String subject) {
        String value = claims != null && claims.get("email") != null && !claims.get("email").isBlank()
                ? claims.get("email") : subject != null && subject.contains("@") ? subject : null;
        return value == null ? null : value.trim().toLowerCase(Locale.ROOT);
    }
}
