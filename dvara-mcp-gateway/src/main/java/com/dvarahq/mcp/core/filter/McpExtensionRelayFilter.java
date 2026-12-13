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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.extension.McpExtensionRelays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Passes an upstream server's extension data back to the caller only for an extension in use on the call.
 *
 * <p>MCP 2026-07-28: "Official extensions define additional {@code _meta} keys under the
 * {@code io.modelcontextprotocol/} prefix, and third-party extensions use their own vendor prefix", and an extension
 * is in use only when both sides advertise it. The gateway declared to the server only the extensions negotiated
 * for this call ({@code McpRequest.negotiatedExtensions}), so data for any other one should not be there. This filter
 * removes, from each {@code _meta} of the result (the result's own and each listed item's):</p>
 * <ul>
 *   <li>a key a relayed extension defines, when that extension was not negotiated on this call;</li>
 *   <li>an {@code io.modelcontextprotocol/} key that is neither reserved by the core protocol nor defined by a relayed
 *       extension: official extension data the gateway does not carry.</li>
 * </ul>
 * Any other key passes as before: a vendor key cannot be told apart from vendor metadata without a description of the
 * extension. Each removal is logged and written as {@value #UNDECLARED_EVENT}, at most once a day per workspace,
 * server, key and reason on this pod.
 *
 * <p>It sits just inside routing (order 797), so it sees the result as the server sent it, before the input request
 * (795), output schema (790), injection (650) and PII (600) filters read it.</p>
 */
public class McpExtensionRelayFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpExtensionRelayFilter.class);

    public static final String UNDECLARED_EVENT = "MCP_EXTENSION_UNDECLARED";
    /** The server sent data for a relayed extension it does not declare. */
    public static final String UNDECLARED_BY_SERVER = "undeclared_by_server";
    /** The server declares the extension, but it was not in use on this call. */
    public static final String NOT_NEGOTIATED = "not_negotiated";
    /** An {@code io.modelcontextprotocol/} key of no extension the gateway relays. */
    public static final String UNKNOWN_EXTENSION = "unknown_extension";

    /** The result fields whose items carry their own {@code _meta}. */
    static final List<String> ITEM_LISTS = List.of("content", "contents", "tools", "resources", "resourceTemplates",
            "prompts", "messages");
    /** The objects inside an item that carry their own {@code _meta}: an embedded resource, a prompt message's content. */
    static final List<String> NESTED = List.of("resource", "content");

    /** The operations whose result may hold a task's result in {@code result}. */
    static final Set<String> TASK_RESULT_OPERATIONS = Set.of("tasks/get");

    static final Duration RECORD_EVERY = Duration.ofHours(24);
    private static final int MAX_REMEMBERED = 10_000;

    private final McpExtensionRelays relays;
    private final AuditWriter auditWriter;
    private final Clock clock;
    private final Map<String, Instant> lastRecorded = new ConcurrentHashMap<>();

    public McpExtensionRelayFilter(McpExtensionRelays relays, AuditWriter auditWriter, Clock clock) {
        this.relays = relays != null ? relays : McpExtensionRelays.NONE;
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        McpResponse response = chain.doFilter(request);
        if (response == null || response.getBody() == null || response.getHttpStatus() >= 400
                || response.getErrorCode() != null) {
            return response;
        }
        List<Removal> removed = new ArrayList<>();
        Map<String, Object> body = relay(response.getBody(), request, removed);
        if (!removed.isEmpty()) {
            response.setBody(body);
            for (Removal removal : removed) {
                record(request, removal);
            }
        }
        return response;
    }

    /** One {@code _meta} key removed, and why. */
    record Removal(String metaKey, String extensionId, String reason) {
    }

    /** The result with every extension key it may not carry removed; the same map when nothing was removed. */
    Map<String, Object> relay(Map<String, Object> result, McpRequest request, List<Removal> removed) {
        int before = removed.size();
        Map<String, Object> copy = withMeta(result, request, removed);
        for (String field : ITEM_LISTS) {
            if (copy.get(field) instanceof List<?> items) {
                List<Object> kept = new ArrayList<>(items.size());
                int itemsBefore = removed.size();
                for (Object item : items) {
                    kept.add(item instanceof Map<?, ?> m ? item(asMap(m), request, removed) : item);
                }
                if (removed.size() > itemsBefore) {
                    copy.put(field, kept);
                }
            }
        }
        // A completed task carries the tool's result in its own "result", which is checked like a result.
        if (TASK_RESULT_OPERATIONS.contains(request.getOperation()) && copy.get("result") instanceof Map<?, ?> inner) {
            int innerBefore = removed.size();
            Map<String, Object> relayed = relay(asMap(inner), request, removed);
            if (removed.size() > innerBefore) {
                copy.put("result", relayed);
            }
        }
        return removed.size() > before ? copy : result;
    }

    private Map<String, Object> item(Map<String, Object> item, McpRequest request, List<Removal> removed) {
        Map<String, Object> copy = withMeta(item, request, removed);
        for (String nested : NESTED) {
            if (copy.get(nested) instanceof Map<?, ?> inner) {
                copy.put(nested, withMeta(asMap(inner), request, removed));
            }
        }
        return copy;
    }

    /** A copy of the object with its {@code _meta} filtered; the {@code _meta} is dropped when nothing is left in it. */
    private Map<String, Object> withMeta(Map<String, Object> object, McpRequest request, List<Removal> removed) {
        Map<String, Object> copy = new LinkedHashMap<>(object);
        if (!(object.get("_meta") instanceof Map<?, ?> meta)) {
            return copy;
        }
        Map<String, Object> kept = new LinkedHashMap<>();
        boolean changed = false;
        for (Map.Entry<?, ?> entry : meta.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Removal removal = decide(key, request);
            if (removal != null) {
                removed.add(removal);
                changed = true;
            } else {
                kept.put(key, entry.getValue());
            }
        }
        if (changed) {
            if (kept.isEmpty()) {
                copy.remove("_meta");
            } else {
                copy.put("_meta", kept);
            }
        }
        return copy;
    }

    /** Why a key is removed, or {@code null} when it stays. */
    Removal decide(String key, McpRequest request) {
        if (McpExtensionRelays.CORE_META_KEYS.contains(key)) {
            return null;
        }
        String owner = relays.ownerOf(key);
        if (owner != null) {
            Set<String> negotiated = request.getNegotiatedExtensions();
            if (negotiated != null && negotiated.contains(owner)) {
                return null;
            }
            Map<String, Object> upstream = request.getUpstreamExtensions();
            boolean declared = upstream != null && upstream.containsKey(owner);
            return new Removal(key, owner, declared ? NOT_NEGOTIATED : UNDECLARED_BY_SERVER);
        }
        if (key.startsWith(McpExtensionRelays.OFFICIAL_PREFIX)) {
            return new Removal(key, null, UNKNOWN_EXTENSION);
        }
        return null;
    }

    private void record(McpRequest request, Removal removal) {
        String metaKey = clean(removal.metaKey());
        if (!due(String.join("|", String.valueOf(request.getWorkspaceId()), String.valueOf(request.getServerId()),
                metaKey, removal.reason()))) {
            return;
        }
        log.warn("MCP server {} in workspace {} sent extension data the call did not negotiate; removed: key={} "
                        + "extension={} reason={}", request.getServerId(), request.getWorkspaceId(), metaKey,
                removal.extensionId(), removal.reason());
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("meta_key", metaKey);
            if (removal.extensionId() != null) {
                payload.put("extension_id", removal.extensionId());
            }
            payload.put("reason", removal.reason());
            if (request.getUpstreamExtensions() != null) {
                payload.put("upstream_extensions", request.getUpstreamExtensions().keySet().stream()
                        .map(McpExtensionRelayFilter::clean).sorted().toList());
            }
            if (request.getTraceId() != null) {
                payload.put("trace_id", request.getTraceId());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), clock.instant(), request.getWorkspaceId(),
                    UNDECLARED_EVENT, payload));
        } catch (Exception e) {
            // The data is removed either way; a failed audit write does not fail the call.
            log.warn("Failed to write {} audit event: {}", UNDECLARED_EVENT, e.getMessage());
        }
    }

    private boolean due(String key) {
        Instant now = clock.instant();
        if (lastRecorded.size() >= MAX_REMEMBERED) {
            lastRecorded.clear();
        }
        boolean[] due = {false};
        lastRecorded.compute(key, (k, last) -> {
            if (last == null || !now.isBefore(last.plus(RECORD_EVERY))) {
                due[0] = true;
                return now;
            }
            return last;
        });
        return due[0];
    }

    /** Server-supplied text: no control characters, at most 200 characters. */
    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String c = value.replaceAll("\\p{Cntrl}", "_");
        return c.length() > 200 ? c.substring(0, 200) : c;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    @Override
    public int order() {
        // Just inside routing (800), before the input request (795) and output schema (790) checks: the result as the
        // server sent it.
        return 797;
    }
}
