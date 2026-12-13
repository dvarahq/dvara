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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.apikey.PlaneApiKeyScope;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.McpDiscovery;
import com.dvarahq.mcp.core.upstream.McpParamHeaders;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The three request headers of MCP's stateless revision, on {@code /mcp}.
 *
 * <p>MCP {@code 2026-07-28} puts {@code Mcp-Method}, {@code Mcp-Name} and {@code MCP-Protocol-Version} on every
 * request, so that a gateway can route and authorize without reading the body. This class does that, in two steps:
 * <ol>
 *   <li><b>Before the body is read</b> ({@link #beforeBody}): a protocol version the gateway does not accept, a
 *       method the key's scopes do not cover, a tool on a virtual server that does not expose it, or a tool or prompt
 *       whose server is not an ACTIVE server of the workspace is refused here. The body, and so the arguments, is
 *       never read.</li>
 *   <li><b>After the body is read</b> ({@link #mismatch}): the headers are caller-supplied and the body is what runs.
 *       A header that names another method, tool, prompt or resource than the body, or another protocol version than
 *       the body's {@code _meta}, is refused. Neither side wins: if they could disagree, a caller could be allowed on
 *       the header and run the body.</li>
 * </ol>
 * A request without the headers (an older client) is served as before. Each refusal is counted
 * ({@code mcp_header_refusals_total}, by reason), logged and audited ({@value #REFUSED_EVENT}).
 *
 * <p><b>On the stateless revision, 2026-07-28,</b> the headers are no longer optional: a request that
 * {@link McpStatelessCore#isStateless} places on it must carry {@code MCP-Protocol-Version} and {@code Mcp-Method},
 * and {@code Mcp-Name} on {@code tools/call}, {@code resources/read} and {@code prompts/get}; and its {@code _meta}
 * must carry the protocol version and the client's capabilities. An {@code Mcp-Name} in MCP's Base64 form
 * ({@code =?base64?...?=}) is decoded before it is used or compared. The JSON-RPC codes are MCP's own: a header that
 * is missing or disagrees is {@code -32020} (HeaderMismatch), an unsupported version {@code -32022}
 * (UnsupportedProtocolVersion, with {@code data.supported} and {@code data.requested}), a malformed {@code _meta}
 * {@code -32602}. Those codes are used for every revision: the headers come from 2026-07-28 itself.
 *
 * <p><b>{@code Mcp-Param-*} headers.</b> A tool's input schema may mark parameters with {@code x-mcp-header};
 * a 2026-07-28 client mirrors their values into {@code Mcp-Param-{name}} headers. On {@code tools/call} each marked
 * parameter is checked against the tool's synced schema ({@link McpParamHeaders#mismatch}): a value in the body needs
 * its header, decoded and equal; no value needs no header. On the older revisions only a header that is sent is
 * checked. A refusal is 400 with {@code -32020}, {@value #PARAM_MISMATCH}, counted and audited as the others.
 */
public class McpHeaderGate {

    private static final Logger log = LoggerFactory.getLogger(McpHeaderGate.class);

    public static final String METHOD_HEADER = "Mcp-Method";
    public static final String NAME_HEADER = "Mcp-Name";
    public static final String VERSION_HEADER = "MCP-Protocol-Version";
    /** The {@code _meta} key a 2026-07-28 request carries its protocol version in. */
    public static final String META_VERSION = "io.modelcontextprotocol/protocolVersion";

    public static final String REFUSED_EVENT = "MCP_HEADER_REFUSED";
    public static final String VERSION_UNSUPPORTED = "MCP_PROTOCOL_VERSION_UNSUPPORTED";
    public static final String SCOPE_DENIED = "MCP_SCOPE_DENIED";
    public static final String NOT_AVAILABLE = "MCP_TOOL_NOT_AVAILABLE";
    public static final String SERVER_NOT_FOUND = "MCP_SERVER_NOT_FOUND";
    public static final String MISMATCH = "MCP_HEADER_MISMATCH";
    /** A tool call whose {@code Mcp-Param-*} headers disagree with its arguments. */
    public static final String PARAM_MISMATCH = "MCP_PARAM_HEADER_MISMATCH";
    /** A 2026-07-28 request whose {@code _meta} lacks what the revision requires. */
    public static final String META_INVALID = "MCP_META_INVALID";
    /** The key in a scope refusal's {@code data} naming the one scope the operation needs. */
    public static final String REQUIRED_SCOPE = "required_scope";

    /**
     * The versions a request may name, newest first: every revision the gateway serves
     * ({@link McpDiscovery#SUPPORTED_PROTOCOL_VERSIONS}). Any other is refused with 400 and MCP's
     * {@code UnsupportedProtocolVersionError}, as the specification requires of an unsupported version.
     */
    public static final Set<String> ACCEPTED_VERSIONS = java.util.Collections.unmodifiableSet(
            new java.util.LinkedHashSet<>(McpDiscovery.SUPPORTED_PROTOCOL_VERSIONS));

    /**
     * A refusal: the HTTP status, the gateway's code, a message for the caller, the JSON-RPC error code, and the
     * fields MCP defines for that code in the error's {@code data} (empty for most).
     */
    public record Refusal(int status, String code, String message, int rpcCode, Map<String, Object> data) {

        /** A refusal whose JSON-RPC code follows its status: {@code -32020} for 400, {@code -32001} otherwise. */
        public Refusal(int status, String code, String message) {
            this(status, code, message, status == 400 ? McpStatelessCore.HEADER_MISMATCH : -32001, Map.of());
        }
    }

    private final McpServerRepository servers;
    private final VirtualMcpResolver virtualResolver;
    private final AuditWriter auditWriter;
    private final MeterRegistry meterRegistry;

    /**
     * Decides scopes as the governed chain does (an OAuth token is held to its scopes) and builds the
     * {@code WWW-Authenticate} challenge of a scope refusal. Absent, scopes are read as an API key's.
     */
    private com.dvarahq.mcp.core.auth.McpCallerAuthenticator authenticator;

    public void setAuthenticator(com.dvarahq.mcp.core.auth.McpCallerAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    /** Any collaborator may be null: that check, the audit or the count is then skipped. */
    public McpHeaderGate(McpServerRepository servers, VirtualMcpResolver virtualResolver, AuditWriter auditWriter,
                         MeterRegistry meterRegistry) {
        this.servers = servers;
        this.virtualResolver = virtualResolver;
        this.auditWriter = auditWriter;
        this.meterRegistry = meterRegistry;
    }

    /** The refusal for a request its headers alone decide, or {@code null} to read the body. */
    public Refusal beforeBody(HttpServletRequest request) {
        String version = header(request, VERSION_HEADER);
        if (version != null && !ACCEPTED_VERSIONS.contains(version)) {
            // MCP's UnsupportedProtocolVersionError, so a client on any revision can pick one and retry.
            return refuse(request, unsupported(VERSION_HEADER, version));
        }
        String method = header(request, METHOD_HEADER);
        if (method == null) {
            return null;
        }
        Refusal scope = scopeRefusal(request, method);
        if (scope != null) {
            return refuseScope(request, scope, method, gatewayForm(request, method,
                    McpStatelessCore.decodeHeaderValue(header(request, NAME_HEADER))));
        }
        String name = header(request, NAME_HEADER);
        if (name == null) {
            return null;
        }
        name = McpStatelessCore.decodeHeaderValue(name);
        if (name == null) {
            return refuse(request, new Refusal(400, MISMATCH,
                    "The Mcp-Name header is not valid: its =?base64?...?= value does not decode."));
        }
        String workspaceId = attribute(request, NativeMcpEndpointFilter.WORKSPACE_ATTR);
        String virtual = attribute(request, NativeMcpEndpointFilter.VIRTUAL_ATTR);
        // The gateway's own search tool is not a member's tool, so the virtual server's allow-list does not
        // name it; the handler answers it when the workspace offers it, and otherwise refuses it as an unknown name.
        if (McpSchema.METHOD_TOOLS_CALL.equals(method) && virtual != null && virtualResolver != null
                && !com.dvarahq.mcp.core.toolsearch.McpToolSearch.TOOL_NAME.equals(name)
                && !virtualResolver.isCallAllowed(workspaceId, virtual, name)) {
            return refuse(request, new Refusal(403, NOT_AVAILABLE,
                    "Tool '" + name + "' is not available on virtual server '" + virtual + "'."));
        }
        // On a server's own address the name is the server's own; it is checked in the /mcp form.
        String serverId = serverOf(method, gatewayForm(request, method, name));
        if (serverId != null && servers != null && workspaceId != null && !activeServer(workspaceId, serverId)) {
            return refuse(request, new Refusal(404, SERVER_NOT_FOUND,
                    "No active MCP server '" + serverId + "' in this workspace."));
        }
        return null;
    }

    /**
     * The refusal for a request whose body names a method the caller's scopes do not cover, or {@code null}.
     * Decided here, before the handler, so the answer is HTTP {@code 403} with an {@code insufficient_scope} challenge
     * a standard OAuth client can act on. The governed chain refused the call too, but inside a JSON-RPC answer the SDK
     * sends with HTTP {@code 200} and no challenge.
     */
    public Refusal scope(HttpServletRequest request, McpSchema.JSONRPCMessage message) {
        if (!(message instanceof McpSchema.JSONRPCRequest call)) {
            return null;
        }
        Refusal refusal = scopeRefusal(request, call.method());
        if (refusal != null) {
            return refuseScope(request, refusal, call.method(),
                    gatewayForm(request, call.method(), nameIn(call.method(), call.params())));
        }
        return null;
    }

    /**
     * A scope refusal: logged, counted, and recorded as {@code MCP_AUTH_REFUSED} with the caller's identifiers,
     * so a SIEM query for refused callers finds it on every path. Without the caller or the authenticator it is
     * recorded as the other header refusals are ({@value #REFUSED_EVENT}).
     */
    private Refusal refuseScope(HttpServletRequest request, Refusal refusal, String method, String name) {
        if (authenticator == null
                || !(request.getAttribute(NativeMcpEndpointFilter.CALLER_ATTR) instanceof com.dvarahq.mcp.core.auth.McpCaller caller)) {
            return refuse(request, refusal);
        }
        log.warn("MCP request refused: {} ({}) workspace={} method={} name={}", refusal.code(), refusal.message(),
                caller.workspaceId(), method, name);
        count(refusal);
        authenticator.recordScopeRefusal(caller, method,
                McpSchema.METHOD_TOOLS_CALL.equals(method) ? name : null,
                refusal.data().get(REQUIRED_SCOPE) instanceof String s ? s : null, "native",
                attribute(request, McpTraceIdFilter.ATTR));
        return refusal;
    }

    private void count(Refusal refusal) {
        if (meterRegistry != null) {
            Counter.builder("mcp_header_refusals_total")
                    .description("MCP requests refused on their Mcp-Method, Mcp-Name or MCP-Protocol-Version headers")
                    .tag("reason", refusal.code())
                    .register(meterRegistry)
                    .increment();
        }
    }

    /**
     * The scope refusal for {@code method}, or {@code null}. With the caller and the authenticator, the governed
     * chain's rule ({@code McpCallerAuthenticator#authorize}); otherwise the key's scopes, as before.
     */
    private Refusal scopeRefusal(HttpServletRequest request, String method) {
        java.util.Optional<PlaneApiKeyScope> needed = PlaneApiKeyScope.forMcpOperation(method);
        if (needed.isEmpty()) {
            return null;
        }
        if (authenticator != null
                && request.getAttribute(NativeMcpEndpointFilter.CALLER_ATTR) instanceof com.dvarahq.mcp.core.auth.McpCaller caller) {
            return authenticator.authorize(caller, method)
                    .map(refused -> new Refusal(403, SCOPE_DENIED, refused.message(), -32001,
                            Map.<String, Object>of(REQUIRED_SCOPE, needed.get().value())))
                    .orElse(null);
        }
        @SuppressWarnings("unchecked")
        List<String> scopes = request.getAttribute(NativeMcpEndpointFilter.SCOPES_ATTR) instanceof List<?> l
                ? (List<String>) l : List.of();
        if (PlaneApiKeyScope.permits(scopes, needed)) {
            return null;
        }
        return new Refusal(403, SCOPE_DENIED, "This API key's scopes do not cover " + method + "; this operation needs "
                + needed.get().value() + ".", -32001, Map.<String, Object>of(REQUIRED_SCOPE, needed.get().value()));
    }

    /**
     * The {@code WWW-Authenticate} value for a scope refusal: {@code error="insufficient_scope"} and the one
     * scope needed, with the resource metadata location. Empty for any other refusal, and when OAuth is off.
     */
    public java.util.Optional<String> challenge(Refusal refusal) {
        if (authenticator == null || !SCOPE_DENIED.equals(refusal.code())
                || !(refusal.data().get(REQUIRED_SCOPE) instanceof String scope)) {
            return java.util.Optional.empty();
        }
        return authenticator.challenge(new com.dvarahq.mcp.core.auth.McpAuthOutcome.Refused(403, SCOPE_DENIED,
                refusal.message(), authenticator.oauthEnabled() ? "insufficient_scope" : null, scope));
    }

    /**
     * The refusal for a body that disagrees with its headers, or {@code null}. On a handshake revision a header that
     * is absent is not compared; one that is present must match exactly. A request on the stateless revision must
     * also carry the headers and the {@code _meta} that revision requires.
     */
    public Refusal mismatch(HttpServletRequest request, McpSchema.JSONRPCMessage message) {
        String method = header(request, METHOD_HEADER);
        String rawName = header(request, NAME_HEADER);
        String name = McpStatelessCore.decodeHeaderValue(rawName);
        String version = header(request, VERSION_HEADER);
        String bodyMethod = message instanceof McpSchema.JSONRPCRequest r ? r.method()
                : message instanceof McpSchema.JSONRPCNotification n ? n.method() : null;
        Object params = message instanceof McpSchema.JSONRPCRequest r ? r.params()
                : message instanceof McpSchema.JSONRPCNotification n ? n.params() : null;
        if (rawName != null && name == null) {
            return refuse(request, new Refusal(400, MISMATCH,
                    "The Mcp-Name header is not valid: its =?base64?...?= value does not decode."));
        }
        // A version named only in _meta is checked as the header is. Without this it was read as a 2026-07-28
        // request and refused for the missing header, which hid the real reason.
        if (version == null && message instanceof McpSchema.JSONRPCRequest
                && McpStatelessCore.meta(params).get(META_VERSION) instanceof String metaOnly && !metaOnly.isBlank()
                && !ACCEPTED_VERSIONS.contains(metaOnly)) {
            return refuse(request, unsupported("params._meta " + META_VERSION, metaOnly));
        }
        // A request on the stateless revision is routed on its headers, so it must carry them.
        boolean stateless = message instanceof McpSchema.JSONRPCRequest
                && McpStatelessCore.isStateless(version, params);
        if (stateless) {
            if (version == null) {
                return refuse(request, new Refusal(400, MISMATCH, "The MCP-Protocol-Version header is missing. MCP "
                        + McpStatelessCore.REVISION + " requires it on every request."));
            }
            if (method == null) {
                return refuse(request, new Refusal(400, MISMATCH, "The Mcp-Method header is missing. MCP "
                        + McpStatelessCore.REVISION + " requires it on every request."));
            }
            if (name == null && bodyMethod != null && McpStatelessCore.NAMED_METHODS.contains(bodyMethod)) {
                return refuse(request, new Refusal(400, MISMATCH, "The Mcp-Name header is missing. MCP "
                        + McpStatelessCore.REVISION + " requires it on " + bodyMethod + "."));
            }
        }
        if (method != null && !method.equals(bodyMethod)) {
            return refuse(request, new Refusal(400, MISMATCH,
                    "The Mcp-Method header says " + method + " and the body says " + bodyMethod + "."));
        }
        String bodyName = nameIn(bodyMethod, params);
        if (name != null && !name.equals(bodyName)) {
            return refuse(request, new Refusal(400, MISMATCH,
                    "The Mcp-Name header says " + name + " and the body says " + bodyName + "."));
        }
        if (method != null && name == null && bodyName != null) {
            // The name was not given, so nothing was authorized on it; with Mcp-Method the specification asks for it.
            return refuse(request, new Refusal(400, MISMATCH,
                    "The Mcp-Name header is missing; the body names " + bodyName + "."));
        }
        Object metaVersion = params instanceof Map<?, ?> p && p.get("_meta") instanceof Map<?, ?> m
                ? m.get(META_VERSION) : null;
        if (version != null && metaVersion != null && !version.equals(metaVersion)) {
            return refuse(request, new Refusal(400, MISMATCH, "The MCP-Protocol-Version header says " + version
                    + " and the body's _meta says " + metaVersion + "."));
        }
        if (stateless) {
            String missing = McpStatelessCore.missingMeta(params);
            if (missing != null) {
                // Malformed, not mismatched: MCP gives this Invalid params, with HTTP 400.
                return refuse(request, new Refusal(400, META_INVALID, missing, McpStatelessCore.INVALID_PARAMS,
                        Map.of()));
            }
        }
        if (McpSchema.METHOD_TOOLS_CALL.equals(bodyMethod) && bodyName != null) {
            return paramHeaders(request, gatewayForm(request, bodyMethod, bodyName), params, stateless);
        }
        return null;
    }

    /**
     * A tool call's {@code Mcp-Param-*} headers against the tool's synced input schema. "Any server that
     * processes the message body MUST validate that encoded header values, after decoding if Base64-encoded, match
     * the corresponding values in the request body." A header is required only on the stateless revision; on the
     * older ones the headers are optional, and one that is sent is checked. A tool the gateway cannot find is not
     * checked here: the chain refuses the call.
     */
    private Refusal paramHeaders(HttpServletRequest request, String toolName, Object params, boolean stateless) {
        Map<String, Object> schema = inputSchemaOf(attribute(request, NativeMcpEndpointFilter.WORKSPACE_ATTR),
                toolName);
        if (schema == null) {
            return null;
        }
        Map<?, ?> arguments = params instanceof Map<?, ?> p && p.get("arguments") instanceof Map<?, ?> a
                ? a : Map.of();
        String reason = McpParamHeaders.mismatch(schema, arguments, name -> {
            java.util.Enumeration<String> values = request.getHeaders(name);
            return values == null ? List.of() : java.util.Collections.list(values);
        }, stateless);
        return reason == null ? null : refuse(request, new Refusal(400, PARAM_MISMATCH, reason));
    }

    /** The input schema of a namespaced tool in its ACTIVE server's synced catalog, or {@code null}. */
    private Map<String, Object> inputSchemaOf(String workspaceId, String toolName) {
        String serverId = serverOf(McpSchema.METHOD_TOOLS_CALL, toolName);
        if (serverId == null || servers == null || workspaceId == null) {
            return null;
        }
        String bare = toolName.substring(serverId.length() + DvaraNativeMcpHandler.NAMESPACE_SEP.length());
        try {
            return servers.findByWorkspaceId(workspaceId).stream()
                    .filter(s -> serverId.equals(s.getServerId()) && VirtualMcpResolver.isActive(s))
                    .filter(s -> s.getToolCatalog() != null)
                    .flatMap(s -> s.getToolCatalog().stream())
                    .filter(t -> bare.equals(t.getName()))
                    .findFirst()
                    .map(McpToolDefinition::getInputSchema)
                    .orElse(null);
        } catch (RuntimeException e) {
            log.debug("Could not read the servers of workspace {}: {}", workspaceId, e.toString());
            return null;
        }
    }

    /**
     * MCP's {@code UnsupportedProtocolVersionError}: 400, {@code -32022}, and the versions the gateway
     * serves in {@code data.supported} beside the one asked for in {@code data.requested}.
     */
    private static Refusal unsupported(String where, String requested) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("supported", List.copyOf(ACCEPTED_VERSIONS));
        data.put("requested", requested);
        return new Refusal(400, VERSION_UNSUPPORTED, "Unsupported protocol version: " + where + " " + requested
                + " is not supported. Supported: " + String.join(", ", ACCEPTED_VERSIONS) + ".",
                McpStatelessCore.UNSUPPORTED_PROTOCOL_VERSION, data);
    }

    /**
     * {@code name} in the form {@code /mcp} uses: unchanged on {@code /mcp}; on a server's own address
     * ({@link NativeMcpEndpointFilter#SERVER_ATTR}) a tool's or prompt's name named for the server, and a resource's
     * URI in the gateway's form.
     */
    static String gatewayForm(HttpServletRequest request, String method, String name) {
        String scoped = attribute(request, NativeMcpEndpointFilter.SERVER_ATTR);
        if (scoped == null || name == null || method == null) {
            return name;
        }
        return switch (method) {
            case McpSchema.METHOD_TOOLS_CALL, McpSchema.METHOD_PROMPT_GET -> McpServerAddress.qualify(scoped, name);
            case McpSchema.METHOD_RESOURCES_READ -> McpServerAddress.qualifyUri(scoped, name);
            default -> name;
        };
    }

    /** What {@code Mcp-Name} carries for a method: a tool's or prompt's name, a resource's URI, or a task id. */
    static String nameIn(String method, Object params) {
        if (!(params instanceof Map<?, ?> p) || method == null) {
            return null;
        }
        Object value = switch (method) {
            case McpSchema.METHOD_TOOLS_CALL, McpSchema.METHOD_PROMPT_GET -> p.get("name");
            case McpSchema.METHOD_RESOURCES_READ, McpSchema.METHOD_RESOURCES_SUBSCRIBE,
                 McpSchema.METHOD_RESOURCES_UNSUBSCRIBE -> p.get("uri");
            // The Tasks extension, "the client MUST set the Mcp-Name header to the value of params.taskId".
            case com.dvarahq.mcp.core.tasks.McpTasks.GET, com.dvarahq.mcp.core.tasks.McpTasks.UPDATE,
                 com.dvarahq.mcp.core.tasks.McpTasks.CANCEL -> p.get("taskId");
            default -> null;
        };
        return value instanceof String s ? s : null;
    }

    /** The server a named call goes to, as {@code /mcp} names it; {@code null} when the name does not say. */
    static String serverOf(String method, String name) {
        if (McpSchema.METHOD_TOOLS_CALL.equals(method) || McpSchema.METHOD_PROMPT_GET.equals(method)) {
            int sep = name.indexOf(DvaraNativeMcpHandler.NAMESPACE_SEP);
            return sep > 0 ? name.substring(0, sep) : null;
        }
        if (McpSchema.METHOD_RESOURCES_READ.equals(method)) {
            NamespacedResourceUri target = NamespacedResourceUri.parse(name);
            return target != null ? target.serverId() : null;
        }
        return null;
    }

    private boolean activeServer(String workspaceId, String serverId) {
        try {
            return servers.findByWorkspaceId(workspaceId).stream()
                    .anyMatch(s -> serverId.equals(s.getServerId()) && VirtualMcpResolver.isActive(s));
        } catch (RuntimeException e) {
            // The body is read and the chain decides, as it always has; a lookup failure does not refuse here.
            log.debug("Could not read the servers of workspace {}: {}", workspaceId, e.toString());
            return true;
        }
    }

    private Refusal refuse(HttpServletRequest request, Refusal refusal) {
        String workspaceId = attribute(request, NativeMcpEndpointFilter.WORKSPACE_ATTR);
        String traceId = attribute(request, McpTraceIdFilter.ATTR);
        log.warn("MCP request refused on its headers: {} ({}) workspace={} method={} name={}", refusal.code(),
                refusal.message(), workspaceId, header(request, METHOD_HEADER), header(request, NAME_HEADER));
        count(refusal);
        if (auditWriter != null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("reason", refusal.code());
            putIfPresent(payload, "mcp_method", header(request, METHOD_HEADER));
            putIfPresent(payload, "mcp_name", header(request, NAME_HEADER));
            putIfPresent(payload, "mcp_protocol_version", header(request, VERSION_HEADER));
            if (refusal.data().get("requested") instanceof String requested) {
                payload.put("mcp_protocol_version_requested", requested);
            }
            putIfPresent(payload, "trace_id", traceId);
            try {
                auditWriter.write(new AuditEvent(com.dvarahq.core.id.Ids.newId(), Instant.now(), workspaceId,
                        REFUSED_EVENT, payload));
            } catch (RuntimeException e) {
                log.warn("Could not record {}: {}", REFUSED_EVENT, e.toString());
            }
        }
        return refusal;
    }

    private static void putIfPresent(Map<String, Object> payload, String key, String value) {
        if (value != null) {
            payload.put(key, value);
        }
    }

    static String header(HttpServletRequest request, String name) {
        String value = request.getHeader(name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String attribute(HttpServletRequest request, String name) {
        Object value = request.getAttribute(name);
        return value == null ? null : value.toString();
    }
}
