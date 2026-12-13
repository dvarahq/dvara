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

import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.McpDiscovery;
import com.dvarahq.mcp.core.extension.McpExtensionAllowList;
import com.dvarahq.mcp.core.extension.McpExtensionGovernor;
import com.dvarahq.mcp.core.virtual.VirtualMcpResolver;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.InitializeRequest;
import io.modelcontextprotocol.spec.McpSchema.InitializeResult;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError;
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Custom MCP server handler for DVARA's northbound {@code /mcp} endpoint. Owns the JSON-RPC method dispatch so the tool surface can be resolved
 * <b>per workspace, dynamically</b> — which the SDK's static {@code tools(...)} /
 * global {@code addTool} model cannot do on a single shared multi-workspace endpoint.
 *
 * <p>The {@link McpTransportContext} (populated from the authenticated request by the
 * provider's context extractor) carries the resolved workspace + the raw API key. On every
 * request:
 * <ul>
 *   <li>{@code initialize} → negotiate (echo the client's protocol version) + advertise
 *       {@code tools} capability.</li>
 *   <li>{@code tools/list} → aggregate the calling workspace's registered MCP servers' tool
 *       catalogs, namespaced {@code {serverId}__{toolName}}, each description scanned by
 *       the injection guardrail (tool-poisoning defense — flagged tools are dropped).</li>
 *   <li>{@code tools/call} → split the namespace, build an {@link McpRequest} and run it
 *       through {@link McpGatewayService} (the full governance filter chain → the native/REST
 *       upstream connector), then map the result/error back to JSON-RPC.</li>
 *   <li>{@code resources/list}, {@code resources/templates/list}, {@code prompts/list} → each ACTIVE server's
 *       list, asked through {@link McpGatewayService}, named for its server.</li>
 *   <li>{@code resources/read}, {@code prompts/get}, {@code completion/complete} → the one server the URI or name
 *       names, through {@link McpGatewayService}.</li>
 *   <li>{@code ping} → empty result. Notifications → no-op.</li>
 * </ul>
 *
 * The SDK still owns the transport (Streamable HTTP / stateless), JSON-RPC framing, and
 * session — only the method semantics are ours.
 *
 * <p><b>MCP 2026-07-28.</b> A request on the stateless revision is dispatched here like any other, so every
 * governed method builds the same {@link McpRequest} and runs the same filter chain. What differs: the methods that
 * revision removed ({@link McpStatelessCore#REMOVED_METHODS}, {@code initialize} among them) are not found, a
 * missing resource is {@code -32602}, and a server's {@code input_required} result of {@code tools/call},
 * {@code resources/read} or {@code prompts/get} is passed through whole.
 * {@link NativeMcpServlet} shapes the answer ({@link McpStatelessCore#shape}).
 */
public class DvaraNativeMcpHandler implements McpStatelessServerHandler {

    private static final Logger log = LoggerFactory.getLogger(DvaraNativeMcpHandler.class);

    /** The audit event a {@code server/discover} writes. */
    public static final String DISCOVERED_EVENT = "MCP_SERVER_DISCOVERED";

    /** Context keys, populated by the provider's context extractor from the request. */
    public static final String WORKSPACE_KEY = "dvara.mcp.workspaceId";
    public static final String API_KEY_KEY = "dvara.mcp.apiKey";
    /** X-Session-Id, lifted from the request so agentic loop detection can key
     *  per-session tool-call history on the northbound tools/call path. */
    public static final String SESSION_KEY = "dvara.mcp.sessionId";
    /** The selected virtual server name, lifted from the X-Dvara-Virtual-Server header. */
    public static final String VIRTUAL_KEY = "dvara.mcp.virtualServer";
    /**
     * The server whose own address ({@code /mcp/{serverId}}) the request came to; absent on {@code /mcp}. Its
     * names are the server's own, and only it is listed or called ({@link McpServerAddress}).
     */
    public static final String SERVER_KEY = "dvara.mcp.server";
    /** The caller-supplied delegated (on-behalf-of) token, lifted from X-Dvara-Delegated-Authorization. */
    public static final String DELEGATED_KEY = "dvara.mcp.delegatedToken";
    /** The delegation chain a run's runtime passes on ({@code X-Dvara-Delegation}). */
    public static final String DELEGATION_CHAIN_KEY = "dvara.mcp.delegationChain";
    /** The raw {@code X-Dvara-End-User} and {@code X-Dvara-Tags} headers, parsed with {@code _meta} per call. */
    public static final String END_USER_KEY = "dvara.mcp.endUser";
    public static final String TAGS_KEY = "dvara.mcp.tags";
    /** The client's headers a server may have forwarded ({@link McpClientHeaders}). */
    public static final String CLIENT_HEADERS_KEY = "dvara.mcp.clientHeaders";
    /** The calling key's scopes, so {@code tools/list} can be governed like a tool call. */
    public static final String SCOPES_KEY = "dvara.mcp.scopes";
    /** The authenticated caller ({@link com.dvarahq.mcp.core.auth.McpCaller}), so a listing can ask policy. */
    public static final String CALLER_KEY = "dvara.mcp.caller";
    /** The trace id {@code McpTraceIdFilter} resolved, so native tool calls are traceable like REST ones. */
    public static final String TRACE_KEY = "dvara.mcp.traceId";
    /**
     * Where a notification to the calling client goes while its request is still open: a
     * {@code Consumer<McpSchema.JSONRPCNotification>} the servlet puts in the context when it answers the request as
     * an event stream. Absent when the answer is a single JSON body, and then no notification can be sent.
     */
    public static final String NOTIFY_KEY = "dvara.mcp.notify";
    /**
     * Sets a header on the HTTP answer ({@code BiConsumer<String, String>}), for a refusal that says when to
     * retry. Absent when the request has no HTTP answer to set one on.
     */
    public static final String RESPONSE_HEADERS_KEY = "dvara.mcp.responseHeaders";
    /** The {@code MCP-Protocol-Version} header of the request, when it carried one. */
    public static final String PROTOCOL_KEY = "dvara.mcp.protocolVersion";
    /** The {@code _meta} key on a listed tool that the workspace holds for human approval. */
    public static final String APPROVAL_REQUIRED_META = "dvara/approval_required";

    static final String NAMESPACE_SEP = "__";
    /**
     * The handshake revisions this handler agrees in {@code initialize}, newest first.
     *
     * <p>Declared here rather than read from the SDK because the SDK does not publish a readable
     * supported-version list, and because this handler answers {@code initialize} <b>itself</b>
     * rather than delegating — so the SDK's own negotiation never runs on this path.</p>
     *
     * <p><b>{@code 2025-11-25} and {@code 2025-06-18}.</b> The {@code InitializeResult} below states only
     * what this handler serves for both: tools, resources and resource templates, prompts and completions, each
     * through the governance chain. Elicitation is not relayed: the endpoint is stateless and cannot carry a request
     * from a server back to the client mid-call. Tasks (experimental in {@code 2025-11-25}) are not offered. Older
     * revisions are not listed: {@code 2025-03-26} allows JSON-RPC batches, which this endpoint does not take, so a
     * client asking for it is answered with the newest, and decides. {@code 2026-07-28} is not agreed here because
     * it has no handshake: it is served per request ({@link McpStatelessCore}), and {@code server/discover}
     * lists it ({@link McpDiscovery#SUPPORTED_PROTOCOL_VERSIONS}).</p>
     */
    private static final List<String> HANDSHAKE_PROTOCOL_VERSIONS = McpDiscovery.HANDSHAKE_PROTOCOL_VERSIONS;

    private final McpServerRepository mcpServerRepository;
    private final McpGatewayService mcpGatewayService;
    private final GuardrailDetector guardrailDetector;
    private final McpJsonMapper json;
    private final VirtualMcpResolver virtualResolver;
    private final String serverVersion;

    public DvaraNativeMcpHandler(McpServerRepository mcpServerRepository,
                                 McpGatewayService mcpGatewayService,
                                 GuardrailDetector guardrailDetector,
                                 McpJsonMapper json,
                                 VirtualMcpResolver virtualResolver) {
        this(mcpServerRepository, mcpGatewayService, guardrailDetector, json, virtualResolver, null);
    }

    /** {@code serverVersion} is what {@code initialize} reports; blank falls back as {@link #serverVersion(String)} says. */
    public DvaraNativeMcpHandler(McpServerRepository mcpServerRepository,
                                 McpGatewayService mcpGatewayService,
                                 GuardrailDetector guardrailDetector,
                                 McpJsonMapper json,
                                 VirtualMcpResolver virtualResolver,
                                 String serverVersion) {
        this.mcpServerRepository = mcpServerRepository;
        this.mcpGatewayService = mcpGatewayService;
        this.guardrailDetector = guardrailDetector;
        this.json = json;
        this.virtualResolver = virtualResolver;
        this.serverVersion = serverVersion(serverVersion);
    }

    /**
     * Asked by {@code tools/list} whether the workspace's policy lets a token caller call each tool, so a tool the
     * caller may not call (an Okta group rule, say) is not listed. Absent, nothing is left out. An API key caller is
     * listed as before: policy has no identity to decide on.
     */
    private com.dvarahq.mcp.core.filter.McpPolicyFilter listingPolicy;

    public void setListingPolicy(com.dvarahq.mcp.core.filter.McpPolicyFilter listingPolicy) {
        this.listingPolicy = listingPolicy;
    }

    /**
     * Tool search and relevance filtering ({@link com.dvarahq.mcp.core.toolsearch.McpToolSearch}). Absent, or
     * off for the workspace, {@code tools/list} and {@code tools/call} are exactly as before.
     */
    private com.dvarahq.mcp.core.toolsearch.McpToolSearch toolSearch;

    public void setToolSearch(com.dvarahq.mcp.core.toolsearch.McpToolSearch toolSearch) {
        this.toolSearch = toolSearch;
    }

    /** The workspace's tool search mode for this request; off on a server's own address. */
    private com.dvarahq.mcp.core.toolsearch.McpToolSearchSettings.Mode searchMode(McpTransportContext context,
                                                                                Map<String, Object> settings) {
        if (toolSearch == null || str(context.get(WORKSPACE_KEY)) == null || scoped(context) != null) {
            return com.dvarahq.mcp.core.toolsearch.McpToolSearchSettings.Mode.OFF;
        }
        return com.dvarahq.mcp.core.toolsearch.McpToolSearchSettings.mode(settings);
    }

    private boolean searchOffered(McpTransportContext context) {
        return toolSearch != null && searchMode(context, toolSearch.settings(str(context.get(WORKSPACE_KEY))))
                != com.dvarahq.mcp.core.toolsearch.McpToolSearchSettings.Mode.OFF;
    }

    /**
     * What {@code tools/list} offers: the caller's tools ({@link #listedTools}); with tool search on, the search
     * tool too; in {@code filter} mode with a known task, only the best matches of the caller's tools. Ranking only
     * picks from the caller's tools, so it can never offer one the caller would not otherwise be shown.
     */
    private List<McpSchema.Tool> offeredTools(McpTransportContext context, JSONRPCRequest request) {
        List<Listed> entries = listedEntries(context);
        String workspaceId = str(context.get(WORKSPACE_KEY));
        Map<String, Object> settings = toolSearch != null ? toolSearch.settings(workspaceId) : Map.of();
        var mode = searchMode(context, settings);
        if (mode == com.dvarahq.mcp.core.toolsearch.McpToolSearchSettings.Mode.OFF || entries.isEmpty()) {
            return tools(entries);
        }
        int topK = com.dvarahq.mcp.core.toolsearch.McpToolSearchSettings.topK(settings);
        List<McpSchema.Tool> offered = tools(entries);
        if (mode == com.dvarahq.mcp.core.toolsearch.McpToolSearchSettings.Mode.FILTER) {
            String session = str(context.get(SESSION_KEY));
            String task = com.dvarahq.mcp.core.toolsearch.McpToolSearch.metaTask(request.params());
            String taskSource = task != null ? "meta" : null;
            if (task == null) {
                task = toolSearch.sessionTask(workspaceId, session);
                taskSource = task != null ? "session" : null;
            }
            if (task != null) {
                var ranking = toolSearch.rank(candidates(entries), task, topK);
                offered = picked(entries, ranking.order());
                toolSearch.recordOffer(new com.dvarahq.mcp.core.toolsearch.McpToolSearch.Offer(workspaceId,
                        "tools_list", mode, taskSource, task.length(), entries.size(), ranking, names(offered),
                        str(context.get(VIRTUAL_KEY)), session, str(context.get(TRACE_KEY))));
            }
        }
        offered.add(searchTool(topK));
        return offered;
    }

    private static List<com.dvarahq.mcp.core.toolsearch.McpToolSearch.Candidate> candidates(List<Listed> entries) {
        List<com.dvarahq.mcp.core.toolsearch.McpToolSearch.Candidate> candidates = new ArrayList<>(entries.size());
        for (Listed entry : entries) {
            candidates.add(new com.dvarahq.mcp.core.toolsearch.McpToolSearch.Candidate(entry.tool().name(),
                    entry.definition()));
        }
        return candidates;
    }

    private static List<McpSchema.Tool> picked(List<Listed> entries, List<Integer> order) {
        List<McpSchema.Tool> picked = new ArrayList<>(order.size());
        for (int i : order) {
            picked.add(entries.get(i).tool());
        }
        return picked;
    }

    private static List<String> names(List<McpSchema.Tool> tools) {
        return tools.stream().map(McpSchema.Tool::name).toList();
    }

    /** The synthetic search tool as {@code tools/list} shows it. */
    static McpSchema.Tool searchTool(int topK) {
        return McpSchema.Tool.builder()
                .name(com.dvarahq.mcp.core.toolsearch.McpToolSearch.TOOL_NAME)
                .title("Search tools")
                .description(com.dvarahq.mcp.core.toolsearch.McpToolSearch.DESCRIPTION)
                .inputSchema(com.dvarahq.mcp.core.toolsearch.McpToolSearch.inputSchema(topK))
                .outputSchema(com.dvarahq.mcp.core.toolsearch.McpToolSearch.outputSchema())
                .annotations(new McpSchema.ToolAnnotations("Search tools", true, false, true, false, null))
                .build();
    }

    /**
     * A call to the search tool. The query is ranked against the tools {@code tools/list} would give this
     * caller, never more, and the matches go back with their full definitions, as {@code tools/list} would show them.
     * No upstream is asked. The query is kept for the session, so a later filtered {@code tools/list} can use it.
     */
    private JSONRPCResponse searchTools(JSONRPCRequest request, McpTransportContext context, CallToolRequest call) {
        String workspaceId = str(context.get(WORKSPACE_KEY));
        Map<String, Object> settings = toolSearch.settings(workspaceId);
        int topK = com.dvarahq.mcp.core.toolsearch.McpToolSearchSettings.topK(settings);
        Map<String, Object> args = call.arguments() != null ? call.arguments() : Map.of();
        String query = args.get("query") instanceof String q
                ? com.dvarahq.mcp.core.toolsearch.McpToolSearch.clip(q) : null;
        int limit = com.dvarahq.mcp.core.toolsearch.McpToolSearch.limit(args.get("limit"), topK);
        boolean unknown = args.keySet().stream().anyMatch(k -> !"query".equals(k) && !"limit".equals(k));
        if (query == null || limit < 0 || unknown) {
            String message = "search_tools takes 'query', a non-empty string, and optionally 'limit', a whole number "
                    + "from 1 to " + topK + ", and nothing else.";
            String version = str(context.get(PROTOCOL_KEY));
            if (version == null && request.params() instanceof Map<?, ?> p && p.get("_meta") instanceof Map<?, ?> m) {
                version = str(m.get(McpHeaderGate.META_VERSION));
            }
            if (McpProtocolRevisions.invalidArgumentsAreAProtocolError(version)) {
                return JSONRPCResponse.error(request.id(), new JSONRPCError(-32602, message,
                        Map.of("dvara_code", com.dvarahq.mcp.core.filter.McpToolInputSchemaFilter.ARGS_INVALID)));
            }
            return JSONRPCResponse.result(request.id(), CallToolResult.builder().addTextContent(message)
                    .isError(true).build());
        }
        List<Listed> entries = listedEntries(context);
        var ranking = toolSearch.rank(candidates(entries), query, limit);
        List<McpSchema.Tool> matches = picked(entries, ranking.order());
        String session = str(context.get(SESSION_KEY));
        toolSearch.remember(workspaceId, session, query);
        toolSearch.recordOffer(new com.dvarahq.mcp.core.toolsearch.McpToolSearch.Offer(workspaceId, "search_tools",
                searchMode(context, settings), "query", query.length(), entries.size(), ranking, names(matches),
                str(context.get(VIRTUAL_KEY)), session, str(context.get(TRACE_KEY))));
        List<Object> definitions = new ArrayList<>(matches.size());
        for (McpSchema.Tool match : matches) {
            definitions.add(json.convertValue(match, Map.class));
        }
        Map<String, Object> structured = Map.of("tools", definitions);
        String text;
        try {
            text = json.writeValueAsString(structured);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return JSONRPCResponse.result(request.id(), CallToolResult.builder().addTextContent(text)
                .structuredContent(structured).build());
    }

    /** Whether {@code caller} may see {@code toolName} of {@code server} in a listing. */
    private boolean listable(com.dvarahq.mcp.core.auth.McpCaller caller, String workspaceId, McpServer server,
                             String toolName) {
        // A caller not on the server's allowed users is shown none of its tools. An enrolled agent
        // runtime's startup discovery is catalogue-only, so it can rebuild its bindings after a restart; tools/call
        // still passes through McpRegistryFilter and applies allowed users with the delegated execution identity.
        if (com.dvarahq.gateway.core.registry.AllowedCallers.restricts(server.getAllowedUsers())
                && !allowedUsersPermitListing(caller, server)) {
            return false;
        }
        // A token narrowed to some tools (mcp:call:<server>/<tool>) is shown only those.
        if (caller != null && !caller.mayCallTool(server.getServerId(), toolName)) {
            return false;
        }
        if (listingPolicy == null || caller == null || caller.method() != com.dvarahq.mcp.core.auth.McpCaller.Method.OAUTH) {
            return true;
        }
        return listingPolicy.allowsListing(workspaceId, server, toolName, caller.method().value(), caller.issuer(),
                caller.subject(), caller.groups());
    }

    static boolean allowedUsersPermitListing(com.dvarahq.mcp.core.auth.McpCaller caller, McpServer server) {
        return caller != null && caller.runtimeCatalogueDiscovery()
                || com.dvarahq.mcp.core.auth.McpCallerAccess.admits(server,
                        com.dvarahq.mcp.core.auth.McpCallerAccess.of(caller));
    }

    private static com.dvarahq.mcp.core.auth.McpCaller caller(McpTransportContext context) {
        return context.get(CALLER_KEY) instanceof com.dvarahq.mcp.core.auth.McpCaller c ? c : null;
    }

    /**
     * Tells {@code tools/list} which tools are held for approval; absent, no tool is marked. It comes
     * from an approvals add-on; without it the plane holds no call, so no tool is marked.
     */
    private com.dvarahq.gateway.core.mcp.McpApprovals approvals;

    public void setApprovals(com.dvarahq.gateway.core.mcp.McpApprovals approvals) {
        this.approvals = approvals;
    }

    /**
     * The version {@code initialize} reports: the one given (the gateway's build version), else this jar's
     * implementation version, else {@code "unknown"}. It said {@code "1.1.0"} in every release.
     */
    /** The version this gateway reports, in {@code initialize} and in each 2026-07-28 result's {@code _meta}. */
    public String serverVersion() {
        return serverVersion;
    }

    static String serverVersion(String given) {
        if (given != null && !given.isBlank()) {
            return given;
        }
        return McpDiscovery.jarVersion();
    }

    /** Records a client's use of Roots, Sampling or Logging. Without an audit writer it only logs. */
    private DeprecatedMcpFeatures deprecatedFeatures = new DeprecatedMcpFeatures(null);

    /**
     * Decides the MCP extensions a client declares. The default allows none and records nothing; the
     * configured one reads the workspace allow-list and audits refusals.
     */
    private McpExtensionGovernor extensionGovernor =
            new McpExtensionGovernor(McpExtensionAllowList.NONE, null, null, java.util.Set.of(), java.time.Clock.systemUTC());

    public void setExtensionGovernor(McpExtensionGovernor governor) {
        if (governor != null) {
            this.extensionGovernor = governor;
        }
    }

    /**
     * The workspace's MCP Apps rules, read on {@code tools/list}. Absent, no rule narrows the workspace's
     * decision (the template read and the app-only call are still checked by {@code McpAppFilter}).
     */
    private com.dvarahq.mcp.core.apps.McpAppLimits appLimits;

    public void setAppLimits(com.dvarahq.mcp.core.apps.McpAppLimits appLimits) {
        this.appLimits = appLimits;
    }

    /** Where a {@code server/discover} is recorded; absent, discoveries are not audited. */
    private com.dvarahq.core.audit.AuditWriter auditWriter;

    public void setAuditWriter(com.dvarahq.core.audit.AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /**
     * Opens the gateway's own task ids on {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel}.
     * Absent or unavailable, no task can be used (and the Tasks relay is not registered, so none is created).
     */
    private com.dvarahq.mcp.core.tasks.McpTaskHandles taskHandles = com.dvarahq.mcp.core.tasks.McpTaskHandles.UNAVAILABLE;

    public void setTaskHandles(com.dvarahq.mcp.core.tasks.McpTaskHandles taskHandles) {
        if (taskHandles != null) {
            this.taskHandles = taskHandles;
        }
    }

    /**
     * Whether {@code server/discover} on 2026-07-28 states {@code tools.listChanged: true}: set when
     * {@code subscriptions/listen} is served ({@link McpSubscriptions}), so the capability is never claimed without
     * the stream that delivers it.
     */
    private boolean toolsListChangedOffered;

    public void setToolsListChangedOffered(boolean toolsListChangedOffered) {
        this.toolsListChangedOffered = toolsListChangedOffered;
    }

    public void setDeprecatedFeatures(DeprecatedMcpFeatures deprecatedFeatures) {
        if (deprecatedFeatures != null) {
            this.deprecatedFeatures = deprecatedFeatures;
        }
    }

    @Override
    public Mono<JSONRPCResponse> handleRequest(McpTransportContext context, JSONRPCRequest request) {
        return Mono.fromCallable(() -> dispatch(context, request))
                .onErrorResume(e -> {
                    // A governance filter refuses by throwing (SESSION_KILLED, MCP_APPROVAL_DENIED,
                    // MCP_APPROVAL_TIMEOUT, AGENT_LOOP_DETECTED). That is a decision, so it keeps its code; and no
                    // other exception's text goes to the client.
                    if (e instanceof com.dvarahq.core.exception.GatewayException ge) {
                        int status = McpExceptionHandler.mapStatus(ge.getCode()).value();
                        Map<String, Object> data = new java.util.LinkedHashMap<>();
                        data.put("dvara_code", ge.getCode() != null ? ge.getCode() : "");
                        data.put("http_status", status);
                        // The approval a parked or denied call is about, so the client can name it.
                        if (ge.getDetails() != null && ge.getDetails().get("approval_id") instanceof String id) {
                            data.put("approval_id", id);
                        }
                        return Mono.just(JSONRPCResponse.error(request.id(), new JSONRPCError(
                                jsonRpcCode(status), ge.getMessage(), data)));
                    }
                    log.warn("Native MCP handler error on {}: {}", request.method(), e.toString());
                    return Mono.just(JSONRPCResponse.error(request.id(),
                            new JSONRPCError(-32603, "Internal error", null)));
                });
    }

    @Override
    public Mono<Void> handleNotification(McpTransportContext context, JSONRPCNotification notification) {
        // notifications/initialized, notifications/cancelled, … — nothing to do server-side. A roots change is
        // recorded as a use of a deprecated feature and otherwise ignored.
        return Mono.fromRunnable(() -> deprecatedFeatures.onNotification(
                str(context.get(WORKSPACE_KEY)), notification.method(), str(context.get(TRACE_KEY))));
    }

    private JSONRPCResponse dispatch(McpTransportContext context, JSONRPCRequest request) {
        String workspaceId = str(context.get(WORKSPACE_KEY));
        String virtualName = str(context.get(VIRTUAL_KEY)); // null unless the client selected one
        // On a server's own address the caller uses the server's own names; put them in the /mcp form, so the
        // request is routed and governed exactly as on /mcp.
        request = McpServerAddress.inbound(request, scoped(context));
        // Roots or sampling declared, or a log level set, in _meta (how 2026-07-28 carries them) is recorded.
        deprecatedFeatures.onRequestMeta(workspaceId, request.params(), str(context.get(TRACE_KEY)));
        // Extensions a 2026-07-28 client declares in _meta are decided and recorded. server/discover answers
        // them back, so it decides them itself.
        if (!McpDiscovery.METHOD.equals(request.method())) {
            // What is granted goes with each governed request, so the connector declares it to an upstream
            // that declares it too, and relays its data back.
            Map<String, Object> granted = metaExtensions(workspaceId, request.params(), str(context.get(TRACE_KEY)));
            if (!granted.isEmpty()) {
                McpTransportContext outer = context;
                context = key -> GRANTED_EXTENSIONS_KEY.equals(key) ? granted : outer.get(key);
            }
        }
        boolean stateless = isStateless(context);
        if (stateless && McpStatelessCore.REMOVED_METHODS.contains(request.method())) {
            // Gone from 2026-07-28. A logging/ method is still recorded as a use of a deprecated feature.
            deprecatedFeatures.onMethod(workspaceId, request.method(), str(context.get(TRACE_KEY)));
            return JSONRPCResponse.error(request.id(), new JSONRPCError(McpStatelessCore.METHOD_NOT_FOUND,
                    "Method not found: " + request.method() + ". MCP " + McpStatelessCore.REVISION
                            + " removed it; send each request with its _meta instead."));
        }
        // Resources/read, prompts/get and a task's later calls are governed and recorded like a tool call, so
        // they carry the caller's end user and tags too. Checked here once; governed() reads them again.
        if (GOVERNED_ATTRIBUTED.contains(request.method())) {
            try {
                attribution(context, request.params());
            } catch (com.dvarahq.gateway.core.attribution.CallerAttribution.InvalidAttributionException e) {
                return JSONRPCResponse.error(request.id(), new JSONRPCError(-32602, e.getMessage(),
                        Map.of("dvara_code", ATTRIBUTION_INVALID)));
            }
        }
        return switch (request.method()) {
            case McpSchema.METHOD_INITIALIZE -> initialize(request, workspaceId, str(context.get(TRACE_KEY)));
            case McpSchema.METHOD_PING -> JSONRPCResponse.result(request.id(), Map.of());
            case McpSchema.METHOD_TOOLS_LIST -> {
                if (!readPermitted(context, McpSchema.METHOD_TOOLS_LIST)) {
                    yield JSONRPCResponse.error(request.id(), new JSONRPCError(-32001,
                            "This API key's scopes do not cover tools/list. It needs mcp:read."));
                }
                yield JSONRPCResponse.result(request.id(), new ListToolsResult(offeredTools(context, request), null));
            }
            case McpDiscovery.METHOD -> {
                if (!readPermitted(context, McpDiscovery.METHOD)) {
                    yield JSONRPCResponse.error(request.id(), new JSONRPCError(-32001,
                            "This API key's scopes do not cover server/discover. It needs mcp:read."));
                }
                yield JSONRPCResponse.result(request.id(),
                        discover(request, context, workspaceId, virtualName, str(context.get(TRACE_KEY)), stateless));
            }
            case McpSchema.METHOD_TOOLS_CALL -> toolsCall(request, context, workspaceId, virtualName);
            case McpSchema.METHOD_RESOURCES_LIST, McpSchema.METHOD_RESOURCES_TEMPLATES_LIST,
                 McpSchema.METHOD_PROMPT_LIST -> listAcrossServers(request, context, workspaceId, virtualName);
            case McpSchema.METHOD_RESOURCES_READ -> resourcesRead(request, context, workspaceId, virtualName);
            case McpSchema.METHOD_PROMPT_GET -> promptsGet(request, context, workspaceId, virtualName);
            case McpSchema.METHOD_COMPLETION_COMPLETE -> complete(request, context, workspaceId, virtualName);
            case com.dvarahq.mcp.core.tasks.McpTasks.GET, com.dvarahq.mcp.core.tasks.McpTasks.UPDATE,
                 com.dvarahq.mcp.core.tasks.McpTasks.CANCEL -> taskMethod(request, context, workspaceId, stateless);
            default -> {
                // A logging/, roots/ or sampling/ method is still not found, and the answer says why.
                String deprecated = deprecatedFeatures.onMethod(workspaceId, request.method(), str(context.get(TRACE_KEY)));
                yield JSONRPCResponse.error(request.id(), new JSONRPCError(-32601, deprecated == null
                        ? "Method not found: " + request.method()
                        : "Method not found: " + request.method() + ". MCP " + DeprecatedMcpFeatures.DEPRECATED_IN
                                + " deprecated " + deprecated + ", and this gateway does not offer it."));
            }
        };
    }

    /** Whether this request is on the stateless revision: the servlet has checked that its header names it. */
    private static boolean isStateless(McpTransportContext context) {
        String version = str(context.get(PROTOCOL_KEY));
        return version != null && McpStatelessCore.STATELESS_VERSIONS.contains(version);
    }

    /**
     * A listing never runs McpAuthFilter, so it checks the key's scopes itself, the same way: a key with
     * scopes needs mcp:read to list tools or discover.
     */
    private static boolean readPermitted(McpTransportContext context, String operation) {
        @SuppressWarnings("unchecked")
        List<String> scopes = context.get(SCOPES_KEY) instanceof List<?> l ? (List<String>) l : List.of();
        return com.dvarahq.gateway.core.apikey.PlaneApiKeyScope.permits(scopes,
                com.dvarahq.gateway.core.apikey.PlaneApiKeyScope.forMcpOperation(operation));
    }

    /**
     * {@code server/discover}: the gateway's own answer for the calling workspace, never a server's. It offers
     * {@code tools} only when the workspace, or the virtual server it selected, has a tool it can call, computed as
     * {@code tools/list} computes it, and the extensions the workspace allow-list grants from those the client
     * declared. No tool is named. The discovery is audited as {@code MCP_SERVER_DISCOVERED}.
     */
    private Map<String, Object> discover(JSONRPCRequest request, McpTransportContext context, String workspaceId,
                                         String virtualName, String traceId, boolean stateless) {
        List<McpSchema.Tool> tools = (virtualName != null && !virtualName.isBlank())
                ? virtualTools(workspaceId, virtualName) : aggregateTools(workspaceId, false, scoped(context));
        Map<?, ?> meta = request.params() instanceof Map<?, ?> p && p.get("_meta") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> info = meta.get("io.modelcontextprotocol/clientInfo") instanceof Map<?, ?> i ? i : Map.of();
        String requested = str(meta.get("io.modelcontextprotocol/protocolVersion"));
        Object declared = extensionsIn(meta.get("io.modelcontextprotocol/clientCapabilities"));
        // A relayed extension is granted only when one of the servers behind this answer declares it.
        Map<String, Object> granted = declared == null ? Map.of()
                : extensionGovernor.negotiate(declared, new McpExtensionGovernor.Caller(workspaceId,
                        str(info.get("name")), str(info.get("version")), requested, McpDiscovery.METHOD, traceId),
                        offeredExtensions(workspaceId, virtualName, scoped(context)));
        // Every revision served is listed. Resources, prompts and completions are offered as initialize offers
        // them, when the workspace has something to call and no virtual server (which exposes tools only) is chosen.
        boolean virtual = virtualName != null && !virtualName.isBlank();
        // Tools.listChanged is true only on 2026-07-28 with subscriptions/listen served, where a stream delivers it.
        Map<String, Object> result = McpDiscovery.result(McpDiscovery.SUPPORTED_PROTOCOL_VERSIONS, !tools.isEmpty(),
                toolsListChangedOffered && stateless, !tools.isEmpty() && !virtual, granted, serverVersion);
        auditDiscovery(workspaceId, virtualName, scoped(context), tools.size(), result, info, requested, traceId);
        return result;
    }

    private void auditDiscovery(String workspaceId, String virtualName, String scoped, int toolsAvailable,
                                Map<String, Object> result, Map<?, ?> clientInfo, String requested, String traceId) {
        if (auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("surface", "native");
        if (virtualName != null && !virtualName.isBlank()) {
            payload.put("virtual_server", virtualName);
        }
        if (scoped != null) {
            payload.put("server_id", scoped);   // discovered on the server's own address
        }
        payload.put("tools_available", toolsAvailable);
        payload.put("capabilities", McpDiscovery.capabilityNames(result));
        putIfPresent(payload, "client_name", str(clientInfo.get("name")));
        putIfPresent(payload, "client_version", str(clientInfo.get("version")));
        putIfPresent(payload, "requested_protocol_version", requested);
        putIfPresent(payload, "trace_id", traceId);
        try {
            auditWriter.write(new com.dvarahq.core.audit.AuditEvent(com.dvarahq.core.id.Ids.newId(),
                    java.time.Instant.now(), workspaceId, DISCOVERED_EVENT, payload));
        } catch (RuntimeException e) {
            // A discovery is a read; a failed audit write does not fail it.
            log.warn("Could not record {} for workspace {}: {}", DISCOVERED_EVENT, workspaceId, e.toString());
        }
    }

    private static void putIfPresent(Map<String, Object> payload, String key, String value) {
        if (value != null && !value.isBlank()) {
            payload.put(key, value);
        }
    }

    /**
     * The tools {@code tools/list} gives the caller of this context: the selected virtual server's curated tools, else
     * the workspace's. A {@code subscriptions/listen} stream compares this list over time, so a change is
     * reported exactly when the caller's own list changes.
     */
    public List<McpSchema.Tool> listedTools(McpTransportContext context) {
        return tools(listedEntries(context));
    }

    private List<Listed> listedEntries(McpTransportContext context) {
        String workspaceId = str(context.get(WORKSPACE_KEY));
        String virtualName = str(context.get(VIRTUAL_KEY));
        com.dvarahq.mcp.core.auth.McpCaller caller = caller(context);
        return (virtualName != null && !virtualName.isBlank())
                ? virtualEntries(workspaceId, virtualName, caller)
                : aggregateEntries(workspaceId, appsGranted(context), scoped(context), caller);
    }

    /** The server whose own address this request came to, or {@code null} on {@code /mcp}. */
    static String scoped(McpTransportContext context) {
        String server = str(context.get(SERVER_KEY));
        return server != null && !server.isBlank() ? server : null;
    }

    /** Whether this request was granted MCP Apps (its _meta declaration, the allow-list and policy). */
    private static boolean appsGranted(McpTransportContext context) {
        return context.get(GRANTED_EXTENSIONS_KEY) instanceof Map<?, ?> granted
                && granted.containsKey(com.dvarahq.mcp.core.apps.McpApps.EXTENSION_ID);
    }

    /**
     * Whether a listed tool is shown at all. MCP Apps: "Host MUST NOT include tools in the agent's tool list
     * when their visibility does not include "model"". A caller with Apps in use is a host and does that itself; any
     * other caller would hand the tool to its model, so the gateway leaves it out.
     */
    private static boolean shown(McpToolDefinition def, boolean apps) {
        return apps || def.getUi() == null || com.dvarahq.mcp.core.apps.McpApps.modelVisible(def.getUi());
    }

    /** The curated, namespaced tools a selected virtual server exposes (allow-listed union of its
     *  members), each still poison-scanned like the full aggregate. */
    private List<McpSchema.Tool> virtualTools(String workspaceId, String virtualName) {
        return virtualTools(workspaceId, virtualName, null);
    }

    private List<McpSchema.Tool> virtualTools(String workspaceId, String virtualName,
                                              com.dvarahq.mcp.core.auth.McpCaller caller) {
        return tools(virtualEntries(workspaceId, virtualName, caller));
    }

    /** One listed tool and the stored definition it was made from, so tool search can check and index it. */
    record Listed(McpSchema.Tool tool, McpToolDefinition definition) {
    }

    private static List<McpSchema.Tool> tools(List<Listed> entries) {
        List<McpSchema.Tool> tools = new ArrayList<>(entries.size());
        for (Listed entry : entries) {
            tools.add(entry.tool());
        }
        return tools;
    }

    private List<Listed> virtualEntries(String workspaceId, String virtualName,
                                        com.dvarahq.mcp.core.auth.McpCaller caller) {
        List<Listed> tools = new ArrayList<>();
        // Policy and allowed users apply per member server; the approval mark reads each member server's synced catalog.
        Map<String, McpServer> servers = new java.util.HashMap<>();
        if (workspaceId != null && (caller != null || approvals != null)) {
            for (McpServer s : mcpServerRepository.findByWorkspaceId(workspaceId)) {
                servers.put(s.getServerId(), s);
            }
        }
        for (VirtualMcpResolver.CuratedTool curated : virtualResolver.curatedTools(workspaceId, virtualName)) {
            McpServer member = servers.get(curated.serverId());
            if (caller != null && member != null && !listable(caller, workspaceId, member, curated.tool().getName())) {
                continue;
            }
            McpToolDefinition def = curated.tool();
            // A virtual server serves no resources, so no template can be read through it: no Apps.
            if (!shown(def, false)) {
                continue;
            }
            if (def.getDescription() != null
                    && guardrailDetector.scan(def.getDescription(), workspaceId).hasDetections()) {
                log.warn("Tool-poisoning: dropping '{}' from virtual server '{}' (workspace {}) — description "
                        + "flagged by the injection guardrail", curated.namespacedName(), virtualName, workspaceId);
                continue;
            }
            tools.add(new Listed(listedTool(curated.namespacedName(), def, workspaceId, curated.serverId(), member,
                    false, false),
                    def));
        }
        return tools;
    }

    private JSONRPCResponse initialize(JSONRPCRequest request, String workspaceId, String traceId) {
        InitializeRequest init = json.convertValue(request.params(), InitializeRequest.class);
        // A declared roots or sampling capability is accepted and ignored, as before; it is recorded so an
        // operator can find the clients that still depend on a deprecated feature.
        deprecatedFeatures.onInitialize(workspaceId, init, traceId);
        String requested = init != null ? init.protocolVersion() : null;
        String protocol = negotiateProtocolVersion(requested);
        InitializeResult result = new InitializeResult(
                protocol,
                // tools(false): the tools capability is present but listChanged is FALSE. DVARA's
                // northbound runs on the SDK's STATELESS transport (so per-workspace tool resolution
                // works on a single shared multi-pod endpoint), and a stateless server holds no
                // client connection to push server-initiated notifications. A workspace's tool set
                // changing (mcp_servers config) propagates on the client's NEXT tools/list — the
                // McpServerCache is invalidated by McpConfigRefresher, so the next list is fresh.
                // Advertising listChanged=true would promise pushes we cannot deliver.
                // Resources, prompts and completions are served from the workspace's servers, through the same
                // governance as tool calls. subscribe and listChanged are false for the reason above: nothing is pushed.
                ServerCapabilities.builder().tools(false).resources(false, false).prompts(false).completions().build(),
                new McpSchema.Implementation(McpDiscovery.SERVER_NAME, serverVersion),
                McpDiscovery.INSTRUCTIONS);
        // A client that declares extensions is answered with the ones granted, in capabilities.extensions. The
        // SDK's records have no such field, so the answer is sent as a map. A client that declares none gets exactly
        // the answer it always got.
        Object declared = extensionsIn(request.params() instanceof Map<?, ?> p ? p.get("capabilities") : null);
        if (declared == null) {
            return JSONRPCResponse.result(request.id(), result);
        }
        McpSchema.Implementation client = init != null ? init.clientInfo() : null;
        Map<String, Object> granted = extensionGovernor.negotiate(declared, new McpExtensionGovernor.Caller(
                workspaceId, client != null ? client.name() : null, client != null ? client.version() : null,
                requested, McpExtensionGovernor.USAGE_INITIALIZE, traceId), offeredExtensions(workspaceId, null));
        @SuppressWarnings("unchecked")
        Map<String, Object> answer = new java.util.LinkedHashMap<>(json.convertValue(result, Map.class));
        @SuppressWarnings("unchecked")
        Map<String, Object> capabilities = answer.get("capabilities") instanceof Map<?, ?> c
                ? new java.util.LinkedHashMap<>((Map<String, Object>) c) : new java.util.LinkedHashMap<>();
        capabilities.put("extensions", granted);
        answer.put("capabilities", capabilities);
        return JSONRPCResponse.result(request.id(), answer);
    }

    /** The {@code extensions} object of a capabilities object, or null when it declares none. */
    private static Object extensionsIn(Object capabilities) {
        return capabilities instanceof Map<?, ?> c && c.get("extensions") instanceof Map<?, ?> e ? e : null;
    }

    /**
     * Extensions declared in a request's {@code _meta} clientCapabilities, decided and recorded. Returns the
     * granted ones, empty when none was declared or granted.
     */
    private Map<String, Object> metaExtensions(String workspaceId, Object params, String traceId) {
        if (!(params instanceof Map<?, ?> p) || !(p.get("_meta") instanceof Map<?, ?> meta)) {
            return Map.of();
        }
        Object declared = extensionsIn(meta.get("io.modelcontextprotocol/clientCapabilities"));
        if (declared == null) {
            return Map.of();
        }
        Map<?, ?> info = meta.get("io.modelcontextprotocol/clientInfo") instanceof Map<?, ?> i ? i : Map.of();
        Object version = meta.get("io.modelcontextprotocol/protocolVersion");
        return extensionGovernor.negotiate(declared, new McpExtensionGovernor.Caller(workspaceId,
                str(info.get("name")), str(info.get("version")), str(version), "request_meta", traceId));
    }

    /** The context key under which a request's granted extensions reach {@link #describeClient}. */
    static final String GRANTED_EXTENSIONS_KEY = "dvara.mcp.grantedExtensions";

    /**
     * The extensions the workspace's servers declared at their last sync: the servers a virtual server joins
     * when one is chosen, else every ACTIVE server of the workspace. {@code server/discover} and {@code initialize}
     * grant a relayed extension only when one of them declares it.
     */
    private java.util.Set<String> offeredExtensions(String workspaceId, String virtualName) {
        return offeredExtensions(workspaceId, virtualName, null);
    }

    /** With {@code scoped}, only that server's (a server's own address). */
    private java.util.Set<String> offeredExtensions(String workspaceId, String virtualName, String scoped) {
        java.util.Set<String> offered = new java.util.HashSet<>();
        if (workspaceId == null) {
            return offered;
        }
        java.util.Set<String> members = null;
        if (virtualName != null && !virtualName.isBlank()) {
            members = new java.util.HashSet<>();
            for (VirtualMcpResolver.CuratedTool curated : virtualResolver.curatedTools(workspaceId, virtualName)) {
                members.add(curated.serverId());
            }
        }
        for (McpServer server : mcpServerRepository.findByWorkspaceId(workspaceId)) {
            if (VirtualMcpResolver.isActive(server) && server.getDeclaredExtensions() != null
                    && (members == null || members.contains(server.getServerId()))
                    && (scoped == null || scoped.equals(server.getServerId()))) {
                offered.addAll(server.getDeclaredExtensions().keySet());
            }
        }
        return offered;
    }

    /**
     * Negotiate the protocol revision, per the specification: <i>"If the server supports the
     * requested protocol version, it MUST respond with the same version. Otherwise, the server MUST
     * respond with another protocol version it supports."</i>
     *
     * <p><b>This used to echo the request</b>, so a client asking for {@code 2026-07-28} —
     * or {@code 1999-01-01}, or {@code not-a-version} — was told it was right. That is worse than
     * answering an old revision: a server that answers {@code 2025-06-18} to a {@code 2026-07-28}
     * request gives the client a signal it can act on and disconnect over. Echoing removes the
     * signal, so the mismatch surfaces later as a series of unexplained absences somewhere else.</p>
     *
     * <p>An unsupported request is <b>not</b> an error response — the specification puts the
     * decision with the client, and refusing here would break clients that are willing to
     * downgrade.</p>
     */
    private String negotiateProtocolVersion(String requested) {
        // The rule lives in McpProtocolRevisions, so the metric counts an initialize under the same revision.
        String agreed = McpProtocolRevisions.negotiate(requested);
        if (requested == null || requested.isBlank() || agreed.equals(requested)) {
            return agreed;
        }
        // INFO rather than WARN: a client on a newer revision is ordinary, and the client decides
        // what to do next. Logged at all because a fleet-wide mismatch is otherwise invisible —
        // every call succeeds, and the behaviour difference shows up somewhere unrelated.
        log.info("MCP initialize: client requested protocol version {}, which this gateway does not "
                + "implement — answering {}. Supported: {}",
                requested, agreed, HANDSHAKE_PROTOCOL_VERSIONS);
        return agreed;
    }

    /** The calling workspace's registered MCP servers' tools, as a caller without MCP Apps sees them. */
    private List<McpSchema.Tool> aggregateTools(String workspaceId) {
        return aggregateTools(workspaceId, false, null);
    }

    /**
     * The calling workspace's registered MCP servers' tools, namespaced + poison-scanned. With {@code apps}, a
     * tool of a server that declares MCP Apps carries its {@code _meta.ui}.
     */
    private List<McpSchema.Tool> aggregateTools(String workspaceId, boolean apps, String scoped) {
        return aggregateTools(workspaceId, apps, scoped, null);
    }

    private List<McpSchema.Tool> aggregateTools(String workspaceId, boolean apps, String scoped,
                                                com.dvarahq.mcp.core.auth.McpCaller caller) {
        return tools(aggregateEntries(workspaceId, apps, scoped, caller));
    }

    private List<Listed> aggregateEntries(String workspaceId, boolean apps, String scoped,
                                          com.dvarahq.mcp.core.auth.McpCaller caller) {
        List<Listed> tools = new ArrayList<>();
        if (workspaceId == null) {
            return tools;
        }
        // A per-server or per-tool rule can take Apps away from a tool; read once for the listing.
        com.dvarahq.mcp.core.apps.McpAppRules rules = apps && appLimits != null
                ? appLimits.rulesFor(workspaceId) : com.dvarahq.mcp.core.apps.McpAppRules.NONE;
        for (McpServer server : mcpServerRepository.findByWorkspaceId(workspaceId)) {
            // Only ACTIVE servers are advertised. A QUARANTINED server's tools went to the model
            // with exactly the parameter text that caused the quarantine; DISABLED and SUSPENDED too.
            if (server.getToolCatalog() == null || !VirtualMcpResolver.isActive(server)) {
                continue;
            }
            // A server's own address lists that server only, under its own names.
            if (scoped != null && !scoped.equals(server.getServerId())) {
                continue;
            }
            boolean serverApps = apps && com.dvarahq.mcp.core.apps.McpApps.declaredBy(server);
            for (McpToolDefinition def : server.getToolCatalog()) {
                boolean toolApps = serverApps && rules.allows(server.getServerId(), def.getName());
                if (!shown(def, toolApps)) {
                    continue;
                }
                // A tool the caller's policy denies on call is not listed.
                if (!listable(caller, workspaceId, server, def.getName())) {
                    continue;
                }
                if (def.getDescription() != null
                        && guardrailDetector.scan(def.getDescription(), workspaceId).hasDetections()) {
                    log.warn("Tool-poisoning: dropping '{}' from server '{}' (workspace {}) — description "
                            + "flagged by the injection guardrail", def.getName(), server.getServerId(), workspaceId);
                    continue;
                }
                tools.add(new Listed(listedTool(scoped != null ? def.getName()
                                : server.getServerId() + NAMESPACE_SEP + def.getName(),
                        def, workspaceId, server.getServerId(), server, toolApps, scoped != null), def));
            }
        }
        return tools;
    }

    /**
     * One tool as {@code tools/list} shows it. The annotations the server declared are kept (they were
     * dropped here, though the catalog holds them), and a tool the workspace holds for approval is marked in its
     * {@code _meta}, so a client can tell in advance that a call to it will wait for a person. The mark is
     * asked with the tool's server, as a call is, so it is set exactly when a call would be held.
     */
    private McpSchema.Tool listedTool(String namespacedName, McpToolDefinition def, String workspaceId,
                                      String serverId, McpServer server, boolean apps, boolean ownNames) {
        var builder = McpSchema.Tool.builder()
                .name(namespacedName)
                .description(def.getDescription())
                .inputSchema(def.getInputSchema() != null ? def.getInputSchema() : Map.of("type", "object"))
                .outputSchema(def.getOutputSchema())   // passed through as declared
                .annotations(toolAnnotations(def.getAnnotations()));
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        if (needsApproval(workspaceId, serverId, server, def.getName())) {
            meta.put(APPROVAL_REQUIRED_META, true);
        }
        // The tool's MCP Apps metadata, only to a caller with the extension in use, the template URI named for
        // its server so resources/read knows where to read it.
        if (apps && def.getUi() != null) {
            Map<String, Object> ui = new java.util.LinkedHashMap<>(def.getUi());
            // On the server's own address the template keeps the server's URI, as its resources do.
            if (!ownNames && ui.get(com.dvarahq.mcp.core.apps.McpApps.RESOURCE_URI) instanceof String uri) {
                ui.put(com.dvarahq.mcp.core.apps.McpApps.RESOURCE_URI,
                        com.dvarahq.mcp.core.apps.McpApps.wrap(serverId, uri));
            }
            meta.put(com.dvarahq.mcp.core.apps.McpApps.META_KEY, ui);
        }
        if (!meta.isEmpty()) {
            builder.meta(meta);
        }
        return builder.build();
    }

    /** The declared annotations as MCP's type; {@code null} when the server declared none. */
    static McpSchema.ToolAnnotations toolAnnotations(Map<String, Object> declared) {
        if (declared == null) {
            return null;
        }
        return new McpSchema.ToolAnnotations(
                declared.get("title") instanceof String t ? t : null,
                hint(declared.get("readOnlyHint")), hint(declared.get("destructiveHint")),
                hint(declared.get("idempotentHint")), hint(declared.get("openWorldHint")),
                hint(declared.get("returnDirect")));
    }

    private static Boolean hint(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value instanceof String s && !s.isBlank() ? Boolean.valueOf(s.trim()) : null;
    }

    /**
     * Whether a call to the tool would wait for a person. The gate is asked with the same inputs a call gives
     * it (the approvals add-on builds the same probe a call does), the server and its synced catalog included, so the destructive switch
     * reads the tool's approved hints here as it does on the call, and does not mark a read-only tool.
     */
    private boolean needsApproval(String workspaceId, String serverId, McpServer server, String toolName) {
        if (approvals == null || workspaceId == null) {
            return false;
        }
        try {
            return approvals.required(workspaceId, serverId, server, toolName, null);
        } catch (RuntimeException e) {
            // A listing is not the place a governance lookup fails a request; the call itself is still governed.
            log.debug("Could not tell whether {}{}{} needs approval: {}", serverId, NAMESPACE_SEP, toolName,
                    e.toString());
            return false;
        }
    }

    /** Counts the progress passed on to callers; absent, nothing is counted. */
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    private JSONRPCResponse toolsCall(JSONRPCRequest request, McpTransportContext context,
                                      String workspaceId, String virtualName) {
        CallToolRequest call = json.convertValue(request.params(), CallToolRequest.class);
        String namespaced = call.name();
        // The gateway's own search tool, answered here when the workspace offers it. It is not a server's tool,
        // so no upstream is asked and the governed chain does not run; it only reads what tools/list would offer.
        if (com.dvarahq.mcp.core.toolsearch.McpToolSearch.TOOL_NAME.equals(namespaced) && searchOffered(context)) {
            return searchTools(request, context, call);
        }
        int sep = namespaced.indexOf(NAMESPACE_SEP);
        if (sep < 0) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32602,
                    "Tool name must be namespaced as serverId" + NAMESPACE_SEP + "toolName: " + namespaced));
        }
        // On a virtual server, a call is only permitted for an allow-listed tool of a member —
        // everything else is invisible-by-default, so reject before touching the upstream.
        if (virtualName != null && !virtualName.isBlank()
                && !virtualResolver.isCallAllowed(workspaceId, virtualName, namespaced)) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32601,
                    "Tool '" + namespaced + "' is not available on virtual server '" + virtualName + "'"));
        }
        String serverId = namespaced.substring(0, sep);
        String toolName = namespaced.substring(sep + NAMESPACE_SEP.length());
        // The end user and tags, from the headers and this call's _meta. A malformed value is refused before
        // anything runs, so a caller never believes a call was attributed when it was not. An MRTR retry and a task
        // are each their own tools/call and carry their own.
        com.dvarahq.gateway.core.attribution.CallerAttribution attribution;
        try {
            attribution = attribution(context, request.params());
        } catch (com.dvarahq.gateway.core.attribution.CallerAttribution.InvalidAttributionException e) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32602, e.getMessage(),
                    Map.of("dvara_code", ATTRIBUTION_INVALID)));
        }

        McpRequest mcpRequest = McpRequest.builder()
                .workspaceId(workspaceId)
                .apiKey(str(context.get(API_KEY_KEY)))   // re-validated by the chain's auth filter
                .sessionId(str(context.get(SESSION_KEY)))  // keys per-session loop detection
                .traceId(str(context.get(TRACE_KEY)))  // trace_id on the audit events and tool-call row
                .delegatedToken(str(context.get(DELEGATED_KEY)))
                .delegationChainToken(str(context.get(DELEGATION_CHAIN_KEY)))  // on-behalf-of upstream token
                .clientHeaders(clientHeaders(context))
                .attribution(attribution)
                .serverId(serverId)
                .operation("tools/call")
                .toolName(toolName)
                .body(toolCallBody(toolName, call, request.params(), isStateless(context)))
                // A 2026-07-28 caller can take a server's input requests and send the answers back (MRTR), so
                // McpInputRequestFilter governs a round trip here as it does on the REST surface.
                .inputRequestsRelayable(isStateless(context))
                .build();
        // When the caller sent a progressToken and its answer is a stream, a held call is reported as
        // progress, and so is the progress the upstream server sends for the call, under the caller's token.
        McpProgressRelay progress = McpProgressRelay.forCall(context, call, meterRegistry);
        if (progress != null) {
            mcpRequest.setApprovalHoldListener(progress::held);
            mcpRequest.setProgressListener(progress);
            // The injection filter sets the screen while the chain runs; it is read when each message is sent.
            progress.screen(message -> {
                java.util.function.UnaryOperator<String> screen = mcpRequest.getProgressMessageScreen();
                return screen != null ? screen.apply(message) : message;
            });
        }
        describeClient(mcpRequest, context, request.params());

        McpResponse response;
        try {
            response = mcpGatewayService.execute(mcpRequest);
        } finally {
            if (progress != null) {
                // "Progress notifications MUST stop after completion": nothing is sent once the call is answered.
                progress.close();
            }
        }

        // MCP 2026-07-28 makes an input validation error a tool execution error (isError: true), not a
        // protocol error, so the model reads which argument was wrong and can retry with a corrected one.
        if (com.dvarahq.mcp.core.filter.McpToolInputSchemaFilter.ARGS_INVALID.equals(response.getErrorCode())) {
            // A request that names 2025-06-18 gets what that revision specifies, a protocol error. Later
            // revisions (2025-11-25 onwards) made it a tool execution error. The version is the request's own.
            // A request that names no revision is on the one the older revisions say to assume, 2025-03-26,
            // which lists invalid arguments among protocol errors too.
            String version = mcpRequest.getMcpProtocolVersion();
            if (McpProtocolRevisions.invalidArgumentsAreAProtocolError(version)) {
                return JSONRPCResponse.error(request.id(), new JSONRPCError(-32602, response.getErrorMessage(),
                        Map.of("dvara_code", response.getErrorCode(), "trace_id",
                                mcpRequest.getTraceId() != null ? mcpRequest.getTraceId() : "")));
            }
            return JSONRPCResponse.result(request.id(), CallToolResult.builder()
                    .addTextContent(response.getErrorMessage())
                    .isError(true)
                    .build());
        }

        // A tool the server's synced catalog does not list. MCP names an unknown tool a protocol error, and
        // its example is {"code": -32602, "message": "Unknown tool: invalid_tool_name"}; the same on every revision.
        // The name is the one the caller sent, so the answer says nothing of what the server offers.
        if (com.dvarahq.mcp.core.filter.McpRegistryFilter.TOOL_NOT_FOUND.equals(response.getErrorCode())) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32602, "Unknown tool: " + namespaced,
                    Map.of("dvara_code", response.getErrorCode(), "trace_id",
                            mcpRequest.getTraceId() != null ? mcpRequest.getTraceId() : "")));
        }
        if (refused(response)) {
            retryAfter(context, response);
            return refusal(request.id(), response, mcpRequest.getTraceId());
        }
        // On 2026-07-28 a server may answer that it needs input first (MRTR). That result, already decided by
        // McpInputRequestFilter, goes back whole: as a tool result it would lose its inputRequests and requestState.
        if (inputRequired(context, response)) {
            return JSONRPCResponse.result(request.id(), response.getBody());
        }
        // A task (CreateTaskResult), negotiated on this call and given the gateway's handle by McpTaskFilter,
        // goes back whole too: its taskId, status and ttlMs are not a tool result.
        if (isStateless(context) && response.getBody() != null
                && com.dvarahq.mcp.core.tasks.McpTasks.RESULT_TYPE.equals(response.getBody().get("resultType"))) {
            return JSONRPCResponse.result(request.id(), response.getBody());
        }
        return JSONRPCResponse.result(request.id(), toCallToolResult(response.getBody()));
    }

    /**
     * A tool call's governed body: its name and arguments, and on 2026-07-28 an MRTR retry's {@code inputResponses}
     * and {@code requestState} as the caller sent them. The connector passes them to the server unchanged;
     * McpInputRequestFilter checks and records them first.
     */
    static Map<String, Object> toolCallBody(String toolName, CallToolRequest call, Object params, boolean stateless) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", toolName);
        body.put("arguments", call.arguments() != null ? call.arguments() : Map.of());
        carryRoundTrip(body, params, stateless);
        return body;
    }

    /**
     * On 2026-07-28, an MRTR retry's {@code inputResponses} and {@code requestState}, copied as the caller sent them
     * into a governed body. Used by {@code tools/call}, {@code resources/read} and {@code prompts/get}
     *: the three requests on which "Servers MAY send InputRequiredResult responses".
     */
    static void carryRoundTrip(Map<String, Object> body, Object params, boolean stateless) {
        if (stateless && params instanceof Map<?, ?> p) {
            for (String field : List.of("inputResponses", "requestState")) {
                if (p.containsKey(field)) {
                    body.put(field, p.get(field));
                }
            }
        }
    }

    /** A server's answer that it needs input first (MRTR), already decided by McpInputRequestFilter. */
    private static boolean inputRequired(McpTransportContext context, McpResponse response) {
        return isStateless(context) && response.getBody() != null
                && "input_required".equals(response.getBody().get("resultType"));
    }

    private static boolean refused(McpResponse response) {
        return response.getHttpStatus() >= 400 || response.getErrorCode() != null;
    }

    /**
     * A refusal's {@code Retry-After} header, sent on the HTTP answer when the request was answered as one JSON
     * body. An event stream has sent its headers already, so there the time is only in {@code data}.
     */
    @SuppressWarnings("unchecked")
    static void retryAfter(McpTransportContext context, McpResponse response) {
        String value = response.getHeaders() != null ? response.getHeaders().get("Retry-After") : null;
        if (value != null && context.get(RESPONSE_HEADERS_KEY) instanceof java.util.function.BiConsumer<?, ?> sink) {
            ((java.util.function.BiConsumer<String, String>) sink).accept("Retry-After", value);
        }
    }

    /** A governed request's refusal or failure as a JSON-RPC error. */
    private static JSONRPCResponse refusal(Object id, McpResponse response, String traceId) {
        return refusal(id, response, traceId, null);
    }

    /**
     * A governed request's refusal or failure as a JSON-RPC error; {@code requestedUri} is the URI a
     * {@code resources/read} named, as the caller wrote it, else {@code null}.
     */
    private static JSONRPCResponse refusal(Object id, McpResponse response, String traceId, String requestedUri) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("dvara_code", response.getErrorCode() != null ? response.getErrorCode() : "");
        data.put("http_status", response.getHttpStatus());
        data.put("trace_id", traceId != null ? traceId : "");
        JSONRPCResponse consent = consentRequired(id, response, data);
        if (consent != null) {
            return consent;
        }
        // A rate-limit refusal says when to retry and which limit it hit, as the REST path's body does.
        if (response.getBody() != null && response.getBody().get("error") instanceof Map<?, ?> error
                && error.get("rate_limit") instanceof Map<?, ?> limit) {
            for (String field : List.of("retry_after_seconds", "limit_type", "alternative_servers")) {
                if (limit.get(field) != null) {
                    data.put(field, limit.get(field));
                }
            }
        }
        // The upstream answered with a JSON-RPC error (an unknown tool, invalid params). It is passed
        // back as it came, its code and message, with its data beside the gateway's own fields.
        Map<?, ?> upstream = upstreamError(response.getBody());
        if (upstream != null && upstream.get("code") instanceof Number rpcCode) {
            if (upstream.get("data") != null) {
                data.put("upstream_data", upstream.get("data"));
            }
            // A client reads which capabilities it lacks from data.requiredCapabilities, the schema's place.
            if (rpcCode.intValue() == McpStatelessCore.MISSING_REQUIRED_CLIENT_CAPABILITY) {
                Map<String, Object> required = requiredCapabilities(upstream.get("data"));
                if (required != null) {
                    data.put("requiredCapabilities", required);
                }
            }
            // MCP's "resource not found" (-32002 before 2026-07-28, -32602 on it) SHOULD name the URI in
            // data.uri. The server's data stays in upstream_data, in its own form; the caller gets the URI it asked
            // for. Nothing else is added.
            if (requestedUri != null && (rpcCode.intValue() == RESOURCE_NOT_FOUND
                    || rpcCode.intValue() == McpStatelessCore.INVALID_PARAMS)) {
                data.putIfAbsent("uri", requestedUri);
            }
            return JSONRPCResponse.error(id, new JSONRPCError(
                    rpcCode.intValue(), String.valueOf(upstream.get("message")), data));
        }
        return JSONRPCResponse.error(id, new JSONRPCError(
                jsonRpcCode(response.getHttpStatus()),
                response.getErrorMessage() != null ? response.getErrorMessage()
                        : "MCP request rejected (" + response.getErrorCode() + ")",
                data));
    }

    /** MCP's URL elicitation error: the client sends the user to a URL before the request can go on. */
    static final int URL_ELICITATION_REQUIRED = -32042;

    /**
     * A call that needs the user's consent, as MCP's {@code URLElicitationRequiredError} ({@code -32042}): the
     * consent page in {@code data.elicitations}, one {@code url}-mode elicitation, so a client that supports URL
     * elicitation opens it for the user and tries again after. The gateway's own fields stay beside it. Null for any
     * other refusal.
     */
    static JSONRPCResponse consentRequired(Object id, McpResponse response, Map<String, Object> data) {
        if (!com.dvarahq.mcp.core.filter.McpConsentFilter.CONSENT_REQUIRED.equals(response.getErrorCode())
                || response.getBody() == null || !(response.getBody().get("error") instanceof Map<?, ?> error)
                || !(error.get(com.dvarahq.mcp.core.filter.McpConsentFilter.CONSENT_URL) instanceof String url)) {
            return null;
        }
        Object elicitationId = error.get(com.dvarahq.mcp.core.filter.McpConsentFilter.ELICITATION_ID);
        Map<String, Object> elicitation = new java.util.LinkedHashMap<>();
        elicitation.put("mode", "url");
        elicitation.put("elicitationId", elicitationId != null ? elicitationId.toString()
                : java.util.UUID.randomUUID().toString());
        elicitation.put("url", url);
        elicitation.put("message", response.getErrorMessage() != null ? response.getErrorMessage()
                : "Allow this client on the consent page.");
        data.put("elicitations", List.of(elicitation));
        data.put(com.dvarahq.mcp.core.filter.McpConsentFilter.CONSENT_URL, url);
        return JSONRPCResponse.error(id, new JSONRPCError(URL_ELICITATION_REQUIRED,
                response.getErrorMessage() != null ? response.getErrorMessage() : "Consent required", data));
    }

    /**
     * The capabilities a server's {@code -32021} says the client must declare, as MCP's schema shapes them: a
     * {@code ClientCapabilities} object keyed by capability ({@code {"sampling": {}}}). That is the
     * {@code MissingRequiredClientCapabilityError} of 2026-07-28, the one revision that defines the code; the
     * 2025-06-18 and 2025-11-25 schemas define no {@code -32021}, and the same object is sent on them, as their
     * {@code ClientCapabilities} is an object keyed by capability too. A server that sends a list of names, not the
     * schema's shape, has it given in that shape, each name with an empty object. Anything else is left out:
     * {@code null}. The server's data stays whole in {@code upstream_data}.
     */
    static Map<String, Object> requiredCapabilities(Object upstreamData) {
        if (!(upstreamData instanceof Map<?, ?> d)) {
            return null;
        }
        Object required = d.get("requiredCapabilities");
        Map<String, Object> shaped = new java.util.LinkedHashMap<>();
        if (required instanceof Map<?, ?> object) {
            object.forEach((name, value) -> shaped.put(String.valueOf(name), value));
        } else if (required instanceof List<?> names) {
            for (Object name : names) {
                if (!(name instanceof String s) || s.isBlank()) {
                    return null;
                }
                shaped.put(s, Map.of());
            }
        } else {
            return null;
        }
        return shaped.isEmpty() ? null : shaped;
    }

    /** The client's forwardable headers the transport context carries; null when it carries none. */
    @SuppressWarnings("unchecked")
    static Map<String, String> clientHeaders(McpTransportContext context) {
        return context.get(CLIENT_HEADERS_KEY) instanceof Map<?, ?> headers ? (Map<String, String>) headers : null;
    }

    /**
     * One governed request to one of the workspace's servers: the same fields a tool call carries, so the
     * filter chain authenticates, limits, checks policy, scans and audits it as it does a tool call.
     */
    private McpRequest governed(McpTransportContext context, String workspaceId, String serverId, String operation,
                                Map<String, Object> body, Object params) {
        McpRequest governed = McpRequest.builder()
                .workspaceId(workspaceId)
                .apiKey(str(context.get(API_KEY_KEY)))
                .sessionId(str(context.get(SESSION_KEY)))
                .traceId(str(context.get(TRACE_KEY)))
                .delegatedToken(str(context.get(DELEGATED_KEY)))
                .delegationChainToken(str(context.get(DELEGATION_CHAIN_KEY)))
                .clientHeaders(clientHeaders(context))
                .attribution(attributionOrNone(context, params))  // checked in dispatch
                .serverId(serverId)
                .operation(operation)
                .body(body)
                .build();
        describeClient(governed, context, params);
        return governed;
    }

    /**
     * What the client said about itself on this request, for the audit record: the revision from the
     * {@code MCP-Protocol-Version} header, else from {@code _meta}; and from {@code _meta}, as a 2026-07-28 client
     * sends it on every request, its name, version and the names of the capabilities it declared.
     */
    static void describeClient(McpRequest target, McpTransportContext context, Object params) {
        Map<?, ?> meta = params instanceof Map<?, ?> p && p.get("_meta") instanceof Map<?, ?> m ? m : Map.of();
        String header = str(context.get(PROTOCOL_KEY));
        String metaVersion = str(meta.get(McpHeaderGate.META_VERSION));
        target.setMcpProtocolVersion(header != null ? header : metaVersion);
        // Where the revision came from, so a request that named none is visible in the record.
        target.setMcpProtocolVersionSource((header != null ? McpProtocolRevisions.Source.HEADER
                : metaVersion != null ? McpProtocolRevisions.Source.META : McpProtocolRevisions.Source.NONE).label());
        if (meta.get("io.modelcontextprotocol/clientInfo") instanceof Map<?, ?> info) {
            target.setMcpClientName(str(info.get("name")));
            target.setMcpClientVersion(str(info.get("version")));
        }
        if (meta.get("io.modelcontextprotocol/clientCapabilities") instanceof Map<?, ?> capabilities) {
            target.setMcpClientCapabilities(capabilities.keySet().stream().map(String::valueOf).sorted().toList());
        }
        // The extensions granted on this request, for the connector to declare to the upstream.
        if (context.get(GRANTED_EXTENSIONS_KEY) instanceof Map<?, ?> granted) {
            @SuppressWarnings("unchecked")
            Map<String, Object> copy = new java.util.LinkedHashMap<>((Map<String, Object>) granted);
            target.setGrantedExtensions(copy);
        }
    }

    /**
     * {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel}, served on 2026-07-28 only, to a caller
     * granted the Tasks extension on this request.
     *
     * <p>The Tasks extension: a server "MUST return" {@code -32021} "for non-declaring clients issuing
     * {@code tasks/get}, {@code tasks/update}, and {@code tasks/cancel} requests", and {@code -32602} for an "Invalid or
     * nonexistent {@code taskId}". A caller that declared Tasks but was not granted it is told the methods are not
     * found: the gateway does not offer them to its workspace. The task id is the gateway's own handle; one that does
     * not open, belongs to another workspace or has expired is answered as a task that does not exist. Otherwise the
     * request goes through the governed chain to the server the handle names, with that server's own task id, and
     * {@code McpTaskFilter} checks that the caller created the task.</p>
     */
    private JSONRPCResponse taskMethod(JSONRPCRequest request, McpTransportContext context, String workspaceId,
                                       boolean stateless) {
        String method = request.method();
        String traceId = str(context.get(TRACE_KEY));
        if (!stateless) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32601, "Method not found: " + method
                    + ". MCP Tasks (" + com.dvarahq.mcp.core.tasks.McpTasks.EXTENSION_ID + ") are served on "
                    + McpStatelessCore.REVISION + " only."));
        }
        Map<?, ?> params = request.params() instanceof Map<?, ?> p ? p : Map.of();
        if (!declaresTasks(params)) {
            taskRefused(workspaceId, method, "not_declared", null, traceId);
            return JSONRPCResponse.error(request.id(), new JSONRPCError(
                    com.dvarahq.mcp.core.tasks.McpTasks.MISSING_CAPABILITY, "Missing required client capability",
                    com.dvarahq.mcp.core.tasks.McpTasks.REQUIRED_CAPABILITIES));
        }
        if (!(context.get(GRANTED_EXTENSIONS_KEY) instanceof Map<?, ?> granted)
                || !granted.containsKey(com.dvarahq.mcp.core.tasks.McpTasks.EXTENSION_ID)) {
            // McpExtensionGovernor has recorded why (MCP_EXTENSION_DENIED); this records the method refused.
            taskRefused(workspaceId, method, "not_granted", null, traceId);
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32601, "Method not found: " + method
                    + ". This gateway does not offer the Tasks extension ("
                    + com.dvarahq.mcp.core.tasks.McpTasks.EXTENSION_ID + ") to this workspace."));
        }
        if (!(params.get("taskId") instanceof String taskId) || taskId.isBlank()) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(
                    com.dvarahq.mcp.core.tasks.McpTasks.INVALID_PARAMS, method + " needs params.taskId."));
        }
        var opened = taskHandles.open(taskId, workspaceId);
        if (opened.problem() != null) {
            taskRefused(workspaceId, method, opened.problem().value(), null, traceId);
            return JSONRPCResponse.error(request.id(), new JSONRPCError(
                    com.dvarahq.mcp.core.tasks.McpTasks.INVALID_PARAMS,
                    opened.problem() == com.dvarahq.mcp.core.tasks.McpTaskHandles.Problem.EXPIRED
                            ? "Failed to retrieve task: Task has expired"
                            : "Failed to retrieve task: Task not found"));
        }
        var handle = opened.handle();
        String scoped = scoped(context);
        if (scoped != null && !scoped.equals(handle.serverId())) {
            // A server's own address reaches that server's tasks only; another's is a task it does not have.
            taskRefused(workspaceId, method, "other_server", null, traceId);
            return JSONRPCResponse.error(request.id(), new JSONRPCError(
                    com.dvarahq.mcp.core.tasks.McpTasks.INVALID_PARAMS, "Failed to retrieve task: Task not found"));
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("taskId", handle.upstreamTaskId());
        if (com.dvarahq.mcp.core.tasks.McpTasks.UPDATE.equals(method)) {
            body.put("inputResponses", params.get("inputResponses") instanceof Map<?, ?> r ? r : Map.of());
        }
        McpRequest governed = governed(context, workspaceId, handle.serverId(), method, body, request.params());
        governed.setTaskHandle(taskId);
        governed.setTaskOwner(handle.owner());
        governed.setTaskRef(handle.ref());
        // The tool that created the task and the approval it runs under, checked by McpTaskFilter.
        governed.setTaskToolName(handle.toolName());
        governed.setTaskApproval(handle.approval());
        // A task's input requests and the answers to them are governed as an MRTR round trip is.
        governed.setInputRequestsRelayable(!com.dvarahq.mcp.core.tasks.McpTasks.CANCEL.equals(method));
        McpResponse response = mcpGatewayService.execute(governed);
        if (refused(response)) {
            if (com.dvarahq.mcp.core.filter.McpTaskFilter.NOT_FOUND.equals(response.getErrorCode())
                    || com.dvarahq.mcp.core.filter.McpTaskFilter.TASK_CANCELLED.equals(response.getErrorCode())) {
                return JSONRPCResponse.error(request.id(), new JSONRPCError(
                        com.dvarahq.mcp.core.tasks.McpTasks.INVALID_PARAMS, response.getErrorMessage()));
            }
            return refusal(request.id(), response, governed.getTraceId());
        }
        return JSONRPCResponse.result(request.id(), response.getBody() != null ? response.getBody() : Map.of());
    }

    /**
     * One {@code tasks/get} for a {@code subscriptions/listen} stream, made as the stream's caller and with its
     * {@code _meta}, so the extension is negotiated, the task's owner checked and the call governed exactly as the
     * caller's own poll would be. The task as {@code tasks/get} gives it, or {@code null} when it was refused.
     */
    Map<String, Object> pollTaskForStream(McpTransportContext context, Object listenParams, String taskHandle) {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("taskId", taskHandle);
        if (listenParams instanceof Map<?, ?> p && p.get("_meta") != null) {
            params.put("_meta", p.get("_meta"));
        }
        JSONRPCResponse answer;
        try {
            answer = dispatch(context, new JSONRPCRequest(McpSchema.JSONRPC_VERSION,
                    com.dvarahq.mcp.core.tasks.McpTasks.GET, "dvara-task-poll", params));
        } catch (RuntimeException e) {
            // A governance refusal throws (a killed session, a loop); the stream stops watching the task.
            log.debug("A subscription's poll of an MCP task was refused: {}", e.toString());
            return null;
        }
        if (answer.error() != null || !(answer.result() instanceof Map<?, ?> result)
                || !(result.get("status") instanceof String)) {
            return null;
        }
        Map<String, Object> task = new java.util.LinkedHashMap<>();
        result.forEach((k, v) -> task.put(String.valueOf(k), v));
        return task;
    }

    /** Whether the request's {@code _meta} clientCapabilities declare the Tasks extension. */
    private static boolean declaresTasks(Map<?, ?> params) {
        return params.get("_meta") instanceof Map<?, ?> meta
                && extensionsIn(meta.get("io.modelcontextprotocol/clientCapabilities")) instanceof Map<?, ?> declared
                && declared.containsKey(com.dvarahq.mcp.core.tasks.McpTasks.EXTENSION_ID);
    }

    /** Records a task method refused before the governed chain ran. A failed write does not fail it. */
    private void taskRefused(String workspaceId, String method, String reason, String taskRef, String traceId) {
        log.info("MCP {} refused for workspace {}: {}", method, workspaceId, reason);
        if (auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("operation", method);
        payload.put("reason", reason);
        putIfPresent(payload, "task_ref", taskRef);
        putIfPresent(payload, "trace_id", traceId);
        try {
            auditWriter.write(new com.dvarahq.core.audit.AuditEvent(com.dvarahq.core.id.Ids.newId(),
                    java.time.Instant.now(), workspaceId, com.dvarahq.mcp.core.filter.McpTaskFilter.REFUSED_EVENT,
                    payload));
        } catch (RuntimeException e) {
            log.warn("Could not record {} for workspace {}: {}", com.dvarahq.mcp.core.filter.McpTaskFilter.REFUSED_EVENT,
                    workspaceId, e.toString());
        }
    }

    /** The list key of each list method's result. */
    private static String listKey(String method) {
        return switch (method) {
            case McpSchema.METHOD_RESOURCES_LIST -> "resources";
            case McpSchema.METHOD_RESOURCES_TEMPLATES_LIST -> "resourceTemplates";
            default -> "prompts";
        };
    }

    /**
     * {@code resources/list}, {@code resources/templates/list} and {@code prompts/list}: the lists of the
     * calling workspace's ACTIVE servers, each asked through the governed chain, as a tool call is. A server the
     * chain refuses, that does not offer the feature, or that fails, adds nothing; the others are still listed.
     * Each entry is named for its server, as a tool is: a prompt {@code serverId__name}, a resource
     * {@code dvara-mcp://serverId/<its uri>}. An entry whose description the injection guardrail flags is dropped,
     * as a tool's is. A virtual server lists none: it exposes allow-listed tools and nothing else.
     */
    private JSONRPCResponse listAcrossServers(JSONRPCRequest request, McpTransportContext context, String workspaceId,
                                              String virtualName) {
        String method = request.method();
        if (!readPermitted(context, method)) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32001,
                    "This API key's scopes do not cover " + method + ". It needs mcp:read."));
        }
        Collected collected = collect(context, workspaceId, virtualName, method, request.params(), cacheHints(context));
        return JSONRPCResponse.result(request.id(), Map.of(listKey(method), collected.entries()));
    }

    /**
     * What one list method gathered from the caller's servers: the entries, how many servers answered it, and whether
     * a server failed this time (so the list may be missing what it would have added).
     */
    private record Collected(List<Map<String, Object>> entries, int answered, boolean incomplete) {
    }

    /**
     * The list a list method gives the caller: each ACTIVE server of the workspace asked through the governed
     * chain, entries poison-scanned and named for their server. Shared by the list methods and by a
     * {@code subscriptions/listen} stream, so a stream compares exactly the list the caller would get.
     */
    @SuppressWarnings("unchecked")
    private Collected collect(McpTransportContext context, String workspaceId, String virtualName, String method,
                              Object params, McpCachePolicy.Upstream cacheHints) {
        String key = listKey(method);
        String scoped = scoped(context);   // a server's own address lists that server, under its own names
        List<Map<String, Object>> entries = new ArrayList<>();
        int answered = 0;
        boolean incomplete = false;
        if (workspaceId != null && (virtualName == null || virtualName.isBlank())) {
            for (McpServer server : mcpServerRepository.findByWorkspaceId(workspaceId)) {
                if (!VirtualMcpResolver.isActive(server)
                        || (scoped != null && !scoped.equals(server.getServerId()))) {
                    continue;
                }
                String serverId = server.getServerId();
                McpResponse response = mcpGatewayService.execute(
                        governed(context, workspaceId, serverId, method, Map.of(), params));
                if (refused(response) || response.getBody() == null
                        || !(response.getBody().get(key) instanceof List<?> listed)) {
                    log.debug("{}: server '{}' adds nothing (status {}, code {})", method, serverId,
                            response.getHttpStatus(), response.getErrorCode());
                    // A server that does not offer the feature never will, so the list is whole without it.
                    // One that failed or was refused this time may add to it next time.
                    if (cacheHints != null && !com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector
                            .CAPABILITY_NOT_OFFERED.equals(response.getErrorCode())) {
                        cacheHints.failed(serverId);
                    }
                    // A refusal is the caller's answer and stays one; a failure (or a rate limit) may not.
                    int status = response.getHttpStatus();
                    incomplete |= status >= 500 || status == 429 || status <= 0;
                    continue;
                }
                answered++;
                if (cacheHints != null) {
                    cacheHints.answered(serverId, response.getUpstreamTtlMs(), response.getUpstreamCacheScope());
                }
                for (Object item : listed) {
                    if (!(item instanceof Map<?, ?> m)) {
                        continue;
                    }
                    Map<String, Object> entry = new java.util.LinkedHashMap<>((Map<String, Object>) m);
                    if (entry.get("description") instanceof String d
                            && guardrailDetector.scan(d, workspaceId).hasDetections()) {
                        log.warn("Poisoning: dropping {} entry '{}' from server '{}' (workspace {}): description "
                                + "flagged by the injection guardrail", method, entry.get("name"), serverId, workspaceId);
                        continue;
                    }
                    if (scoped != null ? !named(method, entry) : !namespace(method, serverId, entry)) {
                        continue;
                    }
                    entries.add(entry);
                }
            }
        }
        return new Collected(entries, answered, incomplete);
    }

    /**
     * What a {@code subscriptions/listen} stream compares over time: {@code content} is the caller's answer,
     * or {@code null} when it could not be read whole this time (never taken for a change); {@code offered} says the
     * caller's servers serve it at all.
     */
    public record StreamView(Object content, boolean offered) {
        static final StreamView NONE = new StreamView(null, false);
    }

    /**
     * The list {@code prompts/list} or {@code resources/list} would give the caller of this context, read as the
     * caller would read it (the same servers, the same governed chain, the same scan). {@code offered} is false when
     * none of its servers answered the list, or a virtual server is chosen (it exposes tools only).
     */
    StreamView listForStream(McpTransportContext context, Object listenParams, String method) {
        if (!readPermitted(context, method)) {
            return StreamView.NONE;
        }
        Collected collected = collect(context, str(context.get(WORKSPACE_KEY)), str(context.get(VIRTUAL_KEY)), method,
                listenParams, null);
        return new StreamView(collected.incomplete() ? null : collected.entries(), collected.answered() > 0);
    }

    /**
     * The contents {@code resources/read} would give the caller of this context for a URI in the gateway's form,
     * read through the governed chain. Not offered when the URI names no server of the caller's workspace, the chain
     * refuses the read, the server asks for input first, or a virtual server is chosen.
     */
    @SuppressWarnings("unchecked")
    StreamView readForStream(McpTransportContext context, Object listenParams, String gatewayUri) {
        String workspaceId = str(context.get(WORKSPACE_KEY));
        String virtualName = str(context.get(VIRTUAL_KEY));
        String scoped = scoped(context);   // the server's own URI, on its own address
        NamespacedResourceUri target = gatewayUri == null ? null : scoped != null
                ? new NamespacedResourceUri(scoped, gatewayUri) : NamespacedResourceUri.parse(gatewayUri);
        if (target == null || workspaceId == null || (virtualName != null && !virtualName.isBlank())
                || !readPermitted(context, McpSchema.METHOD_RESOURCES_READ)) {
            return StreamView.NONE;
        }
        Map<String, Object> readBody = new java.util.LinkedHashMap<>();
        readBody.put("uri", target.uri());
        McpResponse response = mcpGatewayService.execute(governed(context, workspaceId, target.serverId(),
                McpSchema.METHOD_RESOURCES_READ, readBody, listenParams));
        if (refused(response) || response.getBody() == null
                || "input_required".equals(response.getBody().get("resultType"))
                || !(response.getBody().get("contents") instanceof List<?> listed)) {
            // Not read this time: a stream neither acknowledges it nor takes it for a change.
            return StreamView.NONE;
        }
        List<Object> contents = new ArrayList<>();
        for (Object item : listed) {
            if (item instanceof Map<?, ?> m) {
                Map<String, Object> content = new java.util.LinkedHashMap<>((Map<String, Object>) m);
                if (scoped == null) {
                    rewrite(content, "uri", target.serverId());
                }
                contents.add(content);
            }
        }
        return new StreamView(contents, true);
    }

    /** Where this request records what its upstream servers said about caching, or {@code null}. */
    private static McpCachePolicy.Upstream cacheHints(McpTransportContext context) {
        return context.get(McpCachePolicy.CONTEXT_KEY) instanceof McpCachePolicy.Upstream u ? u : null;
    }

    /** Whether a listed entry has the name or address it is listed under, on a server's own address. */
    private static boolean named(String method, Map<String, Object> entry) {
        String field = switch (method) {
            case McpSchema.METHOD_RESOURCES_LIST -> "uri";
            case McpSchema.METHOD_RESOURCES_TEMPLATES_LIST -> "uriTemplate";
            default -> "name";
        };
        return entry.get(field) instanceof String value && !value.isBlank();
    }

    /** Names a listed entry for its server; false when it has no name or address to carry. */
    private static boolean namespace(String method, String serverId, Map<String, Object> entry) {
        return switch (method) {
            case McpSchema.METHOD_RESOURCES_LIST -> rewrite(entry, "uri", serverId);
            case McpSchema.METHOD_RESOURCES_TEMPLATES_LIST -> rewrite(entry, "uriTemplate", serverId);
            default -> {
                if (!(entry.get("name") instanceof String name) || name.isBlank()) {
                    yield false;
                }
                entry.put("name", serverId + NAMESPACE_SEP + name);
                yield true;
            }
        };
    }

    private static boolean rewrite(Map<String, Object> entry, String field, String serverId) {
        if (!(entry.get(field) instanceof String uri) || uri.isBlank()) {
            return false;
        }
        entry.put(field, NamespacedResourceUri.wrap(serverId, uri));
        return true;
    }

    /**
     * {@code resources/read}: the URI names the server, as {@code resources/list} gave it. The server's own
     * URI is read through the governed chain, whose injection filter scans the contents as it scans a tool result, and
     * each content's URI is given back in the gateway's form.
     */
    @SuppressWarnings("unchecked")
    private JSONRPCResponse resourcesRead(JSONRPCRequest request, McpTransportContext context, String workspaceId,
                                          String virtualName) {
        Object uri = request.params() instanceof Map<?, ?> p ? p.get("uri") : null;
        NamespacedResourceUri target = uri instanceof String u ? readTarget(u) : null;
        // A template URI from a tool's _meta.ui keeps the ui:// scheme, and the contents keep that form.
        boolean appForm = uri instanceof String u && com.dvarahq.mcp.core.apps.McpApps.unwrap(u) != null;
        if (target == null) {
            // 2026-07-28 says Invalid params for a resource that does not exist; earlier revisions -32002.
            return JSONRPCResponse.error(request.id(), new JSONRPCError(
                    isStateless(context) ? McpStatelessCore.INVALID_PARAMS : RESOURCE_NOT_FOUND,
                    "Resource not found: the URI must be one resources/list gave, "
                            + NamespacedResourceUri.SCHEME + "://serverId/<the server's URI>.",
                    Map.of("uri", String.valueOf(uri))));
        }
        if (virtualName != null && !virtualName.isBlank()) {
            return notOnVirtualServer(request.id(), "Resource '" + uri + "'", virtualName);
        }
        Map<String, Object> readBody = new java.util.LinkedHashMap<>();
        readBody.put("uri", target.uri());
        carryRoundTrip(readBody, request.params(), isStateless(context));
        McpRequest governed = governed(context, workspaceId, target.serverId(), McpSchema.METHOD_RESOURCES_READ,
                readBody, request.params());
        // On 2026-07-28 a server may answer a read with input requests (MRTR), and the caller can answer them.
        governed.setInputRequestsRelayable(isStateless(context));
        McpResponse response = mcpGatewayService.execute(governed);
        if (refused(response)) {
            // The URI as the caller wrote it: its own on a server's address, the gateway's form on /mcp.
            String requested = scoped(context) != null ? target.uri() : String.valueOf(uri);
            return refusal(request.id(), response, governed.getTraceId(), requested);
        }
        if (inputRequired(context, response)) {
            // Whole: it has no contents to rewrite, and its inputRequests and requestState must reach the caller.
            return JSONRPCResponse.result(request.id(), response.getBody());
        }
        McpCachePolicy.Upstream cacheHints = cacheHints(context);
        if (cacheHints != null) {
            cacheHints.answered(target.serverId(), response.getUpstreamTtlMs(), response.getUpstreamCacheScope());
        }
        Map<String, Object> body = response.getBody() != null
                ? new java.util.LinkedHashMap<>(response.getBody()) : new java.util.LinkedHashMap<>();
        List<Object> contents = new ArrayList<>();
        boolean ownNames = scoped(context) != null;   // the server's own address gives its own URIs back
        if (body.get("contents") instanceof List<?> listed) {
            for (Object item : listed) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> content = new java.util.LinkedHashMap<>((Map<String, Object>) m);
                    if (ownNames) {
                        contents.add(content);
                        continue;
                    }
                    if (appForm && com.dvarahq.mcp.core.apps.McpApps.isTemplate(content.get("uri"))) {
                        content.put("uri", com.dvarahq.mcp.core.apps.McpApps.wrap(target.serverId(),
                                (String) content.get("uri")));
                    } else {
                        rewrite(content, "uri", target.serverId());
                    }
                    contents.add(content);
                }
            }
        }
        body.put("contents", contents);
        return JSONRPCResponse.result(request.id(), body);
    }

    /**
     * The server and its own URI for a URI {@code resources/read} accepts: the form {@code resources/list} gives
     * ({@code dvara-mcp://serverId/…}), or the form for an MCP App template ({@code ui://dvara-mcp/serverId/…}).
     */
    private static NamespacedResourceUri readTarget(String given) {
        String[] app = com.dvarahq.mcp.core.apps.McpApps.unwrap(given);
        return app != null ? new NamespacedResourceUri(app[0], app[1]) : NamespacedResourceUri.parse(given);
    }

    /** {@code prompts/get}: the prompt named {@code serverId__name}, through the governed chain. */
    private JSONRPCResponse promptsGet(JSONRPCRequest request, McpTransportContext context, String workspaceId,
                                       String virtualName) {
        Map<?, ?> params = request.params() instanceof Map<?, ?> p ? p : Map.of();
        String namespaced = params.get("name") instanceof String n ? n : null;
        int sep = namespaced != null ? namespaced.indexOf(NAMESPACE_SEP) : -1;
        if (sep <= 0 || sep + NAMESPACE_SEP.length() >= namespaced.length()) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32602,
                    "Prompt name must be namespaced as serverId" + NAMESPACE_SEP + "promptName: " + namespaced));
        }
        if (virtualName != null && !virtualName.isBlank()) {
            return notOnVirtualServer(request.id(), "Prompt '" + namespaced + "'", virtualName);
        }
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", namespaced.substring(sep + NAMESPACE_SEP.length()));
        if (params.get("arguments") instanceof Map<?, ?> args) {
            body.put("arguments", args);
        }
        carryRoundTrip(body, params, isStateless(context));
        McpRequest governed = governed(context, workspaceId, namespaced.substring(0, sep),
                McpSchema.METHOD_PROMPT_GET, body, request.params());
        // As for a read, a prompt's input requests can be relayed and answered on 2026-07-28.
        governed.setInputRequestsRelayable(isStateless(context));
        McpResponse response = mcpGatewayService.execute(governed);
        return refused(response) ? refusal(request.id(), response, governed.getTraceId())
                : JSONRPCResponse.result(request.id(), response.getBody() != null ? response.getBody() : Map.of());
    }

    /**
     * {@code completion/complete}: the reference names the server, as a listed prompt or resource template
     * does. The server's own name or URI goes to it, through the governed chain.
     */
    @SuppressWarnings("unchecked")
    private JSONRPCResponse complete(JSONRPCRequest request, McpTransportContext context, String workspaceId,
                                     String virtualName) {
        Map<String, Object> params = request.params() instanceof Map<?, ?> p
                ? new java.util.LinkedHashMap<>((Map<String, Object>) p) : new java.util.LinkedHashMap<>();
        Map<String, Object> ref = params.get("ref") instanceof Map<?, ?> r
                ? new java.util.LinkedHashMap<>((Map<String, Object>) r) : null;
        String serverId = null;
        if (ref != null && McpSchema.PromptReference.TYPE.equals(ref.get("type"))
                && ref.get("name") instanceof String name) {
            int sep = name.indexOf(NAMESPACE_SEP);
            if (sep > 0 && sep + NAMESPACE_SEP.length() < name.length()) {
                serverId = name.substring(0, sep);
                ref.put("name", name.substring(sep + NAMESPACE_SEP.length()));
            }
        } else if (ref != null && McpSchema.ResourceReference.TYPE.equals(ref.get("type"))
                && ref.get("uri") instanceof String uri) {
            NamespacedResourceUri target = NamespacedResourceUri.parse(uri);
            if (target != null) {
                serverId = target.serverId();
                ref.put("uri", target.uri());
            }
        }
        if (serverId == null) {
            return JSONRPCResponse.error(request.id(), new JSONRPCError(-32602,
                    "completion/complete needs a ref/prompt named serverId" + NAMESPACE_SEP + "promptName, or a "
                            + "ref/resource whose URI resources/templates/list gave."));
        }
        if (virtualName != null && !virtualName.isBlank()) {
            return notOnVirtualServer(request.id(), "Completion", virtualName);
        }
        Object original = request.params();
        params.put("ref", ref);
        params.remove("_meta");
        McpRequest governed = governed(context, workspaceId, serverId, McpSchema.METHOD_COMPLETION_COMPLETE, params,
                original);
        McpResponse response = mcpGatewayService.execute(governed);
        return refused(response) ? refusal(request.id(), response, governed.getTraceId())
                : JSONRPCResponse.result(request.id(), response.getBody() != null ? response.getBody() : Map.of());
    }

    /** MCP's code for a resource that does not exist. */
    static final int RESOURCE_NOT_FOUND = -32002;

    private static JSONRPCResponse notOnVirtualServer(Object id, String what, String virtualName) {
        return JSONRPCResponse.error(id, new JSONRPCError(-32601,
                what + " is not available on virtual server '" + virtualName + "': it exposes tools only."));
    }

    /** The upstream's own JSON-RPC error inside a refusal body, or {@code null}. */
    private static Map<?, ?> upstreamError(Map<String, Object> body) {
        if (body != null && body.get("error") instanceof Map<?, ?> error
                && error.get(com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector.UPSTREAM_ERROR)
                instanceof Map<?, ?> upstream) {
            return upstream;
        }
        return null;
    }

    private CallToolResult toCallToolResult(Map<String, Object> body) {
        // Native upstreams already return a serialized CallToolResult; reconstruct it.
        if (body != null && body.containsKey("content")) {
            try {
                return json.convertValue(body, CallToolResult.class);
            } catch (Exception ignore) {
                // fall through to text wrap
            }
        }
        // REST upstreams (or odd shapes) → wrap the body as a single text content block.
        String text = body != null ? body.toString() : "";
        return CallToolResult.builder().addTextContent(text).build();
    }

    /** Map DVARA's HTTP-ish status to a JSON-RPC error code (stable, app-specific space). */
    private static int jsonRpcCode(int httpStatus) {
        return switch (httpStatus) {
            case 401, 403 -> -32001;   // auth / policy denied
            case 408, 409 -> -32002;   // approval timeout, or parked for a later decision
            case 429 -> -32003;        // loop / budget / rate
            case 402 -> -32004;        // budget cap
            default -> -32000;         // generic upstream/server error
        };
    }

    /** The governed methods other than tools/call that carry the caller's end user and tags. */
    private static final java.util.Set<String> GOVERNED_ATTRIBUTED = java.util.Set.of(
            McpSchema.METHOD_RESOURCES_READ, McpSchema.METHOD_PROMPT_GET,
            com.dvarahq.mcp.core.tasks.McpTasks.GET, com.dvarahq.mcp.core.tasks.McpTasks.UPDATE,
            com.dvarahq.mcp.core.tasks.McpTasks.CANCEL);

    /** The code a malformed end user or tag is refused with, on both MCP surfaces. */
    public static final String ATTRIBUTION_INVALID = "MCP_ATTRIBUTION_INVALID";

    /** The caller's end user and tags, from the headers held on the context and the request's {@code _meta}. */
    static com.dvarahq.gateway.core.attribution.CallerAttribution attribution(McpTransportContext context,
                                                                                Object params) {
        Map<?, ?> meta = params instanceof Map<?, ?> p && p.get("_meta") instanceof Map<?, ?> m ? m : null;
        return com.dvarahq.gateway.core.attribution.CallerAttribution.parse(
                str(context.get(END_USER_KEY)), str(context.get(TAGS_KEY)), meta);
    }

    /** As {@link #attribution}, for a request dispatch has already checked; none if it somehow fails. */
    private static com.dvarahq.gateway.core.attribution.CallerAttribution attributionOrNone(
            McpTransportContext context, Object params) {
        try {
            return attribution(context, params);
        } catch (com.dvarahq.gateway.core.attribution.CallerAttribution.InvalidAttributionException e) {
            return com.dvarahq.gateway.core.attribution.CallerAttribution.NONE;
        }
    }

    private static String str(Object o) {
        return o != null ? o.toString() : null;
    }
}
