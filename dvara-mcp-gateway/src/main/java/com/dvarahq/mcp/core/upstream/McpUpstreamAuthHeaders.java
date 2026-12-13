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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpCredentialPlacement;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.mcp.McpUpstreamAuth;
import com.dvarahq.gateway.core.mcp.McpUpstreamAuthRules;
import com.dvarahq.gateway.core.mcp.McpUpstreamHeader;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * The headers the gateway authenticates to an MCP server with, the same on every transport and on the tool
 * sync: the credential where the server's {@link McpUpstreamAuth} puts it, then the extra headers resolved for the
 * call.
 *
 * <p>{@link #resolve} works the extra headers out once per call, and refuses the call when one cannot be sent: a
 * secret that does not resolve, a placeholder the caller has no value for, a value with a line break, or settings that
 * break {@link McpUpstreamAuthRules}. Nothing is sent in that case. {@link #apply} then writes them on each request.
 * No value is ever logged or audited; a refusal names the header, never its value.
 */
public final class McpUpstreamAuthHeaders {

    /** The error code of a call refused because its upstream headers could not be sent. */
    public static final String REFUSED_CODE = "MCP_UPSTREAM_AUTH_REFUSED";

    private McpUpstreamAuthHeaders() {
    }

    /** The outcome of {@link #resolve}. */
    public sealed interface Resolution permits Resolved, Refused {
    }

    /** The extra headers for the call, by name in order. Empty when the server asks for none. */
    public record Resolved(Map<String, String> headers) implements Resolution {
    }

    /**
     * The call cannot be sent.
     *
     * @param status 502 when only an administrator can fix it (a secret, the settings), 403 when it is the caller's
     *               (a placeholder with no value for this caller)
     * @param reason a short, stable reason for the audit record
     * @param header the header it is about, or null; a name, never a value
     */
    public record Refused(int status, String reason, String header, String message) implements Resolution {
    }

    /**
     * Works out the extra headers for one call.
     *
     * @param request    the call, for the caller's values and headers; null for the tool sync, which has no caller
     *                   and so sends no templated or forwarded header
     * @param credential the credential the call sends, to check a Basic one has the {@code user:password} form
     * @param secrets    resolves a secret header's credential reference, as the server's own reference is resolved
     */
    public static Resolution resolve(McpServer server, McpRequest request, String credential,
                                     Function<String, Optional<String>> secrets) {
        return resolve(server, request, credential, secrets, false);
    }

    /**
     * As {@link #resolve(McpServer, McpRequest, String, Function)}, accepting the OAuth authorization code grant
     * when {@code authorizationCodeAllowed}: the gateway gets that access from the control plane.
     */
    public static Resolution resolve(McpServer server, McpRequest request, String credential,
                                     Function<String, Optional<String>> secrets, boolean authorizationCodeAllowed) {
        McpUpstreamAuth auth = server.getUpstreamAuth();
        if (auth == null || auth.isEmpty()) {
            return new Resolved(Map.of());
        }
        // The token URL's https:// rule is the token client's, which knows a test server on loopback.
        List<String> problems = McpUpstreamAuthRules.problems(auth, server.getAuthMode(), true,
                authorizationCodeAllowed);
        if (!problems.isEmpty()) {
            return new Refused(502, "invalid_settings", null,
                    "The upstream authentication settings of MCP server '" + server.getServerId()
                            + "' are not valid: " + String.join(" ", problems));
        }
        if (auth.effectivePlacement() == McpCredentialPlacement.BASIC && credential != null && !credential.isBlank()
                && credential.indexOf(':') < 0) {
            return new Refused(502, "basic_credential_not_user_password", "Authorization",
                    "MCP server '" + server.getServerId() + "' uses Basic authentication, and its credential is not "
                            + "in the user:password form");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (McpUpstreamHeader h : auth.getHeaders() != null ? auth.getHeaders() : List.<McpUpstreamHeader>of()) {
            String name = h.getName().trim();
            String value;
            switch (h.getKind()) {
                case LITERAL -> value = h.getValue();
                case SECRET -> {
                    value = secrets.apply(h.getValue().trim()).orElse(null);
                    if (value == null || value.isBlank()) {
                        return new Refused(502, "secret_unresolved", name, "The secret for header " + name
                                + " of MCP server '" + server.getServerId() + "' could not be resolved");
                    }
                }
                case TEMPLATE -> {
                    if (request == null) {
                        continue;   // the tool sync has no caller
                    }
                    value = McpUpstreamAuthRules.render(h.getValue(), variable -> variable(request, variable));
                    if (value == null) {
                        return new Refused(403, "caller_value_missing", name, "Header " + name + " of MCP server '"
                                + server.getServerId() + "' needs a value this caller does not have");
                    }
                }
                default -> throw new IllegalStateException("Unknown header kind " + h.getKind());
            }
            if (McpUpstreamAuthRules.valueProblem(value) != null) {
                return new Refused(h.getKind() == McpUpstreamHeader.Kind.TEMPLATE ? 403 : 502, "value_not_sendable",
                        name, "The value for header " + name + " of MCP server '" + server.getServerId()
                                + "' cannot be sent: " + McpUpstreamAuthRules.valueProblem(value));
            }
            headers.put(name, value);
        }
        if (request != null && auth.getForwardHeaders() != null && request.getClientHeaders() != null) {
            for (String name : auth.getForwardHeaders()) {
                String value = request.getClientHeaders().get(name.trim().toLowerCase(Locale.ROOT));
                // An allow-listed header the client did not send is not sent; nothing else is ever forwarded.
                if (value != null && McpUpstreamAuthRules.valueProblem(value) == null) {
                    headers.put(name.trim(), value);
                }
            }
        }
        return new Resolved(headers);
    }

    /**
     * Writes the credential, where the server puts it, and the call's extra headers ({@link McpServer#getCallHeaders()}).
     * Nothing is written for a blank credential, as before, nor for a SigV4 server's AWS key.
     */
    public static void apply(McpServer server, String credential, BiConsumer<String, String> header) {
        // A SigV4 server's credential is an AWS key: it signs the request and is never sent as a header.
        if (credential != null && !credential.isBlank() && !McpUpstreamSigV4.applies(server)) {
            Map.Entry<String, String> placed = credentialHeader(server, credential);
            header.accept(placed.getKey(), placed.getValue());
        }
        if (server.getCallHeaders() != null) {
            server.getCallHeaders().forEach(header);
        }
    }

    /** {@link #apply} into a map, in order. */
    public static Map<String, String> headers(McpServer server, String credential) {
        Map<String, String> out = new LinkedHashMap<>();
        apply(server, credential, out::put);
        return out;
    }

    /**
     * The credential's header. A {@code REST_BRIDGE} server with no placement set and a {@code restBridgeAuthHeader}
     * keeps sending the raw credential in that header, as before.
     */
    static Map.Entry<String, String> credentialHeader(McpServer server, String credential) {
        McpUpstreamAuth auth = server.getUpstreamAuth();
        McpCredentialPlacement placement = auth != null ? auth.getPlacement() : null;
        if (placement == null && server.getTransport() == McpTransport.REST_BRIDGE
                && server.getRestBridgeAuthHeader() != null && !server.getRestBridgeAuthHeader().isBlank()) {
            return Map.entry(server.getRestBridgeAuthHeader(), credential);
        }
        if (placement == null || placement == McpCredentialPlacement.BEARER) {
            return Map.entry("Authorization", "Bearer " + credential);
        }
        if (placement == McpCredentialPlacement.BASIC) {
            return Map.entry("Authorization", "Basic "
                    + Base64.getEncoder().encodeToString(credential.getBytes(StandardCharsets.UTF_8)));
        }
        String scheme = auth.getScheme() != null && !auth.getScheme().isBlank() ? auth.getScheme().trim() + " " : "";
        return Map.entry(auth.getHeaderName().trim(), scheme + credential);
    }

    /**
     * Whether the server's headers differ from one caller to the next. Such a server is never pooled: a client is
     * built with its headers fixed, so a pooled one would send the first caller's values for everyone.
     */
    public static boolean perCaller(McpServer server) {
        return server.getUpstreamAuth() != null && server.getUpstreamAuth().isPerCaller();
    }

    /**
     * What a pooled client is built from, for its fingerprint: the settings and the resolved values, so a changed
     * setting or a rotated secret builds a new client. Hashed by the caller, never kept in plain form.
     */
    static String fingerprintMaterial(McpServer server) {
        if (server.getUpstreamAuth() == null && server.getCallHeaders() == null) {
            return "";
        }
        return server.getUpstreamAuth() + " " + (server.getCallHeaders() == null ? null
                : new java.util.TreeMap<>(server.getCallHeaders()));
    }

    /** A placeholder's value for this caller, or null. */
    static String variable(McpRequest request, String name) {
        return switch (name) {
            case "user.id" -> request.getUserId();
            case "workspace.id" -> request.getWorkspaceId();
            case "key.id" -> request.getApiKeyId();
            case "auth.issuer" -> request.getAuthIssuer();
            case "client.id" -> request.getClientId();
            default -> name.startsWith(McpUpstreamAuthRules.CLAIM_PREFIX) && request.getCallerClaims() != null
                    ? request.getCallerClaims().get(name.substring(McpUpstreamAuthRules.CLAIM_PREFIX.length()))
                    : null;
        };
    }
}
