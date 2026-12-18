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
package com.dvarahq.mcp.core.sync;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.mcp.core.upstream.McpUpstreamAuthHeaders;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpToolSyncService;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.mcp.core.upstream.EffectiveMcpTransport;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer;
import com.dvarahq.mcp.core.upstream.UpstreamFailureReason;
import com.fasterxml.jackson.core.type.TypeReference;
import com.dvarahq.core.util.JsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fetches a server's tool catalog and turns it into {@link McpToolDefinition}s.
 *
 * <p>The catalog is a <strong>security artifact</strong>, not a convenience: it is the text a model
 * reads on every tool-selection decision, and it is the thing the gateway pins, scans, reads
 * annotations from and bounds the lifetime of. All four of those need it to be populated
 * first, which is why this class matters more than "the control plane shows a tool list".</p>
 *
 * <p><b>Transport handling.</b> Three paths, because the three transports answer
 * {@code tools/list} in genuinely different ways:</p>
 * <ul>
 *   <li><b>REST_BRIDGE</b> — no upstream call at all; tools are synthesized from the stored
 *       OpenAPI spec.</li>
 *   <li><b>STREAMABLE_HTTP / SSE / STDIO</b> — a real MCP session, delegated to
 *       {@link NativeMcpUpstreamConnector#listTools}, which owns the handshake and the client
 *       pool. This used to fall through to the plain POST below, which cannot work: a native
 *       server requires {@code initialize} before it will answer anything, so every native sync
 *       failed. It failed <em>quietly</em> — the POST returned something without a {@code tools}
 *       array and this class logged a warning and returned an empty list, which the caller stored
 *       as an empty catalog. A STDIO sync is refused on the control plane, which starts no STDIO server
 *       ({@link com.dvarahq.mcp.core.upstream.StdioHost}); a gateway reads its tools instead,
 *       as job {@code MCP_STDIO_TOOL_SYNC} ({@link #read}), and the control plane checks what it read.</li>
 *   <li><b>REST</b> — a plain {@code POST {url}/tools/list}. A null transport and the deprecated
 *       {@code HTTP_SSE} alias sync this way too, because {@link EffectiveMcpTransport} routes their tool
 *       calls to REST.</li>
 * </ul>
 *
 * <p><b>Response shape.</b> Both the bare {@code {"tools":[…]}} and the JSON-RPC
 * {@code {"result":{"tools":[…]}}} envelope are accepted. Only the bare form was, and a
 * spec-conformant server answers with the envelope — so the common case produced "no 'tools' array
 * in response" and an empty catalog. An empty catalog is indistinguishable from a server that
 * genuinely offers no tools, which is why this went unnoticed.</p>
 */
public class DefaultMcpToolSyncService implements McpToolSyncService {

    private static final Logger log = LoggerFactory.getLogger(DefaultMcpToolSyncService.class);

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final RestClient restClient;
    private final OpenApiToolSynthesizer synthesizer;
    private final NativeMcpUpstreamConnector nativeConnector;
    private final SecretProvider secretProvider;
    private final ToolPoisoningScanner poisoningScanner;

    public DefaultMcpToolSyncService(RestClient restClient,
                                        OpenApiToolSynthesizer synthesizer,
                                        NativeMcpUpstreamConnector nativeConnector,
                                        SecretProvider secretProvider) {
        this(restClient, synthesizer, nativeConnector, secretProvider, null);
    }

    public DefaultMcpToolSyncService(RestClient restClient,
                                        OpenApiToolSynthesizer synthesizer,
                                        NativeMcpUpstreamConnector nativeConnector,
                                        SecretProvider secretProvider,
                                        ToolPoisoningScanner poisoningScanner) {
        this.restClient = restClient;
        this.synthesizer = synthesizer;
        this.nativeConnector = nativeConnector;
        this.secretProvider = secretProvider;
        this.poisoningScanner = poisoningScanner;
    }

    /** Holds a changed tool risk hint for approval; absent, a change takes effect at once. */
    private ToolAnnotationChangeGuard annotationGuard;

    public void setAnnotationGuard(ToolAnnotationChangeGuard annotationGuard) {
        this.annotationGuard = annotationGuard;
    }

    /** Flags a risk hint that contradicts what the tool does; absent, nothing is flagged at sync. */
    private ToolAnnotationContradictionCheck contradictionCheck;

    public void setContradictionCheck(ToolAnnotationContradictionCheck contradictionCheck) {
        this.contradictionCheck = contradictionCheck;
    }

    /** Pins each tool's definition and holds a change for approval; absent, a change takes effect at once. */
    private ToolDefinitionChangeGuard definitionGuard;

    /** Keeps a tool's MCP Apps metadata and pins its template; absent, no tool keeps any {@code _meta}. */
    private com.dvarahq.mcp.core.apps.McpAppCatalog appCatalog;

    public void setAppCatalog(com.dvarahq.mcp.core.apps.McpAppCatalog appCatalog) {
        this.appCatalog = appCatalog;
    }

    public void setDefinitionGuard(ToolDefinitionChangeGuard definitionGuard) {
        this.definitionGuard = definitionGuard;
    }

    /**
     * Holds a tool new to the catalog for approval when the workspace asks; absent, none is held. An
     * add-on may supply the hold; without it the wiring sets {@link McpNewToolHoldNotInstalled}.
     */
    private com.dvarahq.gateway.core.mcp.McpNewToolHold newToolGuard;

    public void setNewToolGuard(com.dvarahq.gateway.core.mcp.McpNewToolHold newToolGuard) {
        this.newToolGuard = newToolGuard;
    }

    /** Pins the server's reported identity and holds a change for approval; absent, nothing is pinned. */
    private ServerIdentityChangeGuard identityGuard;

    public void setIdentityGuard(ServerIdentityChangeGuard identityGuard) {
        this.identityGuard = identityGuard;
    }

    /** Holds a server that is not what it is pinned to; absent, a mismatch only fails the sync. */
    private ServerPinMismatchGuard pinGuard;

    /** Where a quarantine for a pin mismatch is stored, since a failed sync is not stored by its caller. */
    private com.dvarahq.gateway.core.mcp.McpServerRepository serverRepository;

    public void setPinGuard(ServerPinMismatchGuard pinGuard,
                            com.dvarahq.gateway.core.mcp.McpServerRepository serverRepository) {
        this.pinGuard = pinGuard;
        this.serverRepository = serverRepository;
    }

    /** The legacy HTTP+SSE sunset; absent, a sync over SSE is neither recorded nor refused. */
    private com.dvarahq.mcp.core.upstream.LegacyTransportSunset legacyTransportSunset;

    public void setLegacyTransportSunset(com.dvarahq.mcp.core.upstream.LegacyTransportSunset sunset) {
        this.legacyTransportSunset = sunset;
    }

    @Override
    public List<McpToolDefinition> syncTools(McpServer server) {
        if (legacyTransportSunset != null) {
            legacyTransportSunset.checkSync(server);   // recorded before the sunset, refused from it
        }
        McpTransport transport = EffectiveMcpTransport.of(server.getTransport());
        try {
            Fetched fetched = fetch(server, null);
            log.info("MCP tool sync: server={} transport={} tools={}",
                    server.getServerId(), transport, fetched.tools().size());
            return guard(server, fetched.tools(), fetched.hints());
        } catch (com.dvarahq.core.exception.GatewayException e) {
            throw e;
        } catch (Exception e) {
            com.dvarahq.mcp.core.upstream.McpServerPinMismatch mismatch =
                    nativeConnector.pinMismatch(server, e);
            if (mismatch != null && pinGuard != null) {
                // Nothing ran and nothing was sent. The server is quarantined here and stored here, because
                // the caller stores a sync only when it succeeds.
                pinGuard.hold(server, mismatch);
                if (serverRepository != null) {
                    server.setUpdatedAt(java.time.Instant.now());
                    serverRepository.save(server);
                }
                throw new com.dvarahq.core.exception.GatewayException("MCP_SERVER_PIN_MISMATCH",
                        ("tls_key".equals(mismatch.pin()) ? "The server's TLS key is not the pinned one"
                                : "The server's command no longer runs what it is pinned to")
                                + "; the server is quarantined until the change is approved (MCP server '"
                                + server.getServerId() + "')", e);
            }
            throw notPinnedOrFailed(server, transport, e);
        }
    }

    /**
     * On a gateway: reads a server's tools from this process's network with its credentials, as
     * {@link #syncTools} does, for every transport, and runs no guard: the control plane runs them all on the stored row,
     * as it does for a STDIO report.
     *
     * <p>The server is copied first, so a pin taken here changes no shared copy. A pin mismatch is not held here: it is
     * returned, and the control plane quarantines and stores the server, as {@link #syncTools} does in one process.
     *
     * @param catalogPullToken the token a hosted catalogue accepts, minted by the control plane when this job was claimed;
     *                         null for every other server
     * @throws com.dvarahq.core.exception.GatewayException when the read fails, with a message written for a person
     */
    public McpToolRead read(McpServer bundled, String catalogPullToken) {
        McpServer server = bundled.toBuilder().pins(copyOf(bundled.getPins())).build();
        if (legacyTransportSunset != null) {
            legacyTransportSunset.checkSync(server);
        }
        McpTransport transport = EffectiveMcpTransport.of(server.getTransport());
        try {
            Fetched fetched = fetch(server, catalogPullToken);
            log.info("MCP tool sync read for a gateway job: server={} transport={} tools={}",
                    server.getServerId(), transport, fetched.tools().size());
            return McpToolRead.read(fetched.tools(), fetched.hints() != null ? fetched.hints().identity() : null,
                    fetched.hints() != null ? fetched.hints().extensions() : null,
                    fetched.hints() != null ? fetched.hints().ttlMs() : null,
                    fetched.hints() != null ? fetched.hints().cacheScope() : null, server.getPins());
        } catch (com.dvarahq.core.exception.GatewayException e) {
            throw e;
        } catch (Exception e) {
            com.dvarahq.mcp.core.upstream.McpServerPinMismatch mismatch = nativeConnector.pinMismatch(server, e);
            if (mismatch != null) {
                return McpToolRead.mismatch(mismatch, server.getPins());
            }
            throw notPinnedOrFailed(server, transport, e);
        }
    }

    /**
     * Refuses the sync before anything is read, started or connected to, when the server's workspace refuses servers
     * that are not pinned and this one is not.
     */
    private void refuseIfUnpinned(McpServer server) {
        String unpinned = nativeConnector.refusesUnpinned(server);
        if (unpinned != null) {
            log.warn("MCP tool sync refused: server={} is not pinned ({}), and its workspace refuses unpinned servers",
                    server.getServerId(), unpinned);
            throw new com.dvarahq.core.exception.GatewayException(
                    com.dvarahq.mcp.core.upstream.UnpinnedServerRefusal.SYNC_CODE,
                    com.dvarahq.mcp.core.upstream.UnpinnedServerRefusal.message(server.getServerId(), unpinned));
        }
    }

    /** What a fetch read, before any guard. */
    private record Fetched(List<McpToolDefinition> tools, NativeMcpUpstreamConnector.ToolList hints) {
    }

    /** Reads the server's tools by its transport. The server's pins may change (a STDIO command pinned, templates). */
    private Fetched fetch(McpServer server, String suppliedPullToken) throws Exception {
        // The same resolution tool calls use. A null transport defaulted to STREAMABLE_HTTP here, and
        // HTTP_SSE opened a native session, while both are called over REST.
        McpTransport transport = EffectiveMcpTransport.of(server.getTransport());
        NativeMcpUpstreamConnector.ToolList hints = null;
        List<McpToolDefinition> tools;
        switch (transport) {
            case REST_BRIDGE -> {
                refuseIfUnpinned(server);
                tools = fromOpenApiSpec(server);
            }
            case STREAMABLE_HTTP, SSE, STDIO -> {
                if (transport == McpTransport.STDIO) {
                    // A STDIO server runs only on a gateway. On the control plane the sync is refused here, before
                    // anything is read or started; the owner supplies the tool list in the GitOps import.
                    if (!com.dvarahq.mcp.core.upstream.StdioHost.startsStdio()) {
                        log.warn("MCP tool sync refused: server={} is STDIO, which the control plane does not start",
                                server.getServerId());
                        throw new com.dvarahq.core.exception.GatewayException("MCP_TOOL_SYNC_FAILED",
                                com.dvarahq.mcp.core.upstream.StdioHost.REFUSAL + " (MCP server '"
                                        + server.getServerId() + "')");
                    }
                    // STDIO is turned off on this gateway; nothing is read or started.
                    if (nativeConnector.stdioDisabled()) {
                        log.warn("MCP tool sync refused: server={} is STDIO, and STDIO MCP servers are off",
                                server.getServerId());
                        throw new com.dvarahq.core.exception.GatewayException(
                                com.dvarahq.mcp.core.upstream.StdioSwitch.SYNC_CODE,
                                com.dvarahq.mcp.core.upstream.StdioSwitch.message(server.getServerId()));
                    }
                    // The first start pins what the command runs; a pin taken for another command is
                    // taken again. The connector checks the pin before it starts the process.
                    server.setPins(com.dvarahq.mcp.core.upstream.StdioFingerprints.refresh(server));
                }
                // Read after a STDIO command is pinned here, so a pin this sync takes counts.
                refuseIfUnpinned(server);
                String credential = resolveCredential(server, suppliedPullToken);
                // The sync authenticates as a call does, with the server's static headers.
                McpServer connectTo = withSyncHeaders(server, credential);
                // MCP Apps is declared to the server when its workspace allows it, so the server describes
                // its tools for it; a tool keeps its _meta.ui only when the extension was in use on the list.
                Map<String, Object> offer = appCatalog != null ? appCatalog.offer(server) : Map.of();
                hints = offer.isEmpty() ? nativeConnector.listToolsWithCacheHints(connectTo, credential)
                        : nativeConnector.listToolsWithCacheHints(connectTo, credential, offer);
                boolean apps = hints != null
                        && hints.negotiated().contains(com.dvarahq.mcp.core.apps.McpApps.EXTENSION_ID);
                tools = fromNativeSession(hints != null ? hints.result() : null, apps);
                if (apps) {
                    appCatalog.pinTemplates(server, tools,
                            uri -> nativeConnector.readResourceForSync(connectTo, credential, uri, offer));
                }
            }
            case REST -> {
                refuseIfUnpinned(server);
                Map<String, Object> parsed = fetchRest(server, suppliedPullToken);
                tools = fromRestResponse(server, parsed);
                hints = restHints(parsed);
            }
            // EffectiveMcpTransport resolves HTTP_SSE to REST before this switch.
            case HTTP_SSE -> throw new IllegalStateException("HTTP_SSE resolves to REST");
            default -> throw new IllegalStateException("Unknown transport " + transport);
        }
        return new Fetched(tools, hints);
    }

    /**
     * The message is shown in the control plane, to a workspace user in the workspace pages, so it is ours and names no address or
     * library detail. The exception goes to the log.
     */
    /**
     * A script or an executable this gateway could not pin is not started, and the sync says why in full: the
     * reason the read gave (the file is not on this host, or cannot be read) is the operator's to fix. Any other
     * failure is {@link #syncFailed}.
     */
    private com.dvarahq.core.exception.GatewayException notPinnedOrFailed(McpServer server, McpTransport transport,
                                                                        Exception e) {
        com.dvarahq.mcp.core.upstream.McpServerNotPinned notPinned =
                com.dvarahq.mcp.core.upstream.McpServerNotPinned.find(e);
        if (notPinned == null) {
            return syncFailed(server, transport, e);
        }
        log.warn("MCP tool sync: server={} was not started, its command could not be pinned on this gateway: {}",
                server.getServerId(), notPinned.reason());
        return new com.dvarahq.core.exception.GatewayException("MCP_TOOL_SYNC_FAILED",
                "The gateway could not pin the command of MCP server '" + server.getServerId() + "', so it did not "
                        + "start it: " + (notPinned.reason() != null ? notPinned.reason()
                        : "the script or executable could not be read") + ".", e);
    }

    private com.dvarahq.core.exception.GatewayException syncFailed(McpServer server, McpTransport transport,
                                                                 Exception e) {
        log.error("MCP tool sync failed: server={} transport={}", server.getServerId(), transport, e);
        return new com.dvarahq.core.exception.GatewayException("MCP_TOOL_SYNC_FAILED",
                UpstreamFailureReason.describe(e) + " (MCP server '" + server.getServerId()
                        + "'; the server log has the details)", e);
    }

    /**
     * Every guard a sync runs on the tools it read, in order, and the catalog to store (one method, so a list a
     * gateway reports passes exactly the guards a sync the control plane made itself passes). The server is changed in place.
     */
    private List<McpToolDefinition> guard(McpServer server, List<McpToolDefinition> tools,
                                          NativeMcpUpstreamConnector.ToolList hints) {
        recordCacheDecision(server, hints);
        // The extensions the server declares ride the same write as its catalog. Unknown (a REST server,
        // or an answer that did not say) is recorded as unknown, never as "none".
        server.setDeclaredExtensions(hints != null ? hints.extensions() : null);
        if (hints != null && hints.extensions() != null && !hints.extensions().isEmpty()) {
            log.info("MCP tool sync: server={} declares extensions {}", server.getServerId(),
                    hints.extensions().keySet());
        }
        // The name and version the server reports are pinned, and a change is held like a tool change.
        if (identityGuard != null) {
            identityGuard.holdChange(server, hints != null ? hints.identity() : null);
        }
        // A changed description or schema is held the same way, and every tool's definition is pinned.
        if (definitionGuard != null) {
            definitionGuard.holdChanges(server, tools);
        }
        // With the workspace's hold on, a tool the stored catalog does not list leaves the returned
        // catalog and waits on the server for approval. After the definition guard, so it is held pinned.
        if (newToolGuard != null) {
            newToolGuard.holdNewTools(server, tools);
        }
        // A changed risk hint is held for approval before the poisoning scan runs, so the scan cannot
        // lift a quarantine that a held change needs.
        if (annotationGuard != null) {
            annotationGuard.holdChanges(server, tools);
        }
        // A hint that contradicts the tool's name, description or schema is flagged and audited. After the
        // guard, so a held hint is checked as the pending claim it is. It changes nothing in the catalog.
        if (contradictionCheck != null) {
            contradictionCheck.check(server, tools);
        }
        // Read the catalog before returning it. The caller persists whatever comes back, so a
        // verdict reached here rides the same write as the catalog it is a verdict on.
        if (poisoningScanner != null) {
            // Held tools are read too, as a new tool was before the hold; a finding quarantines the server.
            poisoningScanner.scanAndQuarantine(server, withHeld(server, tools));
        }
        return tools;
    }

    private static com.dvarahq.gateway.core.mcp.McpServerPins copyOf(com.dvarahq.gateway.core.mcp.McpServerPins p) {
        if (p == null) {
            return null;
        }
        var copy = new com.dvarahq.gateway.core.mcp.McpServerPins();
        copy.setTlsKeySha256(p.getTlsKeySha256());
        copy.setStdio(p.getStdio());
        copy.setStdioUnpinned(p.getStdioUnpinned());
        return copy;
    }

    /** The catalog and the tools held for approval, for the scan. The catalog itself when nothing is held. */
    static List<McpToolDefinition> withHeld(McpServer server, List<McpToolDefinition> tools) {
        if (server.getPendingTools() == null || server.getPendingTools().isEmpty()) {
            return tools;
        }
        List<McpToolDefinition> all = new ArrayList<>(tools);
        all.addAll(server.getPendingTools());
        return all;
    }

    /** C1 / synthesize from the stored OpenAPI spec; no upstream call. */
    private List<McpToolDefinition> fromOpenApiSpec(McpServer server) {
        OpenApiToolSynthesizer.Result result = synthesizer.synthesize(
                server.getOpenApiSpec() != null ? server.getOpenApiSpec() : "");
        List<McpToolDefinition> tools = new ArrayList<>();
        for (OpenApiToolSynthesizer.SynthesizedOperation o : result.operations()) {
            tools.add(McpToolDefinition.builder()
                    .name(o.toolName()).description(o.description()).inputSchema(o.inputSchema()).build());
        }
        log.debug("MCP tool sync (REST_BRIDGE): server={} synthesized={} skipped={}",
                server.getServerId(), tools.size(), result.skipped().size());
        return tools;
    }

    /** What the cache decision is: the catalog is kept until the next sync, whatever the server says. */
    public static final String UNTIL_NEXT_SYNC = "until_next_sync";

    /** The last sync's cache decision per server, until the caller takes it for its audit record. */
    private final Map<String, Map<String, Object>> cacheDecisions = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The server's {@code ttlMs} and {@code cacheScope} are recorded, never used. The catalog is what the gateway
     * holds and scans on every sync; if the server's {@code ttlMs} decided when the next sync happens, the entity
     * whose integrity is checked would choose how often it is checked. So nothing here waits for a TTL, and a sync
     * always reads the server again.
     */
    private void recordCacheDecision(McpServer server, NativeMcpUpstreamConnector.ToolList hints) {
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("cache_decision", UNTIL_NEXT_SYNC);
        if (hints != null && hints.ttlMs() != null) {
            decision.put("upstream_ttl_ms", hints.ttlMs());
        }
        if (hints != null && hints.cacheScope() != null) {
            decision.put("upstream_cache_scope", hints.cacheScope());
        }
        if (decision.size() > 1) {
            log.info("MCP tool sync: server={} sent ttlMs={} cacheScope={}; not used, the catalog is kept until the "
                    + "next sync", server.getServerId(), decision.get("upstream_ttl_ms"),
                    decision.get("upstream_cache_scope"));
        }
        cacheDecisions.put(decisionKey(server), decision);
    }

    @Override
    public Map<String, Object> takeCacheDecision(McpServer server) {
        Map<String, Object> decision = cacheDecisions.remove(decisionKey(server));
        return decision != null ? decision : Map.of();
    }

    private static String decisionKey(McpServer server) {
        return server.getId() != null ? server.getId() : server.getWorkspaceId() + "/" + server.getServerId();
    }

    /**
     * A real MCP session. The connector owns {@code initialize} and the client pool, so a sync
     * reuses whatever session the proxy already holds rather than opening a second one.
     */
    private List<McpToolDefinition> fromNativeSession(McpSchema.ListToolsResult result, boolean apps) {
        List<McpToolDefinition> tools = new ArrayList<>();
        if (result == null || result.tools() == null) {
            return tools;
        }
        for (McpSchema.Tool tool : result.tools()) {
            tools.add(McpToolDefinition.builder()
                    .name(tool.name())
                    .description(tool.description())
                    .inputSchema(toMap(tool.inputSchema()))
                    .outputSchema(toMap(tool.outputSchema()))
                    .annotations(toMap(tool.annotations()))
                    // Of a tool's _meta, only MCP Apps' resourceUri and visibility, and only with Apps in use.
                    .ui(apps ? com.dvarahq.mcp.core.apps.McpApps.toolUi(tool.meta()) : null)
                    .build());
        }
        return tools;
    }

    /** The plain-REST shape: POST {url}/tools/list. */
    private Map<String, Object> fetchRest(McpServer server, String suppliedPullToken) throws Exception {
        String base = server.getUrl();
        String url = base.endsWith("/") ? base + "tools/list" : base + "/tools/list";

        RestClient.RequestBodySpec spec = restClient.post()
                .uri(url)
                .contentType(MediaType.APPLICATION_JSON);
        String credential = resolveCredential(server, suppliedPullToken);
        // The credential where the server puts it, and its static headers.
        McpUpstreamAuthHeaders.apply(withSyncHeaders(server, credential), credential, spec::header);
        var signer = com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.signer(server, credential, clockSkew);
        if (signer != null) {
            // The sync is signed as a call is, last, by UpstreamSigV4Interceptor
            spec.attribute(com.dvarahq.gateway.core.aws.UpstreamSigV4Signer.ATTRIBUTE, signer);
        }

        String responseBody = spec.body(Map.of()).retrieve().body(String.class);
        return JsonMapper.instance().readValue(responseBody != null ? responseBody : "{}", MAP_TYPE);
    }

    /** The caching hints a REST server put beside its tools, at the top level or under {@code result}. */
    private static NativeMcpUpstreamConnector.ToolList restHints(Map<String, Object> parsed) {
        Map<?, ?> holder = parsed.get("tools") instanceof List<?> || !(parsed.get("result") instanceof Map<?, ?> r)
                ? parsed : r;
        Long ttlMs = NativeMcpUpstreamConnector.ttlOf(holder.get("ttlMs"));
        String cacheScope = holder.get("cacheScope") instanceof String scope ? scope : null;
        return ttlMs == null && cacheScope == null ? null
                : new NativeMcpUpstreamConnector.ToolList(null, ttlMs, cacheScope);
    }

    private List<McpToolDefinition> fromRestResponse(McpServer server, Map<String, Object> parsed) {
        List<?> toolsList = extractTools(parsed);
        if (toolsList == null) {
            // Deliberately a warning and an empty list rather than a throw: a server that offers
            // no tools is legitimate. The caller cannot tell the two apart, which is why the
            // shapes above are both accepted — narrowing the parser is what made this silent.
            log.warn("MCP tool sync: no 'tools' array in the response from {} (looked at the top "
                    + "level and under 'result')", server.getServerId());
            return List.of();
        }

        List<McpToolDefinition> tools = new ArrayList<>();
        for (Object item : toolsList) {
            if (item instanceof Map<?, ?> toolMap) {
                tools.add(McpToolDefinition.builder()
                        .name(asString(toolMap.get("name")))
                        .description(asString(toolMap.get("description")))
                        .inputSchema(asMap(toolMap.get("inputSchema")))
                        .outputSchema(asMap(toolMap.get("outputSchema")))
                        .annotations(asMap(toolMap.get("annotations")))
                        .build());
            }
        }
        return tools;
    }

    /** Accepts {@code {"tools":[…]}} and the JSON-RPC {@code {"result":{"tools":[…]}}} envelope. */
    private static List<?> extractTools(Map<String, Object> parsed) {
        if (parsed.get("tools") instanceof List<?> direct) {
            return direct;
        }
        if (parsed.get("result") instanceof Map<?, ?> result && result.get("tools") instanceof List<?> nested) {
            return nested;
        }
        return null;
    }

    /** Null resolves nothing for a workspace-owned server. */
    private com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials;

    public void setOwnedCredentials(com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials) {
        this.ownedCredentials = ownedCredentials;
    }

    /** Each host's clock skew for SigV4 servers. */
    private com.dvarahq.gateway.core.aws.AwsClockSkew clockSkew = new com.dvarahq.gateway.core.aws.AwsClockSkew();

    public void setClockSkew(com.dvarahq.gateway.core.aws.AwsClockSkew clockSkew) {
        if (clockSkew != null) {
            this.clockSkew = clockSkew;
        }
    }

    /** The gateway's own AWS identity, for servers that sign with it. Null fails their sync. */
    private com.dvarahq.gateway.core.aws.AwsGatewayCredentials gatewayCredentials;

    public void setGatewayCredentials(com.dvarahq.gateway.core.aws.AwsGatewayCredentials gatewayCredentials) {
        this.gatewayCredentials = gatewayCredentials;
    }

    /**
     * A catalog pull's token, for a record whose {@code credentialRef} names it. An add-on may set the
     * rules and the signer; the default names no reference, so every {@code credentialRef} is a stored credential.
     */
    private com.dvarahq.gateway.core.mcp.McpCatalogPull catalogPull = com.dvarahq.gateway.core.mcp.McpCatalogPull.NONE;

    public void setCatalogPull(com.dvarahq.gateway.core.mcp.McpCatalogPull catalogPull) {
        this.catalogPull = catalogPull != null ? catalogPull : com.dvarahq.gateway.core.mcp.McpCatalogPull.NONE;
    }

    /** Obtains OAuth tokens for servers that use client credentials. Null fails their sync. */
    private com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient tokenClient;

    public void setTokenClient(com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient tokenClient) {
        this.tokenClient = tokenClient;
    }

    /**
     * A sync is not a request, so there is no caller token to delegate — an {@code auth_mode} of
     * DELEGATED resolves nothing here and the fetch is made unauthenticated. That is correct
     * rather than a limitation: a delegated server's catalog is whatever it shows an anonymous
     * caller, and using some other workspace user's token to populate a shared catalog would be
     * worse than showing less.
     */
    private String resolveCredential(McpServer server) {
        return resolveCredential(server, null);
    }

    /**
     * The same, with a catalog-pull token the control plane minted when it handed this sync to a gateway.
     * With one, a catalog-pull record authenticates with it and nothing is signed here; without one,
     * the token is signed here, as before.
     */
    private String resolveCredential(McpServer server, String suppliedPullToken) {
        if (com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.applies(server)) {
            // The sync signs as a call does. Credentials that cannot be had fail the sync; it is never fetched
            // unsigned.
            String ref = server.getCredentialRef();
            String stored = ref == null || ref.isBlank() ? null
                    : com.dvarahq.gateway.core.credential.CredentialReferences
                            .resolve(server.getWorkspaceId(), ref, secretProvider, ownedCredentials).orElse(null);
            var outcome = com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.prepare(server, stored, gatewayCredentials);
            if (outcome instanceof com.dvarahq.gateway.core.aws.UpstreamSigV4Access.Refused refused) {
                throw new IllegalStateException(com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.FAILED_CODE + ": "
                        + refused.message());
            }
            return ((com.dvarahq.gateway.core.aws.UpstreamSigV4Access.Ready) outcome).credential();
        }
        if (com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.applies(server)) {
            // The sync authenticates with an OAuth token as a call does. No token fails the sync; it is never
            // fetched unauthenticated or with another credential instead.
            var outcome = com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.obtain(server, tokenClient,
                    r -> com.dvarahq.gateway.core.credential.CredentialReferences
                            .resolve(server.getWorkspaceId(), r, secretProvider, ownedCredentials));
            if (outcome instanceof com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.Refused refused) {
                throw new IllegalStateException(com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.FAILED_CODE + ": "
                        + refused.message());
            }
            return ((com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.Obtained) outcome).token();
        }
        String ref = server.getCredentialRef();
        if (ref == null || ref.isBlank()) {
            return null;
        }
        if (catalogPull.names(ref)) {
            return catalogPull.token(server, suppliedPullToken);
        }
        try {
            // The sync sends this to the server's URL, exactly as a tool call does, so it follows
            // the same rule — a workspace's server resolves only a credential that workspace owns.
            return com.dvarahq.gateway.core.credential.CredentialReferences
                    .resolve(server.getWorkspaceId(), ref, secretProvider, ownedCredentials).orElse(null);
        } catch (Exception e) {
            log.warn("MCP tool sync: could not resolve credential '{}' for server {} — fetching "
                    + "unauthenticated: {}", ref, server.getServerId(), e.getMessage());
            return null;
        }
    }

    /**
     * The server with the headers a sync sends: its literal and secret headers. A sync has no caller, so a
     * templated or forwarded header is not sent. A header that cannot be sent fails the sync, as it refuses a call.
     */
    private McpServer withSyncHeaders(McpServer server, String credential) {
        if (server.getUpstreamAuth() == null || server.getUpstreamAuth().isEmpty()) {
            return server;
        }
        var resolution = McpUpstreamAuthHeaders.resolve(server, null, credential,
                ref -> com.dvarahq.gateway.core.credential.CredentialReferences
                        .resolve(server.getWorkspaceId(), ref, secretProvider, ownedCredentials),
                tokenClient != null && tokenClient.authorizationCodeAvailable());
        if (resolution instanceof McpUpstreamAuthHeaders.Refused refused) {
            throw new IllegalStateException(refused.message());
        }
        return server.toBuilder().callHeaders(((McpUpstreamAuthHeaders.Resolved) resolution).headers()).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static String asString(Object o) {
        return o instanceof String s ? s : null;
    }

    /** SDK record → plain map, so nothing downstream depends on the MCP SDK's types. */
    private static Map<String, Object> toMap(Object sdkValue) {
        if (sdkValue == null) {
            return null;
        }
        try {
            return JsonMapper.instance().convertValue(sdkValue, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            log.debug("Could not convert {} to a map: {}", sdkValue.getClass().getSimpleName(), e.getMessage());
            return null;
        }
    }
}
