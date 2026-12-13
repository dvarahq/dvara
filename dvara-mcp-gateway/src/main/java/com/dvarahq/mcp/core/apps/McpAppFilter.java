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
package com.dvarahq.mcp.core.apps;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Governs what an MCP App needs from the gateway: its {@code ui://} template and its app-only tools.
 *
 * <p>A host fetches the template with {@code resources/read}, and the app's own tool calls reach the server through
 * the host as ordinary {@code tools/call} requests, so they run the whole chain like any other call. This filter adds
 * what is particular to Apps:</p>
 * <ul>
 *   <li><b>A template is read only with MCP Apps in use</b>: the caller was granted {@code io.modelcontextprotocol/ui}
 *       (its declaration, the workspace allow-list and policy) and the server declares it. Checked before the call and
 *       again after it, on the extension negotiated with the upstream.</li>
 *   <li><b>A template must be the one approved</b>: its hash must equal the {@code uiResourceHash} pinned at sync on a
 *       tool that points to it ({@code not_pinned}, {@code changed}). A changed template is held at the next sync as
 *       any changed definition is.</li>
 *   <li><b>It must pass the template checks</b> ({@link McpAppTemplate#check}): the MIME type, the size, and every CSP
 *       domain and permission on the workspace's lists ({@link McpAppLimits}).</li>
 *   <li><b>Its HTML is scanned.</b> A {@code blob} is decoded into {@code text}, so the injection (650) and PII (600)
 *       filters read the HTML as they read any result. A listing's {@code _meta.ui} is removed: the host takes the
 *       checked one from the read.</li>
 *   <li><b>An app-only tool is called only with MCP Apps</b>. "Host MUST NOT include tools in the agent's tool list
 *       when their visibility does not include "model"". A caller without Apps never sees such a tool, so a call to
 *       one is refused ({@code app_only_tool}).</li>
 *   <li><b>A per-server or per-tool rule can narrow it</b> ({@link McpAppRules}). Where the workspace's
 *       {@code mcp.apps.rules} deny Apps for a tool, a call to it is treated as a call without Apps, and a template
 *       that no allowed tool points to is refused ({@code policy_denied}; {@code policy_error} when the rules cannot
 *       be read) before the upstream is asked. A rule never grants what the checks above refuse.</li>
 * </ul>
 * Each refusal is {@value #REFUSED_EVENT}. It sits at 796, just inside the extension relay (797), so it sees the
 * result has removed what was not negotiated, and before the output filters scan it.
 */
public class McpAppFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpAppFilter.class);

    public static final String REFUSED_EVENT = "MCP_APP_REFUSED";
    /** The error code a refusal carries. */
    public static final String REFUSED_CODE = "MCP_APP_REFUSED";
    public static final String NOT_NEGOTIATED = "not_negotiated";
    public static final String NOT_PINNED = "not_pinned";
    public static final String CHANGED = "changed";
    public static final String APP_ONLY_TOOL = "app_only_tool";
    /** A per-server or per-tool rule ({@code mcp.apps.rules}) denies MCP Apps here. */
    public static final String POLICY_DENIED = "policy_denied";
    /** The workspace's rules could not be read, so MCP Apps is refused. */
    public static final String POLICY_ERROR = "policy_error";

    private final McpAppLimits limits;
    private final AuditWriter auditWriter;
    private final Clock clock;

    public McpAppFilter(McpAppLimits limits, AuditWriter auditWriter, Clock clock) {
        this.limits = limits != null ? limits : McpAppLimits.none();
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        String operation = request.getOperation();
        if ("tools/call".equals(operation)) {
            McpToolDefinition tool = tool(request.getResolvedServer(), request.getToolName());
            if (tool != null && tool.getUi() != null && !McpApps.modelVisible(tool.getUi())
                    && !(McpApps.granted(request) && McpApps.declaredBy(request.getResolvedServer())
                    && limits.rulesFor(request.getWorkspaceId()).allows(request.getServerId(), tool.getName()))) {
                return refuse(request, APP_ONLY_TOOL, "Tool '" + request.getToolName() + "' is only for MCP Apps ("
                        + McpApps.EXTENSION_ID + "), and this request does not use the extension.", null, List.of());
            }
            return chain.doFilter(request);
        }
        if ("resources/list".equals(operation)) {
            return listing(chain.doFilter(request));
        }
        Object uri = request.getBody() != null ? request.getBody().get("uri") : null;
        if (!"resources/read".equals(operation) || !McpApps.isTemplate(uri)) {
            return chain.doFilter(request);
        }
        String templateUri = (String) uri;
        if (!McpApps.granted(request) || !McpApps.declaredBy(request.getResolvedServer())) {
            return refuse(request, NOT_NEGOTIATED, notNegotiated(), templateUri, List.of());
        }
        McpResponse denied = ruleDenies(request, templateUri);
        if (denied != null) {
            return denied;
        }
        McpResponse response = chain.doFilter(request);
        if (response == null || response.getBody() == null || response.getHttpStatus() >= 400
                || response.getErrorCode() != null || "input_required".equals(response.getBody().get("resultType"))) {
            return response;
        }
        if (!McpApps.negotiated(request)) {
            // The server's live server/discover did not declare it, or it is a handshake server.
            return refuse(request, NOT_NEGOTIATED, notNegotiated(), templateUri, List.of());
        }
        return template(request, response, templateUri);
    }

    /**
     * A template is served only when the workspace's rules allow Apps for at least one tool of the server that
     * points to it. A template no tool points to is left to the pin check, which refuses it as {@code not_pinned}.
     */
    private McpResponse ruleDenies(McpRequest request, String templateUri) {
        McpAppRules rules = limits.rulesFor(request.getWorkspaceId());
        if (rules.unreadable()) {
            return refuse(request, POLICY_ERROR, "The workspace's MCP Apps rules could not be read, so no MCP App "
                    + "is served. The tools still work as text.", templateUri, List.of());
        }
        List<String> denying = new ArrayList<>();
        McpServer server = request.getResolvedServer();
        if (server == null || server.getToolCatalog() == null) {
            return null;
        }
        for (McpToolDefinition tool : server.getToolCatalog()) {
            if (templateUri.equals(McpApps.resourceUri(tool))) {
                if (rules.allows(request.getServerId(), tool.getName())) {
                    return null;
                }
                denying.add(String.valueOf(rules.deciding(request.getServerId(), tool.getName())));
            }
        }
        if (denying.isEmpty()) {
            return null;
        }
        return refuse(request, POLICY_DENIED, "The workspace's MCP Apps rules deny this App for server '"
                + request.getServerId() + "' (" + String.join("; ", new java.util.LinkedHashSet<>(denying))
                + "). The tools still work as text.", templateUri, List.copyOf(new java.util.LinkedHashSet<>(denying)));
    }

    private static String notNegotiated() {
        return "An MCP App template is read only with MCP Apps (" + McpApps.EXTENSION_ID + ") in use: declare it in "
                + "the request's _meta, and the workspace and the server must allow it.";
    }

    @SuppressWarnings("unchecked")
    private McpResponse template(McpRequest request, McpResponse response, String templateUri) {
        List<String> pins = pins(request.getResolvedServer(), templateUri);
        McpAppLimits.Allowed allowed = limits.forWorkspace(request.getWorkspaceId());
        Map<String, Object> body = new LinkedHashMap<>(response.getBody());
        List<Object> contents = new ArrayList<>();
        if (body.get("contents") instanceof List<?> listed) {
            for (Object item : listed) {
                if (!(item instanceof Map<?, ?> m) || !McpApps.isTemplate(m.get("uri"))) {
                    contents.add(item);
                    continue;
                }
                McpAppTemplate t = McpAppTemplate.of((Map<String, Object>) m);
                McpAppTemplate.Problem problem = t.check(allowed);
                if (problem != null) {
                    return refuse(request, problem.reason(), problem.message(), templateUri, problem.values());
                }
                if (pins.isEmpty()) {
                    return refuse(request, NOT_PINNED, "This MCP App template has not been approved: no tool "
                            + "of the server points to it with a pinned hash. Sync the server's tools.", templateUri,
                            List.of());
                }
                String hash = t.hash();
                if (!pins.contains(hash)) {
                    return refuse(request, CHANGED, "This MCP App template differs from the approved one. The "
                            + "change waits for approval at the server's next tool sync.", templateUri,
                            List.of(hash));
                }
                Map<String, Object> content = new LinkedHashMap<>((Map<String, Object>) m);
                if (t.fromBlob()) {
                    // So the injection and PII filters read the HTML, not its base64.
                    content.remove("blob");
                    content.put("text", t.html());
                }
                contents.add(content);
            }
        }
        body.put("contents", contents);
        response.setBody(body);
        return response;
    }

    /** A listing's {@code _meta.ui} is the server's unchecked default; the host takes the checked one from the read. */
    @SuppressWarnings("unchecked")
    private static McpResponse listing(McpResponse response) {
        if (response == null || response.getBody() == null || !(response.getBody().get("resources") instanceof List<?> l)) {
            return response;
        }
        boolean changed = false;
        List<Object> kept = new ArrayList<>();
        for (Object item : l) {
            if (item instanceof Map<?, ?> m && McpApps.isTemplate(m.get("uri"))
                    && m.get("_meta") instanceof Map<?, ?> meta && meta.containsKey(McpApps.META_KEY)) {
                Map<String, Object> entry = new LinkedHashMap<>((Map<String, Object>) m);
                Map<String, Object> rest = new LinkedHashMap<>((Map<String, Object>) meta);
                rest.remove(McpApps.META_KEY);
                if (rest.isEmpty()) {
                    entry.remove("_meta");
                } else {
                    entry.put("_meta", rest);
                }
                kept.add(entry);
                changed = true;
            } else {
                kept.add(item);
            }
        }
        if (changed) {
            Map<String, Object> body = new LinkedHashMap<>(response.getBody());
            body.put("resources", kept);
            response.setBody(body);
        }
        return response;
    }

    /** The template hashes pinned on the approved tools that point to a template. */
    static List<String> pins(McpServer server, String templateUri) {
        List<String> pins = new ArrayList<>();
        if (server != null && server.getToolCatalog() != null) {
            for (McpToolDefinition tool : server.getToolCatalog()) {
                if (templateUri.equals(McpApps.resourceUri(tool)) && tool.getUiResourceHash() != null) {
                    pins.add(tool.getUiResourceHash());
                }
            }
        }
        return pins;
    }

    private static McpToolDefinition tool(McpServer server, String name) {
        if (server == null || server.getToolCatalog() == null || name == null) {
            return null;
        }
        for (McpToolDefinition tool : server.getToolCatalog()) {
            if (name.equals(tool.getName())) {
                return tool;
            }
        }
        return null;
    }

    private McpResponse refuse(McpRequest request, String reason, String message, String uri, List<String> values) {
        log.warn("MCP App refused: workspace={} server={} operation={} uri={} tool={} reason={}",
                request.getWorkspaceId(), request.getServerId(), request.getOperation(), uri, request.getToolName(),
                reason);
        if (auditWriter != null) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("server_id", request.getServerId());
                payload.put("operation", request.getOperation());
                if (request.getToolName() != null) {
                    payload.put("tool_name", request.getToolName());
                }
                if (uri != null) {
                    payload.put("resource_uri", McpAppTemplate.clean(uri));
                }
                payload.put("reason", reason);
                if (!values.isEmpty()) {
                    payload.put(CHANGED.equals(reason) ? "served_hash" : "values",
                            CHANGED.equals(reason) ? values.get(0) : values);
                }
                if (request.getTraceId() != null) {
                    payload.put("trace_id", request.getTraceId());
                }
                auditWriter.write(new AuditEvent(Ids.newId(), clock.instant(), request.getWorkspaceId(),
                        REFUSED_EVENT, payload));
            } catch (RuntimeException e) {
                // The refusal stands either way.
                log.warn("Failed to write {} audit event: {}", REFUSED_EVENT, e.getMessage());
            }
        }
        return McpResponse.builder()
                .httpStatus(403)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error", "code", "mcp_app_refused",
                        "reason", reason)))
                .latencyMs(0).responseBytes(0)
                .errorCode(REFUSED_CODE).errorMessage(message)
                .build();
    }

    @Override
    public int order() {
        // Just inside the extension relay (797): the result removed what was not negotiated, before the
        // input request (795), output schema (790), injection (650) and PII (600) filters read it.
        return 796;
    }
}
