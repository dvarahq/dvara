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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The sunset of the legacy HTTP+SSE transport for upstream MCP servers ({@code transport=SSE}).
 *
 * <p>MCP 2026-07-28 deprecates the transport, and the specification keeps a deprecated feature for at least 12
 * months. An operator running a server on it needs a date, not an annotation. Until the sunset date a call or a tool
 * sync over SSE works as before; each use is logged at WARN and written as {@value #EVENT_TYPE}, at most once a day
 * per workspace and server on this pod. From the sunset date (UTC) the gateway refuses to use SSE: a call is answered
 * 410 {@value #REFUSED_CODE}, a sync fails with {@code MCP_TRANSPORT_SUNSET}, and both are recorded. The date is
 * {@code dvara.mcp-gateway.legacy-sse-sunset}, by default {@link #DEFAULT_SUNSET}.
 *
 * <p>Only {@code SSE} is the legacy transport. The deprecated {@code HTTP_SSE} value is an old name for {@code REST}
 * and is routed as REST, so it is not touched here.
 */
public class LegacyTransportSunset {

    private static final Logger log = LoggerFactory.getLogger(LegacyTransportSunset.class);

    public static final String EVENT_TYPE = "MCP_DEPRECATED_TRANSPORT_USED";
    public static final String REFUSED_CODE = "mcp_transport_sunset";
    public static final String SYNC_REFUSED_CODE = "MCP_TRANSPORT_SUNSET";
    /** The revision that deprecates the transport. */
    public static final String DEPRECATED_IN = "2026-07-28";
    /** The earliest date the specification may remove it: 12 months after it was deprecated. */
    public static final LocalDate DEFAULT_SUNSET = LocalDate.parse("2027-07-28");

    static final Duration RECORD_EVERY = Duration.ofHours(24);
    private static final int MAX_REMEMBERED = 10_000;

    private final LocalDate sunset;
    private final AuditWriter auditWriter;
    private final Clock clock;
    private final Map<String, Instant> lastRecorded = new ConcurrentHashMap<>();

    /**
     * @param sunset      the first day (UTC) the transport is refused; null means {@link #DEFAULT_SUNSET}
     * @param auditWriter where uses are recorded; null logs them only
     */
    public LegacyTransportSunset(LocalDate sunset, AuditWriter auditWriter, Clock clock) {
        this.sunset = sunset != null ? sunset : DEFAULT_SUNSET;
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public LocalDate sunset() {
        return sunset;
    }

    /**
     * The refusal for a call to this server, or empty when the call may go ahead. A call over SSE before the sunset
     * goes ahead and is recorded; one on or after it is refused and recorded.
     */
    public Optional<McpResponse> refusal(McpServer server, String operation, String traceId) {
        if (!isLegacy(server)) {
            return Optional.empty();
        }
        boolean refused = isPast();
        record(server, operation, traceId, refused);
        if (!refused) {
            return Optional.empty();
        }
        String message = message(server);
        return Optional.of(McpResponse.builder()
                .httpStatus(410)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error", "code", REFUSED_CODE)))
                .latencyMs(0)
                .responseBytes(0)
                .errorCode(REFUSED_CODE)
                .errorMessage(message)
                .build());
    }

    /** A tool sync over SSE: recorded before the sunset, refused from it. */
    public void checkSync(McpServer server) {
        if (!isLegacy(server)) {
            return;
        }
        boolean refused = isPast();
        record(server, "tools/sync", null, refused);
        if (refused) {
            throw new GatewayException(SYNC_REFUSED_CODE, message(server));
        }
    }

    private static boolean isLegacy(McpServer server) {
        return server != null && server.getTransport() == McpTransport.SSE;
    }

    private boolean isPast() {
        return !LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).isBefore(sunset);
    }

    private String message(McpServer server) {
        return "MCP server '" + server.getServerId() + "' uses the legacy HTTP+SSE transport, which MCP "
                + DEPRECATED_IN + " deprecated and this gateway stopped using on " + sunset
                + ". Register the server with transport=STREAMABLE_HTTP.";
    }

    private void record(McpServer server, String operation, String traceId, boolean refused) {
        Instant now = clock.instant();
        String key = server.getWorkspaceId() + "|" + server.getServerId() + "|" + refused;
        Instant last = lastRecorded.get(key);
        if (last != null && Duration.between(last, now).compareTo(RECORD_EVERY) < 0) {
            return;
        }
        if (lastRecorded.size() >= MAX_REMEMBERED) {
            lastRecorded.clear();
        }
        lastRecorded.put(key, now);
        if (refused) {
            log.warn("MCP server '{}' (workspace {}) uses the legacy HTTP+SSE transport; refused since {}. "
                    + "Register it with transport=STREAMABLE_HTTP.", server.getServerId(), server.getWorkspaceId(), sunset);
        } else {
            log.warn("MCP server '{}' (workspace {}) uses the legacy HTTP+SSE transport, deprecated by MCP {}. "
                    + "The gateway stops using it on {}. Register it with transport=STREAMABLE_HTTP.",
                    server.getServerId(), server.getWorkspaceId(), DEPRECATED_IN, sunset);
        }
        if (auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", server.getServerId());
        payload.put("transport", McpTransport.SSE.name());
        payload.put("operation", operation);
        payload.put("deprecated_in", DEPRECATED_IN);
        payload.put("sunset", sunset.toString());
        payload.put("refused", refused);
        if (traceId != null) {
            payload.put("trace_id", traceId);
        }
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), now, server.getWorkspaceId(), EVENT_TYPE, payload));
        } catch (RuntimeException e) {
            log.warn("Could not record {} for MCP server '{}': {}", EVENT_TYPE, server.getServerId(), e.toString());
        }
    }
}
