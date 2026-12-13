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
package com.dvarahq.mcp.server.config;

import com.dvarahq.gateway.core.trace.RequestIds;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.mcp.server.web.DvaraNativeMcpHandler;
import com.dvarahq.mcp.server.web.McpTraceIdFilter;
import com.dvarahq.mcp.server.web.NativeMcpEndpointFilter;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Northbound native MCP server endpoint. Mounts the
 * official MCP Java SDK's <b>stateless</b> Streamable-HTTP server transport at {@code /mcp}
 * so native MCP clients (Spring AI 2.0's MCP client, Claude Desktop, Cursor, the MCP
 * Inspector) connect to DVARA as an MCP server and get the full governance chain
 * transparently.
 *
 * <p><b>Why the stateless transport + a custom handler ({@link DvaraNativeMcpHandler}):</b>
 * the SDK's {@code tools(...)} / global {@code addTool} model registers a single shared
 * tool set — it cannot serve a <i>different, per-workspace</i> tool list on one shared
 * endpoint. The stateless transport lets us install our own
 * {@link io.modelcontextprotocol.server.McpStatelessServerHandler} that resolves the tool
 * surface per request from the authenticated workspace. The SDK still owns the transport,
 * JSON-RPC framing, and protocol-version negotiation.
 *
 * <p><b>Path separation:</b> the servlet is mapped at the <i>exact</i> path {@code /mcp}
 * (no {@code /*}), so the legacy bespoke-REST surface ({@code POST /mcp/{serverId}/...},
 * served by {@code McpGatewayController} via the DispatcherServlet) is untouched. A server's own
 * address, {@code /mcp/{serverId}} (one segment), is forwarded to it by
 * {@code McpServerAddressFilter}.
 *
 * <p>The {@link NativeMcpEndpointFilter} guard runs ahead of the servlet and stashes
 * the resolved workspace + raw key on the request; the {@link McpTransportContext} extractor
 * here lifts them into the per-request context the handler reads.
 *
 * <p>Gated by {@code dvara.mcp-gateway.native.enabled} (default {@code true}).
 */
@Configuration
@org.springframework.boot.context.properties.EnableConfigurationProperties(
        com.dvarahq.mcp.core.extension.McpExtensionProperties.class)
@ConditionalOnProperty(name = "dvara.mcp-gateway.native.enabled", havingValue = "true", matchIfMissing = true)
public class NativeMcpServerConfiguration {

    /** The single MCP endpoint path (MCP Streamable HTTP — one endpoint, POST + GET). */
    public static final String MCP_ENDPOINT = "/mcp";
    /** The request attribute holding the HTTP answer, so the handler can set a header on it. */
    public static final String RESPONSE_ATTR = "dvara.mcp.native.response";

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    @Bean
    public com.dvarahq.mcp.core.virtual.VirtualMcpResolver virtualMcpResolver(
            McpServerRepository mcpServerRepository,
            com.dvarahq.gateway.core.mcp.VirtualMcpServerRepository virtualMcpServerRepository) {
        return new com.dvarahq.mcp.core.virtual.VirtualMcpResolver(mcpServerRepository, virtualMcpServerRepository);
    }

    @Bean
    public DvaraNativeMcpHandler dvaraNativeMcpHandler(McpServerRepository mcpServerRepository,
                                                       McpGatewayService mcpGatewayService,
                                                       GuardrailDetector guardrailDetector,
                                                       com.dvarahq.mcp.core.virtual.VirtualMcpResolver virtualMcpResolver,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               org.springframework.boot.info.BuildProperties> buildProperties,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.core.audit.AuditWriter> auditWriter,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.gateway.core.mcp.McpApprovals> approvals,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.core.workspace.WorkspaceRepository> workspaces,
                                                       com.dvarahq.mcp.core.extension.McpExtensionProperties extensions,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.core.policy.PolicyEngine> policyEngine,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.mcp.core.extension.McpExtensionRelays> relays,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.mcp.core.tasks.McpTaskHandles> taskHandles,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               io.micrometer.core.instrument.MeterRegistry> meterRegistry,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.mcp.core.apps.McpAppLimits> appLimits,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.mcp.core.filter.McpPolicyFilter> listingPolicy,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.gateway.core.cache.EmbeddingService> embeddings,
                                                       org.springframework.beans.factory.ObjectProvider<
                                                               com.dvarahq.mcp.core.McpGatewayProperties> properties) {
        // Initialize reports the gateway's build version; without build info the handler falls back itself.
        var build = buildProperties.getIfAvailable();
        DvaraNativeMcpHandler handler = new DvaraNativeMcpHandler(mcpServerRepository, mcpGatewayService, guardrailDetector,
                JSON, virtualMcpResolver, build != null ? build.getVersion() : null);
        // A client's use of Roots, Sampling or Logging is audited as well as logged.
        handler.setDeprecatedFeatures(new com.dvarahq.mcp.server.web.DeprecatedMcpFeatures(auditWriter.getIfAvailable()));
        // A server/discover is audited as a read of the catalog.
        handler.setAuditWriter(auditWriter.getIfAvailable());
        // Tools/list marks the tools the workspace holds for approval. None without the approvals add-on.
        handler.setApprovals(approvals.getIfAvailable());
        // A client's extensions are decided against the workspace allow-list.
        var governor = new com.dvarahq.mcp.core.extension.McpExtensionGovernor(
                com.dvarahq.mcp.core.extension.McpExtensionAllowList.parse(extensions.getAllowed()),
                workspaces.getIfAvailable(), auditWriter.getIfAvailable(), java.util.Set.of(), java.time.Clock.systemUTC());
        // A workspace policy can deny an allowed extension by name and version.
        governor.setPolicyEngine(policyEngine.getIfAvailable());
        // An extension the gateway relays is granted too, and declared to an upstream that declares it.
        governor.setRelays(relays.getIfAvailable());
        handler.setExtensionGovernor(governor);
        // Tasks/get, tasks/update and tasks/cancel open the gateway's own task ids.
        handler.setTaskHandles(taskHandles.getIfAvailable());
        // The upstream progress passed on to callers is counted.
        handler.setMeterRegistry(meterRegistry.getIfAvailable());
        // Tools/list leaves out the MCP Apps metadata of a tool the workspace's rules deny it for.
        handler.setAppLimits(appLimits.getIfAvailable());
        handler.setListingPolicy(listingPolicy.getIfAvailable());
        // Tool search and relevance filtering, off unless a workspace turns them on; ranked in process.
        com.dvarahq.mcp.core.McpGatewayProperties bound = properties.getIfAvailable();
        handler.setToolSearch(new com.dvarahq.mcp.core.toolsearch.McpToolSearch(workspaces.getIfAvailable(),
                embeddings.getIfAvailable(), bound != null ? bound.getToolSearch().getRanker() : null,
                auditWriter.getIfAvailable(), java.time.Clock.systemUTC()));
        return handler;
    }

    /**
     * The stateless Streamable-HTTP transport, bound to our handler. The context extractor
     * lifts the workspace + raw key (stashed on the request by {@link NativeMcpEndpointFilter})
     * into the {@link McpTransportContext} the handler resolves per request.
     */
    @Bean
    public HttpServletStatelessServerTransport nativeMcpTransport(DvaraNativeMcpHandler handler,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.McpGatewayProperties> properties) {
        HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                .jsonMapper(JSON)
                .messageEndpoint(MCP_ENDPOINT)
                .contextExtractor(request -> transportContext(request, null))
                // The SDK reads a body only up to this; the servlet in front holds it to the same limit.
                .maxRequestSize(maxRequestBytes(properties))
                .build();
        transport.setMcpHandler(handler);
        return transport;
    }

    /**
     * The per-request context the handler reads: the workspace, raw key and the rest, stashed on the request by
     * {@link NativeMcpEndpointFilter} and {@link McpTraceIdFilter}. {@code notify}, when not null, is where a
     * notification to the calling client goes while its request is open.
     */
    public static McpTransportContext transportContext(jakarta.servlet.http.HttpServletRequest request,
            java.util.function.Consumer<io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification> notify) {
        Map<String, Object> ctx = new HashMap<>();
        Object workspace = request.getAttribute(NativeMcpEndpointFilter.WORKSPACE_ATTR);
        Object rawKey = request.getAttribute(NativeMcpEndpointFilter.RAW_KEY_ATTR);
        if (workspace != null) ctx.put(DvaraNativeMcpHandler.WORKSPACE_KEY, workspace);
        if (rawKey != null) ctx.put(DvaraNativeMcpHandler.API_KEY_KEY, rawKey);
        // Carry the selected virtual server name so tools/list is curated and
        // tools/call is allow-list-enforced.
        Object virtual = request.getAttribute(NativeMcpEndpointFilter.VIRTUAL_ATTR);
        if (virtual != null) ctx.put(DvaraNativeMcpHandler.VIRTUAL_KEY, virtual);
        // The server whose own address (/mcp/{serverId}) the request came to.
        Object server = request.getAttribute(NativeMcpEndpointFilter.SERVER_ATTR);
        if (server != null) ctx.put(DvaraNativeMcpHandler.SERVER_KEY, server);
        // Carry the caller-supplied delegated (on-behalf-of) token to the handler.
        Object delegated = request.getAttribute(NativeMcpEndpointFilter.DELEGATED_ATTR);
        if (delegated != null) ctx.put(DvaraNativeMcpHandler.DELEGATED_KEY, delegated);
        // The delegation chain a run's runtime passes on with the agent's own token.
        String chain = request.getHeader(com.dvarahq.gateway.core.a2a.DelegationChainReader.HEADER);
        if (chain != null && !chain.isBlank()) ctx.put(DvaraNativeMcpHandler.DELEGATION_CHAIN_KEY, chain);
        // The end user and tags the caller names in headers; read with the request's _meta on tools/call.
        String endUser = request.getHeader(com.dvarahq.gateway.core.attribution.CallerAttribution.END_USER_HEADER);
        if (endUser != null) ctx.put(DvaraNativeMcpHandler.END_USER_KEY, endUser);
        String tags = request.getHeader(com.dvarahq.gateway.core.attribution.CallerAttribution.TAGS_HEADER);
        if (tags != null) ctx.put(DvaraNativeMcpHandler.TAGS_KEY, tags);
        // The client's headers a server may have forwarded; each server forwards only the ones it lists.
        ctx.put(DvaraNativeMcpHandler.CLIENT_HEADERS_KEY, com.dvarahq.mcp.server.web.McpClientHeaders.capture(request));
        // The key's scopes, so tools/list is governed like a tool call.
        Object scopes = request.getAttribute(NativeMcpEndpointFilter.SCOPES_ATTR);
        if (scopes != null) ctx.put(DvaraNativeMcpHandler.SCOPES_KEY, scopes);
        // The authenticated caller, so tools/list can leave out the tools its policy denies.
        Object caller = request.getAttribute(NativeMcpEndpointFilter.CALLER_ATTR);
        if (caller != null) ctx.put(DvaraNativeMcpHandler.CALLER_KEY, caller);
        // Carry X-Session-Id so agentic loop detection can key per-session
        // tool-call history on the northbound tools/call path. Prefer the attribute
        // McpTraceIdFilter already resolved; fall back to the header only when it passes
        // the same check, so a refused id joins no session.
        Object sessionId = request.getAttribute(McpTraceIdFilter.SESSION_ATTR);
        if (sessionId == null) {
            sessionId = RequestIds.checked(request.getHeader(McpTraceIdFilter.SESSION_HEADER));
        }
        if (sessionId != null && !sessionId.toString().isBlank()) {
            ctx.put(DvaraNativeMcpHandler.SESSION_KEY, sessionId);
        }
        // The trace id McpTraceIdFilter resolved, so native tool calls carry one.
        Object traceId = request.getAttribute(McpTraceIdFilter.ATTR);
        if (traceId != null && !traceId.toString().isBlank()) {
            ctx.put(DvaraNativeMcpHandler.TRACE_KEY, traceId);
        }
        if (notify != null) {
            ctx.put(DvaraNativeMcpHandler.NOTIFY_KEY, notify);
        }
        // A header on the HTTP answer, e.g. Retry-After on a rate-limit refusal. Ignored once it is committed.
        if (request.getAttribute(RESPONSE_ATTR) instanceof jakarta.servlet.http.HttpServletResponse response) {
            ctx.put(DvaraNativeMcpHandler.RESPONSE_HEADERS_KEY,
                    (java.util.function.BiConsumer<String, String>) (name, value) -> {
                        if (!response.isCommitted()) {
                            response.setHeader(name, value);
                        }
                    });
        }
        // What the upstream servers asked for this request say about caching, filled in by the handler.
        ctx.put(com.dvarahq.mcp.server.web.McpCachePolicy.CONTEXT_KEY,
                new com.dvarahq.mcp.server.web.McpCachePolicy.Upstream());
        // The revision this request names, so the handler can answer it as that revision specifies.
        String version = request.getHeader(com.dvarahq.mcp.server.web.McpHeaderGate.VERSION_HEADER);
        if (version != null && !version.isBlank()) {
            ctx.put(DvaraNativeMcpHandler.PROTOCOL_KEY, version.trim());
        }
        return McpTransportContext.create(ctx);
    }

    /**
     * Registers the SDK servlet at the <i>exact</i> {@code /mcp} path. An exact servlet
     * mapping matches only {@code /mcp}; {@code /mcp/{serverId}/...} continues to the
     * DispatcherServlet and the legacy REST controller.
     */
    @Bean
    public ServletRegistrationBean<com.dvarahq.mcp.server.web.NativeMcpServlet> nativeMcpServlet(
            HttpServletStatelessServerTransport transport, DvaraNativeMcpHandler handler,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.McpGatewayProperties> properties,
            McpServerRepository mcpServerRepository,
            com.dvarahq.mcp.core.virtual.VirtualMcpResolver virtualMcpResolver,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.audit.AuditWriter> auditWriter,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistry,
            ApiKeyRepository apiKeyRepository,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.workspace.WorkspaceRepository> workspaces,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.auth.McpCallerAuthenticator> authenticator) {
        // The SDK transport answers every request with one JSON body; this servlet answers a tools/call that
        // asked for progress as an event stream, so a held call can be reported while it waits.
        var servlet = new com.dvarahq.mcp.server.web.NativeMcpServlet(transport, handler, JSON,
                maxRequestBytes(properties));
        // Mcp-Method, Mcp-Name and MCP-Protocol-Version are decided on before the body is read, then matched
        // against it.
        var headerGate = new com.dvarahq.mcp.server.web.McpHeaderGate(mcpServerRepository, virtualMcpResolver,
                auditWriter.getIfAvailable(), meterRegistry.getIfAvailable());
        // Scopes decided as the governed chain decides them, and a scope refusal sent with its challenge.
        headerGate.setAuthenticator(authenticator.getIfAvailable(
                () -> new com.dvarahq.mcp.core.auth.McpCallerAuthenticator(apiKeyRepository)));
        servlet.setHeaderGate(headerGate);
        // Requests counted by the protocol revision they are on.
        servlet.setMeterRegistry(meterRegistry.getIfAvailable());
        // Subscriptions/listen on 2026-07-28, and tools.listChanged in server/discover only when it is served.
        com.dvarahq.mcp.core.McpGatewayProperties bound = properties.getIfAvailable();
        var subscriptionProperties = (bound != null ? bound : new com.dvarahq.mcp.core.McpGatewayProperties())
                .getSubscriptions();
        // The ttlMs of a 2026-07-28 result, never longer than max-ttl, nor than the poll interval for the lists
        // a subscription reports changes to.
        servlet.setCachePolicy(new com.dvarahq.mcp.server.web.McpCachePolicy(
                (bound != null ? bound : new com.dvarahq.mcp.core.McpGatewayProperties()).getCaching().getMaxTtl(),
                subscriptionProperties.isEnabled() ? subscriptionProperties.getPollInterval() : null));
        if (subscriptionProperties.isEnabled()) {
            var callerAuthenticator = authenticator.getIfAvailable(
                    () -> new com.dvarahq.mcp.core.auth.McpCallerAuthenticator(apiKeyRepository));
            servlet.setSubscriptions(new com.dvarahq.mcp.server.web.McpSubscriptions(handler, JSON,
                    subscriptionProperties, callerCheck(callerAuthenticator, workspaces.getIfAvailable()),
                    auditWriter.getIfAvailable(), meterRegistry.getIfAvailable()));
            handler.setToolsListChangedOffered(true);
        }
        var registration = new ServletRegistrationBean<>(servlet, MCP_ENDPOINT);
        registration.setName("dvara-native-mcp");
        registration.setLoadOnStartup(1);
        return registration;
    }

    /**
     * How a {@code subscriptions/listen} stream checks its caller on each poll: the credential as
     * {@link NativeMcpEndpointFilter} checks it, still for the same workspace, and the workspace not suspended. A
     * failed workspace lookup lets the stream go on, as the filter lets a request through.
     */
    static com.dvarahq.mcp.server.web.McpSubscriptions.CallerCheck callerCheck(
            com.dvarahq.mcp.core.auth.McpCallerAuthenticator authenticator,
            com.dvarahq.core.workspace.WorkspaceRepository workspaces) {
        return (rawCredential, workspaceId) -> {
            var outcome = authenticator.authenticate(rawCredential);
            // A key that expired while the stream was open ends it saying so.
            if (outcome instanceof com.dvarahq.mcp.core.auth.McpAuthOutcome.Refused refused
                    && "MCP_AUTH_EXPIRED".equals(refused.code())) {
                return "MCP_AUTH_EXPIRED";
            }
            if (!(outcome instanceof com.dvarahq.mcp.core.auth.McpAuthOutcome.Authenticated authenticated)
                    || !java.util.Objects.equals(authenticated.caller().workspaceId(), workspaceId)) {
                return "MCP_AUTH_REVOKED";
            }
            if (workspaces != null && workspaceId != null) {
                try {
                    if (workspaces.findById(workspaceId).map(com.dvarahq.core.workspace.Workspace::getStatus)
                            .filter(com.dvarahq.core.workspace.WorkspaceStatus.SUSPENDED::equals).isPresent()) {
                        return "MCP_WORKSPACE_SUSPENDED";
                    }
                } catch (RuntimeException e) {
                    return null;
                }
            }
            return null;
        };
    }

    /**
     * Transport guard in front of the native servlet — Origin / Accept enforcement +
     * Bearer→workspace resolution.
     */
    @Bean
    public NativeMcpEndpointFilter nativeMcpEndpointFilter(
            ApiKeyRepository apiKeyRepository,
            @Value("${dvara.mcp-gateway.native.allowed-origins:}") List<String> allowedOrigins,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.workspace.WorkspaceRepository> workspaces,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.auth.McpCallerAuthenticator> authenticator,
            org.springframework.beans.factory.ObjectProvider<McpServerRepository> servers,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.audit.AuditWriter> auditWriter) {
        List<String> origins = allowedOrigins.stream().filter(s -> s != null && !s.isBlank()).toList();
        // The plane's shared authenticator, so /mcp accepts what the governance chain accepts.
        var callerAuthenticator = authenticator.getIfAvailable(
                () -> new com.dvarahq.mcp.core.auth.McpCallerAuthenticator(apiKeyRepository));
        // With the workspace repository, a suspended workspace is refused before tools/list.
        var filter = new NativeMcpEndpointFilter(callerAuthenticator, origins, workspaces.getIfAvailable());
        // A server's own address is refused unless it names an ACTIVE server of the caller's workspace.
        filter.setServers(servers.getIfAvailable());
        // A refusal for a suspended workspace is recorded, as the filter chain records it on the other paths.
        filter.setAuditWriter(auditWriter.getIfAvailable());
        return filter;
    }

    /**
     * A governed MCP server's own address, {@code /mcp/{serverId}}, forwarded to this servlet with the server
     * named, so it is served by the same handler and governed chain as {@code /mcp}.
     */
    @Bean
    public com.dvarahq.mcp.server.web.McpServerAddressFilter mcpServerAddressFilter() {
        return new com.dvarahq.mcp.server.web.McpServerAddressFilter();
    }

    /** {@code dvara.mcp-gateway.limits.max-request-bytes} as the SDK takes it; the default when unbound. */
    static int maxRequestBytes(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.McpGatewayProperties> properties) {
        com.dvarahq.mcp.core.McpGatewayProperties bound = properties.getIfAvailable();
        return (bound != null ? bound : new com.dvarahq.mcp.core.McpGatewayProperties()).getLimits()
                .maxRequestBytesAsInt();
    }
}
