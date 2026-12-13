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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.mcp.core.auth.McpAuthOutcome;
import com.dvarahq.mcp.core.auth.McpCaller;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import com.dvarahq.mcp.server.config.NativeMcpServerConfiguration;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Transport-level guard in front of the northbound native MCP servlet ({@code /mcp}).
 * The SDK servlet owns the JSON-RPC body, so the spec's HTTP-level MUSTs and
 * DVARA's workspace binding are enforced here, ahead of it:
 *
 * <ul>
 *   <li><b>Origin</b> validation (DNS-rebinding defense). A present {@code Origin} not in
 *       the configured allow-list is rejected 403. Absent {@code Origin} (non-browser
 *       clients like Spring AI's MCP client) is allowed.</li>
 *   <li><b>Accept</b> on POST must list both {@code application/json} and
 *       {@code text/event-stream} (the client MUST per the Streamable HTTP spec).</li>
 *   <li><b>Bearer→workspace</b>: resolves {@code Authorization: Bearer <credential>} through
 *       {@link McpCallerAuthenticator} — an ACTIVE API key, or (with
 *       {@code dvara.mcp-gateway.oauth.enabled}) an OAuth access token issued for this resource — and
 *       stashes the workspace id on the request (consumed by the tool plumbing).
 *       Missing/invalid/revoked → 401, with an RFC 9728 {@code WWW-Authenticate} challenge when OAuth
 *       is on.</li>
 *   <li><b>No token in the query string</b>: a request carrying {@code access_token} in its URI is
 *       refused 400 (MCP 2026-07-28, <i>Token Requirements</i>; OAuth 2.1 §5.1). It is never read.</li>
 * </ul>
 *
 * <p><b>MCP-Protocol-Version</b> is not validated here, and this filter is not where negotiation
 * happens. {@link DvaraNativeMcpHandler} answers {@code initialize} itself — it does not delegate to
 * the embedded SDK server — and negotiates against the handshake revisions it actually implements
 * ({@code HANDSHAKE_PROTOCOL_VERSIONS}: {@code 2025-11-25} and {@code 2025-06-18}). The stateless revision,
 * {@code 2026-07-28}, has no handshake; {@link McpHeaderGate} and {@link NativeMcpServlet} apply it per request
 *.</p>
 *
 * <p>This javadoc previously said the SDK was "the authority on which protocol revisions it
 * supports" and negotiated at {@code initialize}. That is true of the SDK and was never true of
 * this path, and the gap it papered over was the handler echoed whatever version the client
 * asked for, including ones that do not exist. Duplicating a version list <em>here</em> is still
 * the wrong move — but the reason is that the handler owns the decision, not that the SDK does.</p>
 *
 * <p>Only applies to the exact native endpoint path; the legacy REST surface
 * ({@code /mcp/{serverId}/...}) keeps its own auth.</p>
 *
 * <p><b>A server's own address.</b> {@code /mcp/{serverId}} is forwarded here by
 * {@link McpServerAddressFilter}, with the server in {@link #SERVER_ATTR}, so every check above runs on it as on
 * {@code /mcp}. Then the server must be an ACTIVE server of the caller's workspace, or the request is refused
 * {@code 404} as an unknown server, before the body is read and before anything is sent to a server. The
 * {@code X-Dvara-Virtual-Server} header is refused there ({@code 400}): the address already names one server.</p>
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class NativeMcpEndpointFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(NativeMcpEndpointFilter.class);

    /** Request attributes set on success, read by the tool plumbing. */
    public static final String WORKSPACE_ATTR = "dvara.mcp.native.workspaceId";
    public static final String API_KEY_ATTR = "dvara.mcp.native.apiKeyName";
    /** The raw bearer token — carried into the McpRequest so the governance chain's auth filter re-validates it. */
    public static final String RAW_KEY_ATTR = "dvara.mcp.native.rawKey";
    /** The selected virtual server name, from the {@code X-Dvara-Virtual-Server} header (optional). */
    public static final String VIRTUAL_ATTR = "dvara.mcp.native.virtualServer";
    public static final String VIRTUAL_HEADER = "X-Dvara-Virtual-Server";
    /** The caller-supplied delegated (on-behalf-of) token, from {@code X-Dvara-Delegated-Authorization}. */
    public static final String DELEGATED_ATTR = "dvara.mcp.native.delegatedToken";
    public static final String DELEGATED_HEADER = "X-Dvara-Delegated-Authorization";

    /**
     * The server a request to its own address ({@code /mcp/{serverId}}) names, set by
     * {@link McpServerAddressFilter} before it forwards the request here.
     */
    public static final String SERVER_ATTR = "dvara.mcp.native.server";

    /** The calling key's scopes, for the handler's {@code tools/list} check. */
    public static final String SCOPES_ATTR = "dvara.mcp.native.scopes";

    /** How the caller authenticated ({@code api_key} or {@code oauth}), and the token's issuer. */
    public static final String AUTH_METHOD_ATTR = "dvara.mcp.native.authMethod";
    public static final String AUTH_ISSUER_ATTR = "dvara.mcp.native.authIssuer";
    /** The authenticated caller, so a request's scopes are checked on its body before anything runs. */
    public static final String CALLER_ATTR = "dvara.mcp.native.caller";

    private final McpCallerAuthenticator authenticator;
    private final List<String> allowedOrigins;
    private final com.dvarahq.core.workspace.WorkspaceRepository workspaces;
    /** Where a server's own address is checked against the caller's workspace; null skips the check. */
    private com.dvarahq.gateway.core.mcp.McpServerRepository servers;

    public void setServers(com.dvarahq.gateway.core.mcp.McpServerRepository servers) {
        this.servers = servers;
    }

    /** Where a refusal for a suspended workspace is recorded. Null records nothing; the 403 does not change. */
    private com.dvarahq.core.audit.AuditWriter auditWriter;

    public void setAuditWriter(com.dvarahq.core.audit.AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /** How much of a refused request's body is read to name its JSON-RPC method in the audit record. */
    static final int METHOD_PEEK_BYTES = 64 * 1024;

    public NativeMcpEndpointFilter(ApiKeyRepository apiKeyRepository, List<String> allowedOrigins) {
        this(apiKeyRepository, allowedOrigins, null);
    }

    /**
     * @param workspaces where a suspended workspace is detected. A native {@code tools/call}
     *                   was already refused by the filter chain, but {@code tools/list} never runs it,
     *                   so a suspended workspace could still list every tool. Null skips the check.
     */
    public NativeMcpEndpointFilter(ApiKeyRepository apiKeyRepository, List<String> allowedOrigins,
                                   com.dvarahq.core.workspace.WorkspaceRepository workspaces) {
        this(new McpCallerAuthenticator(apiKeyRepository), allowedOrigins, workspaces);
    }

    /** With the shared authenticator, so OAuth access tokens are accepted here when enabled. */
    public NativeMcpEndpointFilter(McpCallerAuthenticator authenticator, List<String> allowedOrigins,
                                   com.dvarahq.core.workspace.WorkspaceRepository workspaces) {
        this.authenticator = authenticator;
        this.allowedOrigins = allowedOrigins != null ? allowedOrigins : List.of();
        this.workspaces = workspaces;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Exact native endpoint only — legacy /mcp/{serverId}/... is handled elsewhere.
        return !NativeMcpServerConfiguration.MCP_ENDPOINT.equals(request.getServletPath())
                && !NativeMcpServerConfiguration.MCP_ENDPOINT.equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        // 1. Origin (DNS-rebinding defense).
        String origin = request.getHeader("Origin");
        if (origin != null && !originAllowed(origin)) {
            sendError(response, 403, "Origin not allowed");
            return;
        }

        // 2. Accept must list json + event-stream on POST (JSON-RPC requests).
        if ("POST".equalsIgnoreCase(request.getMethod())) {
            String accept = request.getHeader("Accept");
            if (accept == null || !accept.contains("application/json") || !accept.contains("text/event-stream")) {
                sendError(response, 400, "Accept must list application/json and text/event-stream");
                return;
            }
        }

        // 3. Never a token in the URI: it is in every access log and proxy log on the way.
        if (request.getParameter("access_token") != null
                || (request.getQueryString() != null && request.getQueryString().contains("access_token="))) {
            sendError(response, 400, "Access tokens must be sent in the Authorization header, not the query string");
            return;
        }

        // 4. Bearer → workspace.
        String rawKey = bearerToken(request.getHeader("Authorization"));
        // With the trace id, for the record of a refused credential type.
        McpAuthOutcome outcome = authenticator.authenticate(rawKey, response.getHeader(McpTraceIdFilter.HEADER));
        if (outcome instanceof McpAuthOutcome.Refused refused) {
            // The code, never the credential.
            log.warn("Native MCP auth failed: {}", refused.code());
            authenticator.challenge(refused).ifPresent(value -> response.setHeader("WWW-Authenticate", value));
            sendError(response, refused.status(), nativeMessage(refused));
            return;
        }
        McpCaller caller = ((McpAuthOutcome.Authenticated) outcome).caller();
        com.dvarahq.core.workspace.Workspace suspended = suspendedWorkspace(caller.workspaceId());
        if (suspended != null) {
            log.warn("Native MCP request refused: workspace {} is SUSPENDED", caller.workspaceId());
            writeSuspendedBlock(request, response, caller, suspended);
            sendError(response, 403, "Workspace is suspended");
            return;
        }
        request.setAttribute(SCOPES_ATTR, caller.scopes());
        request.setAttribute(CALLER_ATTR, caller);
        request.setAttribute(WORKSPACE_ATTR, caller.workspaceId());
        request.setAttribute(API_KEY_ATTR, caller.principal());
        request.setAttribute(RAW_KEY_ATTR, rawKey);
        request.setAttribute(AUTH_METHOD_ATTR, caller.method().value());
        if (caller.issuer() != null) {
            request.setAttribute(AUTH_ISSUER_ATTR, caller.issuer());
        }
        String virtual = request.getHeader(VIRTUAL_HEADER);   // optional virtual-server selector
        // A server's own address serves that server, of the caller's workspace, and no virtual server.
        if (request.getAttribute(SERVER_ATTR) instanceof String serverId) {
            if (virtual != null && !virtual.isBlank()) {
                sendError(response, 400, VIRTUAL_HEADER + " cannot be used on a server's own address; use /mcp");
                return;
            }
            if (!activeServer(caller.workspaceId(), serverId)) {
                log.warn("Native MCP request refused: no active MCP server '{}' in workspace {}", serverId,
                        caller.workspaceId());
                sendError(response, 404, "No active MCP server '" + serverId + "' in this workspace");
                return;
            }
        }
        if (virtual != null && !virtual.isBlank()) {
            request.setAttribute(VIRTUAL_ATTR, virtual.trim());
        }
        String delegated = request.getHeader(DELEGATED_HEADER);   // optional on-behalf-of token
        if (delegated != null && !delegated.isBlank()) {
            String token = bearerToken(delegated.trim());   // strip optional "Bearer "
            request.setAttribute(DELEGATED_ATTR, token);
            // The user it names, read once here, so tools/list sees the caller tools/call sees.
            request.setAttribute(CALLER_ATTR, authenticator.withDelegatedUser(caller, token));
        }

        chain.doFilter(request, response);
    }

    /**
     * Whether {@code serverId} is an ACTIVE server of the workspace, read as {@code tools/list} reads it. A
     * lookup failure lets the request through, as {@link McpHeaderGate} does: the governed chain still decides each
     * call.
     */
    private boolean activeServer(String workspaceId, String serverId) {
        if (servers == null || workspaceId == null) {
            return true;
        }
        try {
            return servers.findByWorkspaceId(workspaceId).stream()
                    .anyMatch(s -> serverId.equals(s.getServerId())
                            && com.dvarahq.mcp.core.virtual.VirtualMcpResolver.isActive(s));
        } catch (RuntimeException e) {
            log.warn("Could not read the MCP servers of workspace {}, allowing: {}", workspaceId, e.toString());
            return true;
        }
    }

    /**
     * The workspace when it is suspended, or null. Same posture as the MCP filter chain's check: a lookup failure lets
     * the request through.
     */
    private com.dvarahq.core.workspace.Workspace suspendedWorkspace(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return null;
        }
        try {
            return workspaces.findById(workspaceId)
                    .filter(w -> com.dvarahq.core.workspace.WorkspaceStatus.SUSPENDED.equals(w.getStatus()))
                    .orElse(null);
        } catch (RuntimeException e) {
            log.warn("Could not read status for workspace {}, allowing: {}", workspaceId, e.toString());
            return null;
        }
    }

    /**
     * {@code WORKSPACE_SUSPENDED_BLOCK}, as the MCP filter chain writes it for the per-server paths. This filter
     * refuses before the chain runs, so a refusal on {@code /mcp} left no record. Same event type and payload keys, so
     * one query finds every refusal for a suspended workspace; the key's id (never the key) and the auth method beside
     * them. Best effort: the 403 is the contract, and the record may not break it.
     */
    private void writeSuspendedBlock(HttpServletRequest request, HttpServletResponse response, McpCaller caller,
                                     com.dvarahq.core.workspace.Workspace workspace) {
        if (auditWriter == null) {
            return;
        }
        try {
            java.util.Map<String, Object> rpc = peekRpc(request);
            java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("reason", com.dvarahq.mcp.core.filter.McpWorkspaceContextFilter.suspendedReason(workspace));
            payload.put("plane", "mcp");
            if (request.getAttribute(SERVER_ATTR) instanceof String serverId) {
                payload.put("server_id", serverId);
            }
            String method = McpHeaderGate.header(request, McpHeaderGate.METHOD_HEADER);
            if (method == null && rpc.get("method") instanceof String m) {
                method = m;
            }
            if (method != null) {
                payload.put("operation", method);
            }
            if ("tools/call".equals(method) && rpc.get("params") instanceof java.util.Map<?, ?> params
                    && params.get("name") instanceof String tool) {
                payload.put("tool_name", tool);
            }
            if (caller.apiKeyId() != null) {
                payload.put("api_key_id", caller.apiKeyId());
            }
            payload.put("auth_method", caller.method().value());
            String traceId = response.getHeader(McpTraceIdFilter.HEADER);
            if (traceId != null) {
                payload.put("trace_id", traceId);
            }
            auditWriter.write(new com.dvarahq.core.audit.AuditEvent(com.dvarahq.core.id.Ids.newId(),
                    java.time.Instant.now(), caller.workspaceId(),
                    com.dvarahq.mcp.core.filter.McpWorkspaceContextFilter.BLOCK_EVENT, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}",
                    com.dvarahq.mcp.core.filter.McpWorkspaceContextFilter.BLOCK_EVENT, e.getMessage());
        }
    }

    /**
     * The JSON-RPC message of a request this filter refuses, read up to {@link #METHOD_PEEK_BYTES}, or an empty map. The
     * request is refused, so nothing else will read the body.
     */
    @SuppressWarnings("unchecked")
    static java.util.Map<String, Object> peekRpc(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return java.util.Map.of();
        }
        try {
            byte[] body = request.getInputStream().readNBytes(METHOD_PEEK_BYTES + 1);
            if (body.length == 0 || body.length > METHOD_PEEK_BYTES) {
                return java.util.Map.of();
            }
            Object parsed = com.dvarahq.core.util.JsonMapper.instance().readValue(body, Object.class);
            return parsed instanceof java.util.Map<?, ?> map ? (java.util.Map<String, Object>) map : java.util.Map.of();
        } catch (Exception e) {
            return java.util.Map.of();
        }
    }

    private boolean originAllowed(String origin) {
        if (allowedOrigins.contains(origin)) {
            return true;
        }
        // localhost is always allowed (local dev / loopback is not a rebinding vector). The host is compared exactly:
        // a prefix match also accepted http://localhost.attacker.example.
        try {
            java.net.URI uri = java.net.URI.create(origin);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            return ("http".equals(scheme) || "https".equals(scheme))
                    && ("localhost".equals(host) || "127.0.0.1".equals(host));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The API-key messages this endpoint has always sent; a token refusal says which check failed. */
    private static String nativeMessage(McpAuthOutcome.Refused refused) {
        return switch (refused.code()) {
            case "MCP_AUTH_REQUIRED" -> "Bearer token required";
            case "MCP_AUTH_INVALID", "MCP_AUTH_REVOKED" -> "Invalid or revoked API key";
            default -> refused.message();
        };
    }

    private static String bearerToken(String authorization) {
        if (authorization == null) return null;
        return authorization.startsWith("Bearer ") ? authorization.substring(7) : authorization;
    }

    private static void sendError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        // The trace id McpTraceIdFilter resolved and put on X-Trace-ID, as every MCP refusal body carries it.
        String traceId = response.getHeader(McpTraceIdFilter.HEADER);
        response.getWriter().write("{\"error\":{\"code\":" + status + ",\"message\":\"" + json(message)
                + "\",\"trace_id\":\"" + json(traceId != null ? traceId : "") + "\"}}");
    }

    private static String json(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
