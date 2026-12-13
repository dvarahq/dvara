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
import com.dvarahq.core.id.Ids;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records a client's use of the MCP features that the 2026-07-28 revision deprecates: Roots, Sampling
 * and Logging. The gateway offers none of them. A client that still relies on one gets the same
 * answers as before; the use is logged at WARN and written as {@value #EVENT_TYPE}, so an operator can
 * find who depends on a feature before the specification removes it (not before 2027-07-28).
 *
 * <p>The same workspace, feature, usage, method and client is recorded at most once per
 * {@link #RECORD_EVERY} on this pod. Most desktop clients declare {@code roots} on every connection,
 * and one row per connection would bury the fact in repeats. A failed audit write never fails the
 * request.</p>
 *
 * <p>The posture, the dates and what to use instead are in
 * {@code docs/claude/abstractions-mcp/deprecations.md}.</p>
 */
public class DeprecatedMcpFeatures {

    private static final Logger log = LoggerFactory.getLogger(DeprecatedMcpFeatures.class);

    public static final String EVENT_TYPE = "MCP_DEPRECATED_FEATURE_USED";
    /** The revision that deprecates the three features. */
    public static final String DEPRECATED_IN = "2026-07-28";
    /** The specification keeps a deprecated feature for at least 12 months. */
    public static final String REMOVAL_NOT_BEFORE = "2027-07-28";

    static final Duration RECORD_EVERY = Duration.ofHours(24);
    /** Bounds the memory of what was recorded; past it the memory starts again. */
    private static final int MAX_REMEMBERED = 10_000;

    /** The notification a client sends when its roots change. */
    static final String ROOTS_LIST_CHANGED = "notifications/roots/list_changed";

    private final AuditWriter auditWriter;
    private final Clock clock;
    private final Map<String, Instant> lastRecorded = new ConcurrentHashMap<>();

    /** @param auditWriter where uses are recorded; null logs them only */
    public DeprecatedMcpFeatures(AuditWriter auditWriter) {
        this(auditWriter, Clock.systemUTC());
    }

    public DeprecatedMcpFeatures(AuditWriter auditWriter, Clock clock) {
        this.auditWriter = auditWriter;
        this.clock = clock;
    }

    /** {@code initialize}: a declared {@code roots} or {@code sampling} capability is a use. */
    public void onInitialize(String workspaceId, McpSchema.InitializeRequest init, String traceId) {
        if (init == null || init.capabilities() == null) {
            return;
        }
        McpSchema.Implementation client = init.clientInfo();
        if (init.capabilities().roots() != null) {
            record(workspaceId, "roots", "client_capability", null, client, init.protocolVersion(), traceId);
        }
        if (init.capabilities().sampling() != null) {
            record(workspaceId, "sampling", "client_capability", null, client, init.protocolVersion(), traceId);
        }
    }

    /**
     * A request for a method of a deprecated feature ({@code logging/setLevel}, and any other
     * {@code logging/}, {@code roots/} or {@code sampling/} method). Records it and returns the feature,
     * or returns null when the method is not one.
     */
    public String onMethod(String workspaceId, String method, String traceId) {
        String feature = featureOf(method);
        if (feature != null) {
            record(workspaceId, feature, "method", method, null, null, traceId);
        }
        return feature;
    }

    /**
     * Any request's {@code _meta}. From 2026-07-28 there is no {@code initialize}: a client sends its capabilities
     * in {@code _meta} on each request, and sets a log level there instead of calling {@code logging/setLevel}.
     */
    @SuppressWarnings("unchecked")
    public void onRequestMeta(String workspaceId, Object params, String traceId) {
        if (!(params instanceof Map<?, ?> p) || !(p.get("_meta") instanceof Map<?, ?> meta)) {
            return;
        }
        McpSchema.Implementation client = null;
        if (meta.get(META_CLIENT_INFO) instanceof Map<?, ?> info) {
            client = new McpSchema.Implementation(String.valueOf(info.get("name")),
                    info.get("version") != null ? String.valueOf(info.get("version")) : null);
        }
        String version = meta.get(META_PROTOCOL_VERSION) != null ? String.valueOf(meta.get(META_PROTOCOL_VERSION)) : null;
        if (meta.get(META_CLIENT_CAPABILITIES) instanceof Map<?, ?> caps) {
            if (caps.get("roots") != null) {
                record(workspaceId, "roots", "client_capability", null, client, version, traceId);
            }
            if (caps.get("sampling") != null) {
                record(workspaceId, "sampling", "client_capability", null, client, version, traceId);
            }
        }
        if (meta.get(META_LOG_LEVEL) != null) {
            record(workspaceId, "logging", "request_meta", null, client, version, traceId);
        }
    }

    static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    static final String META_LOG_LEVEL = "io.modelcontextprotocol/logLevel";

    /** {@code notifications/roots/list_changed} is a use of Roots. */
    public void onNotification(String workspaceId, String method, String traceId) {
        if (ROOTS_LIST_CHANGED.equals(method)) {
            record(workspaceId, "roots", "notification", method, null, null, traceId);
        }
    }

    static String featureOf(String method) {
        if (method == null) {
            return null;
        }
        String m = method.toLowerCase(Locale.ROOT);
        if (m.startsWith("logging/")) {
            return "logging";
        }
        if (m.startsWith("roots/")) {
            return "roots";
        }
        if (m.startsWith("sampling/")) {
            return "sampling";
        }
        return null;
    }

    private void record(String workspaceId, String feature, String usage, String method,
                        McpSchema.Implementation client, String requestedVersion, String traceId) {
        String clientName = client != null ? clean(client.name()) : null;
        String clientVersion = client != null ? clean(client.version()) : null;
        if (!due(String.join("|", String.valueOf(workspaceId), feature, usage, String.valueOf(method),
                String.valueOf(clientName), String.valueOf(clientVersion)))) {
            return;
        }
        log.warn("MCP client {} {} in workspace {} uses {} ({}{}), which MCP {} deprecates. The gateway does "
                        + "not support it; it may be removed from the specification from {}.",
                clientName != null ? clientName : "(unnamed)", clientVersion != null ? clientVersion : "",
                workspaceId, feature, usage, method != null ? " " + method : "", DEPRECATED_IN, REMOVAL_NOT_BEFORE);
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("feature", feature);
            payload.put("usage", usage);
            if (method != null) {
                payload.put("method", method);
            }
            if (clientName != null) {
                payload.put("client_name", clientName);
            }
            if (clientVersion != null) {
                payload.put("client_version", clientVersion);
            }
            if (requestedVersion != null) {
                payload.put("requested_protocol_version", requestedVersion);
            }
            payload.put("deprecated_in", DEPRECATED_IN);
            payload.put("removal_not_before", REMOVAL_NOT_BEFORE);
            payload.put("gateway_support", "none");
            if (traceId != null) {
                payload.put("trace_id", traceId);
            }
            auditWriter.write(new AuditEvent(Ids.newId(), clock.instant(), workspaceId, EVENT_TYPE, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", EVENT_TYPE, e.getMessage());
        }
    }

    /** The client names itself: no control characters in the log, and no more than 200 characters. */
    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String c = value.replaceAll("\\p{Cntrl}", "_");
        return c.length() > 200 ? c.substring(0, 200) : c;
    }

    /** True when this key was not recorded in the last {@link #RECORD_EVERY}; marks it recorded. */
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
}
